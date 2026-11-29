package com.cubsync.cubclone.hook;

import android.util.Log;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;

/**
 * 相机共享：让自建空间里的应用直接用主空间的相机，和输入法共用同一套思路。
 *
 * <p>{@code cameraserver} 只接受「设备用户白名单」里的用户发起连接，而这份白名单由
 * system_server 的 {@code CameraServiceProxy} 一次性算好下发（{@code notifySystemEvent}）。
 * 白名单算错或算早一次，空间里所有应用连相机都会被拒：
 * {@code cannot connect from device user N, currently allowed device users: 0}。
 *
 * <p>这里不去改白名单的时序（那是系统自己的事，也是 Shizuku 层碰不到的地方），而是直接在
 * {@code getEnabledUserHandles()} 的返回值里补上我们建的空间，让它每次重算都带上。
 *
 * <p><b>不像任何“按安装状态判断”的逻辑</b>：空间里有没有相机应用、有没有装输入法，都不影响
 * 这里补 uid。开关与「必要应用共享主应用」是同一个（{@code persist.sys.cubclone.ime.on}），
 * 关掉即回到系统默认行为。
 */
final class CameraShareHook {

    private static final String TAG = "CubCloneHook";
    private static final String CLS = "com.android.server.camera.CameraServiceProxy";

    static final String PROP_LAST = "sys.cubclone.hook.cam";
    static final String PROP_HITS = "sys.cubclone.hook.cam.hits";

    private static final AtomicInteger HITS = new AtomicInteger();

    private final XposedInterface xp;

    CameraShareHook(XposedInterface xp) {
        this.xp = xp;
    }

    int apply(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName(CLS, false, cl);
        } catch (Throwable t) {
            HookMain.mark(PROP_LAST, "no-class");
            Log.w(TAG, "cam: no " + CLS);
            return 0;
        }
        Method target = null;
        for (Method m : c.getDeclaredMethods()) {
            if (!"getEnabledUserHandles".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == int.class) {
                target = m;
                break;
            }
        }
        if (target == null) {
            HookMain.mark(PROP_LAST, "no-method");
            Log.w(TAG, "cam: getEnabledUserHandles not found");
            return 0;
        }
        try {
            target.setAccessible(true);
            try {
                xp.deoptimize(target);
            } catch (Throwable ignored) {
            }
            xp.hook(target)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        if (!HookMain.flagOn(HookMain.P_IME)) return r;
                        if (!(r instanceof Set)) return r;
                        Set set = (Set) r;
                        int added = 0;
                        for (int uid : spaces()) {
                            if (uid > 0 && !set.contains(Integer.valueOf(uid))) {
                                set.add(Integer.valueOf(uid));
                                added++;
                            }
                        }
                        if (added > 0) {
                            int k = HITS.incrementAndGet();
                            HookMain.mark(PROP_HITS, String.valueOf(k));
                            HookMain.mark(PROP_LAST, "add:" + added);
                        }
                        return r;
                    });
            HookMain.mark(PROP_LAST, "hooked");
            Log.i(TAG, "cam: getEnabledUserHandles hooked");
            return 1;
        } catch (Throwable t) {
            HookMain.mark(PROP_LAST, "fail:" + t);
            Log.w(TAG, "cam hook failed: " + t);
            return 0;
        }
    }

    /** 自建空间列表；属性为准，App/CLI 建号时写入 */
    private static int[] spaces() {
        String csv = "";
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, WmVisibleHook.PROP_SPACES, "");
            csv = v == null ? "" : v.toString().trim();
        } catch (Throwable ignored) {
        }
        if (csv.isEmpty()) return new int[0];
        String[] parts = csv.split(",");
        int[] out = new int[parts.length];
        int n = 0;
        for (String s : parts) {
            try {
                out[n++] = Integer.parseInt(s.trim());
            } catch (Throwable ignored) {
            }
        }
        int[] ret = new int[n];
        System.arraycopy(out, 0, ret, 0, n);
        return ret;
    }
}
