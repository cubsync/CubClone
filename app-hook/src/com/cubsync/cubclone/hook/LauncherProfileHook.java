package com.cubsync.cubclone.hook;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;

/**
 * 让系统桌面（launcher）看不到我们建的空间。
 *
 * <p>现象（G7 实测，2026-11-25）：建一个 clone 空间并装进应用后，桌面自动多出一页——
 * 空间里的电话/设置/图库/CubDesk 全被摆上去了，点开就是那个空间的数据。
 * launcher 的 {@code app_icons.db} 里能查到 {@code profileId=19} 与 {@code profileId=1022}
 * （19 是该空间的 userId，1022 是它的 serialNo）。
 *
 * <p>根因是 AOSP 语义而不是厂商特例：{@code UserManager.getUserProfiles()} 的定义就是
 * 「当前用户 + 同一个 profile 组里的所有用户」，而 clone profile 的 {@code profileGroupId}
 * 就是父用户 0。launcher 拿这个列表去 {@code LauncherApps} 拉应用，自然把分身应用也当自己的。
 *
 * <p>做法：hook {@code UserManagerService.getProfileIds()}，<b>只在调用者是桌面时</b>把返回数组里
 * 我们建的 uid 去掉。系统设置、权限管理、安装器拿这个列表不受影响；系统自带的 999 和其他
 * 用户一律不动。
 *
 * <p>为什么不动 launcher：动它要么给它加模块作用域（违背零配置），要么改它的数据库
 * （每个 ROM 一套 schema，升级即碎）。这里改的是 system_server 里 AOSP 自己的返回值。
 *
 * <p>为什么不用 {@code LauncherAppsService} 那一层：2026-11-27 在 G7 上实测，钩子挂上了
 * （{@code lp=2}）但计数器 {@code lp.q}/{@code lp.a} 一次都不涨——Flyme 桌面根本不走这个服务，
 * 它直接问 PackageManager 要列表。拦一个对方不经过的门等于没拦。
 */
final class LauncherProfileHook {

    private static final String TAG = "CubCloneHook";
    private static final String UMS = "com.android.server.pm.UserManagerService";

    static final String PROP_HITS = "sys.cubclone.hook.lp.hits";
    static final String PROP_LAST = "sys.cubclone.hook.lp";

    /**
     * 默认 HOME 解析失败时兜底认这些包名（只是兜底，正常靠 resolveActivity）。
     *
     * <p>`com.android.launcher` 必须在内：OP12（ColorOS 16）的桌面包名就是这个，
     * 以前只列了 `com.android.launcher3`，导致 {@link #fromLauncher} 判假、
     * 拦截一次都不触发（2026-11-28 实测 `lp=5` 装上但 `lp.hits` 全空）。
     */
    private static final String[] KNOWN_LAUNCHERS = {
            "com.android.launcher",
            "com.android.launcher3",
            "com.android.launcher3u",
            "com.meizu.flyme.launcher",
            "com.oppo.launcher",
            "com.coloros.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.miui.home",
            "com.huawei.android.launcher",
            "com.bbk.launcher2",
            "com.sec.android.app.launcher",
    };

    private static final AtomicInteger HITS = new AtomicInteger();
    /** -2 = 尚未解析；-1 = 解析失败；>0 = 桌面 uid */
    private static volatile int homeUid = -2;

    private final XposedInterface xp;

    LauncherProfileHook(XposedInterface xp) {
        this.xp = xp;
    }

