package com.cubsync.cubclone;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 分身/空间领域逻辑的唯一来源。
 *
 * 把「空间列表、归属判定、名称、精简、扫描」这些纯业务从 Activity 里抽出来集中在这里，
 * UI（MainActivity/SettingsActivity）只读这里、只调这里，不各自维护缓存 ——
 * 避免「改一个功能导致别处状态不同步」的 bug。
 */
public final class CloneStore {

    private CloneStore() {}

    static final String OWNED = "cubclone_owned";
    /** 旧版归属标记 key（wb_clone），loadMarks 兜底读它做迁移，不再新写 */
    private static final String OWNED_LEGACY = "wb_clone";

    /** 归属判据要用 Context 读本地登记；两个入口 Activity 的 onCreate 都会调 attach() */
    static Context appCtx;
    /**
     * 隐藏分身的集合缓存。以前每次 isHidden 都 getStringSet + new HashSet 拷贝，
     * 而 bindCard 对每一行、每个分身各调一次 —— 245 个系统应用滚一屏就是几百次
     * 加锁读取 + 集合分配。改内存快照后只在 hide/unhide 时换引用。
     */
    private static volatile Set<String> HIDDEN;
    /** 隐藏集合的版本号：列表复用要靠它判断「隐藏状态变没变」 */
    private static volatile int HIDDEN_VER;

    static int hiddenVersion() {
        return HIDDEN_VER;
    }

    static void attach(Context c) {
        if (appCtx == null && c != null) {
            // 走 Locales.wrap：默认空间名（「空间 N」/「Clone N」）要按应用内语言生成，
            // getApplicationContext() 拿的是系统语言，英文模式会落成中文名。
            appCtx = Locales.wrap(c);
            mirrorPrefs();
        }
    }

