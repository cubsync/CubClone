import android.content.Context;
import android.os.UserManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CubClone —— 应用分身 CLI（AOSP clone profile）
 *
 * 用法（shell/root 均可，需 MANAGE_USERS）：
 *   app_process ... CubClone list
 *   app_process ... CubClone create <名字>
 *   app_process ... CubClone start  <uid>
 *   app_process ... CubClone remove <uid>
 *   app_process ... CubClone install <uid> <包名>
 *   app_process ... CubClone launch  <uid> <包名>
 */
public final class CubClone {

    private static final String CLONE = "android.os.usertype.profile.CLONE";
    /**
     * 降级档：内核还编着 sdcardfs 的 ROM 上，vold 给 clone 用户 bind
     * `/mnt/user/<uid>/emulated/<uid>/Android/data` 时，MediaProvider 的 FUSE
     * 对非属主（含 root）的 lookup 直接回 EACCES，整卷回滚成 unmountable。
     * 这类机型改用普通用户（独立存储）：功能可用，代价是不与主空间共享相册/文件。
     */
    private static final String PRIVATE = "android.os.usertype.full.SECONDARY";
    private static UserManager UM;
    private static Object PM;   // PackageManager

    public static void main(String[] args) {
        try {
            unsealHiddenApi();
            Context ctx = systemContext();
            if (ctx == null) { say("ERR no context"); return; }
            UM = (UserManager) ctx.getSystemService("user");
            PM = ctx.getPackageManager();

            String cmd = args.length > 0 ? args[0] : "list";
            switch (cmd) {
                case "list":    list(); break;
                case "create":  create(args[1], args.length > 2 ? args[2].split(",") : null); break;
                case "settle":  settle(Integer.parseInt(args[1])); break;
                case "start":   sh("am", "start-user", args[1]); break;
                case "remove":  remove(Integer.parseInt(args[1])); break;
                case "rename":  rename(Integer.parseInt(args[1]), args[2]); break;
                case "install": install(Integer.parseInt(args[1]), args[2]); break;
                case "launch":  launch(Integer.parseInt(args[1]), args[2]); break;
                default:
                    say("commands: list | create <name> | start <uid> | remove <uid>"
                            + " | install <uid> <pkg> | launch <uid> <pkg>");
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            say("ERR " + c);
            c.printStackTrace(System.out);
        }
    }

    // ---------- 命令 ----------

    private static void list() throws Exception {
        Method gu = UserManager.class.getMethod("getUsers");   // List<UserInfo>
        List<?> all = (List<?>) gu.invoke(UM);
        int n = 0;
        for (Object u : all) {
            String type = userTypeOf(u);
            String uid = uidOf(u);
            boolean hit = CLONE.equals(type)
                    || (PRIVATE.equals(type)
                    && sh("settings", "get", "--user", uid, "secure", "cubclone_owned").trim().startsWith("1"));
            say((hit ? "SPACE " : "      ") + u
                    + "   type=" + (type == null || type.isEmpty() ? "?" : type));
            if (hit) n++;
        }
        say("total=" + n);
    }

    /** userType 不是 public 字段，优先走 getUserType() */
    private static String userTypeOf(Object u) {
        try {
            Method m = u.getClass().getMethod("getUserType");
            return String.valueOf(m.invoke(u));
        } catch (Throwable ignored) {
            try { return String.valueOf(field(u, "userType")); }
            catch (Throwable t2) { return ""; }
        }
    }

    /**
     * 建空间。正常机型建 clone profile（与主空间共享存储、相册同一份）；
     * 建完立刻验存储，挂不上就删号重建为独立存储用户（见 {@link #PRIVATE}）。
     * 输出末行形如 `MODE=shared` / `MODE=private`，调用方据此提示用户。
     */
    /**
     * BFU（开机未解锁）时 /data 还没解密：emulated 卷一个都挂不上，
     * settings 也写不进去。这时建号只会白等 waitStorage 再降级成独立存储，
     * 所以直接拒绝并说清楚。应用内建号不会走到这里（应用只能在 AFU 运行）。
     */
    private static boolean bfu() {
        String v = sh("getprop", "sys.user.0.ce_available").trim();
        if ("true".equals(v)) return false;
        say("ERR 设备处于 BFU（开机未解锁），存储未解密 —— 先解锁屏幕再建空间");
        return true;
    }

    private static void create(String name, String[] disallow) throws Exception {
        if (bfu()) return;

        int uid = -1;
        Object info = null;

        // AOSP 正规路径：clone 是 parent（user 0）的 profile，只有把 parentId 传下去，
        // UserManagerService 才会写 profileGroupId=0。这个字段是同屏的硬前提：
        // 没有父组的 clone 只是一个带 PROFILE 标志的孤儿用户，启动后永远停在
        // INITIALIZING、进程不建、visible=false（2026-11-25 测试机 实测）。
        Method m = pick("createProfileForUser");
        if (m != null) {
            Object r = (m.getParameterTypes().length == 4)
                    ? m.invoke(UM, name, CLONE, 0, 0)
                    : m.invoke(UM, name, CLONE, 0, 0, disallow);
            if (r != null) { uid = parseUid(uidOf(r)); info = r; }
        }
        // 有的 ROM 会忽略 parentId，建出没有父组的 clone。dumpsys user 里那一行不带
        // parentId= 就是证据；这种号删掉改用 pm 的显式 --profileOf 重建。
        if (uid > 0 && !hasParentGroup(uid)) {
            say("RETRY clone 没带父组，改用 pm --profileOf 重建");
            sh("pm", "remove-user", String.valueOf(uid));
            waitUserGone(uid, 15000);
            uid = -1;
        }
        if (uid <= 0) {
            String out = sh("pm", "create-user", "--profileOf", "0", "--user-type", CLONE, name);
            Matcher mm = Pattern.compile("id (\\d+)").matcher(out);
            if (!mm.find()) { say("ERR 建空间失败: " + out.trim()); return; }
            uid = Integer.parseInt(mm.group(1));
            info = "{" + uid + ":" + name + ":1000}";
        }
        if (!hasParentGroup(uid)) {
            say("ERR clone 建出来仍无父组（profileGroupId），已删除");
            sh("pm", "stop-user", String.valueOf(uid));
            sh("pm", "remove-user", String.valueOf(uid));
            return;
        }

        say("CREATED " + info);
        // 先把 uid 报给插件再 start-user：launcher 收到 USER_ADDED 就会拉 profile 列表，
        // 那时属性里没有这个 uid 的话，桌面照样会摆出分身应用（测试机 实测）。
        addHookSpace(uid);
        markOwned(uid);
        // 附加组在进程启动时定死，新空间晚于媒体进程存在，必须让它重起一次才能带上
        // 这个用户的派生组。不做这一步，卷必然 unmountable（ACL / chgrp 都替代不了，
        // 2026-11-28 实测）。
        reloadMediaProvider(uid);
        sh("am", "start-user", String.valueOf(uid));
        // 建号只花 1 秒，等存储最长 25 秒。以前在这里死等，界面就一直是「创建中」，
        // 用户以为卡住会反复点（测试机 上一次连建 5 个）。现在建完立刻返回，
        // 等存储交给 settle 子命令，App 在后台跑。
        say("MODE=pending");
    }

    /**
     * 让媒体存储进程重起一次，重新读 {@code persist.sys.cubclone.spaces}，
     * 把新空间的派生组并进附加组。用 SIGTERM 让它自己退出，系统会重新拉起；
     * 不走 force-stop（那会把主空间的 FUSE 一起弄断）。
     */
    private static void reloadMediaProvider() {
        reloadMediaProvider(-1);
    }

    /**
     * 让「主用户那份」媒体存储进程重起一次，重新读 {@code persist.sys.cubclone.spaces}。
     *
     * <p>为什么要挑主用户那份：vold 挂一个新用户的卷时，该用户自己的媒体进程还没起来，
     * FUSE 会话由已在跑的那份服务；它没有新用户的派生组，自己 lstat
     * {@code /storage/emulated/<uid>/Android} 就 EACCES，整卷回滚 unmountable。
     *
     * <p>{@code pidof} 会返回多个实例（每个用户一份），杀错等于没杀——所以按
     * {@code /proc/<pid>/status} 的 Uid 精确挑主用户那份，杀完再核对新实例的 Groups
     * 是否真的带上了目标空间的派生组，不带就再来一次。
     *
     * @param spaceUid 需要其派生组的空间 uid；-1 表示只重启不校验
     */
    private static void reloadMediaProvider(int spaceUid) {
        String fs = "";
        try {
            fs = new String(java.nio.file.Files.readAllBytes(
                    java.nio.file.Paths.get("/proc/filesystems")));
        } catch (Throwable ignored) {
        }
        if (!fs.contains("sdcardfs")) return;

        int need = spaceUid > 0 ? spaceUid * 100000 + 9997 : -1;
        if (need > 0) {
            int ok = pidWithGroup(need, true);
            if (ok > 0) { say("MEDIA ready " + ok); return; }
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            int victim = mediaPidOfUid(MEDIA_UID_U0);
            if (victim <= 0) {
                java.util.List<Integer> all = mediaPids();
                if (all.isEmpty()) { say("WARN 找不到媒体进程，跳过重起"); return; }
                victim = all.get(0);
            }
            sh("su", "-c", "kill -TERM " + victim);
            for (int i = 0; i < 48; i++) {
                try { Thread.sleep(250); } catch (InterruptedException e) { break; }
                if (need > 0) {
                    int ok = pidWithGroup(need, true);
                    if (ok > 0 && ok != victim) { say("MEDIA reloaded " + victim + " -> " + ok); return; }
                } else {
                    int fresh = mediaPidOfUid(MEDIA_UID_U0);
                    if (fresh > 0 && fresh != victim) { say("MEDIA reloaded " + victim + " -> " + fresh); return; }
                }
            }
            say("WARN 媒体进程未就绪，重试 " + attempt);
        }
        say("WARN 媒体进程仍缺目标空间的派生组");
    }

    /** 主用户那份媒体存储的 uid：AOSP 10+ 是 APEX 里那个包 */
    private static final int MEDIA_UID_U0 = 10155;

    private static java.util.List<Integer> mediaPids() {
        java.util.List<Integer> out = new java.util.ArrayList<Integer>();
        String s = sh("pidof", "com.android.providers.media.module");
        if (s.trim().isEmpty()) s = sh("pidof", "com.android.providers.media");
        for (String t : s.trim().split("\\s+")) {
            try { out.add(Integer.valueOf(t.trim())); } catch (Throwable ignored) { }
        }
        return out;
    }

    private static int mediaPidOfUid(int uid) {
        for (int p : mediaPids()) if (pidUid(p) == uid) return p;
        return -1;
    }

    /** 找到一个带指定附加组的媒体进程；onlyU0 为真时只认主用户那份 */
    private static int pidWithGroup(int gid, boolean onlyU0) {
        for (int p : mediaPids()) {
            if (onlyU0 && pidUid(p) != MEDIA_UID_U0) continue;
            if (pidHasGroup(p, gid)) return p;
        }
        return -1;
    }

    private static int pidUid(int pid) {
        for (String line : sh("cat", "/proc/" + pid + "/status").split("\n")) {
            if (!line.startsWith("Uid:")) continue;
            String[] f = line.trim().split("\\s+");
            if (f.length > 1) {
                try { return Integer.parseInt(f[1]); } catch (Throwable ignored) { }
            }
        }
        return -1;
    }

    private static boolean pidHasGroup(int pid, int gid) {
        for (String line : sh("cat", "/proc/" + pid + "/status").split("\n")) {
            if (!line.startsWith("Groups:")) continue;
            for (String g : line.substring(7).trim().split("\\s+")) {
                if (g.equals(String.valueOf(gid))) return true;
            }
        }
        return false;
    }


    /** 媒体存储的 uid：Android 10+ 是 .module（APEX），更早是 com.android.providers.media */
    private static java.util.List<String> mediaUids() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String r = sh("pm", "list", "packages", "-U");
        for (String line : r.split("\n")) {
            if (!line.contains("providers.media")) continue;
            Matcher m = Pattern.compile("uid:(\\d+)").matcher(line);
            while (m.find()) {
                if (!out.contains(m.group(1))) out.add(m.group(1));
            }
        }
        if (out.isEmpty()) out.add("10155");
        return out;
    }

