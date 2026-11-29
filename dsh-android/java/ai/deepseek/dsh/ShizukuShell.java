package ai.deepseek.dsh;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Shizuku 通道（2026-10-15 新建）——照上游 {@code shellViaShizuku} 的做法，
 * 用 Shizuku 以 <b>shell (uid 2000)</b> 身份<b>原生</b>执行命令。
 *
 * <h2>为什么需要它</h2>
 * 无 root 设备上，本壳原先只有 proot 一条路。但 proot 在本场景下有两个治不好的问题：
 * <ol>
 *   <li><b>硬链接不可用</b>：Android SELinux 不允许硬链接，而引擎的会话持久化
 *       （{@code dsh-session-persistence-jsonl}）用 {@code link()} 做 TOCTOU 保护
 *       （{@code index.js:3142}）→ 实测 {@code EACCES: permission denied, link ...} →
 *       <b>每轮对话都"本轮运行失败"</b>；</li>
 *   <li><b>路径翻译失败</b>：proot 的 {@code --link2symlink} 依赖
 *       {@code readlink("/proc/self/cwd")}，该调用在 Android 16 上失败
 *       （proot 自带字符串："can't readlink '/proc/self/cwd'"、
 *       "link2symlink not initialized"）→ 同时导致 {@code getcwd} 失效
 *       → Node 报 {@code ENOSYS: uv_cwd} → 引擎<b>根本起不来</b>。</li>
 * </ol>
 * 上游的解法是<b>完全不用 proot</b>：经 Shizuku {@code newProcess()} 以 shell 身份
 * 直接原生运行引擎（官方 APK 的 dex 里只有 {@code shellViaShizuku} /
 * {@code ShizukuShellLoader} / {@code --nice-name=rish}，<b>没有任何 proot 代码</b>）。
 * 真实文件系统下上述两个问题都不存在，官方 README 因此说同款设备"约 13 秒进入 Web UI"。
 *
 * <h2>实现要点（逐条对齐上游）</h2>
 * <ul>
 *   <li>{@code Shizuku.newProcess(String[] cmd, String[] env, String dir)} 是
 *       <b>private</b>（rish 也这么调），故全程<b>用反射</b>，避免编译期类引用
 *       ——本工程曾因直接引用 Shizuku 类导致 {NoClassDefFoundError} 使无 root 设备启动即崩；</li>
 *   <li>返回的 {@code ShizukuRemoteProcess} 是标准 {@link Process} 子类，
 *       可直接取 stdout/stderr 与 {@code waitFor()}；</li>
 *   <li>权限不足时给出结构化结果，由调用方决定回退 proot 还是提示用户去授权。</li>
 * </ul>
 *
 * <p>⚠️ 本类<b>不修改</b>任何 rootfs/payload 位置（最小可验证版）：
 * shell 身份读 app 私有目录会受限，因此实际能否跑通要在真机验证；
 * 若可行，再按上游把引擎放到共享存储。
 */
public final class ShizukuShell {

    private ShizukuShell() {
    }

    /** Shizuku 的包名（官方同款）。 */
    public static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";