    int apply(ClassLoader cl) {
        Class<?> ums;
        try {
            ums = Class.forName(UMS, false, cl);
        } catch (Throwable t) {
            Log.w(TAG, "lp: no " + UMS);
            return 0;
        }
        int n = 0;
        for (Method m : ums.getDeclaredMethods()) {
            if (!"getProfileIds".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 2 || pt[0] != int.class) {
                continue;
            }
            try {
                m.setAccessible(true);
                try {
                    xp.deoptimize(m);
                } catch (Throwable ignored) {
                }
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            // 桌面防护总开关（默认开）；关了就当没装
                            if (!HookMain.propOn(LauncherAppsHook.PROP_ENABLE)) {
                                return chain.proceed();
                            }
                            Object r = chain.proceed();
                            android.content.Context ctx = null;
                            try {
                                ctx = contextOf(chain.getThisObject());
                            } catch (Throwable ignored) {
                            }
                            if (!(r instanceof int[])) {
                                return r;
                            }
                            if (!fromLauncher(chain.getThisObject())) {
                                return r;
                            }
                            int[] arr = (int[]) r;
                            int kept = 0;
                            for (int uid : arr) {
                                if (!WmVisibleHook.ours(uid, ctx)) {
                                    kept++;
                                }
                            }
                            if (kept == arr.length) {
                                return r;
                            }
                            int[] out = new int[kept];
                            int i = 0;
                            for (int uid : arr) {
                                if (!WmVisibleHook.ours(uid, ctx)) {
                                    out[i++] = uid;
                                }
                            }
                            int k = HITS.incrementAndGet();
                            HookMain.mark(PROP_HITS, String.valueOf(k));
                            HookMain.mark(PROP_LAST, arr.length + "->" + out.length);
                            if (k == 1) {
                                Log.i(TAG, "lp: launcher profile list " + arr.length + " -> " + kept);
                            }
                            return out;
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "lp hook failed: " + m + " " + t);
            }
        }
        n += hookGetProfiles(cl);
        n += hookGetUsers(cl);
        Log.i(TAG, "lp: hooks=" + n);
        return n;
    }

    /**
     * AOSP 的 {@code UserManagerService.getProfiles(int, boolean, ...)}。
     *
     * <p>{@code LauncherSettings}、{@code UserCache}、{@code UserManagerState} 这几个
     * launcher 侧的用户枚举入口都走它（{@code UserManager.getProfiles()}），而
     * {@code getProfileIds} 只是同一份数据的另一个公共方法。只拦后者会漏掉直接调前者的
     * 桌面 —— 表现为新空间一建好，桌面照样按「多了个 profile」重载 workspace。
     *
     * <p>同样只在调用者是桌面时过滤，返回值是 {@code List<UserInfo>}。
     */
    private int hookGetProfiles(ClassLoader cl) {
        Class<?> ums;
        try {
            ums = Class.forName(UMS, false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : ums.getDeclaredMethods()) {
            if (!"getProfiles".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 1 || pt[0] != int.class) {
                continue;
            }
            if (!java.util.List.class.isAssignableFrom(m.getReturnType())) {
                continue;
            }
            try {
                m.setAccessible(true);
                try {
                    xp.deoptimize(m);
                } catch (Throwable ignored) {
                }
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!HookMain.propOn(LauncherAppsHook.PROP_ENABLE)) {
                                return chain.proceed();
                            }
                            Object r = chain.proceed();
                            if (!(r instanceof java.util.List)) {
                                return r;
                            }
                            if (!fromLauncher(chain.getThisObject())) {
                                return r;
                            }
                            android.content.Context ctx = null;
                            try {
                                ctx = contextOf(chain.getThisObject());
                            } catch (Throwable ignored) {
                            }
                            java.util.List<?> in = (java.util.List<?>) r;
                            java.util.ArrayList<Object> out =
                                    new java.util.ArrayList<Object>(in.size());
                            int dropped = 0;
                            for (Object o : in) {
                                int uid = userInfoId(o);
                                if (uid > 0 && WmVisibleHook.ours(uid, ctx)) {
                                    dropped++;
                                    continue;
                                }
                                out.add(o);
                            }
                            if (dropped == 0) {
                                return r;
                            }
                            int k = HITS.incrementAndGet();
                            HookMain.mark(PROP_HITS, String.valueOf(k));
                            HookMain.mark(PROP_LAST, in.size() + "->" + out.size());
                            Log.i(TAG, "lp: getProfiles " + in.size() + " -> " + out.size());
                            return out;
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "lp getProfiles hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /**
     * {@code UserManagerService.getUsers(boolean)} —— launcher 枚举「所有用户」的入口。
     *
     * <p>新建空间后桌面要给它铺默认图标时，先在这里拿到用户列表。{@code getProfiles}
     * 只覆盖「同一 profile 组」，而 {@code getUsers} 是更靠上的全量枚举；两条都要过滤，
     * 否则某条路径漏掉就会给我们的空间建一屏默认图标。
     */
    private int hookGetUsers(ClassLoader cl) {
        Class<?> ums;
        try {
            ums = Class.forName(UMS, false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : ums.getDeclaredMethods()) {
            if (!"getUsers".equals(m.getName())) {
                continue;
            }
            if (!java.util.List.class.isAssignableFrom(m.getReturnType())) {
                continue;
            }
            try {
                m.setAccessible(true);
                try {
                    xp.deoptimize(m);
                } catch (Throwable ignored) {
                }
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!HookMain.propOn(LauncherAppsHook.PROP_ENABLE)) {
                                return chain.proceed();
                            }
                            Object r = chain.proceed();
                            if (!(r instanceof java.util.List)) {
                                return r;
                            }
                            if (!fromLauncher(chain.getThisObject())) {
                                return r;
                            }
                            android.content.Context ctx = null;
                            try {
                                ctx = contextOf(chain.getThisObject());
                            } catch (Throwable ignored) {
                            }
                            java.util.List<?> in = (java.util.List<?>) r;
                            java.util.ArrayList<Object> out =
                                    new java.util.ArrayList<Object>(in.size());
                            int dropped = 0;
                            for (Object o : in) {
                                int uid = userInfoId(o);
                                if (uid > 0 && WmVisibleHook.ours(uid, ctx)) {
                                    dropped++;
                                    continue;
                                }
                                out.add(o);
                            }
                            if (dropped == 0) {
                                return r;
                            }
                            int k = HITS.incrementAndGet();
                            HookMain.mark(PROP_HITS, String.valueOf(k));
                            HookMain.mark(PROP_LAST, in.size() + "->" + out.size());
                            Log.i(TAG, "lp: getUsers " + in.size() + " -> " + out.size());
                            return out;
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "lp getUsers hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /** UserInfo 的 id 字段是 public，直接读；拿不到就放行。 */
    private static int userInfoId(Object o) {
        try {
            Field f = o.getClass().getField("id");
            return f.getInt(o);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 当前 Binder 调用者是不是桌面 */
    private static boolean fromLauncher(Object ums) {
        int uid = Binder.getCallingUid();
        int home = homeUid(ums);
        if (home > 0 && uid == home) {
            return true;
        }
        return isKnownLauncher(ums, uid);
    }

    private static int homeUid(Object ums) {
        int v = homeUid;
        if (v != -2) {
            return v;
        }
        try {
            PackageManager pm = contextOf(ums).getPackageManager();
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                v = pm.getPackageUid(ri.activityInfo.packageName, 0);
            } else {
                v = -1;
            }
        } catch (Throwable t) {
            v = -1;
        }
        homeUid = v;
        return v;
    }

    private static boolean isKnownLauncher(Object ums, int uid) {
        try {
            String[] pkgs = contextOf(ums).getPackageManager().getPackagesForUid(uid);
            if (pkgs == null) {
                return false;
            }
            for (String p : pkgs) {
                if (p == null) {
                    continue;
                }
                for (String k : KNOWN_LAUNCHERS) {
                    if (k.equals(p)) {
                        return true;
                    }
                }
                // 兜底：包名带 launcher 的（新 ROM 常改包名）。排除 overlay / rro 资源覆盖包，
                // 它们的 uid 与宿主桌面不同，不能当成桌面。
                String lp = p.toLowerCase(java.util.Locale.ROOT);
                if (lp.contains("launcher") && !lp.contains("overlay") && !lp.contains("rro")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Context contextOf(Object ums) throws Exception {
        Field f = ums.getClass().getDeclaredField("mContext");
        f.setAccessible(true);
        return (Context) f.get(ums);
    }
}