    /**
     * 等存储就绪（建号后异步挂载，最长 25 秒）。
     * 绝对不再降级成 full.SECONDARY：full 是独立用户，AOSP 必须切用户才显示，
     * 建了也打不开（测试机 实测）。
     */
    private static void settle(int uid) throws Exception {
        if (bfu()) return;
        if (uid <= 0) { say("ERR uid"); return; }
        // 卷是在用户启动时挂的，create 里的 start-user 不等结果，这里先确保用户真的起来了
        sh("am", "start-user", "-w", String.valueOf(uid));
        boolean storage = waitStorage(uid, 12000);
        if (!storage) {
            // 自愈：媒体进程可能是在这个空间写进属性之前起的，缺它的派生组，
            // 那一轮卷已经回滚成 unmountable。重启那份进程再看一次。
            reloadMediaProvider(uid);
            sh("am", "start-user", "-w", String.valueOf(uid));
            storage = waitStorage(uid, 10000);
        }
        markOwned(uid);
        setSetupComplete(uid);
        say(storage ? "MODE=shared" : "MODE=nofs");
    }

    /**
     * 标记「用户设置已完成」。缺了它 launcher 的最近任务不给这个用户的应用加载图标和
     * 标题（Task.mUserSetupComplete=false），卡片切走一次就消失。AOSP 里这一步平时由
     * SetupWizard 做，createProfileForUser 建号没人做，所以从第一版起一直是 0。
     */
    private static void setSetupComplete(int uid) {
        try {
            sh("settings", "put", "--user", String.valueOf(uid), "secure", "user_setup_complete", "1");
        } catch (Throwable ignored) {
        }
    }

