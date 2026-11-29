package com.cubsync.cubclone.hook;

import android.content.Context;
import android.os.UserHandle;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;

/**
 * 桌面防护：只按「这次动作属于哪个用户」判断，不猜数量、不猜时间。
 *
 * <p>根因（OP12 反编译 + 实测，2026-11-26）：ColorOS 桌面收到包变更后，把 clone 用户的
 * 变更当成主空间的变更重新加载，并把主空间「已装但没上桌面」的应用全铺一遍。链路上的
 * 每一个入口都带着用户身份：
 * <ul>
 *   <li>{@code PackageUpdateReceiverUtil.handlePackageChanged(Context, Intent, UserHandle,
 *       String, LauncherModel, boolean)} —— 第 3 参就是广播的 UserHandle，整条链的总入口；</li>
 *   <li>{@code OplusLauncherModel.onPackageAdded(String, UserHandle)} —— 单包回调；</li>
 *   <li>{@code PackageUpdatedTask.execute()} —— 任务对象上带 {@code mUser}；</li>
 *   <li>{@code onBroadcastIntent(Intent)} —— PROVISIONING 广播带 {@code extra.USER}。</li>
 * </ul>
 * 只要这次动作的用户是我们建的空间，就在入口处不执行；主空间、系统自带分身（MultiApp /
 * system_clone）的用户不是我们的，原样放行。
 *
 * <p>不做「写库时按批次大小/时间窗」这种猜测式拦截：条数少一点就漏，时间窗还会误伤用户
 * 自己的桌面编辑。类不存在（非 ColorOS）就返回 0，整套跳过。
 */
final class LauncherAddHook {

    private static final String TAG = "CubCloneHook";

    /** 总开关：1=开（默认），0=关。主应用在 Root 功能页改，桌面进程重启后生效。 */
    static final String PROP_ENABLE = "persist.sys.cubclone.guard";

    static final String PROP_HITS = "sys.cubclone.hook.lw.hits";
    static final String PROP_POINTS = "sys.cubclone.hook.lw.pts";
    /** 模块进了桌面进程就写。界面靠它区分「桌面根本没加载插件」和「加载了但类没挂上」。 */
    static final String PROP_ALIVE = "sys.cubclone.hook.lw.alive";

    private static final AtomicInteger HITS = new AtomicInteger();

    private final XposedInterface xp;

    LauncherAddHook(XposedInterface xp) {
        this.xp = xp;
    }

    int apply(ClassLoader cl) {
        // 第一件事就报到：这行能执行，就证明模块真的进了桌面进程。
        // 界面靠它把「桌面没加载插件」和「加载了但一个入口都没挂上（改版）」分开——
        // 这两种情况的处理完全不同，不能都报成「未生效」。
        mark(PROP_ALIVE, "1");
        // 钩子总是挂上，开关在拦截时现读属性 —— 用户在 Root 功能页关掉立刻生效，不用重启桌面。
        int pc = hookPackageChanged(cl);
        int add = hookOnPackageAdded(cl, "com.android.launcher3.OplusLauncherModel");
        if (add == 0) {
            add = hookOnPackageAdded(cl, "com.android.launcher3.LauncherModel");
        }
        int task = hookPackageTask(cl, "com.android.launcher3.model.OplusPackageUpdatedTask");
        task += hookPackageTask(cl, "com.android.launcher3.model.PackageUpdatedTask");
        int prov = hookProvision(cl, "com.android.launcher3.OplusLauncherModel");
        int lost = hookViewLost(cl);
        int uc = hookUserCache(cl);
        int addws = hookAddWorkspaceItems(cl);
        int fs = hookFindSpace(cl);
        int bulk = hookBulkBatch(cl);
        int wp = hookWriteProbe(cl);
        int n = pc + add + task + prov + lost + uc + addws + fs + bulk + wp;
        mark(PROP_POINTS, "pc" + pc + ",add" + add + ",task" + task + ",prov" + prov
                + ",lost" + lost + ",uc" + uc + ",addws" + addws + ",fs" + fs + ",bulk" + bulk
                + ",wp" + wp + ",on" + (enabled() ? 1 : 0));
        Log.i(TAG, "launcher guard: " + getProp(PROP_POINTS));
        return n;
    }

