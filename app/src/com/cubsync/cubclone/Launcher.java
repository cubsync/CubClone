package com.cubsync.cubclone;

import android.content.Context;

/**
 * 分身内应用操作：安装进分身 / 从分身移除 / 启动。
 *
 * ⚠ 安全铁律：所有接受 uid 的操作都必须先过 {@link #safe(int)}。
 * 一旦把 uid 0（机主）当成替身传进来，卸载/删除的就是主身份的数据。
 * 本类永不执行 rm -rf 之类的文件删除，只用 PackageManager/UserManager 的定向接口。
 */
public final class Launcher {

    /** 分身的 uid 下限：AOSP 给 clone profile 分配的都在 10 以上 */
    private static final int MIN_CLONE_UID = 10;

    private Launcher() {}

    /** uid 是否可以被当作分身处理 —— 唯一的守门函数 */
    public static boolean safe(int uid) {
        return uid >= MIN_CLONE_UID;
    }

    /** 被分身用户里启动一个应用 */
    public static boolean launch(Context ctx, int uid, String pkg) {
        if (!safe(uid) || !Shell.ready()) return false;
        if (!CloneStore.ensureTelecom(uid)) return false;
        Shell.exec("am start-user " + uid);

        String comp = component(uid, pkg);
        String out;
        if (comp != null) {
            out = Shell.exec("am start --user " + uid + " -n " + comp);
        } else {
            out = Shell.exec("monkey -p " + pkg
                    + " -c android.intent.category.LAUNCHER 1 --user " + uid);
        }
        return !out.contains("Error") && !out.contains("Exception");
    }

    /**
     * 按原样把应用拉起来（备份完把刚才停掉的应用放回去用）。
     * 不能走 launch()：那个有 safe(uid) 门槛（uid &lt; 10 直接拒），主空间恰好是 0。
     */
    public static boolean relaunch(int user, String pkg) {
        if (!Shell.ready()) return false;
        if (user > 0 && !CloneStore.ensureTelecom(user)) return false;
        String comp = component(user, pkg);
        String out;
        if (comp != null) {
            out = Shell.exec("am start --user " + user + " -n " + comp);
        } else {
            out = Shell.exec("monkey -p " + pkg
                    + " -c android.intent.category.LAUNCHER 1 --user " + user);
        }
        return !out.contains("Error") && !out.contains("Exception");
    }

    /** 拿到该用户在指定包下的启动组件；失败返回 null */
    private static String component(int uid, String pkg) {
        String c = resolve(uid, pkg);
        if (c != null) return c;
        // 图标被隐藏的应用（LSPosed 等的「隐藏图标」＝把 launcher 组件设成 disabled）：
        // resolve-activity 只认启用的组件，直接回「No activity found」。组件本身还在，
        // 带 MATCH_DISABLED_COMPONENTS(512) 再查一次，alias 就启动它指向的 targetActivity
        // —— 不动组件状态，主空间的隐藏照旧（LSPosed 管理器自己也是这么打开的）。
        return disabledEntry(uid, pkg);
    }

    private static String resolve(int uid, String pkg) {
        String out = Shell.exec("cmd package resolve-activity --brief --user " + uid + " " + pkg);
        String last = null;
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.contains("/") && !s.startsWith("priority") && !s.startsWith("No activity")) {
                last = s;
            }
        }
        return last;
    }

    /**
     * 从「含禁用组件」的查询里找还能起来的入口。
     * -p 限定到这一个包，避免把系统里其它被禁用的组件卷进来；每块再核一次 packageName。
     */
    private static String disabledEntry(int uid, String pkg) {
        String out = Shell.exec("cmd package query-activities --user " + uid
                + " --query-flags 512 -a android.intent.action.MAIN"
                + " -c android.intent.category.LAUNCHER -p " + pkg);
        for (String block : out.split("Activity #")) {
            if (!pkg.equals(field(block, "packageName="))) continue;
            // alias 被禁用：targetActivity 才是真入口，禁用只作用在 alias 上
            String target = field(block, "targetActivity=");
            if (target != null) return pkg + "/" + target;
            // 普通 activity 被禁用：shell 改不了组件状态（SecurityException: Shell cannot
            // change component state），只有 root 能启用后启动；Shizuku-only 时如实失败
            String name = field(block, "name=");
            if (name != null && Shell.rootOk) {
                Shell.exec("pm enable --user " + uid + " " + pkg + "/" + name);
                String c = resolve(uid, pkg);
                if (c != null) return c;
            }
        }
        return null;
    }

    /** 取一段里 "key=value" 的 value（到空格或换行为止）；没有返回 null */
    private static String field(String block, String key) {
        int i = block.indexOf(key);
        if (i < 0) return null;
        String v = block.substring(i + key.length()).trim();
        int e = v.indexOf('\n');
        int sp = v.indexOf(' ');
        if (e < 0 || (sp >= 0 && sp < e)) e = sp;
        return e > 0 ? v.substring(0, e) : v;
    }

    /** 把主用户已有的应用装进分身（不是重新下载，是点亮安装状态） */
    public static String installExisting(int uid, String pkg) {
        if (!safe(uid)) return "REFUSED uid<" + MIN_CLONE_UID;
        // 之前被「隐藏」过的（pm disable-user）要顺手 enable，否则装回来也看不见
        Shell.exec("pm enable --user " + uid + " " + pkg + " >/dev/null 2>&1");
        return Shell.exec("pm install-existing --user " + uid + " " + pkg);
    }

    /**
     * 在分身里「隐藏」一个应用：`pm disable-user`，图标消失、跑不起来，但**不删数据**，
     * `pm enable` 一键还原。这是 shell 身份能做到的、最接近 Island 用
     * `setApplicationHidden` 的效果（`pm hide` 要 MANAGE_USERS，shell 没有）。
     */
    public static String disable(int uid, String pkg) {
        if (!safe(uid)) return "REFUSED uid<" + MIN_CLONE_UID;
        return Shell.exec("pm disable-user --user " + uid + " " + pkg);
    }

    /** 取消隐藏 */
    public static String enable(int uid, String pkg) {
        if (!safe(uid)) return "REFUSED uid<" + MIN_CLONE_UID;
        return Shell.exec("pm enable --user " + uid + " " + pkg);
    }

    /** 从分身里卸载该应用（主用户那份不受影响） */
    public static String uninstall(int uid, String pkg) {
        if (!safe(uid)) return "REFUSED uid<" + MIN_CLONE_UID;
        return Shell.exec("pm uninstall --user " + uid + " " + pkg);
    }

    /** 列出某个用户下已安装的包名 */
    public static java.util.Set<String> packagesOf(int uid) {
        java.util.Set<String> set = new java.util.HashSet<String>();
        if (!safe(uid)) return set;
        String out = Shell.exec("pm list packages -e --user " + uid);
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.startsWith("package:")) set.add(s.substring(8).trim());
        }
        return set;
    }

    /** 防止分身里也出现一份本 App，导致启动时弹"用哪个应用打开"选择器 */
    public static void hideSelfFrom(int uid) {
        if (!safe(uid)) return;
        Shell.exec("pm uninstall --user " + uid + " com.cubsync.cubclone");
    }
}