    /**
     * Shizuku 是否已安装。
     * <p>用 PackageManager 判断，不引用 Shizuku 类（避免类加载副作用）。
     */
    public static boolean installed(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Shizuku binder 是否已就绪且<b>已被本应用授权</b>。
     * <p>全程反射：{@code Shizuku.pingBinder()} + {@code Shizuku.checkSelfPermission()}。
     * 任一环节缺失（类不在、未安装、未授权）都返回 false，不抛异常。
     */
    public static boolean ready() {
        return readyDetail().startsWith("ok");
    }

    /**
     * 与 {@link #ready()} 同判据，但<b>返回可读的失败原因</b>，用于日志定位。
     *
     * <p>⚠️ 2026-10-15 修：上一版把 {@code Shizuku.checkSelfPermission()} 当成 boolean 判，
     * 而它的真实签名是 <b>int</b>（返回 {@code PackageManager.PERMISSION_GRANTED}=0）。
     * 于是 {@code instanceof Boolean} 永远为 false —— 即使已授权也判"未授权"，
     * 用户实测"已授权但仍走 proot"正是这个原因。
     *
     * @return {@code ok} / {@code no-class} / {@code no-binder} / {@code no-permission:<code>}
     *         / {@code error:<msg>}
     */
    public static String readyDetail() {
        try {
            Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
            Object ping = sk.getMethod("pingBinder").invoke(null);
            boolean pingOk = (ping instanceof Boolean) && ((Boolean) ping);
            if (!pingOk) {
                return "no-binder";
            }
            Object granted = sk.getMethod("checkSelfPermission").invoke(null);
            // 真实签名是 int；为稳妥同时兼容 Boolean（不同 SDK 版本可能包装不同）
            int code;
            if (granted instanceof Integer) {
                code = (Integer) granted;
            } else if (granted instanceof Boolean) {
                code = ((Boolean) granted) ? 0 : -1;
            } else {
                return "no-permission:non-int(" + (granted == null ? "null" : granted.getClass().getSimpleName()) + ")";
            }
            return code == android.content.pm.PackageManager.PERMISSION_GRANTED
                    ? "ok" : ("no-permission:" + code);
        } catch (ClassNotFoundException e) {
            return "no-class";
        } catch (Throwable t) {
            return "error:" + t;
        }
    }

    /** 请求 Shizuku 授权（需在主线程调用，Shizuku 内部会拉起授权弹窗）。 */
    public static boolean requestPermission(int requestCode) {
        try {
            Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
            Method m = sk.getMethod("requestPermission", int.class);
            m.invoke(null, requestCode);
            return true;
        } catch (Throwable t) {
            DshLog.throwable("[shizuku] requestPermission", t);
            return false;
        }
    }

    /**
     * 以 shell 身份启动一个进程（照上游 {@code shellViaShizuku}）。
     *
     * @param cmd 完整 argv（不经本地 shell）。
     * @param env 环境变量数组（{@code KEY=VALUE}），可为 null。
     * @param dir 工作目录，可为 null。
     * @return 远端 {@link Process}；不可用时返回 null。
     */
    public static Process newProcess(String[] cmd, String[] env, String dir) {
        try {
            Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
            // newProcess 是 private（rish 亦如此调用）
            Method m = sk.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Object proc = m.invoke(null, cmd, env, dir);
            if (proc instanceof Process) {
                return (Process) proc;
            }
            DshLog.line("[shizuku] newProcess 返回非 Process: "
                    + (proc == null ? "null" : proc.getClass().getName()));
            return null;
        } catch (Throwable t) {
            DshLog.throwable("[shizuku] newProcess", t);
            return null;
        }
    }

    /**
     * 自检：以 shell 身份跑一条命令并回读 stdout（用于验证通道是否真的可用）。
     * <p>上游的等价动作是 {@code shellViaShizuku("id")}。这里<b>只读</b>，不改任何状态。
     *
     * @return 形如 {@code uid=2000(shell) ...} 的输出；失败返回 null。
     */
    public static String selfTest() {
        Process p = newProcess(new String[]{"/system/bin/sh", "-c", "id"}, null, "/");
        if (p == null) {
            return null;
        }
        try {
            String out = readAll(p.getInputStream());
            p.waitFor();
            return out.trim();
        } catch (Throwable t) {
            DshLog.throwable("[shizuku] selfTest", t);
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    /** 读干一个流（Bounded，避免异常流把内存吃光）。 */
    private static String readAll(InputStream is) throws Exception {
        if (is == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(is));
        String line;
        while ((line = r.readLine()) != null) {
            sb.append(line).append('\n');
            if (sb.length() > 8192) {
                break;
            }
        }
        return sb.toString();
    }
}