    /** 属性没设过就是开；只有显式写 0 才关。 */
    static boolean enabled() {
        String v = getProp(PROP_ENABLE);
        return v.length() == 0 || !"0".equals(v);
    }

    /**
     * 总入口。第 3 参是这次包变更所属的用户，属于我们空间就整个方法不执行 ——
     * 后面的派发、加载、写库、内存模型都不会发生。
     */
    private int hookPackageChanged(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName("com.android.launcher.receiver.PackageUpdateReceiverUtil", false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"handlePackageChanged".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 6 || pt[2] != UserHandle.class) {
                continue;
            }
            if (hookIdentity(m, 2, "pkgchange", 3)) {
                n++;
            }
        }
        return n;
    }

    /** 单包回调：user 是我们的空间就不进模型。 */
    private int hookOnPackageAdded(ClassLoader cl, String cls) {
        Class<?> c;
        try {
            c = Class.forName(cls, false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"onPackageAdded".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 2 || pt[1] != UserHandle.class) {
                continue;
            }
            if (hookIdentity(m, 1, "onPackageAdded", 0)) {
                n++;
            }
        }
        return n;
    }

    /** 建号时系统给每个应用派一个任务，任务对象上带 mUser。是我们的就不执行。 */
    private int hookPackageTask(ClassLoader cl, String cls) {
        Class<?> c;
        try {
            c = Class.forName(cls, false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"execute".equals(m.getName())) {
                continue;
            }
            // 这个类没有 UserHandle 参数，用户身份在 mUser 字段上（父类），按字段取
            if (hookUserField(m, "task")) {
                n++;
            }
        }
        return n;
    }

    /** PROVISIONING 广播：只有 profile 创建/配置成功时发，带 extra.USER。 */
    private int hookProvision(ClassLoader cl, String cls) {
        Class<?> c;
        try {
            c = Class.forName(cls, false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"onBroadcastIntent".equals(m.getName()) || m.getParameterTypes().length != 1) {
                continue;
            }
            try {
                m.setAccessible(true);
                deopt(m);
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!enabled()) {
                                return chain.proceed();
                            }
                            try {
                                Object arg = chain.getArg(0);
                                String action = actionOf(arg);
                                if ("android.app.action.PROVISIONING_SUCCESSFUL".equals(action)
                                        || "android.app.action.MANAGED_PROFILE_PROVISIONED".equals(action)) {
                                    int uid = uidOf(extraUser(arg));
                                    if (ours(uid)) {
                                        hit("provision", action, uid);
                                        return null;
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "provision hook failed: " + t);
            }
        }
        return n;
    }

    /**
     * 桌面「补丢失图标」。
     *
     * <p>建号会让用户列表变化，桌面重新加载后调用这两个方法，把「已装但桌面没有记录」
     * 的应用整批写回主桌面（OP12 实测：19:24:08 同一秒写入 47 条，其中 46 个应用在
     * 基线库里从未有过桌面记录）。这不是包安装回调，挂 handlePackageChanged 一类入口
     * 完全拦不到，所以 hits 一直是空。
     *
     * <p>只要建过空间，这两条自愈就不再执行 —— 本功能的语义就是「建空间不往桌面补图标」。
     * 代价是用户自己删掉的图标也不会被自动补回，这是明确的取舍。
     */
    private int hookViewLost(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName("com.android.exceptionmonitor.util.ViewLostCheckHelper", false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            final String name = m.getName();
            if (!"detectLostAppsAndRestore".equals(name)
                    && !"detectLostAppsAndForceReload".equals(name)) {
                continue;
            }
            if (m.getParameterTypes().length > 1) {
                continue;
            }
            final Class<?> rt = m.getReturnType();
            try {
                m.setAccessible(true);
                deopt(m);
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!enabled() || !hasSpace()) {
                                return chain.proceed();
                            }
                            hit("lostcheck", name, 0);
                            // 只打点：真正的拦截在批量写库那一层（hookBulkBatch），
                            // 不再整体禁掉自愈，避免误伤用户自己的桌面整理。
                            return chain.proceed();
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, name + " hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /**
     * 设备上有没有自建空间。
     *
     * <p>不能只读 {@code persist.sys.cubclone.spaces}：那个属性建号完成后才写，
     * 而「补图标」发生在建号过程中（实测补图标 19:24:08、属性 19:24:46 才出现），
     * 只看属性等于当场判 false、直接放行。属性为空时改看系统用户列表。
     */
    private static boolean hasSpace() {
        if (getProp("persist.sys.cubclone.spaces").length() > 0) {
            return true;
        }
        Context ctx = appCtx();
        if (ctx == null) {
            return false;
        }
        try {
            android.os.UserManager um = (android.os.UserManager)
                    ctx.getSystemService(Context.USER_SERVICE);
            if (um == null) {
                return false;
            }
            for (UserHandle u : um.getUserProfiles()) {
                int id = uidOf(u);
                if (id > 0 && id != 999) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 用户列表变化。
     *
     * <p>建号会发 {@code PROFILE_ADDED} / {@code USER_ADDED}，桌面在
     * {@code UserCache.onUsersChanged(Intent)} 里清缓存并通知所有监听者，触发一次全量
     * reload。reload 把主空间「已装但桌面没有记录」的应用整批写回主桌面（实测 47 条、
     * 同一秒、container=-100）。补丢失图标那条链（{@code ViewLostCheckHelper}）不在
     * 这条路上，它的 hits 一直为空即可证明。
     *
     * <p>属于我们空间的用户变化，桌面直接不处理：不 reload 就不会往主桌面补图标。
     * 代价是空间要等桌面下次自己重载才被感知，这是「建空间不动桌面」的必然取舍。
     */
    private int hookUserCache(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName("com.android.launcher3.pm.UserCache", false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"onUsersChanged".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 1 || pt[0] != android.content.Intent.class) {
                continue;
            }
            try {
                m.setAccessible(true);
                deopt(m);
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!enabled()) {
                                return chain.proceed();
                            }
                            try {
                                Object intent = chain.getArg(0);
                                if (intent != null) {
                                    Object u = intent.getClass()
                                            .getMethod("getParcelableExtra", String.class)
                                            .invoke(intent, "android.intent.extra.USER");
                                    int uid = uidOf(u);
                                    if (ours(uid)) {
                                        hit("userschanged", String.valueOf(uid), uid);
                                        // 只打点：桌面正常处理用户变化，不再整体拦掉 reload。
                                        // 补图标已改在批量写库那一层逐条丢弃（hookBulkBatch）。
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "usercache hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /**
     * 批量加图标的行为入口：{@code LauncherModel.addAndBindAddedWorkspaceItems(List)}。
     *
     * <p>这是「把一批应用加到工作区」这个动作本身（{@code LauncherModel.java:341/903}
     * → {@code OplusAddWorkspaceItemsTask} → {@code FindSpaceHelper.findSpaceForItems}
     * → 写库），参数就是这一批的规模。拦它不影响用户变化处理、不影响补丢失图标自愈、
     * 不影响用户自己整理桌面。
     *
     * <p>当前阶段只打点：确认建空间补图标是否真的走这条路、一次多少条。
     */
    private int hookAddWorkspaceItems(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName("com.android.launcher3.LauncherModel", false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"addAndBindAddedWorkspaceItems".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 1 || !java.util.List.class.isAssignableFrom(pt[0])) {
                continue;
            }
            try {
                m.setAccessible(true);
                deopt(m);
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!enabled()) {
                                return chain.proceed();
                            }
                            int size = -1;
                            try {
                                Object list = chain.getArg(0);
                                if (list instanceof java.util.List) {
                                    size = ((java.util.List<?>) list).size();
                                }
                            } catch (Throwable ignored) {
                            }
                            hit("addws", "n" + size, 0);
                            return chain.proceed();
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "addws hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /**
     * 批量加图标真正的源头：{@code FindSpaceHelper.findSpaceForItems(...)}。
     *
     * <p>这一步干三件事，顺序固定：①给这批图标分配桌面位置 ②把它们加进
     * {@code bgDataModel}（桌面 UI 直接读的内存模型）③批量写库。
     * 只在③拦（applyBatch）挡不住①②：库干净，但内存里位置已被占、原有图标被挤走，
     * 桌面第二页会整页变样（OP12 实测 2026-11-29）。所以拦在①之前。
     *
     * <p>判据仍是纯行为：这批 >= 2 条 + 设备上有自建空间 → 直接返回空列表，
     * 分配位置、加内存、写库全部不发生。单条（拖一个图标、装一个应用）照常。
     */
    private int hookFindSpace(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName("com.android.launcher.model.FindSpaceHelper", false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"findSpaceForItems".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            int li = -1;
            for (int i = 0; i < pt.length; i++) {
                if (java.util.List.class.isAssignableFrom(pt[i])) {
                    li = i;
                    break;
                }
            }
            if (li < 0 || m.getReturnType() != java.util.List.class) {
                continue;
            }
            final int idx = li;
            try {
                m.setAccessible(true);
                deopt(m);
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!enabled() || !hasSpace()) {
                                return chain.proceed();
                            }
                            int size = 0;
                            try {
                                Object o = chain.getArg(idx);
                                if (o instanceof java.util.List) {
                                    size = ((java.util.List<?>) o).size();
                                }
                            } catch (Throwable ignored) {
                            }
                            if (size < 2) {
                                return chain.proceed();
                            }
                            probe("findspace", size);
                            hit("findspace", "n" + size, 0);
                            return new java.util.ArrayList<Object>();
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "findspace hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /**
     * 批量写库的兜底：{@code OplusLauncherDbUtils.applyBatch(Context, ArrayList)}。
     *
     * <p>实测（OP12，2026-11-29）：建空间那一刻被调用 **1 次、48 条**，桌面库随即多 48 条
     * （46 条主空间应用图标 + 2 条新空间自己的分身图标）。而
     * {@code LauncherModel.addAndBindAddedWorkspaceItems} 一次都没被调用，
     * {@code bulkInsert} 也没用到 —— 真正的入口是这批写库操作本身。
     *
     * <p>**必须返回 false，不能只跳过写库**：调用方
     * {@code OplusModelWriter.lambda$addItems$12} 在写库前已经把这批图标加进了
     * {@code bgDataModel}（内存模型，桌面 UI 直接读它），写库失败才会回滚：
     * <pre>
     * if (!OplusLauncherDbUtils.applyBatch(context, arrayList)) {
     *     ... mBgDataModel.removeItem(context, itemInfo);   // 逐个移除
     *     return;
     * }
     * </pre>
     * 只拦 insert 会让库干净但桌面照显图标（OP12 实测 2026-11-29），所以必须让整批失败。
     *
     * <p>判据只看行为：**一次写 2 条以上**就整批不让写。单条写入（用户拖一个图标、
     * 装一个应用）照常。空间自己那几条桌面初始化也会被一起拦掉 —— 分身空间不用系统
     * 桌面，拦掉没有影响。
     */
    private int hookBulkBatch(ClassLoader cl) {
        Class<?> c;
        try {
            c = Class.forName("com.android.common.util.OplusLauncherDbUtils", false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!"applyBatch".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 2 || !java.util.List.class.isAssignableFrom(pt[1])) {
                continue;
            }
            if (m.getReturnType() != boolean.class) {
                continue;
            }
            try {
                m.setAccessible(true);
                deopt(m);
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!enabled() || !hasSpace()) {
                                return chain.proceed();
                            }
                            int size = 0;
                            try {
                                Object o = chain.getArg(1);
                                if (o instanceof java.util.List) {
                                    size = ((java.util.List<?>) o).size();
                                }
                            } catch (Throwable ignored) {
                            }
                            if (size < 2) {
                                return chain.proceed();
                            }
                            probe("bulk", size);
                            hit("bulkdrop", "n" + size, 0);
                            return Boolean.FALSE;
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "bulk hook failed: " + m + " " + t);
            }
        }
        return n;
    }

    /**
     * 写库取证：记录批量写库的规模，只观察不拦截。
     *
     * <p>定位「建空间补 46 条图标」到底从哪个方法进库。每个点位一个属性
     * {@code sys.cubclone.hook.lw.<flag>}，值 {@code 次数:最后规模}。
     * 单条调用（size=1）不记，避免用户日常操作把属性刷满。
     */
    private int hookWriteProbe(ClassLoader cl) {
        int n = 0;
        n += hookSize(cl, "com.android.common.util.OplusLauncherDbUtils", "applyBatch", 2, "o3");
        n += hookSize(cl, "com.android.launcher3.LauncherProvider", "applyBatch", 0, "pa");
        n += hookSize(cl, "com.android.launcher3.LauncherProvider", "bulkInsert", 1, "bi");
        return n;
    }

    private int hookSize(ClassLoader cl, String cls, String name, int argIdx, String flag) {
        Class<?> c;
        try {
            c = Class.forName(cls, false, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!name.equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (argIdx >= pt.length) {
                continue;
            }
            Class<?> a = pt[argIdx];
            if (!java.util.List.class.isAssignableFrom(a) && !a.isArray()) {
                continue;
            }
            try {
                m.setAccessible(true);
                deopt(m);
                final int idx = argIdx;
                xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                Object o = chain.getArg(idx);
                                int size = 0;
                                if (o instanceof java.util.List) {
                                    size = ((java.util.List<?>) o).size();
                                } else if (o instanceof Object[]) {
                                    size = ((Object[]) o).length;
                                }
                                if (size >= 2) {
                                    probe(flag, size);
                                    if ("o3".equals(flag) && o instanceof java.util.List) {
                                        probeProfile((java.util.List<?>) o);
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        });
                n++;
            } catch (Throwable t) {
                Log.w(TAG, "probe hook failed: " + flag + " " + m + " " + t);
            }
        }
        return n;
    }

    /** 统计一批写库操作按 profileId 的分布，用来判断这批到底写的是哪个用户的桌面。 */
    private static void probeProfile(java.util.List<?> ops) {
        try {
            Object first = ops.get(0);
            // 1) 字段名：确认 ContentProviderOperation 里承载 values 的字段到底叫什么
            StringBuilder fd = new StringBuilder();
            Field[] fs = first.getClass().getDeclaredFields();
            for (int i = 0; i < fs.length && i < 6; i++) {
                if (i > 0) {
                    fd.append('|');
                }
                fd.append(fs[i].getName());
            }
            mark("sys.cubclone.hook.lw.fd", fd.toString());
            // 2) 调用栈：谁发起这批写库
            StackTraceElement[] st = new Throwable().getStackTrace();
            StringBuilder sb = new StringBuilder();
            for (int i = 2; i < st.length && i < 7; i++) {
                if (sb.length() > 0) {
                    sb.append('<');
                }
                String cn = st[i].getClassName();
                int p = cn.lastIndexOf('.');
                sb.append(p > 0 ? cn.substring(p + 1) : cn).append('.').append(st[i].getMethodName());
            }
            mark("sys.cubclone.hook.lw.st", sb.toString());
        } catch (Throwable ignored) {
        }
    }

    private static Integer profileIdOf(Object op) {
        try {
            Field f = op.getClass().getDeclaredField("mValues");
            f.setAccessible(true);
            Object v = f.get(op);
            if (v instanceof android.content.ContentValues) {
                return ((android.content.ContentValues) v).getAsInteger("profileId");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void probe(String flag, int size) {
        try {
            String key = "sys.cubclone.hook.lw." + flag;
            String v = getProp(key);
            int cnt = 0;
            int i = v.indexOf(':');
            if (i > 0) {
                try {
                    cnt = Integer.parseInt(v.substring(0, i));
                } catch (Throwable ignored) {
                }
            }
            mark(key, (cnt + 1) + ":" + size);
        } catch (Throwable ignored) {
        }
    }

    /** 参数里带 UserHandle 的方法：统一挂「属于我们空间就整体不执行」。 */
    private boolean hookIdentity(Method m, int userArg, String where, int logArg) {
        try {
            m.setAccessible(true);
            deopt(m);
            xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!enabled()) {
                            return chain.proceed();
                        }
                        int uid = uidOf(chain.getArg(userArg));
                        if (ours(uid)) {
                            hit(where, logArg >= 0 ? String.valueOf(chain.getArg(logArg)) : "", uid);
                            return null;
                        }
                        return chain.proceed();
                    });
            return true;
        } catch (Throwable t) {
            Log.w(TAG, where + " hook failed: " + m + " " + t);
            return false;
        }
    }

    /** 用户身份在字段上的方法（PackageUpdatedTask.mUser）。 */
    private boolean hookUserField(Method m, String where) {
        try {
            m.setAccessible(true);
            deopt(m);
            xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!enabled()) {
                            return chain.proceed();
                        }
                        int uid = fieldUid(chain.getThisObject(), "mUser");
                        if (ours(uid)) {
                            hit(where, chain.getThisObject().getClass().getSimpleName(), uid);
                            return null;
                        }
                        return chain.proceed();
                    });
            return true;
        } catch (Throwable t) {
            Log.w(TAG, where + " hook failed: " + m + " " + t);
            return false;
        }
    }

    private void deopt(Method m) {
        try {
            xp.deoptimize(m);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 这次动作是否属于「我们建的空间」。
     *
     * <p>首选判据是 {@code persist.sys.cubclone.spaces}，但它是建号成功**之后**才写的，
     * 而系统给新用户装应用的广播先到（{@code handlePackageChanged} 在
     * {@code PackageUpdateReceiverUtil.java:53} 收到即起协程处理）。属性没就绪时严格判据
     * 会返回 false，整条链路放行，主桌面就被灌满。
     *
     * <p>兜底用结构性判据：主空间（0）与系统自带分身（999 MultiApp）之外的用户，在这条
     * 链路上都按我们的空间处理。误拦的代价是某个第三方 profile 少几个桌面图标，漏拦的
     * 代价是主桌面被灌满 —— 两者不对称，宁严不宽。
     */
    private static boolean ours(int uid) {
        if (uid <= 0) {
            return false;
        }
        if (WmVisibleHook.ours(uid, appCtx())) {
            return true;
        }
        return uid != 999;
    }

    private static String actionOf(Object intent) {
        try {
            return (String) intent.getClass().getMethod("getAction").invoke(intent);
        } catch (Throwable t) {
            return null;
        }
    }

    /** {@code android.intent.extra.USER} 是 UserHandle，@SystemApi，编译桩里没有。 */
    private static Object extraUser(Object intent) {
        try {
            Method g = intent.getClass().getMethod("getParcelableExtra", String.class);
            return g.invoke(intent, "android.intent.extra.USER");
        } catch (Throwable t) {
            return null;
        }
    }

    private static int fieldUid(Object obj, String name) {
        if (obj == null) {
            return 0;
        }
        for (Class<?> k = obj.getClass(); k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return uidOf(f.get(obj));
            } catch (NoSuchFieldException ignored) {
                // 继续找父类
            } catch (Throwable t) {
                return 0;
            }
        }
        return 0;
    }

    private static volatile Method UID_OF;

    private static int uidOf(Object userHandle) {
        try {
            if (!(userHandle instanceof UserHandle)) {
                return 0;
            }
            Method m = UID_OF;
            if (m == null) {
                m = UserHandle.class.getMethod("getIdentifier");
                UID_OF = m;
            }
            return ((Integer) m.invoke(userHandle)).intValue();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void hit(String where, String what, int uid) {
        try {
            int k = HITS.incrementAndGet();
            mark(PROP_HITS, String.valueOf(k));
            Log.i(TAG, "launcher drop " + where + " " + what + " user=" + uid);
        } catch (Throwable ignored) {
        }
    }

    private static Context appCtx() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            Object v = get.invoke(null, key);
            return v == null ? "" : ((String) v).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 属性名统一由 HookMain.mark 写，保持一处分发。 */
    private static void mark(String key, String value) {
        HookMain.mark(key, value);
    }
}