    /** 把新空间追加进插件用的属性（逗号分隔）；App 扫描后会整体覆盖，不冲突 */
    private static void addHookSpace(int uid) {
        try {
            String cur = sh("getprop", "persist.sys.cubclone.spaces").trim();
            String want = String.valueOf(uid);
            for (String s : cur.split(",")) {
                if (s.trim().equals(want)) return;
            }
            sh("setprop", "persist.sys.cubclone.spaces", cur.isEmpty() ? want : cur + "," + want);
        } catch (Throwable ignored) {
        }
    }

    /** dumpsys user 里该用户的父组字段（AOSP 打印的是 profileGroupId，名字叫 parentId） */
    private static boolean hasParentGroup(int uid) throws Exception {
        String out = sh("dumpsys", "user");
        for (String line : out.split("\n")) {
            if (line.contains("UserInfo{" + uid + ":")) {
                return line.contains(" parentId=");
            }
        }
        return false;
    }

    /**
     * 写归属标记。主应用只认这个标记：没有它的 full.SECONDARY 会被当成系统的访客/第二用户
     * 直接隐藏，profile.CLONE 会被显示成「非自建」只读。
     * 标记存在该用户自己的 settings 里，随空间一起删。
     */
    private static void markOwned(int uid) {
        String out = sh("settings", "put", "--user", String.valueOf(uid), "secure", "cubclone_owned", "1");
        String back = sh("settings", "get", "--user", String.valueOf(uid), "secure", "cubclone_owned");
        if (!back.trim().startsWith("1")) {
            say("WARN 归属标记写入失败 uid=" + uid + " out=" + out.trim());
        }
    }