    /**
     * 设置镜像：把 shared_prefs/clone.xml 定期复制一份到 files/clone.xml.bak。
     * 有过教训——外部 sed 把 XML 写坏，系统直接按默认值重建，隐藏清单/备份目录/分身登记
     * 一次全丢。有镜像至少能捞回来。半天轮换一次，旧的那份留作 .bak2。
     */
    private static void mirrorPrefs() {
        try {
            java.io.File src = new java.io.File(
                    appCtx.getFilesDir().getParentFile(), "shared_prefs/clone.xml");
            java.io.File bak = new java.io.File(appCtx.getFilesDir(), "clone.xml.bak");
            if (!src.exists()) return;
            if (bak.exists() && src.lastModified() - bak.lastModified() < 6 * 3600 * 1000L) return;
            if (bak.exists()) {
                java.io.File old = new java.io.File(appCtx.getFilesDir(), "clone.xml.bak2");
                old.delete();
                bak.renameTo(old);
            }
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            java.io.FileOutputStream out = new java.io.FileOutputStream(bak);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 归属判据只认「跟着空间走」的标记，不认 uid。
     * ⚠uid 会被系统复用：删掉 15 号空间后，系统的分身或别的空间可能又拿到 15 ⇒
     * 以前按 uid 登记就会把别人的空间当成自己建的（ESP 上就这么误判过）。
     * 判据：建完往该空间自己的 settings 里写 cubclone_owned=1（存这个用户的库，随空间一起删）。
     */
    private static final Set<Integer> MARKED = new HashSet<Integer>();
    private static boolean marksLoaded;

    /** 三方包集合的副本：设置页要按它数「这个空间里有几个三方应用」（不额外起 shell） */
    static volatile Set<String> THIRD = new HashSet<String>();

    /** 主空间系统包集合缓存（建空间算「不装集合」用；`pm list packages -s` 一次 86ms） */
    private static volatile Set<String> SYS_PKGS;
    private static volatile Set<String> ALL_PKGS;

    /** 主界面数据变更标志：建/删/装/精简空间后置 true，onResume 重拉 */
    static volatile boolean dirty = true;
    /** 应用元信息（图标/名字）变更标志 */
    static volatile boolean metaDirty = false;

    /** 分身空间名字缓存：uid → 系统里的名字（`cmd user list --all -v` 的 name= 字段） */
    static volatile Map<Integer, String> SPACE_NAMES = new HashMap<Integer, String>();
    /**
     * 空间类型：true＝{@code profile.CLONE}（分身 profile，和主用户同组，天然同屏可见），
     * false＝{@code full.SECONDARY}（独立用户：Flyme 不支持 clone profile 时的降级结果，
     * 窗口可见性要插件补，见 WmVisibleHook）。
     */
    static volatile Map<Integer, Boolean> SPACE_TYPES = new HashMap<Integer, Boolean>();

    /** 这个空间是不是分身 profile（false＝完整独立用户）；未知按 false */
    static boolean isCloneSpace(int uid) {
        Boolean b = SPACE_TYPES.get(Integer.valueOf(uid));
        return b != null && b.booleanValue();
    }

    static boolean marked(int uid) {
        synchronized (MARKED) {
            return MARKED.contains(Integer.valueOf(uid));
        }
    }

    static Set<Integer> markedUids() {
        synchronized (MARKED) {
            return new HashSet<Integer>(MARKED);
        }
    }

    /**
     * 每次刷新都从设备重读一遍归属标记。
     *
     * <p>只读一次会漏：进程活着的时候别处建了空间（命令行、或另一个入口），
     * 标记在设备上、内存里没有 ⇒ 这个空间被当成「别人的空间」，它的**全部**包
     * 会被整片列出来——包括没有桌面图标的系统组件，界面上就是一行行空图标 + 包名。
     * 一次 shell 循环读回来约 100–200ms，换来列表永远和设备的真实状态一致。
     */
    static void ensureMarks() {
        marksLoaded = true;
        loadMarks();
    }

    /** 从设备上重新读一遍标记；顺带把「我们装过分身、但还没标记」的老空间补上标记 */
    static void loadMarks() {
        final String out = Shell.exec(
                "for u in $(cmd user list --all -v 2>/dev/null"
                + " | grep -E 'type=(profile[.]CLONE|full[.]SECONDARY)'"
                + " | sed -n 's/^[0-9]*: id=\\([0-9]*\\),.*/\\1/p'); do "
                + "echo \"CSPACE $u\"; "
                + "m=$(settings get --user $u secure " + OWNED + " 2>/dev/null); "
                + "[ -z \"$m\" ] && m=$(settings get --user $u secure " + OWNED_LEGACY + " 2>/dev/null); "
                + "case \"$m\" in 1*) echo \"MARK $u\";; esac; done; ");
        Set<Integer> now = new HashSet<Integer>();
        List<Integer> all = new ArrayList<Integer>();
        for (String line : out.split("\n")) {
            String t = line.trim();
            try {
                if (t.startsWith("MARK ")) now.add(Integer.valueOf(t.substring(5).trim()));
                else if (t.startsWith("CSPACE ")) all.add(Integer.valueOf(t.substring(7).trim()));
            } catch (Throwable ignored) {
            }
        }
        synchronized (MARKED) {
            MARKED.clear();
            MARKED.addAll(now);
        }
        // 老空间（本版本之前建的，没写 settings 标记）：只有我们确实往里装过分身才认，
        // 凭 flags 猜会把 ROM 自带的分身认成我们的。
        for (Integer u : all) {
            if (marked(u.intValue())) continue;
            Set<String> kept = keptPkgs(appCtx, u.intValue());
            if (kept != null && !kept.isEmpty()) markOurs(u.intValue());
        }
    }

    static void markOurs(int uid) {
        synchronized (MARKED) {
            MARKED.add(Integer.valueOf(uid));
        }
        Shell.exec("settings put --user " + uid + " secure " + OWNED + " 1");
        Shell.exec("settings delete --user " + uid + " secure " + OWNED_LEGACY);
    }

    static void unmarkOurs(int uid) {
        synchronized (MARKED) {
            MARKED.remove(Integer.valueOf(uid));
        }
        Shell.exec("settings delete --user " + uid + " secure " + OWNED);
        Shell.exec("settings delete --user " + uid + " secure " + OWNED_LEGACY);
    }

    /** 建空间用的系统用户名：直接写用户起的名字；没起名则按界面语言默认「空间 N / Clone N」 */
    static String cloneName(String base) {
        String b = base == null ? "" : base.replace("'", "").trim();
        if (b.length() > 20) b = b.substring(0, 20);
        if (b.isEmpty()) {
            int n = listSpaceUids().size() + 1;
            b = appCtx != null
                    ? appCtx.getString(R.string.space_name, String.valueOf(n))
                    : "Space " + n;
        }
        return b;
    }

    /** 这个 CLONE 空间是不是我们建的：只认空间里写的归属标记，不再靠名字前缀猜 */
    static boolean isOurs(String sysName, int uid) {
        return marked(uid);
    }

    /**
     * 一次 shell 把所有 profile.CLONE 空间的数据端上来：「SPACE / FSPACE uid」+ 包 + 图标。
     * 归属由 Java 侧按 $OURS 分类，shell 不看 flags。
     * ⚠别用 awk：Shizuku 起的 sh 里没有 awk，整条命令会静默失败、列表全空。
     */
    /**
     * 刚建好、还没跑完 prune 的空间。扫描时只报空间本身、不拉应用列表：
     * 新空间的系统应用此时还没 disable，拉出来会先铺一屏再消失（G7 实测）。
     * 只在内存里，App 重启就没了 —— 那时 prune 早跑完，不需要这个标记。
     */
    static final Set<Integer> PENDING = java.util.Collections.synchronizedSet(new HashSet<Integer>());

    static void markPending(int uid) {
        PENDING.add(Integer.valueOf(uid));
    }

    static void clearPending(int uid) {
        PENDING.remove(Integer.valueOf(uid));
    }

    static boolean isPending(int uid) {
        return PENDING.contains(Integer.valueOf(uid));
    }

    private static final String SCAN =
            "RM=\" $(dumpsys user 2>/dev/null"
            + " | sed -n 's/.*UserInfo{\\([0-9]*\\):.*<removing>.*/\\1/p' | tr '\\n' ' ') \"; "
            // 每个空间的三条 pm 查询并行跑（各写各的临时文件，最后 cat）。
            // 以前串行：六个空间 = 18 次跨进程查询首尾相接，实测 1.6s；并起来只花最慢那个的时间。
            + "SD=/data/local/tmp/cubclone-scan.$$; rm -rf $SD; mkdir -p $SD; "
            + "cmd user list --all -v 2>/dev/null"
            + " | grep -E 'type=(profile[.]CLONE|full[.]SECONDARY)' | { while read -r ln; do "
            + "u=$(echo \"$ln\" | sed -n 's/^[0-9]*: id=\\([0-9]*\\),.*/\\1/p'); "
            + "case \"$RM\" in *\" $u \"*) continue;; esac; "
            // 普通用户（full.SECONDARY）只有带我们归属标记的才算空间：
            // 系统里自己建的「访客/第二用户」不能被当成分身显示
            + "case \"$ln\" in *type=profile[.]CLONE*) ;; "
            + "*) case \" $OURS \" in *\" $u \"*) ;; *) continue;; esac;; esac; "
            // 刚建好、还没 prune 的空间：只报空间本身，不拉应用列表 ——
            // 此时新空间的系统应用还没禁用，拉出来会先铺一屏再消失（G7 实测）
            + "case \" $PEND \" in *\" $u \"*) echo \"SPACE $u\" > $SD/$u.txt; continue;; esac; "
            + "( case \" $OURS \" in *\" $u \"*) echo \"SPACE $u\"; t=ICO;; "
            + "*) echo \"FSPACE $u\"; t=EXT;; esac; "            + "pm list packages -e --user $u | sed \"s/^package:/PKG $u /\"; "
            + "pm list packages -d --user $u | sed \"s/^package:/OFF $u /\"; "
            + "cmd package query-activities --user $u"
            + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
            + " | sed -n \"s/.*packageName=\\([^ ]*\\).*/$t $u \\1/p\" | sort -u"
            + " ) > $SD/$u.txt & done; wait; }; "
            + "cat $SD/*.txt 2>/dev/null; rm -rf $SD; ";

    /** 拼上「我们建的空间」清单再跑 SCAN */
    static String listBatch(Context c) {
        attach(c);
        StringBuilder sb = new StringBuilder("OURS=\" ");
        for (Integer u : markedUids()) sb.append(u).append(' ');
        sb.append("\"; PEND=\" ");
        synchronized (PENDING) {
            for (Integer u : PENDING) sb.append(u).append(' ');
        }
        sb.append("\"; ");
        return sb.toString() + SCAN;
    }

    /** 建空间命令：算出「不装集合」一起带给 CLI，新空间建号时就不装这些应用 */
    static String createCmd(Context c, String name) {
        attach(c);
        // 记下建号时刻：插件只在建号窗口内拦「批量往主桌面容器写条目」，
        // 平时用户自己整理桌面（批量拖动、恢复备份）不受影响。
        try {
            Shell.exec("setprop persist.sys.cubclone.buildts "
                    + (System.currentTimeMillis() / 1000));
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder(CLI).append(" create '")
                .append(name.replace("'", "")).append("'");
        Set<String> niSet = notInstallSet(c);
        // 诊断：不装集合里到底有没有 Play 商店、一共多少个。建号后读 persist.sys.cubclone.nidiag
        try {
            Shell.exec("setprop persist.sys.cubclone.nidiag "
                    + (niSet.contains("com.android.vending") ? "HAS" : "NO") + "/" + niSet.size());
        } catch (Throwable ignored) {
        }
        StringBuilder ni = new StringBuilder();
        for (String p : niSet) {
            if (ni.length() > 0) ni.append(',');
            ni.append(p);
        }
        if (ni.length() > 0) sb.append(" '").append(ni).append("'");
        return sb.toString();
    }

    /** 主空间全部系统包（缓存；失败返回空集，调用方按「没算出来」处理） */
    static Set<String> systemPkgs() {
        Set<String> s = SYS_PKGS;
        if (s != null) return s;
        Set<String> out = new HashSet<String>();
        String r = Shell.exec("pm list packages -s 2>/dev/null");
        for (String line : r.split("\n")) {
            String t = line.trim();
            if (t.startsWith("package:")) out.add(t.substring(8).trim());
        }
        if (!out.isEmpty()) SYS_PKGS = out;
        return out;
    }

    /** 主空间全部已装包（含没有桌面图标的）；「显示无图标应用」用 */
    static Set<String> allPkgNames() {
        Set<String> s = ALL_PKGS;
        if (s != null) return s;
        Set<String> out = new HashSet<String>();
        String r = Shell.exec("pm list packages 2>/dev/null");
        for (String line : r.split("\n")) {
            String t = line.trim();
            if (t.startsWith("package:")) out.add(t.substring(8).trim());
        }
        if (!out.isEmpty()) ALL_PKGS = out;
        return out;
    }

    /**
     * 空间跑起来的最低要求：这些包必须装进去，其余系统包一律不装。
     *
     * <p>不硬编码整份清单：按包名特征匹配主空间实际存在的包，ROM 换了也不会漏。
     * 文件选择器不用包名猜，直接问系统「谁处理 OPEN_DOCUMENT」—— 按名字含 picker
     * 猜会误收「Aicy Touch」这类识屏服务（它的包名就叫 com.meizu.picker），
     * 于是它既被勾上、又是红字，用户点「默认」也去不掉。
     */
    /** 真正选文件的包：问系统谁处理 OPEN_DOCUMENT / GET_CONTENT，不按包名猜 */
    static Set<String> filePickerPkgs(Context c) {
        Set<String> out = new HashSet<String>();
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            addPicker(pm, out, new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"));
            addPicker(pm, out, new Intent(Intent.ACTION_GET_CONTENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"));
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void addPicker(android.content.pm.PackageManager pm, Set<String> out, Intent i) {
        try {
            ResolveInfo ri = pm.resolveActivity(i,
                    android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) out.add(ri.activityInfo.packageName);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 系统里的桌面包＝注册了 HOME 的候选 ∩ 系统应用。
     * 只按包名含 launcher 匹配会漏掉 com.miui.home 这类；HOME 候选全收又会把
     * 自己申请了 HOME 的第三方工具收进空间，所以两条都要过。
     */
    static Set<String> homePkgs(Context c, Set<String> sysAll) {
        Set<String> out = new HashSet<String>();
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> ris = c.getPackageManager().queryIntentActivities(i, 0);
            for (ResolveInfo ri : ris) {
                if (ri == null || ri.activityInfo == null) continue;
                String p = ri.activityInfo.packageName;
                if (sysAll.contains(p)) out.add(p);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static Set<String> essentialPkgs(Context c) {
        Set<String> out = new HashSet<String>();
        out.add("android");
        Set<String> all = systemPkgs();
        Set<String> pickers = filePickerPkgs(c);
        Set<String> homes = homePkgs(c, all);
        for (String p : all) {
            if (p.endsWith(".documentsui")          // AOSP 文件选择器
                    || pickers.contains(p)          // 系统实际用来选文件的那个包
                    || p.contains("permissioncontroller")
                    || p.contains("packageinstaller")
                    || p.endsWith(".ext.services")
                    || p.equals("com.android.phone")
                    || p.equals("com.android.keychain")
                    || p.contains("soterserver")     // 支付安全组件
                    || p.contains("ifaa")
                    || p.contains("providers.media")
                    // ↓ 缺了这三个，空间里的应用根本起不来（G7 实测 2026-11-27）
                    || p.endsWith("providers.settings")   // Settings.Global 的提供者，
                                                          // 少了它任何 Activity 在 PhoneWindow
                                                          // 构造时就 NPE 闪退
                    || p.endsWith("externalstorage")      // /storage 访问
                    || p.endsWith("providers.downloads")  // 下载管理器
                    || p.equals("com.android.settings")   // 「应用信息」页由它提供
                    // ↓ 缺了它，空间里任何应用弹一次 Toast，SystemUI 就崩一次（G7 实测 2026-11-27）
                    //   ToastUI.createContextAsUser(空间用户) 抛 Own package not found
                    //   → SystemUI 进程重启 → 重启后第一屏就是锁屏，用户看到「点一下就锁屏」
                    || p.equals("com.android.systemui")
                    // ↓ 缺了它，第一次启动空间 system_server 就自杀（OP12 Android 15 实测）：
                    //   USER_STARTING 广播里 TelecomSystem 要 createContextAsUser(空间用户)，
                    //   抛 Own package not found → RuntimeException 带走 system_server，表现是软重启
                    || p.equals("com.android.server.telecom")
                    // ↓ 缺了它，主空间的 NFC 服务遍历用户时 createContextAsUser(空间用户) 抛
                    //   Own package not found → NFC 进程连续崩溃 → RescueParty 重启框架（esp 实测）
                    || p.equals("com.android.nfc")
                    // ↓ 缺了它，系统桌面按用户查 AppFeatureProvider 抛 SecurityException →
                    //   桌面连续重启，每次重启把主空间应用重新铺一遍桌面（OP12 实测 2026-11-28）
                    //   authority 名叫 com.oplus.customize.coreapp...，但真正的宿主是
                    //   com.oplus.appplatform（dumpsys package providers 可查）。只按 authority
                    //   名字去匹配会漏掉宿主，补丁等于没打（2026-11-29 实测）。
                    || p.contains("oplus.customize")
                    || p.equals("com.oplus.appplatform")
                    || homes.contains(p)                  // 系统注册了 HOME 的桌面，退出应用有地方可回
                    || (p.contains("launcher")            // 名字兜底：HOME 解析不到时别把桌面漏了
                        && !p.endsWith(".overlay")
                        && !p.contains("auto_generated_rro"))
                    ) {
                out.add(p);
            }
        }
        out.addAll(mustKeep(c));      // WebView + 全部输入法
        // 解析器（浏览器 / 看图）不进不可取消的底线：ROM 可能把自家助手设成默认，
        // 那会把「识屏」这类跟分身无关的应用钉死。默认装，可在预装清单里取消。
        return out;
    }

    /**
     * 建号时要排除的包 = 主空间全部包 − 必需包 − 禁用清单 − 不装清单。
     *
     * <p>交给系统的 {@code createProfileForUser(..., disallowedPackages)} 一次生效：
     * 建号那一刻这些包在这个用户里就是「未安装」，不需要建完再一个个禁用。
     * G7 实测：传 249 个 → 新空间只剩 8 个包，与系统自带分身完全一致。
     *
     * <p>禁用清单要排除在「不装」之外：它们是「装了但不给用」，得先装进去再禁用。
     */
    static Set<String> notInstallSet(Context c) {
        Set<String> out = new HashSet<String>();
        // 总开关：关掉＝三个清单都不执行，建号就是系统默认行为（全装）
        if (!pruneSys(c)) return out;
        // 用「主空间全部包」而不是「pm -s 系统包」：厂商把自家应用装在 /data、
        // 不标 FLAG_SYSTEM，pm -s 查不到，新空间就会带一堆第三方形态的自带应用。
        Set<String> all = allPkgNames();
        if (all.isEmpty()) return out;          // 查不到就传空，退回老行为（不误伤）
        Set<String> keep = essentialPkgs(c);
        keep.addAll(preinstallOn(c));      // 预装清单（默认＝底线＋浏览器/看图，可改）
        keep.addAll(extraDisable(c));      // 不装清单：装进去后由 pruneSpace 禁用（可见但不可用）
        // 不装清单优先级最高，放在最后统一剔除：预装清单里重叠的也按「不装」处理。
        keep.removeAll(extraUninstall(c));
        for (String p : all) {
            if (!keep.contains(p)) out.add(p);
        }
        return out;
    }

    /** 某空间登记的包；null 表示老版本建的空间，没登记过 */
    static Set<String> keptPkgs(Context c, int uid) {
        try {
            return c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                    .getStringSet("space_pkgs_" + uid, null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 这个空间里还剩几个「带桌面图标的三方应用」。用来判断空间是不是真的空了。
     * 返回 -1 ＝ 判不了（主身份应用清单还没加载完），调用方不许据此下结论。
     */
    static int iconsInSpace(int uid) {
        if (THIRD.isEmpty()) return -1;
        String out = Shell.exec("cmd package query-activities --user " + uid
                + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
                + " | sed -n 's/.*packageName=\\([^ ]*\\).*/\\1/p' | sort -u");
        int n = 0;
        for (String p : out.split("\n")) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            if (appCtx != null && t.equals(appCtx.getPackageName())) continue;
            if (THIRD.contains(t)) n++;
        }
        return n;
    }

    static void markKept(Context c, int uid, String pkg) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> old = sp.getStringSet("space_pkgs_" + uid, null);
        Set<String> s = old == null ? new HashSet<String>() : new HashSet<String>(old);
        if (!s.add(pkg)) return;
        sp.edit().putStringSet("space_pkgs_" + uid, s).apply();
    }

    /**
     * 只有我们建的空间才登记「这个空间该有它」。
     * ⚠非自建空间一旦被登记，loadMarks 的老空间迁移会把它认成我们建的 ——
     * 之后就会被精简、被算进名额、还能被删空间。所以非自建空间一律不登记。
     */
    static void markKeptIfOurs(Context c, int uid, String pkg) {
        ensureMarks();
        if (isOurs(null, uid)) markKept(c, uid, pkg);
    }

    /** 这个空间里是否已经有这个包：我们的空间看登记表，非自建空间没有登记表，直接问系统 */
    static boolean spaceHas(Context c, int uid, String pkg) {
        Set<String> kept = keptPkgs(c, uid);
        if (kept != null) return kept.contains(pkg);
        ensureMarks();
        if (isOurs(null, uid)) return false;   // 老的自己空间没登记表：沿用旧口径（当未装，装了也算幂等）
        return installedIn(uid, pkg);
    }

    /** 系统里这个用户下是否装了这个包（只查启用的；被 disable 的按「未装」处理，装一次会顺手 enable） */
    static boolean installedIn(int uid, String pkg) {
        String out = Shell.exec("pm list packages -e --user " + uid + " " + pkg);
        // pm 的过滤参数是子串匹配（查 via 会带回 via.pro），必须逐行全等
        for (String line : out.split("\n")) {
            if (line.trim().equals("package:" + pkg)) return true;
        }
        return false;
    }

    static void unmarkKept(Context c, int uid, String pkg) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> old = sp.getStringSet("space_pkgs_" + uid, null);
        if (old == null) return;
        Set<String> s = new HashSet<String>(old);
        if (!s.remove(pkg)) return;
        sp.edit().putStringSet("space_pkgs_" + uid, s).apply();
    }

    // ---------------- 隐藏（纯显示层，不碰系统状态） ----------------

    /** 被用户隐藏的分身（"uid:pkg" 集合）：应用保持启用、能跑，只是不在列表里显示 */
    static Set<String> hiddenClones() {
        Set<String> s = HIDDEN;
        if (s != null) return s;
        synchronized (CloneStore.class) {
            if (HIDDEN != null) return HIDDEN;
            Set<String> v = appCtx == null ? null
                    : appCtx.getSharedPreferences("clone", Context.MODE_PRIVATE)
                    .getStringSet("hidden_clones", null);
            HIDDEN = v == null ? new HashSet<String>() : new HashSet<String>(v);
            return HIDDEN;
        }
    }

    static boolean isHidden(int uid, String pkg) {
        return hiddenClones().contains(uid + ":" + pkg);
    }

    static void hideClone(Context c, int uid, String pkg) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> old = sp.getStringSet("hidden_clones", null);
        Set<String> s = old == null ? new HashSet<String>() : new HashSet<String>(old);
        s.add(uid + ":" + pkg);
        sp.edit().putStringSet("hidden_clones", s).apply();
        HIDDEN = new HashSet<String>(s);   // copy-on-write，volatile 换引用
        HIDDEN_VER++;
    }

    static void unhideClone(Context c, int uid, String pkg) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> old = sp.getStringSet("hidden_clones", null);
        if (old == null) return;
        Set<String> s = new HashSet<String>(old);
        if (!s.remove(uid + ":" + pkg)) return;
        sp.edit().putStringSet("hidden_clones", s).apply();
        HIDDEN = new HashSet<String>(s);
        HIDDEN_VER++;
    }

    /** 隐藏清单（配置）：设置页勾选要隐藏的系统应用；建空间时才一次性固化进 hidden_sys */
    static Set<String> hideList() {
        if (appCtx == null) return new HashSet<String>();
        Set<String> s = appCtx.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getStringSet("hide_list", null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    /** 建空间时把隐藏结果对账到隐藏清单：清单有、结果无的 → hideSys（=前台点隐藏）；
     *  清单无、结果有的 → unhideSys（取消勾选后下次建空间恢复）。复用前台函数、不整体覆盖。 */
    static void applyHideList(Context c) {
        Set<String> want = hideList();
        Set<String> have = hiddenSys();
        for (String p : want) if (!have.contains(p)) hideSys(c, p);
        for (String p : have) if (!want.contains(p)) unhideSys(c, p);
    }

    /** 已隐藏的主空间系统应用（pkg 集合，执行结果）：保持启用、能跑，只不在主界面显示 */
    static Set<String> hiddenSys() {
        if (appCtx == null) return new HashSet<String>();
        Set<String> s = appCtx.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getStringSet("hidden_sys", null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    static boolean isSysHidden(String pkg) {
        return hiddenSys().contains(pkg);
    }

    static void hideSys(Context c, String pkg) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> old = sp.getStringSet("hidden_sys", null);
        Set<String> s = old == null ? new HashSet<String>() : new HashSet<String>(old);
        s.add(pkg);
        sp.edit().putStringSet("hidden_sys", s).apply();
    }

    static void unhideSys(Context c, String pkg) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> old = sp.getStringSet("hidden_sys", null);
        if (old == null) return;
        Set<String> s = new HashSet<String>(old);
        if (!s.remove(pkg)) return;
        sp.edit().putStringSet("hidden_sys", s).apply();
    }

    /**
     * `cmd user list --all -v` 的一行是否属于空间类型。
     * 正常机型是 clone profile；内核带 sdcardfs 的机型上 clone 共享存储挂不上
     * （vold 在 Android/data 的 lookup 被 MediaProvider 的 FUSE 拒掉），
     * CubClone 会降级建成 full.SECONDARY（独立存储），同样算空间。
     */
    static boolean isSpaceType(String line) {
        return line.contains("type=profile.CLONE") || line.contains("type=full.SECONDARY");
    }

    /** 空间名（建空间时给的名字），用来给老空间猜「这个空间本来是给谁建的」 */
    static String spaceName(int uid) {
        String out = Shell.exec("cmd user list --all -v 2>/dev/null");
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (!isSpaceType(t) || !t.contains("id=" + uid + ",")) continue;
            int i = t.indexOf("name=");
            int j = i < 0 ? -1 : t.indexOf(',', i);
            if (j > i) return t.substring(i + 5, j).trim();
        }
        return null;
    }

    /** 自己给过桌面图标的包，同样算用户要的 */
    static Set<String> shortcutPkgs(Context c, int uid) {
        Set<String> out = new HashSet<String>();
        try {
            ShortcutManager sm = (ShortcutManager) c.getSystemService(Context.SHORTCUT_SERVICE);
            if (sm == null) return out;
            String prefix = "clone_" + uid + "_";
            for (ShortcutInfo si : sm.getPinnedShortcuts()) {
                String id = si.getId();
                if (id != null && id.startsWith(prefix)) out.add(id.substring(prefix.length()));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 老空间没登记表时的兜底：空间名 == 应用名，就当这个应用是用户要的 */
    static Set<String> sameNamePkgs(Context c, int uid) {
        Set<String> out = new HashSet<String>();
        String name = spaceName(uid);
        if (name == null || name.length() == 0) return out;
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
                if (ri.activityInfo == null) continue;
                if (name.equals(String.valueOf(ri.loadLabel(pm)))) {
                    out.add(ri.activityInfo.packageName);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * 分身里的隐式 Intent 要靠这些应用解析：浏览器（点链接）、看图、文件选择器。
     * 默认打开方式是按用户隔离的 —— 分身里一个解析器都没装的话，
     * 应用点个链接就是 "No activity found"，所以这几个必须留在空间里。
     *
     * <p>只收「点开就有用」的两类：浏览器、看图。分享（ACTION_SEND）不收——
     * 它只是分享面板少几项，不影响应用起不来，而且各家 ROM 常把自家助手设成文本分享默认，
     * 收进来会让「识屏 / 助手」这种跟分身无关的应用被钉成不可取消的底线。
     */
    static Set<String> resolverPkgs(Context c) {
        Set<String> out = new HashSet<String>();
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            addResolver(pm, out, new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("http://example.com/")));
            addResolver(pm, out, new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("content://media/external/images/media/1"))
                    .setType("image/jpeg"));
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void addResolver(android.content.pm.PackageManager pm, Set<String> out,
                                    Intent i) {
        try {
            android.content.pm.ResolveInfo ri =
                    pm.resolveActivity(i, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                String p = ri.activityInfo.packageName;
                if (!isAssistantPkg(p)) out.add(p);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 系统助手 / 识屏 / 语音：不少 ROM 把它们设成默认浏览器，不能当解析器收进预装 */
    private static boolean isAssistantPkg(String p) {
        return p.contains("assistant") || p.contains("voiceassist")
                || p.contains("aicy") || p.contains("glance") || p.contains("sceneinfo");
    }

    /** 分身里没它们就用不了的东西（硬必需，锁定不可禁用/卸载）：输入法、WebView */
    /**
     * 不可取消的底线：WebView，加上「必要时」的输入法。
     *
     * <p>输入法按条件走：增强插件在跑、且输入法重定向开关开着（{@code InputRedirectHook}
     * 把空间里的输入法绑定重定向回主空间），就不预装，省一份也免得带进用户没勾的输入法；
     * 没装插件、没 root，或用户关掉了那个开关时，必须自带一套，否则空间里没法打字。
     */
    static Set<String> mustKeep(Context c) {
        Set<String> out = new HashSet<String>();
        out.add("com.android.webview");
        out.add("com.google.android.webview");
        if (!imeRedirectReady()) out.addAll(imePkgs(c));
        return out;
    }

    /**
     * 插件是否在跑、且输入法重定向开关开着。
     *
     * <p>{@code sys.cubclone.hook.ver} 由插件在 system_server 启动时写，非空即代表在跑；
     * {@code persist.sys.cubclone.ime.on} 没设过算开（与插件侧 {@code flagOn} 一致）。
     */
    static boolean imeRedirectOn() {
        try {
            String ver = Shell.raw("getprop", "sys.cubclone.hook.ver").trim();
            if (ver.length() == 0) return false;
            String on = Shell.raw("getprop", "persist.sys.cubclone.ime.on").trim();
            return on.length() == 0 || !"0".equals(on);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 主空间自带的那套输入法（插件不可用时才需要预装） */
    static Set<String> imePkgs(Context c) {
        Set<String> out = new HashSet<String>();
        out.add("com.android.inputmethod.latin");
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            addIme(out, android.provider.Settings.Secure.getString(
                    cr, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD));
            String all = android.provider.Settings.Secure.getString(
                    cr, android.provider.Settings.Secure.ENABLED_INPUT_METHODS);
            if (all != null) {
                for (String s : all.split(":")) addIme(out, s);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /**
     * Play / GMS / GSF：**不默认装**，也不进必装底线。
     *
     * <p>国内外情况不同，国内非必需；需要的人自己在预装清单里勾选，勾了就按普通预装处理。
     * 这里只作为可选项清单保留，供界面展示与用户勾选，不参与任何默认集合。
     */
    static Set<String> optionalKeep(Context c) {
        Set<String> out = new HashSet<String>();
        out.add("com.google.android.gms");
        out.add("com.google.android.gsf");
        out.add("com.android.vending");
        return out;
    }

    private static void addIme(Set<String> out, String comp) {
        if (comp == null) return;
        int i = comp.indexOf('/');
        String p = (i > 0 ? comp.substring(0, i) : comp).trim();
        if (p.length() > 0) out.add(p);
    }

    /** 「建空间后禁用多余系统应用」开关（老 key keep_sys 语义相反，读到时迁移成 prune_sys） */
    /**
     * 共享存储是否真的能用：先看卷状态，再实地探一次目录。
     * <p>卷报 mounted 不代表该用户的目录存在——sdcardfs 模式下挂载点由 vold 在
     * 「卷刚 MOUNTED」那一刻批量创建，运行期新建的用户赶不上，目录永远不会出现。
     * 所以只看 sm 的状态会误判为可用，必须再探 `/storage/emulated/&lt;uid&gt;`。
     * <p>这里只做检测，供界面如实提示，不做修复。
     */
    static boolean storageReady(int uid) {
        String out = Shell.exec("sm list-volumes all");
        if (out != null && !out.startsWith("ERR_")) {
            for (String line : out.split("\n")) {
                String t = line.trim();
                if (t.startsWith("emulated;" + uid + " ")) {
                    if (!t.contains(" mounted")) return false;
                    break;
                }
            }
        }
        String probe = Shell.exec("test -d /storage/emulated/" + uid + " && echo D_OK || echo D_NO");
        return probe != null && probe.contains("D_OK");
    }

    static boolean pruneSys(Context c) {
        SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        if (sp.contains("keep_sys")) {
            boolean v = !sp.getBoolean("keep_sys", false);
            sp.edit().putBoolean("prune_sys", v).remove("keep_sys").apply();
            return v;
        }
        return sp.getBoolean("prune_sys", true);
    }

    /** 用户勾选的「禁用」系统应用（建空间时 pm disable-user，不可用但保留安装记录） */
    static Set<String> extraDisable(Context c) {
        Set<String> s = c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getStringSet("disable_extra", null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    /** 用户勾选的「彻底卸载」系统应用（prune 时最高优先级：直接 uninstall，而不是 disable） */
    static Set<String> extraUninstall(Context c) {
        Set<String> s = c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getStringSet("uninstall_extra", null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    /** 用户额外勾选的「预装」系统应用：本来会被排除，勾了就跟着底线一起装进新空间。
     * 底线（{@link #essentialPkgs}）不可取消，不在这里。 */
    static Set<String> preinstallExtra(Context c) {
        Set<String> s = c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getStringSet("preinstall_extra", null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    /** 用户从「默认预装」里取消掉的解析器（浏览器 / 看图），建空间时不再装 */
    static Set<String> preinstallOff(Context c) {
        Set<String> s = c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getStringSet("preinstall_off", null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    /** 默认预装＝底线 + 系统默认浏览器；看图不进默认（相册要用自己勾），第三方应用一律不进 */
    static Set<String> defaultPreinstall(Context c) {
        Set<String> s = essentialPkgs(c);
        String browser = browserPkg(c);
        if (browser != null && isSystemApp(c, browser)) s.add(browser);
        s.remove(c.getPackageName());
        return s;
    }

    /** 当前默认浏览器；没有默认处理者就返回 null */
    static String browserPkg(Context c) {
        try {
            android.content.pm.ResolveInfo ri = c.getPackageManager().resolveActivity(
                    new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://example.com/")),
                    android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                String p = ri.activityInfo.packageName;
                if (!isAssistantPkg(p)) return p;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 清单只管系统应用：第三方应用由「克隆应用」带进空间，不走预装 */
    static boolean isSystemApp(Context c, String pkg) {
        try {
            android.content.pm.ApplicationInfo ai = c.getPackageManager().getApplicationInfo(pkg, 0);
            return (ai.flags & (android.content.pm.ApplicationInfo.FLAG_SYSTEM
                    | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 预装清单的实际集合（新空间要装的系统应用）。
     * 保存过就用保存的那份；没保存过＝默认。老版本只存过「额外勾选」，升级时并进默认。
     */
    static Set<String> preinstallOn(Context c) {
        android.content.SharedPreferences sp =
                c.getSharedPreferences("clone", Context.MODE_PRIVATE);
        Set<String> s = sp.getStringSet("preinstall_on", null);
        if (s == null) {
            s = defaultPreinstall(c);
            Set<String> extra = sp.getStringSet("preinstall_extra", null);
            if (extra != null) s.addAll(extra);
        }
        // 老版本点「默认」时把第三方浏览器也存了进来，这里按「只看系统应用」清掉
        Set<String> out = new HashSet<String>();
        for (String p : s) {
            if (isSystemApp(c, p)) out.add(p);
        }
        return out;
    }

    /** 内置必需白名单（文件选择器/相机/通讯录/拨号/短信/媒体库）；与 pruneSpace 的 ESS 字符串保持一致 */
    static boolean isEssentialPkg(String p) {
        return p.endsWith(".documentsui") || p.contains(".camera")
                || p.contains("contacts") || p.contains("dialer")
                || p.contains("messaging") || p.contains("providers.media");
    }

    /**
     * 清掉分身空间里「用户没要」的东西。
     *
     * 判据＝登记表（＋给过桌面图标的包）；不再按「三方 / 系统」猜 —— 一加那种
     * 连主身份里 25 个三方应用一起灌进新空间的系统，按老判据一个都删不掉。
     *
     * 两遍：① 所有带桌面图标的包，只留登记表 / 解析器 / 输入法 / Play 这些；
     *       ② 再扫一遍三方包，连**没有桌面图标**的那些也删（它们只是被灌进来的，
     *          留着会在分身里偷偷起服务、收推送）。
     *
     * @param fresh true＝这个空间刚建出来（不可能有用户数据），登记表为空也照删；
     *              false＝清理老空间，什么线索都没有就不动，宁可留一堆也不误删。
     * @return 重试一次后仍然没删掉的包数
     * ⚠只 `pm disable-user --user <uid>`（禁用），主身份那份毫发无损，随时 `pm enable` 装回。
     */
    static int pruneSpace(Context c, int uid, boolean fresh) {
        if (!Launcher.safe(uid)) return 0;
        applyHideList(c);   // 建空间时执行隐藏清单：等价于对清单里每个系统应用前台点一次隐藏
        Set<String> rec = keptPkgs(c, uid);
        Set<String> keep = rec == null ? new HashSet<String>() : new HashSet<String>(rec);
        keep.addAll(shortcutPkgs(c, uid));
        if (!fresh) keep.addAll(sameNamePkgs(c, uid));
        // 预装 / 解析器 / 输入法 / Play 一律留着，否则分身里打不了字、点链接没反应
        keep.addAll(preinstallOn(c));
        keep.addAll(mustKeep(c));
        StringBuilder kp = new StringBuilder(" ");
        for (String p : keep) kp.append(p).append(' ');
        // 预装（含底线）以「装进去」为准：历史清单里即使有重叠，也不卸、不禁用
        Set<String> pre = essentialPkgs(c);
        pre.addAll(preinstallOn(c));
        Set<String> ulSet = extraUninstall(c);
        Set<String> diSet = extraDisable(c);
        // 不装清单优先级最高：即使某个包同时出现在预装清单/必需清单里，也按「不装」处理。
        // 原来的写法是 ulSet.removeAll(pre)，等于让预装压过不装，Play 商店这类
        // 被系统强制装进 profile 的包就永远卸不掉。
        pre.removeAll(ulSet);
        diSet.removeAll(ulSet);
        StringBuilder ul = new StringBuilder(" ");
        // 不装清单：建号时已经通过 disallowedPackages 传下去，但 ColorOS 建 profile 时
        // 会对 Play 商店这类包强制安装（实测 654 个包都排除了，只有 com.android.vending 漏网）。
        // 对这类漏网的，建号后用 pm uninstall --user 把安装记录移除 —— 结果就是「没装」，
        // 不是禁用。UL 走的是 uninstall，不是 disable。
        for (String p : ulSet) ul.append(p).append(' ');
        StringBuilder di = new StringBuilder(" ");   // 禁用清单：禁用（不可用，先于保留）
        for (String p : diSet) di.append(p).append(' ');
        String q = String.valueOf((char) 34);      // "
        final String ESS = "*.documentsui|*.camera*|*contacts*|*dialer*"
                + "|*messaging*|*providers.media*";
        String cmd =
                "KP=" + q + kp + q + "; UL=" + q + ul + q + "; DI=" + q + di + q
                + "; DL=" + q + " " + q + "; "
                + "un() { "
                + "case " + q + "$UL" + q + " in *" + q + " $1 " + q + "*) "
                + "pm uninstall --user " + uid + " " + q + "$1" + q
                + " >/dev/null 2>&1 || echo " + q + "FAIL $1" + q + "; "
                + "DL=" + q + "$DL$1 " + q + "; return 0;; esac; "
                + "case " + q + "$DI" + q + " in *" + q + " $1 " + q + "*) "
                + "pm disable-user --user " + uid + " " + q + "$1" + q
                + " >/dev/null 2>&1 || echo " + q + "FAIL $1" + q + "; "
                + "DL=" + q + "$DL$1 " + q + "; return 0;; esac; "
                + "case " + q + "$KP" + q + " in *" + q + " $1 " + q + "*) return 0;; esac; "
                + "case " + q + "$DL" + q + " in *" + q + " $1 " + q + "*) return 0;; esac; "
                + "case " + q + "$1" + q + " in " + ESS + ") return 0;; esac; "
                + "pm disable-user --user " + uid + " " + q + "$1" + q
                + " >/dev/null 2>&1 || echo " + q + "FAIL $1" + q + "; "
                + "DL=" + q + "$DL$1 " + q + "; }; "
                // 不装清单先单独处理：遍历只覆盖「有桌面图标」和「第三方」两类，
                // Play 商店这种系统包两样都不占，又已被禁用（不在 -e 列表里），
                // 永远轮不到 un()。这里直接按清单逐个卸载，结果就是「没装」。
                + "for p in $UL; do pm uninstall --user " + uid + " $p >/dev/null 2>&1; done; "
                + "for p in $(cmd package query-activities --user " + uid
                + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
                + " | sed -n " + q + "s/.*packageName=\\([^ ]*\\).*/\\1/p" + q
                + " | sort -u); do un $p; done; "
                + "for p in $(pm list packages -3 -e --user " + uid
                + " | sed " + q + "s/^package://" + q + "); do un $p; done";
        String out = Shell.exec(cmd);

        List<String> fails = new ArrayList<String>();
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.startsWith("FAIL ")) fails.add(t.substring(5).trim());
        }
        if (fails.isEmpty()) return 0;
        // 刚建好的用户里偶发 "Failure [not installed for user]"（包正在被系统处理），重试一次
        int still = 0;
        for (String p : fails) {
            String r = Launcher.disable(uid, p).toLowerCase();
            if (r.contains("success") || r.contains("not installed")) continue;
            still++;
            android.util.Log.w("CubClone", "prune fail uid=" + uid + " " + p + " " + r.trim());
        }
        return still;
    }

    /**
     * 反向操作：把主身份里的系统应用重新装回分身空间。
     * 全部是 `pm install-existing --user`，只动该用户的安装记录，不碰主身份。
     */
    static void restoreSpace(int uid) {
        if (!Launcher.safe(uid)) return;
        Shell.exec("for p in $(pm list packages -s); do p=${p#package:}; "
                + "pm install-existing --user " + uid + " $p >/dev/null 2>&1; "
                + "pm enable --user " + uid + " $p >/dev/null 2>&1; done");
    }

    /**
     * 空间显示名：系统里的名字 → 「空间 <uid>」兜底。
     * 系统名只能建空间时给（setUserName 要 MANAGE_USERS，shell 身份必被拒）。
     */
    static String nameOf(Context c, int uid) {
        // 空间名就是系统名（LSP 管理器里看到的那个），一套名字，不再另存「界面名」。
        String sys = SPACE_NAMES.get(Integer.valueOf(uid));
        if (sys == null || sys.trim().length() == 0) {
            sys = spaceName(uid);          // 外部空间不在缓存里，现查一次
        }
        if (sys != null && sys.trim().length() > 0) {
            String t2 = sys.trim();
            if (t2.length() > 0 && !t2.equalsIgnoreCase("space")) return t2;
        }
        // 兜底（系统名是 space / 读不到）：直接用空间 id。
        // ⛔ 不能按「第几个建的空间」编号：那个号随建的顺序排、删过空间还会留洞，
        // 同一个空间昨天叫「空间 2」今天可能叫「空间 24」，用户看到的号会自己变。
        return c.getString(R.string.space_name, String.valueOf(uid));
    }

    /**
     * 这个 CLONE 空间的存储（/data/user/N、/data/media/N）是否已就绪。
     * createProfileForUser 只建号、不建存储：存储是首次 start-user 时由系统
     * prepareUserStorage 创建并打上 INITIALIZED 标志。没 INITIALIZED 的分身，
     * 备份还原会报 /data/user/N 不存在。
     */
    static boolean spaceReady(int uid) {
        String out = Shell.exec("cmd user list --all -v 2>/dev/null");
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (isSpaceType(t) && t.contains("id=" + uid + ",")) {
                return t.contains("INITIALIZED");
            }
        }
        return true; // 查不到就不折腾（多半是已删除的 stale uid）
    }

    /**
     * 空间里缺 com.android.server.telecom 时补装。
     *
     * system_server 的 TelecomSystem 收到 USER_STARTING 会 createContextAsUser(空间用户)，
     * 这个包在空间里不存在就抛 IllegalStateException: Own package not found，
     * 直接带走 system_server —— 用户看到的是「打开应用没多久就软重启」。
     * 原生分身的号里是装着的；我们建空间时以前没带上，这里补。
     */
    static boolean ensureTelecom(int uid) {
        if (uid <= 0) return true;
        final String pkg = "com.android.server.telecom";
        try {
            if (!Shell.ready()) return false;
            if (hasPackage(uid, pkg)) return true;
            // 机身里根本没有这个包（精简 ROM）就无从补，也不该为此装个不存在的包
            if (!hasPackage(0, pkg)) return true;
            Shell.exec("pm install-existing --user " + uid + " " + pkg);
            if (hasPackage(uid, pkg)) return true;
            android.util.Log.w("CubClone", "telecom 补装失败 uid=" + uid);
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 补一个「主空间服务会跨用户找它」的包：缺了不挡空间启动，但会让主空间的系统进程崩。
     * 机身没有这个包（精简 ROM）就跳过。
     */
    static void ensurePkg(int uid, String pkg) {
        if (uid <= 0 || !Shell.ready()) return;
        try {
            if (hasPackage(uid, pkg) || !hasPackage(0, pkg)) return;
            Shell.exec("pm install-existing --user " + uid + " " + pkg);
            if (!hasPackage(uid, pkg)) {
                android.util.Log.w("CubClone", pkg + " 补装失败 uid=" + uid);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 主空间 NFC：缺了会连崩到 RescueParty 重启框架（esp 实测）。 */
    static void ensureNfc(int uid) {
        ensurePkg(uid, "com.android.nfc");
    }

    /** 桌面跨用户查的配置 provider：缺了桌面连崩、每次重启重新铺一屏图标（OP12 实测）。 */
    static void ensureOplusCoreApp(int uid) {
        ensurePkg(uid, "com.oplus.customize.coreapp");
    }

    /** 老空间补桌面：主空间后来多装了系统桌面，空间里也得有一份，切过去才有地方可回。 */
    static void ensureHome(int uid) {
        if (uid <= 0 || appCtx == null) return;
        for (String p : homePkgs(appCtx, systemPkgs())) ensurePkg(uid, p);
    }

    /** 进应用时把所有空间补一遍（老空间建号时还没有这些规则） */
    static void ensureSystemAll() {
        try {
            if (!Shell.ready()) return;
            String csv = Shell.exec("getprop persist.sys.cubclone.spaces").trim();
            for (String s : csv.split(",")) {
                int u = 0;
                try { u = Integer.parseInt(s.trim()); } catch (Throwable ignored) { }
                if (u > 0) {
                    ensureTelecom(u);
                    ensureNfc(u);
                    ensureOplusCoreApp(u);
                    ensureHome(u);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 精确匹配包名：pm 的过滤器是子串，overlay 包会误命中 */
    private static boolean hasPackage(int uid, String pkg) {
        String out = Shell.exec("pm list packages --user " + uid + " " + pkg);
        for (String line : out.split("\n")) {
            if (line.trim().equals("package:" + pkg)) return true;
        }
        return false;
    }

    /** 补 start 一个未初始化的空间并等它就绪。走 Shell.exec，Shizuku shell 身份即可，无需 root。 */
    static void startSpace(final int uid) {
        if (spaceReady(uid)) return;
        // 补不上 telecom 就别启动：启动会直接带走 system_server（软重启），比「空间没起来」更糟
        if (!ensureTelecom(uid)) {
            android.util.Log.w("CubClone", "skip start-user " + uid + ": telecom 未就绪");
            return;
        }
        ensureNfc(uid);
        ensureOplusCoreApp(uid);
        ensureHome(uid);
        Shell.exec("am start-user " + uid);
        for (int i = 0; i < 20 && !spaceReady(uid); i++) {
            try { Thread.sleep(500); } catch (InterruptedException e) { break; }
        }
    }

    /**
     * 等新空间的共享存储挂好（CLI settle，最长 25 秒，跑在后台线程）。
     * 建号已经返回了，这一步只影响「相册/文件能不能和主空间共用」，不挡界面。
     */
    static boolean settleSpace(Context c, int uid) {
        attach(c);
        return Shell.exec(CLI + " settle " + uid).contains("MODE=shared");
    }

    /**
     * 建号后的「就绪」步骤：只等存储，完了立刻摘掉「准备中」。
     * 装输入法、预处理系统应用都不影响「空间能不能用」，放到 {@link #cleanSpace} 里后置，
     * 否则「准备中」要挂十几秒（G7 实测装输入法就占了大头）。
     */
    static boolean readySpace(Context c, int uid) {
        boolean shared = false;
        try {
            shared = settleSpace(c, uid);
            markOurs(uid);
        } finally {
            clearPending(uid);
        }
        return shared;
    }

    /**
     * 建号后的收尾：装输入法 + 只禁用你勾的那几个 + 执行隐藏清单。
     *
     * <p>系统应用在建号时就被排除了（见 {@link #notInstallSet}），这里**不再批量禁用**——
     * 以前那套「先全装 237 个、再逐个 pm disable」是 11-05 走反了的路，三家参考实现
     * 没有一家这么做，而且每个包起一次进程，24 个包就是 4–8 秒的 CPU 高峰。
     *
     * <p>没被排除掉的老空间仍可通过 {@link #pruneSpace} 手动重扫。
     */
    static int cleanSpace(Context c, int uid) {
        try {
            ensureIme(uid);                     // 输入法是「空间能用」的前提，不受清单开关管
            markSetupComplete(uid);             // 缺了它最近任务不给这个空间的应用加载图标和标题
            if (pruneSys(c)) {                  // 总开关：关掉＝禁用清单和隐藏清单都不执行
                applyDisableList(c, uid);
                applyHideList(c);
                // 不装清单放最后：ColorOS 建 profile 时会强制装 Play 商店这类包，
                // 而 applyDisableList 又可能把它「先装回去再禁用」。最后统一
                // pm uninstall --user 把安装记录摘掉，结果才是「没装」而不是「装好禁用」。
                applyUninstallList(c, uid);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /**
     * 标记「用户设置已完成」。缺了它，launcher 的最近任务不会给这个用户的应用加载
     * 图标和标题（{@code Task.mUserSetupComplete=false}），卡片切走一次就消失。
     *
     * <p>AOSP 里这一步平时由 SetupWizard 做；我们用 {@code createProfileForUser} 直接建号，
     * 没人做，所以从第一版起这个标记一直是 0（2026-11-27 G7 实测：系统分身 999 是 1，
     * 自建空间是 0，同一张芝麻粒卡片在 999 里有图标名字、在我们空间里全空）。
     */
    static void markSetupComplete(int uid) {
        if (!Shell.ready()) return;
        if (!Launcher.safe(uid)) return;
        Shell.exec("settings put --user " + uid + " secure user_setup_complete 1");
    }

    /** 老空间补「用户设置完成」标记：一次 shell 批量查，只对没置上的写。 */
    static void ensureSetupComplete(Set<Integer> uids) {
        if (uids == null || uids.isEmpty() || !Shell.ready()) return;
        StringBuilder sb = new StringBuilder();
        for (Integer u : uids) {
            int uid = u.intValue();
            if (!Launcher.safe(uid)) continue;
            sb.append("v=$(settings get --user ").append(uid)
                    .append(" secure user_setup_complete); [ \"$v\" = 1 ] || settings put --user ")
                    .append(uid).append(" secure user_setup_complete 1; ");
        }
        if (sb.length() > 0) Shell.exec(sb.toString());
    }

    /**
     * 不装清单：把安装记录从该用户摘掉（{@code pm uninstall --user}），不是禁用。
     *
     * <p>和 {@link #applyDisableList} 的区别：那边是「装了但不给用」，这边是「压根没有」。
     * 建号时已经通过 {@code disallowedPackages} 排除过一轮，这里兜的是系统强制安装
     * （ColorOS 建 profile 会给 Play 商店装上）以及禁用清单把它装回来的情况。
     */
    static void applyUninstallList(Context c, int uid) {
        Set<String> ul = extraUninstall(c);
        if (ul.isEmpty() || !Launcher.safe(uid)) return;
        StringBuilder sb = new StringBuilder();
        for (String p : ul) {
            sb.append("pm uninstall --user ").append(uid).append(' ').append(p)
                    .append(" >/dev/null 2>&1; ");
        }
        Shell.exec(sb.toString());
    }

    /**
     * 禁用清单：装了但不给用。先确保装上（万一被排除在「不装」之外算错了），再禁用。
     * 只处理用户勾选的几个包，不是全量遍历。
     */
    static void applyDisableList(Context c, int uid) {
        Set<String> dis = extraDisable(c);
        if (dis.isEmpty() || !Launcher.safe(uid)) return;
        StringBuilder sb = new StringBuilder();
        for (String p : dis) {
            sb.append("pm install-existing --user ").append(uid).append(' ').append(p)
                    .append(" >/dev/null 2>&1; ");
            sb.append("pm disable-user --user ").append(uid).append(' ').append(p)
                    .append(" >/dev/null 2>&1; ");
        }
        Shell.exec(sb.toString());
    }

    /**
     * 建号之后的收尾（兼容老调用点）：就绪 + 预处理一次做完。
     * 界面要即时反馈时用 {@link #readySpace} + {@link #cleanSpace} 分两步。
     */
    static boolean prepareSpace(Context c, int uid) {
        boolean shared = readySpace(c, uid);
        cleanSpace(c, uid);
        return shared;
    }

    /**
     * 本机分身存储状态：
     * 0＝本机不需要（内核没有 sdcardfs 驱动）
     * 1＝需要修（有 sdcardfs 驱动，且 vold 真的在用 → 分身卷 unmountable）
     * 2＝已修（有驱动，但一个 sdcardfs 挂载都没有 → 走的是纯 FUSE，和正常机型一致）
     * null＝判不了（提权没就绪，或还在 BFU、存储没挂）
     *
     * 判断必须提权执行：应用进程读 /proc/filesystems 会被 SELinux 拒
     * （avc denied untrusted_app proc_filesystems:file read），拿到空串必然漏报。
     *
     * 判据只用「驱动是否存在 + 系统里 sdcardfs 挂载数」两个客观事实，
     * 不看任何属性 —— 属性只在开机瞬间有意义，事后读出来是空（11-18 实测）。
     */
    /**
     * 设备上已装模块的版本，不需要任何权限。
     * 模块 2.4 起在 system.prop / post-fs-data 里留了 sys.cubclone.module.code，
     * 普通进程 getprop 就能读——不用 su，也不用碰 /data/adb（普通应用根本进不去）。
     * @return {code, version}；null = 没装，或是 2.3 及更早（那时还没有这个标记）
     */
    public static String[] moduleInstalled() {
        String code = Shell.raw("getprop", "sys.cubclone.module.code").trim();
        if (!code.matches("\\d+")) return null;
        String v = Shell.raw("getprop", "sys.cubclone.module.version").trim();
        return new String[]{code, v.length() == 0 ? code : v};
    }

    // ---------------- 「解锁数量上限」模块（LSPosed） ----------------

    /** 目标上限的硬边界，与 hook 里的 MAX_LIMIT 保持一致 */
    public static final int HOOK_MAX = 21474;
    public static final int HOOK_DEFAULT = 10;

    /** persist 属性重启后还在；hook 启动时优先读它，读不到才用默认值 */
    static final String HOOK_LIMIT_PERSIST = "persist.sys.cubclone.hook.limit";

    /** 模块包名（增强插件是独立 APK，装在设备上但不显示图标） */
    static final String HOOK_PKG = "com.cubsync.cubclone.hook";

    /**
     * hook 是否已跑起来。两个证据任一成立即可：
     * <ul>
     *   <li>{@code sys.cubclone.hook}=1：system_server 里挂上了（数量上限）；</li>
     *   <li>{@code sys.cubclone.hook.lw}>0：桌面进程里挂上了（禁用补图标）。</li>
     * </ul>
     * 只看前者的话，system 没加载、只有桌面进程加载时会被误判成「已装未生效」。
     */
    public static boolean hookActive() {
        if ("1".equals(Shell.raw("getprop", "sys.cubclone.hook").trim())) {
            return true;
        }
        String lw = Shell.raw("getprop", "sys.cubclone.hook.lw").trim();
        return lw.matches("\\d+") && Integer.parseInt(lw) > 0;
    }

    /**
     * 正在运行的插件版本：hook 在 system_server 启动时上报 {@code sys.cubclone.hook.ver}。
     * 这是「当前真正在跑的那一版」——重装 APK 但没重启时它还是旧值。
     * 1.0.7 及更早的模块不写这个属性，那时返回 null（调用方按「运行中但版本未知」显示）。
     */
    public static String hookRunningVersion() {
        String v = Shell.raw("getprop", "sys.cubclone.hook.ver").trim();
        return v.length() == 0 ? null : v;
    }

    /**
     * 设备上已安装的插件版本（模块 APK 的 versionName）；没装返回 null。
     *
     * <p>必须走 PackageManager：普通应用跑 {@code dumpsys package} 没有 DUMP 权限，
     * 拿到的是空输出，之前就是这样把「已装版本」读成 null，界面显示成「已装?」。
     */
    public static String hookInstalledVersion() {
        try {
            if (appCtx != null) {
                android.content.pm.PackageInfo pi =
                        appCtx.getPackageManager().getPackageInfo(HOOK_PKG, 0);
                String v = pi.versionName == null ? "" : pi.versionName.trim();
                return v.length() == 0 ? null : v;
            }
        } catch (Throwable ignored) {
            // 没装 → NameNotFoundException；其它异常同样按「读不到」处理
        }
        return null;
    }

    /**
     * 主应用里内嵌的插件版本（assets/CubCloneHook.apk）。它就是「可用的最新版」，
     * 不需要联网：出主应用时带的就是哪一版。
     */
    public static String hookBundledVersion() {
        if (appCtx == null) return null;
        java.io.File f = new java.io.File(appCtx.getCacheDir(), "hook-bundled.apk");
        try {
            java.io.InputStream in = appCtx.getAssets().open("CubCloneHook.apk");
            java.io.OutputStream out = new java.io.FileOutputStream(f);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Throwable ignored) { }
                try { out.close(); } catch (Throwable ignored) { }
            }
            android.content.pm.PackageInfo pi = appCtx.getPackageManager()
                    .getPackageArchiveInfo(f.getAbsolutePath(), 0);
            String v = pi == null || pi.versionName == null ? "" : pi.versionName.trim();
            return v.length() == 0 ? null : v;
        } catch (Throwable t) {
            return null;
        } finally {
            try { f.delete(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 比较两个版本号：&gt;0 表示 a 比 b 新。
     * 主段按数字比；后缀按 dev &lt; alpha &lt; beta &lt; rc &lt; 正式，同后缀比 N。
     */
    public static int verCmp(String a, String b) {
        if (a == null) return b == null ? 0 : -1;
        if (b == null) return 1;
        String[] pa = a.split("-", 2);
        String[] pb = b.split("-", 2);
        String[] na = pa[0].split("\\.");
        String[] nb = pb[0].split("\\.");
        for (int i = 0; i < Math.max(na.length, nb.length); i++) {
            int x = i < na.length ? toInt(na[i]) : 0;
            int y = i < nb.length ? toInt(nb[i]) : 0;
            if (x != y) return x < y ? -1 : 1;
        }
        int sa = suffixRank(pa.length > 1 ? pa[1] : null);
        int sb = suffixRank(pb.length > 1 ? pb[1] : null);
        if (sa != sb) return sa < sb ? -1 : 1;
        int xa = suffixNum(pa.length > 1 ? pa[1] : null);
        int xb = suffixNum(pb.length > 1 ? pb[1] : null);
        if (xa != xb) return xa < xb ? -1 : 1;
        return 0;
    }

    private static int toInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** dev=0 alpha=1 beta=2 rc=3 正式=4 */
    private static int suffixRank(String suf) {
        if (suf == null || suf.length() == 0) return 4;
        if (suf.startsWith("dev")) return 0;
        if (suf.startsWith("alpha")) return 1;
        if (suf.startsWith("beta")) return 2;
        if (suf.startsWith("rc")) return 3;
        return 4;
    }

    private static int suffixNum(String suf) {
        if (suf == null) return 0;
        int i = suf.indexOf('.');
        return i < 0 ? 0 : toInt(suf.substring(i + 1));
    }

    /**
     * 解锁模块生效时返回实际目标值（&gt;0）；没装、没在 LSPosed 里启用、或 hook 没跑起来返回 null。
     * 只看 {@code sys.cubclone.hook}：这个属性只有 system_server 里的 hook 会写，普通进程 getprop 就能读。
     */
    public static Integer hookLimit() {
        if (!"1".equals(Shell.raw("getprop", "sys.cubclone.hook").trim())) return null;
        String v = Shell.raw("getprop", HOOK_LIMIT_PERSIST).trim();
        if (v.length() == 0) v = Shell.raw("getprop", "sys.cubclone.hook.limit").trim();
        try {
            int n = Integer.parseInt(v);
            if (n >= 1 && n <= HOOK_MAX) return Integer.valueOf(n);
        } catch (Throwable ignored) {
        }
        return Integer.valueOf(HOOK_DEFAULT);
    }

    /**
     * 写目标上限。persist 属性重启后不丢，hook 下次开机直接读到；
     * 同时写一份运行时属性，让已生效的 system_server 状态在界面上能读回一致的值。
     * @return 失败原因，null = 成功
     */
    public static String writeHookLimit(int n) {
        if (n < 1 || n > HOOK_MAX) return "range";
        String out = Shell.exec("setprop " + HOOK_LIMIT_PERSIST + " " + n);
        String back = Shell.raw("getprop", HOOK_LIMIT_PERSIST).trim();
        if (!String.valueOf(n).equals(back)) {
            return out.length() == 0 ? "readback=" + back : out.trim();
        }
        return null;
    }

    /** assets 里内置的解锁模块（app/build.sh 从 dist/ 拷进来） */
    static final String HOOK_ASSET = "CubCloneHook.apk";

    /** 安装拦截开关：hook 每次拦截现读这个属性，缺省 1（开） */
    public static final String HOOK_INSTALL_PERSIST = "persist.sys.cubclone.hook.install";

    /**
     * 空间增删改后打个「待刷新」标记：进程被杀也不会丢，主页 onResume 消费一次。
     * 只靠静态 dirty 不行 —— 建空间是在后台线程里跑完的，用户可能已经先回到主页。
     */
    static void markSpacesDirty(Context c) {
        dirty = true;
        try {
            c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                    .edit().putBoolean("spaces_dirty", true).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 取并清「待刷新」标记（只让主页刷一次，别每次 onResume 都重扫） */
    static boolean takeSpacesDirty(Context c) {
        try {
            android.content.SharedPreferences sp = c.getSharedPreferences("clone", Context.MODE_PRIVATE);
            boolean v = sp.getBoolean("spaces_dirty", false);
            if (v) sp.edit().putBoolean("spaces_dirty", false).apply();
            return v;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 读安装拦截开关。
     * @return null ＝ 没 root 读不到；属性没写过按「开」算（和 hook 的缺省一致）
     */
    public static Boolean installConverge() {
        if (!Shell.ready()) return null;
        String v = Shell.raw("getprop", HOOK_INSTALL_PERSIST).trim();
        if (v.length() == 0) return Boolean.TRUE;
        return Boolean.valueOf(!"0".equals(v));
    }

    // ── 桌面防护（建空间不往主空间桌面补图标） ─────────────────────

    public static final String HOOK_GUARD_PERSIST = "persist.sys.cubclone.guard";
    /** 主桌面是否隐藏我们建的空间（框架层两条钩子）：1=隐藏（默认），0=恢复原厂 */
    public static final String HOOK_HIDE_PERSIST = "persist.sys.cubclone.hide";

    /** 读「主桌面隐藏分身应用」开关：属性没写过按「开」算。null = 没 root。 */
    public static Boolean hideOn() {
        if (!Shell.ready()) return null;
        String v = Shell.raw("getprop", HOOK_HIDE_PERSIST).trim();
        if (v.length() == 0) return Boolean.TRUE;
        return Boolean.valueOf(!"0".equals(v));
    }

    /** 写「主桌面隐藏分身应用」开关。插件每次判断现读，立即生效、不用重启。 */
    public static String writeHide(boolean on) {
        String val = on ? "1" : "0";
        String out = Shell.exec("setprop " + HOOK_HIDE_PERSIST + " " + val);
        String back = Shell.raw("getprop", HOOK_HIDE_PERSIST).trim();
        if (!val.equals(back)) {
            return out.length() == 0 ? "readback=" + back : out.trim();
        }
        return null;
    }

    /** 读桌面防护开关：属性没写过按「开」算（和插件缺省一致）。null ＝ 没 root。 */
    public static Boolean guardOn() {
        if (!Shell.ready()) return null;
        String v = Shell.raw("getprop", HOOK_GUARD_PERSIST).trim();
        if (v.length() == 0) return Boolean.TRUE;
        return Boolean.valueOf(!"0".equals(v));
    }

    /** 写桌面防护开关。插件每次拦截现读，立即生效、不用重启桌面。 */
    public static String writeGuard(boolean on) {
        String val = on ? "1" : "0";
        String out = Shell.exec("setprop " + HOOK_GUARD_PERSIST + " " + val);
        String back = Shell.raw("getprop", HOOK_GUARD_PERSIST).trim();
        if (!val.equals(back)) {
            return out.length() == 0 ? "readback=" + back : out.trim();
        }
        return null;
    }

    /**
     * 系统服务里两个拦截点的挂载数，形如 {@code la1,lp2}。空串 = 模块没加载。
     *
     * <p>读 {@code sys.cubclone.hook.apply}（形如 {@code ctor=3,m=1,…,lp=2,la=1,…}）而不是
     * {@code la}/{@code lp} 两个属性：后两者只在命中时写，重启后没触发过就是空，会被误判成没挂上。
     */
    public static String guardPoints() {
        String apply = Shell.raw("getprop", "sys.cubclone.hook.apply").trim();
        if (apply.length() == 0) return "";
        return "la" + numAfter(apply, ",la=") + ",lp" + numAfter(apply, ",lp=");
    }

    /** 从 {@code a=1,b=2} 里取某个键后面的整数；取不到返回 0 */
    private static int numAfter(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return 0;
        int j = i + key.length();
        int n = 0;
        while (j < s.length() && s.charAt(j) >= '0' && s.charAt(j) <= '9') {
            n = n * 10 + (s.charAt(j) - '0');
            j++;
        }
        return n;
    }

    /** 用户枚举拦截点的挂载数（{@code LauncherProfileHook}）。空串 = 模块没加载。 */
    public static String guardAlive() {
        return Shell.raw("getprop", "sys.cubclone.hook.lp").trim();
    }

    /**
     * 这台机器的桌面有没有「建号后往主空间补图标」这条链路。
     *
     * <p>判据用桌面进程自己上报的挂载数 {@code sys.cubclone.hook.lw.pts}
     * （形如 {@code pc1,add2,task2,prov1,db2,np1,wr3,on1}）：写库/绑定那几个钩子一个都挂不上，
     * 说明这台桌面没有这套实现（魅族、AOSP 之类），根本不需要拦，界面就该显示「不需要」，
     * 而不是拿品牌去猜。
     *
     * @return {@code null} = 桌面还没上报过（无法判断），不要让界面下结论
     */
    public static Boolean guardNeeded() {
        String pts = Shell.raw("getprop", "sys.cubclone.hook.lw.pts").trim();
        if (pts.length() == 0) return null;
        int n = numAfter(pts, ",db=") + numAfter(pts, ",np=") + numAfter(pts, ",wr=");
        return Boolean.valueOf(n > 0);
    }

    /** 桌面防护实际拦下的次数；0 表示从没触发过，空串表示属性没写。 */
    public static String guardHits() {
        return Shell.raw("getprop", "sys.cubclone.hook.la.hits").trim();
    }

    /**
     * 写安装拦截开关。hook 每次拦截现读，所以**立即生效、不用重启**。
     * @return 失败原因，null = 成功
     */
    public static String writeInstallConverge(boolean on) {
        String val = on ? "1" : "0";
        String out = Shell.exec("setprop " + HOOK_INSTALL_PERSIST + " " + val);
        String back = Shell.raw("getprop", HOOK_INSTALL_PERSIST).trim();
        if (!val.equals(back)) {
            return out.length() == 0 ? "readback=" + back : out.trim();
        }
        return null;
    }

    /**
     * 建号链上的实际有效上限：两道闸取小的那个。一次 dumpsys 同时读两个字段，
     * 各自读一次要跑两遍 shell（dumpsys user 几百毫秒）。
     * @return <=0 表示这台机器两道闸都不限
     */
    public static int readCap() {
        int per = -1, all = -1;
        try {
            String out = Shell.exec("dumpsys user");
            int i = out.indexOf("android.os.usertype.profile.CLONE:");
            if (i >= 0) {
                String sub = out.substring(i, Math.min(out.length(), i + 600));
                for (String line : sub.split("\n")) {
                    String ln = line.trim();
                    if (ln.startsWith("mMaxAllowedPerParent:")) per = num(ln);
                    else if (ln.startsWith("mMaxAllowed:")) all = num(ln);
                }
            }
        } catch (Throwable ignored) {
        }
        return effectiveCap(per, all);
    }

    /** 两道闸谁小谁说了算；任意一个 <= 0 视为「不限」，只取另一个 */
    public static int effectiveCap(int perParent, int maxAll) {
        if (perParent <= 0) return maxAll <= 0 ? 0 : maxAll;
        if (maxAll <= 0) return perParent;
        return Math.min(perParent, maxAll);
    }

    private static int num(String line) {
        try {
            return Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 把内置的解锁模块装进系统。
     * 只负责「装」：LSPosed 里的启用和重启必须用户自己来 —— 改 LSPosed 的配置库属于侵入，
     * 它自己的守护进程会覆盖，不能当产品功能。
     * @return null = 成功；否则是失败原因
     */
    public static String installUnlockModule(Context c) {
        byte[] data;
        try {
            java.io.InputStream in = c.getAssets().open(HOOK_ASSET);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            data = bos.toByteArray();
        } catch (Throwable t) {
            return "no-asset(" + t.getClass().getSimpleName() + ")";
        }
        String path = "/data/local/tmp/CubCloneHook.apk";
        String err = Shell.write(path, data);
        if (err != null && err.length() > 0) return "write: " + err;
        // ⛔ 必须带 --user 0：不加这个，pm install 会把模块装进每一个分身空间，
        //    在分身里多出一份没用的 APK，LSPosed 也会对着非 0 用户报「模块未激活」。
        String out = Shell.exec("pm install -r --user 0 " + path);
        return out.contains("Success") ? null : out.trim();
    }

    static Integer storageState() {
        if (!Shell.ready()) return null;
        String out = Shell.exec(
                "if [ \"$(grep -c sdcardfs /proc/filesystems 2>/dev/null)\" = \"0\" ]; then echo NO_NEED; "
                + "elif [ ! -d /storage/emulated/0 ]; then echo UNKNOWN; "
                + "elif [ \"$(mount 2>/dev/null | grep -c sdcardfs)\" -gt 0 ]; then echo BROKEN; "
                + "else echo FIXED; fi");
        if (out.indexOf("FIXED") >= 0) return Integer.valueOf(2);
        if (out.indexOf("BROKEN") >= 0) return Integer.valueOf(1);
        if (out.indexOf("NO_NEED") >= 0) return Integer.valueOf(0);
        return null;
    }

    /** 设备还没解锁：共享存储没挂，迁移做不了（调用方应弹选项窗让用户解锁后重试） */
    // ---------------- 「生成修复模块」 ----------------
    // 模块做两件事：
    // ① 让 vold / MediaProvider 不再走 sdcardfs 分支（纯 FUSE）。内核带 sdcardfs 时，
    //    vold 给 clone 用户 bind Android/data 会先 UnmountTree(target)，而 target 在 FUSE
    //    视图里被 MediaProvider 按「不该由我管」直接回 EACCES —— 整卷回滚成 unmountable。
    //    关掉后 clone 卷正常挂上，且与主空间共用同一份存储（相册是同一份文件）。
    // ② 切到纯 FUSE 后，所有文件读写由 MediaProvider 进程代理。它操作底层文件时受 POSIX
    //    约束：sdcardfs 时代建的文件属主是 media_rw(1023)，MediaProvider 只是 other，
    //    ftruncate 直接 EPERM → SQLite 报 4618 SQLITE_IOERR_SHMOPEN，应用打不开库。
    //    原生 FUSE 机型（无 sdcardfs 的机器）文件属主本来就是 MediaProvider 自己，所以没这问题。
    //    模块把 sdcardfs 时代的属主一次性迁成 FUSE 形态：顶层 Android/media/<包> 归该包，
    //    里面只把残留的 media_rw(1023) 改成 MediaProvider；应用自己建的文件和权限都不动。
    // ⛔ 只改属主，不动内容、不搬动、不删除。
    // 判据只用「/proc/filesystems 里有 sdcardfs」：静态、BFU 也可见。
    // ⛔ 不能拿 mount 或卷状态当判据 —— 脚本跑在 post-fs-data，那时还没解锁，一条挂载都没有。

    /**
     * 模块版本：应用内置的这一份就是「最新」。模块内容有任何改动，必须同时把 code 加一，
     * 否则用户刷了新版也会被判成「已是最新」。
     */
    public static final String MODULE_VERSION = "3.0.0";
    public static final int MODULE_CODE = 9;

    // id 与 name 都是模块在用户设备上的身份，1.x 发出去之后就不再动：换 id 会变成两个模块并存，
    // 换 name 会让用户在管理器里看到模块「改名」。只有 version / versionCode 可以前进。
    private static final String MODULE_PROP =
            "id=cubclone_sdcardfs_fix\n"
            + "name=CubClone 存储放行\n"
            + "version=" + MODULE_VERSION + "\n"
            + "versionCode=" + MODULE_CODE + "\n"
            + "author=cubsync\n"
            + "description=让自建分身的共享存储可以挂载：接管 zygote 的 setgroups，给媒体存储进程"
            + "补上分身的每用户派生组（Zygisk PLT 钩，四个 ABI 同一套实现）。不改挂载方式、"
            + "不改文件、不碰主空间数据。从 2.x 升级时自动把老模块改过的媒体文件属主改回 media_rw，"
            + "老模块「关闭 sdcardfs」的行为不再保留。\n";

    /**
     * service.sh：只做一件事——从 2.x 升级上来时，把老模块改过的媒体文件属主改回 media_rw。
     *
     * <p>2.x 的做法是 resetprop external_storage.sdcardfs.enabled=false 让 vold 走纯 FUSE，
     * 再把 /data/media 下原本属于 media_rw(1023) 的文件 chown 成媒体存储进程的 uid。新版不再
     * 关 sdcardfs，撤掉老模块后那些文件属主不对，sdcardfs 视图下应用读写会被拒。这里只做属主
     * 回迁，不动内容、不动位置、不碰 Android/data 与 Android/obb。
     *
     * <p>只在「内核带 sdcardfs」且「跑过老模块（老日志在）」的机器上执行一次，其余写标记退出。
     */
    private static final String MODULE_SVC =
            "#!/system/bin/sh\n"
            + "# 一次性迁移：把老模块（2.x，关 sdcardfs 走纯 FUSE）改过的媒体文件属主改回 media_rw。\n"
            + "#\n"
            + "# 老模块的做法是 resetprop external_storage.sdcardfs.enabled=false，再把 /data/media 下\n"
            + "# 原本属于 media_rw(1023) 的文件 chown 成媒体存储进程的 uid。新版不再关 sdcardfs，\n"
            + "# 撤掉老模块后那些文件属主不对，sdcardfs 视图下应用读写会被拒。这里只做属主回迁，\n"
            + "# 不动内容、不动位置、不碰 Android/data 与 Android/obb（那是各应用自己的数据目录）。\n"
            + "#\n"
            + "# 只在「内核带 sdcardfs」且「跑过老模块」的机器上执行一次，其余情况直接写标记退出。\n"
            + "\n"
            + "LOG=/data/adb/cubclone_sdcardfs_fix.log\n"
            + "MARK=/data/adb/cubclone_sdcardfs_fix.reverted\n"
            + "say() { echo \"$(date '+%F %T') [migrate] $*\" >> \"$LOG\"; }\n"
            + "\n"
            + "# 版本标记：应用零权限 getprop 就能判断模块装没装、是不是最新\n"
            + "RP=\"\"\n"
            + "for p in /data/adb/ap/bin/resetprop /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop; do\n"
            + "  [ -x \"$p\" ] && { RP=\"$p\"; break; }\n"
            + "done\n"
            + "[ -z \"$RP\" ] && RP=$(command -v resetprop 2>/dev/null)\n"
            + "if [ -n \"$RP\" ]; then\n"
            + "  \"$RP\" sys.cubclone.module.code 9\n"
            + "  \"$RP\" sys.cubclone.module.version 3.0.0\n"
            + "else\n"
            + "  setprop sys.cubclone.module.code 9 2>/dev/null\n"
            + "  setprop sys.cubclone.module.version 3.0.0 2>/dev/null\n"
            + "fi\n"
            + "\n"
            + "[ -f \"$MARK\" ] && exit 0\n"
            + "\n"
            + "if ! grep -q sdcardfs /proc/filesystems 2>/dev/null; then\n"
            + "  say \"无 sdcardfs，无需回迁\"\n"
            + "  touch \"$MARK\"\n"
            + "  exit 0\n"
            + "fi\n"
            + "\n"
            + "if [ ! -f /data/adb/cubclone-sdcardfs-fix.log ]; then\n"
            + "  say \"未见老模块痕迹，无需回迁\"\n"
            + "  touch \"$MARK\"\n"
            + "  exit 0\n"
            + "fi\n"
            + "\n"
            + "n=0\n"
            + "for d in /data/media/*/; do\n"
            + "  [ -d \"$d\" ] || continue\n"
            + "  u=$(basename \"$d\")\n"
            + "  case \"$u\" in ''|*[!0-9]*) continue;; esac\n"
            + "  mp=$((u * 100000 + 10155))          # 该用户的媒体存储进程 uid\n"
            + "  c=$(find \"$d\" -mindepth 1 \\\n"
            + "        \\( -path \"$d/Android/data\" -o -path \"$d/Android/obb\" \\) -prune -o \\\n"
            + "        -user \"$mp\" -print 2>/dev/null | wc -l)\n"
            + "  [ \"$c\" -eq 0 ] && continue\n"
            + "  find \"$d\" -mindepth 1 \\\n"
            + "        \\( -path \"$d/Android/data\" -o -path \"$d/Android/obb\" \\) -prune -o \\\n"
            + "        -user \"$mp\" -exec chown 1023:1023 {} + 2>/dev/null\n"
            + "  say \"用户 $u 回迁 $c 项\"\n"
            + "  n=$((n + c))\n"
            + "done\n"
            + "\n"
            + "say \"完成，共 $n 项\"\n"
            + "touch \"$MARK\"\n"
            + "";

    /** 卸载：清标记，让重新刷入时再走一遍回迁（幂等，已迁的不会再动） */
    private static final String MODULE_UNINSTALL =
            "#!/system/bin/sh\n"
            + "rm -f /data/adb/cubclone_sdcardfs_fix.reverted\n";

    /** 安装阶段只做文件权限，不对机型设限：本模块在所有 Android 11+ 上都是安全的 */
    private static final String MODULE_CUSTOMIZE =
            "if ! command -v ui_print >/dev/null 2>&1; then ui_print() { echo \"$1\"; }; fi\n"
            + "ui_print \"- CubClone 存储放行\"\n"
            + "chmod 0755 $MODPATH/service.sh $MODPATH/uninstall.sh 2>/dev/null\n"
            + "for f in $MODPATH/zygisk/*.so; do chmod 0644 \"$f\" 2>/dev/null; done\n"
            + "ui_print \"- 安装完成，重启后新建的分身空间即可挂载共享存储\"\n";

    private static final String MODULE_README =
            "CubClone 存储放行模块\n"
            + "\n"
            + "它做什么：\n"
            + "  接管 zygote 的 setgroups，在媒体存储进程启动时把自建空间的每用户派生组\n"
            + "  (<uid>09997) 并进附加组。sdcardfs 机型上该组是 /data/media/<uid> 的属组，\n"
            + "  缺了它，媒体存储自己 lstat 分身目录就 EACCES，vold 绑 Android/data 失败，\n"
            + "  整卷回滚成 unmountable——分身里根本没有外部存储。\n"
            + "\n"
            + "不做什么：不改挂载方式、不改 external_storage.sdcardfs.enabled、不动文件内容、\n"
            + "  不给其它进程加组（只有媒体存储进程会带上这些组）。\n"
            + "\n"
            + "从 2.x 升级：本模块沿用同一个 id（cubclone_sdcardfs_fix），刷入即替换老模块；\n"
            + "  老模块的 post-fs-data.sh / system.prop 不再随包下发，重启后 sdcardfs 分支自动恢复。\n"
            + "  首次开机把老模块改过的媒体文件属主改回 media_rw(1023)，记录写在\n"
            + "  /data/adb/cubclone_sdcardfs_fix.log。\n"
            + "\n"
            + "用法：在 APatch / KernelSU / Magisk（含 ZygiskNext）里刷入本 zip，重启手机即可。\n"
            + "注意：ROM OTA 升级后模块通常要重刷一次。\n";


    /**
     * 现场生成模块 zip 到公共 Download 目录（走 MediaStore，不需要存储权限）。
     * 返回给用户看的相对路径（Download/xxx.zip）；失败返回 null。
     */
    static String writeFixModule(Context c) {
        try {
            byte[] zip = buildFixModuleZip();
            if (zip == null) return null;
            // 文件名跟 1.x 一致：用户上一版就是这个包名，重新生成要原地覆盖，不能在 Download 里多出一份。
            // cubclone-shared-storage.zip 是 2.0 测试期用错的名字，一并清掉。
            String name = "cubclone-sdcardfs-fix.zip";
            android.net.Uri col = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            for (String base : new String[]{"cubclone-sdcardfs-fix", "cubclone-shared-storage"}) {
                try {
                    c.getContentResolver().delete(col,
                            "(" + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?"
                            + " OR " + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?)"
                            + " AND " + android.provider.MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                            new String[]{base + ".zip", base + " (%).zip",
                                    android.os.Environment.DIRECTORY_DOWNLOADS + "/"});
                } catch (Throwable ignored) {
                }
            }
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip");
            v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS);
            android.net.Uri uri = c.getContentResolver().insert(col, v);
            if (uri == null) return null;
            java.io.OutputStream os = c.getContentResolver().openOutputStream(uri);
            if (os == null) return null;
            try {
                os.write(zip);
                os.flush();
            } finally {
                try { os.close(); } catch (Throwable ignored) { }
            }
            return android.os.Environment.DIRECTORY_DOWNLOADS + "/" + name;
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] buildFixModuleZip() {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        java.util.zip.ZipOutputStream zos = null;
        try {
            zos = new java.util.zip.ZipOutputStream(bos);
            putEntry(zos, "module.prop", MODULE_PROP);
            putEntry(zos, "service.sh", MODULE_SVC);
            putEntry(zos, "uninstall.sh", MODULE_UNINSTALL);
            putEntry(zos, "customize.sh", MODULE_CUSTOMIZE);
            putEntry(zos, "README.txt", MODULE_README);
            // Zygisk 本体：assets 里有几个 ABI 就打几个。单架构包只有本机那份；
            // universal 包四份都在，生成的 zip 拿到别的架构机器上也能加载。
            int abis = 0;
            for (String abi : new String[]{"arm64-v8a", "armeabi-v7a", "x86_64", "x86"}) {
                byte[] so = readAsset("zygisk-" + abi + ".so");
                if (so == null || so.length == 0) continue;
                putEntry(zos, "zygisk/" + abi + ".so", so);
                abis++;
            }
            if (abis == 0) return null;
            zos.finish();
            zos.close();
            zos = null;
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (zos != null) try { zos.close(); } catch (Throwable ignored) { }
        }
    }

    private static byte[] readAsset(String name) {
        java.io.InputStream in = null;
        try {
            in = appCtx.getAssets().open(name);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static void putEntry(java.util.zip.ZipOutputStream zos, String name, byte[] body)
            throws java.io.IOException {
        zos.putNextEntry(new java.util.zip.ZipEntry(name));
        zos.write(body);
        zos.closeEntry();
    }

    private static void putEntry(java.util.zip.ZipOutputStream zos, String name, String body)
            throws java.io.IOException {
        putEntry(zos, name, body.getBytes("UTF-8"));
    }




    /** 功能开关：hook / 模块每次现读，缺省 1（开）；写 0 即透传，不用卸载模块 */
    public static final String PROP_IME_ON = "persist.sys.cubclone.ime.on";
    public static final String PROP_PICK_ON = "persist.sys.cubclone.pick.on";
    public static final String PROP_STORE_ON = "persist.sys.cubclone.store.on";

    public static boolean flagOn(String key) {
        return !"0".equals(Shell.raw("getprop", key).trim());
    }

    /** 写开关并回读校验；返回 null 表示成功 */
    public static String writeFlag(String key, boolean on) {
        String out = Shell.exec("setprop " + key + " " + (on ? "1" : "0"));
        String want = on ? "1" : "0";
        String back = Shell.raw("getprop", key).trim();
        if (!want.equals(back)) {
            return out.length() == 0 ? "readback=" + back : out.trim();
        }
        return null;
    }

    /**
     * 插件是否已把输入法整条链路重定向到主用户。
     *
     * <p>必需的两个：{@code ime.q}（让空间能列出主用户的输入法）、{@code ime}（绑定时换回主用户）。
     * {@code ime.cp}（{@code InputMethodSettings.isCurrentProfile(int)}）只作为附加信号——
     * Android 16 / ColorOS 上这个方法已经不存在（属性里是 {@code no-method}），
     * 拿它当必要条件会让整条判据永远不成立，输入法就被白白装进空间。
     */
    static boolean imeRedirectReady() {
        return flagOn(PROP_IME_ON)
                && hookOk("sys.cubclone.hook.ime.q")
                && hookOk("sys.cubclone.hook.ime");
    }

    private static boolean hookOk(String key) {
        String v = Shell.raw("getprop", key).trim();
        return v.length() > 0 && !v.startsWith("no-method") && !v.startsWith("fail");
    }

    /** ensureIme 的结果：imes＝分身里真正可用的输入法个数，def＝写进去的默认输入法 */
    static final class ImeResult {
        final int imes;
        final String def;
        final String err;

        ImeResult(int imes, String def, String err) {
            this.imes = imes;
            this.def = def;
            this.err = err;
        }

        boolean ok() {
            return err == null;
        }
    }

    /**
     * 让分身有能用的输入法：把主空间在用的输入法装进分身，再把主空间的输入法设置抄过去。
     *
     * clone profile 是原生多用户，系统给每个用户各跑一个输入法实例 —— 所以这里能同步的
     * 只有**设置**（默认是谁、启用了哪些、上次用的子类型），词库/账号/皮肤这些数据
     * 各空间一份，不共享。想真正共享主空间那一个实例，只能改 system_server（LSPosed 或
     * ROM 补丁），普通应用包括 Shizuku 都做不到。
     *
     * 与旧版 syncIme 的区别：幂等（可反复调）、按分身**实际装着**的输入法过滤启用列表
     * （旧版直接抄，主空间有、分身没有的包会留下指向空包的僵尸项）、连子类型设置一起抄、
     * 写完回读校验、失败有原因。
     *
     * @return 结果；失败时 err 非空
     */
    static ImeResult ensureIme(int uid) {
        if (!Shell.ready()) return new ImeResult(0, "", "需要 root 或 Shizuku");
        if (!Launcher.safe(uid)) return new ImeResult(0, "", "uid " + uid);
        String q = String.valueOf((char) 34);
        // ① 主空间（user 0）当前的四项输入法设置，一次取回
        String a = Shell.exec("echo D:$(settings get --user 0 secure default_input_method); "
                + "echo E:$(settings get --user 0 secure enabled_input_methods); "
                + "echo S:$(settings get --user 0 secure selected_input_method_subtype); "
                + "echo H:$(settings get --user 0 secure input_methods_subtype_history)");
        if (a.trim().startsWith("ERR")) return new ImeResult(0, "", a.trim());
        String def = tag(a, "D:");
        String en = tag(a, "E:");
        String sub = tag(a, "S:");
        String hist = tag(a, "H:");
        // ①a 哪些输入法不带：卸载清单（用户明确要清掉的应用）+ 新空间输入法清单里取消勾选的
        Set<String> skipIme = new HashSet<String>();
        try {
            Set<String> ul = extraUninstall(appCtx);
            if (ul != null) skipIme.addAll(ul);
        } catch (Throwable ignored) {
        }
        try {
            skipIme.addAll(imeExclude(appCtx));
        } catch (Throwable ignored) {
        }
        List<String> want = new ArrayList<String>();
        if (!skipIme.contains(pkgOf(def))) addComp(want, def);
        if (!isNull(en)) {
            for (String s : en.split(":")) {
                if (!skipIme.contains(pkgOf(s))) addComp(want, s);
            }
        }
        // ①b 主空间**所有**输入法都带进分身（不只是当前启用的那几个）——
        //     用户想在新空间里随时切换任意输入法，不用先回主空间启用。
        //     同样跳过上面那两份清单里的包。
        String imeOut = Shell.exec(
                "cmd package query-services -a android.view.InputMethod --brief 2>/dev/null");
        for (String line : imeOut.split("\n")) {
            String t = line.trim();
            int sl = t.indexOf('/');
            // 只要 "包/类" 形状：排除 "Service #0:"、属性行（带空格或 =）
            if (sl <= 0 || t.indexOf(' ') >= 0 || t.indexOf('=') >= 0) continue;
            String p = pkgOf(t);
            if (p == null || skipIme.contains(p)) continue;
            addComp(want, t);
        }
        if (want.isEmpty()) return new ImeResult(0, "", "主空间没有可用输入法");
        // ② 装进分身并启用（install-existing 幂等），最后一次列出分身里真正可用的包
        //    插件可用时不装：它把「这个用户有哪些输入法」和「绑到哪个用户」都重定向到主用户，
        //    空间里一个输入法包都不需要有，跟系统自带分身一个效果。
        List<String> pkgs = new ArrayList<String>();
        for (String comp : want) {
            String p = pkgOf(comp);
            if (p == null || pkgs.contains(p)) continue;
            pkgs.add(p);
        }
        Set<String> avail = new HashSet<String>();
        if (imeRedirectReady()) {
            avail.addAll(pkgs);
        } else {
            StringBuilder sb = new StringBuilder();
            for (String p : pkgs) {
                sb.append("pm install-existing --user ").append(uid).append(' ').append(p)
                        .append(" >/dev/null 2>&1; ")
                        .append("pm enable --user ").append(uid).append(' ').append(p)
                        .append(" >/dev/null 2>&1; ");
            }
            sb.append("echo A:$(pm list packages --user ").append(uid)
                    .append(" -e | sed 's/^package://' | tr '\\n' ' ')");
            for (String s : tag(Shell.exec(sb.toString()), "A:").trim().split("\\s+")) {
                if (s.length() > 0) avail.add(s);
            }
        }
        // ③ 启用列表只留分身里真有的组件（顺序照主空间，重复去掉）
        StringBuilder enOut = new StringBuilder();
        List<String> keep = new ArrayList<String>();
        for (String comp : want) {
            String p = pkgOf(comp);
            if (p == null || !avail.contains(p) || keep.contains(comp)) continue;
            keep.add(comp);
            if (enOut.length() > 0) enOut.append(':');
            enOut.append(comp);
        }
        if (keep.isEmpty()) return new ImeResult(0, "", "分身里装不上输入法");
        // 默认项必须也在启用列表里，否则系统会说「没有可用输入法」直接回落到英文键盘
        String useDef;
        if (!isNull(def) && avail.contains(pkgOf(def))) {
            useDef = def;
            if (!keep.contains(def)) {
                if (enOut.length() > 0) enOut.append(':');
                enOut.append(def);
                keep.add(def);
            }
        } else {
            useDef = keep.get(0);
        }
        if (!isNull(en) && en.endsWith(":")) enOut.append(':');   // 老版本设置带尾冒号，原样保留
        // ④ 子类型历史同样只留分身里有的包（格式 "包/类;子类型id"，冒号分隔）
        StringBuilder hOut = new StringBuilder();
        if (!isNull(hist)) {
            for (String e : hist.split(":")) {
                if (e.trim().length() == 0) continue;
                int i = e.indexOf(';');
                String p = pkgOf(i > 0 ? e.substring(0, i) : e);
                if (p == null || !avail.contains(p)) continue;
                if (hOut.length() > 0) hOut.append(':');
                hOut.append(e);
            }
        }
        // ⑤ 写入并回读校验
        StringBuilder w = new StringBuilder();
        w.append("settings put --user ").append(uid).append(" secure enabled_input_methods ")
                .append(q).append(enOut).append(q).append("; ");
        w.append("settings put --user ").append(uid).append(" secure default_input_method ")
                .append(q).append(useDef).append(q).append("; ");
        if (!isNull(sub)) {
            w.append("settings put --user ").append(uid)
                    .append(" secure selected_input_method_subtype ").append(sub).append("; ");
        }
        if (hOut.length() > 0) {
            w.append("settings put --user ").append(uid)
                    .append(" secure input_methods_subtype_history ").append(q).append(hOut)
                    .append(q).append("; ");
        }
        w.append("echo D:$(settings get --user ").append(uid).append(" secure default_input_method)");
        String got = tag(Shell.exec(w.toString()), "D:");
        if (!useDef.equals(got)) return new ImeResult(keep.size(), useDef, "设置没写进去");
        return new ImeResult(keep.size(), useDef, null);
    }

    /** 取 "前缀:值" 形式回显里的某个值（没这行返回 ""） */
    private static String tag(String out, String prefix) {
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.startsWith(prefix)) return t.substring(prefix.length()).trim();
        }
        return "";
    }

    private static boolean isNull(String s) {
        return s == null || s.length() == 0 || s.equals("null");
    }

    /**
     * 一次空间扫描的结果。设置页和独立的空间管理页共用同一份，
     * 免得两边各解析一遍批处理输出、字段口径漂移。
     */
    static final class SpaceScan {
        final List<Integer> uids = new ArrayList<Integer>();
        final List<Set<String>> counts = new ArrayList<Set<String>>();
        final List<Set<String>> live = new ArrayList<Set<String>>();
        final List<Boolean> foreign = new ArrayList<Boolean>();
        int perParent = -1;
        int maxAll = -1;

        /** 我们自己建的空间数（不含系统自带） */
        int oursCount() {
            int n = 0;
            for (Boolean b : foreign) if (!b.booleanValue()) n++;
            return n;
        }

        /** 建号链上的实际有效上限；<=0 表示这机器两道闸都不限 */
        int cap() {
            return effectiveCap(perParent, maxAll);
        }
    }

    /**
     * 扫全机空间。会 start 我们自己建但从未启动过的分身（自愈），
     * 所以要跑在后台线程，别在 UI 线程调。
     */
    static SpaceScan scanSpaces(Context c) {
        SpaceScan r = new SpaceScan();
        // 归属标记必须先读：listBatch 要用它分 SPACE/FSPACE
        ensureMarks();
        // 刷新系统名缓存：改名后（系统名变了）不刷这里，界面就还是旧名
        listSpaceUids();
        // 刚建好、还在 prepareSpace 里的空间别在这里再 start：它会白等 spaceReady，
        // 让整次扫描卡十几秒（界面一直「读取中」）。
        for (Integer u : markedUids()) {
            if (isPending(u.intValue())) continue;
            startSpace(u.intValue());
        }

        String out = Shell.exec(listBatch(c)
                + "dumpsys user | sed -n '/android.os.usertype.profile.CLONE:/,/^$/p'");
        for (String line : out.split("\n")) {
            String ln = line.trim();
            if (ln.length() == 0) continue;
            if (ln.startsWith("SPACE ") || ln.startsWith("FSPACE ")) {
                try {
                    r.uids.add(Integer.valueOf(Integer.parseInt(ln.substring(6).trim())));
                    r.counts.add(new HashSet<String>());
                    r.live.add(new HashSet<String>());
                    r.foreign.add(Boolean.valueOf(ln.startsWith("FSPACE ")));
                } catch (Throwable ignored) {
                }
            } else if (ln.startsWith("PKG ")) {
                String[] pp = ln.split("\\s+");
                if (pp.length < 3) continue;
                if (pp[2].equals(c.getPackageName())) continue;
                int idx = indexOfUid(r.uids, pp[1]);
                if (idx < 0) continue;
                r.live.get(idx).add(pp[2]);
                // 计数＝enabled 的三方；系统复制的包建号时已被 disable，落在 OFF，不计
                if (THIRD.contains(pp[2])) r.counts.get(idx).add(pp[2]);
            } else if (ln.startsWith("OFF ") || ln.startsWith("EXT ")) {
                String[] pp = ln.split("\\s+");
                if (pp.length < 3) continue;
                int idx = indexOfUid(r.uids, pp[1]);
                if (idx >= 0) r.live.get(idx).add(pp[2]);
            } else if (ln.startsWith("mMaxAllowedPerParent:")) {
                r.perParent = num(ln);
            } else if (ln.startsWith("mMaxAllowed:")) {
                r.maxAll = num(ln);
            }
        }
        return r;
    }

    private static int indexOfUid(List<Integer> uids, String uid) {
        try {
            return uids.indexOf(Integer.valueOf(Integer.parseInt(uid)));
        } catch (Throwable t) {
            return -1;
        }
    }

    /** CLI 调用前缀：jar 由主应用释放到 /data/local/tmp/cubclone.jar */
    static final String CLI =
            "CLASSPATH=/data/local/tmp/cubclone.jar app_process /system/bin CubClone";

    /**
     * 某空间里所有带桌面图标的<b>三方</b>应用包名。
     * 批量备份用它拼 EXTRA_ITEMS —— 系统应用（设置/计算器/收音机）不备，
     * 它们每个空间都自带一份，备了只是白占体积。
     */
    static List<String> launchablePkgs(Context c, int uid) {
        String sys = Shell.exec("pm list packages -s --user " + uid
                + " | sed 's/^package://' | sort -u");
        Set<String> system = new HashSet<String>();
        for (String p : sys.split("\n")) {
            String t = p.trim();
            if (t.length() > 0) system.add(t);
        }
        String out = Shell.exec("cmd package query-activities --user " + uid
                + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
                + " | sed -n 's/.*packageName=\\([^ ]*\\).*/\\1/p' | sort -u");
        List<String> r = new ArrayList<String>();
        for (String p : out.split("\n")) {
            String t = p.trim();
            if (t.length() == 0) continue;
            if (c != null && t.equals(c.getPackageName())) continue;
            if (system.contains(t)) continue;
            if (isEssentialPkg(t)) continue;
            r.add(t);
        }
        return r;
    }

    /** 只收 "包/类" 形状的输入法组件，别把 settings 回显的杂项当组件 */
    private static void addComp(List<String> out, String comp) {
        if (comp == null) return;
        String t = comp.trim();
        int i = t.indexOf('/');
        if (i <= 0 || i == t.length() - 1) return;
        if (!out.contains(t)) out.add(t);
    }

    // ---------------- 新空间输入法清单 ----------------

    /**
     * 建新空间时**不带**进去的输入法（只存用户取消勾选的那些包名）。
     * 默认空集合 ＝ 全部带进去。清单是全局的，对所有新空间生效；
     * 已建好的空间点空间行的「输入法」按钮，也按这份清单重同步一次。
     */
    static Set<String> imeExclude(Context c) {
        try {
            Set<String> s = c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                    .getStringSet("ime_exclude", null);
            return s == null ? new HashSet<String>() : new HashSet<String>(s);
        } catch (Throwable t) {
            return new HashSet<String>();
        }
    }

    static void setImeExclude(Context c, Set<String> s) {
        c.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .edit().putStringSet("ime_exclude", new HashSet<String>(s)).apply();
    }

    /** 主空间所有输入法：{包名, 显示名}，按显示名排序 */
    static List<String[]> allImes(Context c) {
        List<String[]> out = new ArrayList<String[]>();
        if (c == null) return out;
        try {
            List<ResolveInfo> list = c.getPackageManager().queryIntentServices(
                    new Intent("android.view.InputMethod"), 0);
            Set<String> seen = new HashSet<String>();
            if (list != null) {
                for (ResolveInfo ri : list) {
                    if (ri == null || ri.serviceInfo == null) continue;
                    String p = ri.serviceInfo.packageName;
                    if (p == null || !seen.add(p)) continue;
                    CharSequence lab = null;
                    try {
                        lab = ri.serviceInfo.loadLabel(c.getPackageManager());
                    } catch (Throwable ignored) {
                    }
                    out.add(new String[]{p, lab == null ? p : lab.toString()});
                }
            }
        } catch (Throwable ignored) {
        }
        Collections.sort(out, new Comparator<String[]>() {
            public int compare(String[] a, String[] b) {
                return a[1].compareToIgnoreCase(b[1]);
            }
        });
        return out;
    }

    /** 这个包是不是输入法（挂了 android.view.InputMethod 服务）—— 决定装完要不要同步输入法设置 */
    static boolean isIme(String pkg) {
        if (pkg == null || pkg.length() == 0 || !Shell.ready()) return false;
        String out = Shell.exec(
                "cmd package query-services -a android.view.InputMethod --brief 2>/dev/null");
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.startsWith(pkg + "/")) return true;
        }
        return false;
    }

    private static String pkgOf(String comp) {
        if (comp == null) return null;
        int i = comp.indexOf('/');
        String p = (i > 0 ? comp.substring(0, i) : comp).trim();
        return p.length() == 0 ? null : p;
    }

    /** 我们建的分身空间；建号计数、自动复用、空间序号都只认这一份 */
    static java.util.List<Integer> listSpaceUids() {
        java.util.List<Integer> ids = listSpaceUids(false);
        syncHookSpaces(ids);
        return ids;
    }

    /**
     * 建号成功即刻把 uid 并进插件空间表。
     *
     * <p>不能等列表刷新才同步：桌面补图标在随后几分钟内就可能发生，这段时间
     * {@code persist.sys.cubclone.spaces} 若还是空的，插件侧
     * {@code hasSpace()} 判 false，写库兜底全部放行，图标就铺上来了。
     */
    static void addHookSpace(int uid) {
        if (uid <= 0) return;
        HOOK_SYNC.execute(() -> {
            String cur = Shell.exec("getprop persist.sys.cubclone.spaces").trim();
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>();
            if (cur.length() > 0) {
                for (String s : cur.split(",")) {
                    String x = s.trim();
                    if (x.length() > 0) set.add(x);
                }
            }
            if (!set.add(String.valueOf(uid))) return;
            StringBuilder sb = new StringBuilder();
            for (String s : set) {
                if (sb.length() > 0) sb.append(',');
                sb.append(s);
            }
            Shell.exec("setprop persist.sys.cubclone.spaces '" + sb + "'");
        });
    }

    /** 上次报给增强插件的空间列表；没变就不重复发 shell */
    private static volatile String HOOK_SPACES = "";
    private static final java.util.concurrent.ExecutorService HOOK_SYNC =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * 把「我们建的空间」报给增强插件（`persist.sys.cubclone.spaces`）。
     *
     * <p>插件 hook 的是 {@code WindowManagerService.isCurrentProfile(int)}：AOSP 判断
     * 「某个用户的窗口要不要显示给当前用户」只有这一道闸（{@code showToCurrentUser()}）。
     * 8A 上空间是 {@code profile.CLONE}（user 0 的子 profile），天然为真；G7 的 Flyme
     * 不支持 clone profile，建出来是 {@code full.SECONDARY}，不在 {@code mCurrentProfileIds}
     * 里，于是 task 建出来也是 {@code visible=false} —— 这就是「启动了但不显示」（G7 实测）。
     *
     * <p>用 persist 属性而不是写死：空间增删后下一次判断就生效，不用重启。
     * 发命令丢到独立线程，别让这条 shell 拖慢调用方（有些调用点在 UI 线程上）。
     */
    private static void syncHookSpaces(java.util.List<Integer> ids) {
        StringBuilder sb = new StringBuilder();
        for (Integer id : ids) {
            if (sb.length() > 0) sb.append(',');
            sb.append(id.intValue());
        }
        final String csv = sb.toString();
        // 不能只跟内存里的上次值比：属性可能被外部改写/清空（排查时 setprop 过），
        // 只比内存会让「属性已经空了」这种情况永远修不回来。以设备上的实际值为准。
        HOOK_SYNC.execute(() -> {
            String cur = Shell.exec("getprop persist.sys.cubclone.spaces").trim();
            if (!csv.equals(cur)) {
                Shell.exec("setprop persist.sys.cubclone.spaces '" + csv + "'");
            }
        });
    }

    /**
     * 「可选目标空间」：我们建的空间；开了「管理非自建空间」时把 ROM 自带的分身空间也带上。
     * 只给「装到哪个空间 / 备份哪个空间 / 恢复到哪个空间」这类目标选择用 ——
     * 名额计算、自动复用、空间序号不能跟着走，否则会把别人的空间算成自己的。
     */
    static java.util.List<Integer> pickableSpaceUids(Context c) {
        if (!manageForeign(c)) return listSpaceUids();
        ensureMarks();
        return listSpaceUids(true);
    }

    /** 「管理非自建空间」开关（默认关：非自建空间只读） */
    static boolean manageForeign(Context c) {
        Context cc = c != null ? c : appCtx;
        if (cc == null) return false;
        return cc.getSharedPreferences("clone", Context.MODE_PRIVATE)
                .getBoolean("manage_foreign", false);
    }

    /**
     * 分身空间 uid 列表。
     * `cmd user list --all -v` 约 0.2s；以前用 app_process 起 JVM 要 2.1s，每次刷新都白等。
     *
     * @param includeForeign 是否带上非自建空间（ROM 自带 MultiApp 等）；普通用户
     *                       （full.SECONDARY）只有带我们的归属标记才算，任何模式都不放进来
     */
    private static java.util.List<Integer> listSpaceUids(boolean includeForeign) {
        java.util.List<Integer> ids = new ArrayList<Integer>();
        Map<Integer, String> names = new HashMap<Integer, String>();
        Map<Integer, Boolean> types = new HashMap<Integer, Boolean>();
        Set<Integer> ghosts = new HashSet<Integer>();
        // 顺带取一次「卡在 <removing> 的幽灵空间」：这类档案 pm remove-user 早返回 Success 了，
        // 但状态停在 STOPPING，`am stop-user` 也会被拒（-4 related users can't be stopped），
        // 只有重启能清 —— 界面上不能再把它当成活着的空间。
        String out = Shell.exec("cmd user list --all -v 2>/dev/null; echo '#RM#'; "
                + "dumpsys user 2>/dev/null | grep '<removing>'");
        boolean rm = false;
        for (String line : out.split("\n")) {
            String t = line.trim();
            if (t.startsWith("#RM#")) {
                rm = true;
                continue;
            }
            if (rm) {
                int a = t.indexOf('{'), b = a < 0 ? -1 : t.indexOf(':', a);
                if (a >= 0 && b > a) {
                    try {
                        ghosts.add(Integer.valueOf(t.substring(a + 1, b)));
                    } catch (Throwable ignored) {
                    }
                }
                continue;
            }
            if (!isSpaceType(t)) continue;
            int i = t.indexOf("id=");
            if (i < 0) continue;
            int j = i + 3, k = j;
            while (k < t.length() && Character.isDigit(t.charAt(k))) k++;
            try {
                int uid = Integer.parseInt(t.substring(j, k));
                int n = t.indexOf("name=");
                int e = n < 0 ? -1 : t.indexOf(',', n);
                String nm = e > n ? t.substring(n + 5, e).trim() : "";
                if (!Launcher.safe(uid)) continue;
                // 名字无条件记下来：isOurs(null, uid) 的调用方（删分身、回收空间）
                // 要靠它认出「名字带前缀」的空间，不然会把我们自己的空间判成只读
                if (nm.length() > 0) names.put(Integer.valueOf(uid), nm);
                // 类型也一起记：空间管理页要标「克隆型 / 独立型」，
                // 两者的系统行为不同（前者天然同屏可见，后者要靠插件补）
                final boolean cloneType = t.contains("type=profile.CLONE");
                types.put(Integer.valueOf(uid), Boolean.valueOf(cloneType));
                final boolean mine = isOurs(nm, uid);
                if (mine) {
                    ids.add(Integer.valueOf(uid));
                } else if (includeForeign && cloneType) {
                    // 非自建分身：只有显式要「可选目标空间」时才列；
                    // 名字已记进 SPACE_NAMES，界面直接显示系统名，不用再起一次 shell 查
                    ids.add(Integer.valueOf(uid));
                }
            } catch (Throwable ignored) {
            }
        }
        ids.removeAll(ghosts);
        SPACE_NAMES = names;
        SPACE_TYPES = types;
        return ids;
    }

    /** 所有分身空间（含非自建）：只给「空间还活着吗」这类判断用，不能拿来算名额 */
    static java.util.List<Integer> allSpaceUids() {
        ensureMarks();
        return listSpaceUids(true);
    }

    /**
     * 找一个可以装下该应用的分身空间。
     * 规则：空间里不能已经有这个应用；优先挑应用最少的那个。
     * 找不到返回 -1。
     */
    static int pickReusableSpace(Context c, String pkg) {
        java.util.List<Integer> l = reusableSpaces(c, pkg);
        return l.isEmpty() ? -1 : l.get(0).intValue();
    }

    /**
     * 能装这个应用的空间（我们自己建的、且还没有它），按 uid 升序 —— 老空间先用。
     * 以前按「已装分身数」升序排，结果每次都塞进最新那个空空间，看起来像「总建到最后一个」。
     * ⚠判断「空间里已经有它」只能用登记表：新建空间时系统会把主身份的全部包灌进来
     * （红米 180 个、一加 378 个），按包列表算的话每个空间都「已经有它」，永远不肯复用。
     */
    static java.util.List<Integer> reusableSpaces(Context c, String pkg) {
        java.util.List<Integer> out = new ArrayList<Integer>();
        for (int uid : listSpaceUids()) {
            Set<String> kept = keptPkgs(c, uid);
            if (kept != null && kept.contains(pkg)) continue;
            out.add(Integer.valueOf(uid));
        }
        Collections.sort(out);
        return out;
    }
}