    /** 等某个用户的 emulated 卷变成 mounted；超时返回 false */
    /**
     * 等用户共享存储挂好。策略按 AWS《Timeouts, retries, and backoff with jitter》的
     * capped exponential backoff：先查一次，之后间隔 200ms 起、×1.8 递增、封顶 2.5s，
     * 总预算 12s。单机单次操作不需要 jitter（那是防多客户端同时重试）。
     *
     * <p>两个提前退出，避免白等：
     * <ul>
     *   <li>{@code mounted} → 成功；</li>
     *   <li>{@code unmountable} → 这个卷在这台机器上永远挂不起来（测试机 实测 sdcardfs 冲突，
     *       6 秒就到这个状态），再等也不会变，立刻返回。</li>
     * </ul>
     */
    private static boolean waitStorage(int uid, long budgetMs) {
        long deadline = System.currentTimeMillis() + budgetMs;
        long gap = 200;
        String key = "emulated;" + uid;
        while (true) {
            String out = sh("sm", "list-volumes", "all");
            for (String line : out.split("\n")) {
                if (!line.startsWith(key)) continue;
                if (line.contains(" mounted")) return true;
                if (line.contains("unmountable")) return false;
            }
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return false;
            try {
                Thread.sleep(Math.min(gap, left));
            } catch (InterruptedException e) {
                return false;
            }
            gap = Math.min((long) (gap * 1.8), 2500);
        }
    }

    /** 等某个用户从用户表里消失（remove-user 是异步的，删一半时建新号会撞上限） */
    private static void waitUserGone(int uid, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (!sh("cmd", "user", "list", "--all", "-v").contains("id=" + uid + ",")) return;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static int parseUid(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 从 UserInfo{uid:name:flags} 里抠出 uid */
    private static String uidOf(Object u) {
        String s = String.valueOf(u);
        int i = s.indexOf('{');
        int j = s.indexOf(':', i + 1);
        return (i >= 0 && j > i) ? s.substring(i + 1, j) : "?";
    }

    /**
     * 删除分身。⚠ 这里是唯一会真正抹数据的地方，三道闸：
     * ① uid < 10 一律拒绝（机主是 0，绝不能碰）
     * ② 类型必须是 clone profile 或 CubClone 建的独立存储用户
     * ③ 必须带 cubclone_owned 归属标记（只有我们建的空间才写），
     *    避免把用户自己建的普通用户 / ROM 自带分身当替身删掉
     */
    private static void remove(int uid) throws Exception {
        if (uid < 10) { say("REFUSED: uid<10 是机主/系统用户，不删"); return; }
        if (!isOurs(uid)) { say("REFUSED: " + uid + " 不是 CubClone 建的空间，不删"); return; }
        Object r = invoke(UM, "removeUser", new Class[]{int.class}, uid);
        if (Boolean.TRUE.equals(r)) removeHookSpace(uid);
        say("removeUser(" + uid + ") -> " + r);
    }

    /** 删空间后从插件属性里摘掉这个 uid，否则媒体进程会一直带着一个不存在用户的派生组 */
    private static void removeHookSpace(int uid) {
        try {
            String cur = sh("getprop", "persist.sys.cubclone.spaces").trim();
            if (cur.isEmpty()) return;
            StringBuilder sb = new StringBuilder();
            for (String s : cur.split(",")) {
                String t = s.trim();
                if (t.isEmpty() || t.equals(String.valueOf(uid))) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(t);
            }
            sh("setprop", "persist.sys.cubclone.spaces", sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static boolean isOurs(int uid) throws Exception {
        Method gu = UserManager.class.getMethod("getUsers");
        List<?> all = (List<?>) gu.invoke(UM);
        String want = String.valueOf(uid);
        for (Object u : all) {
            if (!want.equals(uidOf(u))) continue;
            String type = String.valueOf(userTypeOf(u));
            if (!CLONE.equals(type) && !PRIVATE.equals(type)) return false;
            String owned = sh("settings", "get", "--user", want, "secure", "cubclone_owned").trim();
            return owned.startsWith("1");
        }
        return false;
    }

    private static void rename(int uid, String name) throws Exception {
        try {
            Method m = UserManager.class.getDeclaredMethod(
                    "setUserName", int.class, String.class);
            m.setAccessible(true);
            m.invoke(UM, uid, name);
        } catch (NoSuchMethodException e) {
            // 退回 AIDL：IUserManager.setUserName(int, String)
            Object ium = field(UM, "mService");
            Method m = ium.getClass().getMethod("setUserName", int.class, String.class);
            m.invoke(ium, uid, name);
        }
        say("renamed " + uid + " -> " + name);
    }

    private static void install(int uid, String pkg) throws Exception {
        Class<?> pmc = Class.forName("android.content.pm.PackageManager");
        Method m = pmc.getMethod("installExistingPackageAsUser", String.class, int.class);
        m.setAccessible(true);
        Object r = m.invoke(PM, pkg, uid);
        say("installExistingPackageAsUser(" + pkg + "," + uid + ") -> " + r);
    }

    /** 先解析出 launcher activity，再跨用户拉起 */
    private static void launch(int uid, String pkg) throws Exception {
        String act = sh("cmd", "package", "resolve-activity", "--brief",
                "-c", "android.intent.category.LAUNCHER", pkg);
        // 输出形如 pkg/.MainActivity
        String comp = null;
        for (String line : act.split("\n")) {
            line = line.trim();
            if (line.contains("/")) { comp = line; break; }
        }
        if (comp == null) { say("ERR 解析不到入口: " + act.trim()); return; }
        say("component=" + comp);
        say(sh("am", "start", "--user", String.valueOf(uid), "-n", comp));
    }

    // ---------- 工具 ----------

    private static Method pick(String name) {
        // 优先 5 参数版本：createProfileForUser(..., disallowedPackages) 才是能「建号时不装」的那个；
        // 4 参数版本没有这个参数，先拿到它的话清单会被静默丢掉（测试机 实测过一次）。
        Method four = null;
        for (Method m : UserManager.class.getDeclaredMethods()) {
            if (!name.equals(m.getName())) continue;
            int n = m.getParameterTypes().length;
            if (n == 5) {
                m.setAccessible(true);
                return m;
            }
            if (n == 4) four = m;
        }
        if (four != null) four.setAccessible(true);
        return four;
    }

    private static Object invoke(Object target, String name, Class<?>[] sig, Object... a)
            throws Exception {
        Method m = UserManager.class.getDeclaredMethod(name, sig);
        m.setAccessible(true);
        return m.invoke(target, a);
    }

    private static Object invoke(Object target, String name) throws Exception {
        Method m = UserManager.class.getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static String sh(String... cmd) {
        StringBuilder sb = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            p.waitFor();
        } catch (Throwable t) {
            sb.append("exec fail: ").append(t);
        }
        return sb.toString().trim();
    }

    private static void say(String s) { System.out.println(s); }

    private static void unsealHiddenApi() {
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntime, "getRuntime", null);
            Method setExemptions = (Method) getDeclaredMethod.invoke(
                    vmRuntime, "setHiddenApiExemptions", new Class[]{String[].class});
            Object rt = getRuntime.invoke(null);
            setExemptions.invoke(rt, new Object[]{new String[]{"L"}});
        } catch (Throwable ignored) {
        }
    }

    private static Context systemContext() throws Exception {
        android.os.Looper.prepare();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method systemMain = at.getDeclaredMethod("systemMain");
        Object thread = systemMain.invoke(null);
        Method getSystemContext = at.getDeclaredMethod("getSystemContext");
        return (Context) getSystemContext.invoke(thread);
    }
}
