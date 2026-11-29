package ai.deepseek.dsh;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URL;

/**
 * 引擎探针（EngineProbe）——启动复用的判据层（2026-10-15 新建）。
 *
 * <p><b>为什么需要它</b>：本壳原先每次 {@code bootstrap()} 第一件事就是
 * {@code killPersistedEngine()}（<b>无条件</b>杀掉上一任引擎），然后重新解压校验、
 * 重新拉起、重新等 URL。真机日志六次启动六次先杀：
 * <pre>
 *   16:50:26 [root] killPersistedEngine pid=8776  -> killed-8776
 *   19:56:35 [root] killPersistedEngine pid=18258 -> killed-18258
 *   23:27:03 [root] killPersistedEngine pid=3773  -> killed-3773
 *   00:01:14 [root] killPersistedEngine pid=8672  -> killed-8672
 *   00:31:51 [root] killPersistedEngine pid=26079 -> killed-26079
 *   01:05:19 [root] killPersistedEngine pid=16641 -> killed-16641
 *   01:08:31 [root] killPersistedEngine pid=15497 -> killed-15497
 * </pre>
 * 而相邻两次杀的间隔长达数小时，说明引擎一直健康地活在 3080 上、
 * 并没自行退出——真正让每次启动都变成冷启动（约 21 秒）的是这个无条件回收。
 *
 * <p><b>判据去哪抄</b>：官方 {@code EngineProbe.kt}（307 行）。它的核心枚举是
 * <pre>
 *   enum class EngineAvailability { OUR_PROCESS, OUR_HTTP, PORT_FOREIGN, DOWN }
 * </pre>
 * 其中：
 * <ul>
 *   <li>{@code OUR_PROCESS}：本进程托管的子进程句柄在手——<b>最强的归属证据</b>；</li>
 *   <li>{@code OUR_HTTP}：HTTP 有应答，且能佐证是自家的引擎（200 已认证 /
 *       303 令牌交换 / 401 + 本代 token 行）；</li>
 *   <li>{@code PORT_FOREIGN}：端口能连，但既非本进程托管、日志指纹也对不上
 *       → <b>有别的进程占着 3080</b>；</li>
 *   <li>{@code DOWN}：无人应答。</li>
 * </ul>
 * 与该枚举配套的两条硬纪律（官方注释里写死的教训，本类照抄）：
 * <ol>
 *   <li>{@code canStopTrackedEngine(availability, managedAlive) =
 *       managedAlive && availability != PORT_FOREIGN} ——
 *       <b>强制重启只能杀自己托管的那个子进程，绝不杀推测出来的监听者</b>。
 *       否则「重启」会变成误杀别人的服务。</li>
 *   <li>健康位 {@code running} 与鉴权位 {@code auth} <b>正交</b>：
 *       {@code 401} 只说明需要鉴权，<b>不得</b>因此判定引擎不健康，
 *       更不得触发杀引擎（官方 decision D3/W2）。</li>
 * </ol>
 *
 * <p><b>本壳与官方的差异（必须显式说明，不能假装一样）</b>：
 * 官方 {@code managedAlive} 来自 Process 对象句柄——它自己 spawn 了引擎。
 * 本壳在 root/chroot 路径下，引擎是 {@code su -c …} 的孩子，App 拿不到句柄、
 * 也读不到 root 进程的 {@code /proc/&lt;pid&gt;/cmdline}。所以本壳的
 * {@code managedAlive} 等价物是：
 * <pre>
 *   pid 文件里的 pid 仍存活 且 /proc/&lt;pid&gt;/cmdline（经 su 读）含 "bin.js"
 * </pre>
 * 这仍然是「可核对的归属证据」（不是猜测），且读不到时判 DOWN/不杀。
 *
 * <p><b>cookie 为什么能跨重启复用（已实证）</b>：引擎侧
 * {@code dsh-client-connection} 的 {@code BrowserAuth} 把签名密钥持久化在
 * {@code $DSH_HOME/.credentials.yaml} 的 {@code client-connection/browser-session}
 * 记录里（源码注释：create its durable signing secret when this Harness home
 * has none），而 launchToken 只是进程内随机数（PROCESS_LAUNCH_TOKENS map）。
 * 因此：<b>cookie 活得比引擎进程久</b>（默认 30 天），拿它直接 GET / 是 200 而不是 401。
 * 实测（本机 curl）：无凭据 401 → token 兑换得 303 + cookie →
 * 仅带 cookie 再 GET → <b>200，41385 字节，title 为 DeepSeek Harness</b>。
 *
 * <p>所有连接一律 {@code Proxy.NO_PROXY}：官方 issue #118 —— 系统 HTTP 代理会把
 * loopback 请求也送出去，导致「网页能开、App 却说引擎离线」。
 */
public final class EngineProbe {

    public static final String ENGINE_URL = "http://127.0.0.1:3080";
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 3080;

    /** 偏好文件名（与 DshBridge / DshService 的悬浮球恢复共用同一个）。 */
    private static final String PREFS = "dsh-shell";

    /** 启动 URL 的持久化键（含 token；引擎每次启动都换 token，所以每次重启都要覆盖）。 */
    private static final String KEY_LAUNCH_URL = "engineLaunchUrl";

    /** 可用性枚举（照官方 EngineProbe.EngineAvailability）。 */
    public static final int DOWN = 0;
    public static final int OUR_PROCESS = 1;
    public static final int OUR_HTTP = 2;
    public static final int PORT_FOREIGN = 3;

    /** 探针结果。 */
    public static final class Health {
        public int availability = DOWN;
        /** HTTP 状态码；没连上为 -1。 */
        public int code = -1;
        /** 端口是否可连（TCP 探测）。 */
        public boolean listening;
        public long latencyMs = -1;
        public String error;

        public boolean running() {
            // 照官方：200/303 视为已鉴权健康；401/403 是「需要鉴权」而非「不健康」
            return code == 200 || code == 303 || code == 401 || code == 403;
        }

        public boolean authOk() {
            return code == 200 || code == 303;
        }

        public String name() {
            switch (availability) {
                case OUR_PROCESS: return "OUR_PROCESS";
                case OUR_HTTP:    return "OUR_HTTP";
                case PORT_FOREIGN:return "PORT_FOREIGN";
                default:          return "DOWN";
            }
        }
    }

    private EngineProbe() {
    }

    // ------------------------------------------------------------------
    // 可用性判据（纯函数，可单测；照官方 classifyXxx）
    // ------------------------------------------------------------------

    /**
     * 照官方 {@code classifyEngineAvailability}：
     * managedAlive → OUR_PROCESS；日志有本代 token 行且 HTTP ∈ {200,303,401,403} → OUR_HTTP；
     * 端口能连或有 HTTP 应答 → PORT_FOREIGN；否则 DOWN。
     */
    public static int classify(int httpCode, boolean managedAlive,
                               boolean logHasTokenLine, boolean portReachable) {
        if (managedAlive) {
            return OUR_PROCESS;
        }
        if (logHasTokenLine
                && (httpCode == 200 || httpCode == 303 || httpCode == 401 || httpCode == 403)) {
            return OUR_HTTP;
        }
        if (portReachable || httpCode >= 0) {
            return PORT_FOREIGN;
        }
        return DOWN;
    }

    /** 照官方 {@code canStopTrackedEngine}：只有「自己托管的」才允许杀。 */
    public static boolean canStopTrackedEngine(int availability, boolean managedAlive) {
        return managedAlive && availability != PORT_FOREIGN;
    }

    /**
     * 是否可以把这颗引擎直接复用（跳过冷启动）。
     *
     * <p>判据是「归属明确 + 健康」两条都要满足：
     * <ul>
     *   <li>归属：{@code OUR_PROCESS}（pid 文件 + cmdline 双证）或
     *       {@code OUR_HTTP}（日志有本代 token 行且 HTTP 应答可信）；</li>
     *   <li>健康：{@code running()}——注意 <b>401 也算健康</b>，它只是要鉴权，
     *       而我们手上就有 cookie 可以补上（这条正是官方 D3/W2 的纪律）。</li>
     * </ul>
     * {@code PORT_FOREIGN} 一律不复用（那是别人的进程），{@code DOWN} 也无从复用。
     */
    public static boolean canReuse(int availability, boolean running) {
        return running && (availability == OUR_PROCESS || availability == OUR_HTTP);
    }

    // ------------------------------------------------------------------
    // 启动 URL 的持久化（复用的前提）
    // ------------------------------------------------------------------

    /**
     * 落盘启动 URL。
     *
     * <p>为什么必须落盘：URL 里那枚 token 是壳侧兑换 cookie 的唯一输入，
     * 而它原先只活在本进程内存里（{@code DshRuntime.url}），App 一重启就没了。
     * 于是「不杀旧引擎」也没法用它——这正是必须和复用一起做的原因。
     */
    public static void saveLaunchUrl(Context ctx, String url) {
        if (ctx == null || url == null || url.length() == 0) {
            return;
        }
        try {
            SharedPreferences.Editor e = prefs(ctx).edit();
            e.putString(KEY_LAUNCH_URL, url);
            e.apply();
        } catch (Throwable t) {
            DshLog.throwable("[probe] saveLaunchUrl", t);
        }
    }

    /** 读回上次落盘的启动 URL；没有返回 null。 */
    public static String loadLaunchUrl(Context ctx) {
        if (ctx == null) {
            return null;
        }
        try {
            String s = prefs(ctx).getString(KEY_LAUNCH_URL, null);
            if (s != null && s.length() > 0) {
                return s;
            }
        } catch (Throwable t) {
            DshLog.throwable("[probe] loadLaunchUrl", t);
        }
        return null;
    }

    public static void clearLaunchUrl(Context ctx) {
        try {
            prefs(ctx).edit().remove(KEY_LAUNCH_URL).apply();
        } catch (Throwable ignored) {
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------
    // 探活
    // ------------------------------------------------------------------

    /**
     * 探一次引擎（阻塞，必须在后台线程调用）。
     *
     * @param timeoutMs 连接/读取超时，官方 {@code check()} 默认 800ms
     */
    public static Health check(int timeoutMs) {
        Health h = new Health();
        long t0 = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            URL u = new URL(ENGINE_URL + "/");
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("GET");
            // 带上壳侧 cookie：引擎握手成功后应回 200；没 cookie 时应回 401
            // ——两者都说明「引擎在、且是我们家的」。
            String cookie = EngineAuth.cookieHeader();
            if (cookie != null && cookie.length() > 0) {
                c.setRequestProperty("Cookie", cookie);
            }
            h.code = c.getResponseCode();
            h.latencyMs = System.currentTimeMillis() - t0;
        } catch (java.net.SocketTimeoutException te) {
            // 官方口径：区分 timeout（常被代理吞掉）与 refused（端口没开）
            h.error = "timeout";
        } catch (java.net.ConnectException ce) {
            h.error = "refused";
        } catch (Throwable t) {
            h.error = t.getClass().getSimpleName();
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
        h.listening = (h.code >= 0) || portReachable(1000);
        return h;
    }

    /**
     * 手上这枚 launch token 是否仍被活着的引擎接受（归属的强证据）。
     *
     * <p>为什么它能证明归属：引擎的 launch token 是 {@code PROCESS_LAUNCH_TOKENS}
     * 里的进程内随机值（{@code dsh-client-connection} :244-250），<b>不落盘</b>——
     * 只有当初把它打印到日志的那颗进程认得。所以「带着老 token 去问，对方回 303」
     * 就等于对方说「我就是当初那颗」。别人占着 3080 是不可能认得这枚 token 的。
     *
     * <p>实测：同一枚 token 连用三次全部 303 → <b>token 不是一次性的</b>，
     * 所以复用时可以放心把它当凭证用（这一点是本功能成立的前提）。
     *
     * @return true 表示回 303（token 被接受）
     */
    public static boolean tokenAccepted(String token, int timeoutMs) {
        if (token == null || token.length() == 0) {
            return false;
        }
        HttpURLConnection c = null;
        try {
            URL u = new URL(ENGINE_URL + "/?token=" + token);
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setInstanceFollowRedirects(false);   // 要的就是那个 303 本身
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            return code == 303 || code == 200;
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 把 availability 常量翻成日志里的名字。 */
    public static String nameOf(int availability) {
        Health h = new Health();
        h.availability = availability;
        return h.name();
    }

    /** TCP 探测端口（照官方 {@code portReachable}）。 */
    public static boolean portReachable(int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(HOST, PORT), timeoutMs);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 读引擎日志尾部，判断是否有「本代启动」的 token 行。
     *
     * <p>官方用它做 {@code OUR_HTTP} 的佐证：有 token 行说明这个 3080
     * 是本壳当初启动的那颗（而不是别的进程占了端口后恰好也回 200）。
     * 本壳日志写在共享存储，App 私有的 dsh-log.txt 也在。
     */
    public static boolean logHasTokenLine(File logFile) {
        if (logFile == null || !logFile.isFile()) {
            return false;
        }
        java.io.RandomAccessFile raf = null;
        try {
            // 只读尾部 64KB：日志可以很大（实测近 600KB），全读会拖慢启动
            long len = logFile.length();
            long from = Math.max(0, len - (64L << 10));
            raf = new java.io.RandomAccessFile(logFile, "r");
            raf.seek(from);
            byte[] buf = new byte[(int) Math.min(len - from, 64L << 10)];
            raf.readFully(buf);
            String tail = new String(buf, "UTF-8");
            int i = tail.lastIndexOf("http://127.0.0.1:");
            if (i < 0) {
                return false;
            }
            return tail.indexOf("token=", i) > 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 从日志尾部捞出<b>最后一枚</b> launch URL（即最后启动的那颗引擎打印的）。
     *
     * <p>为什么需要它：升级到「复用活引擎」这版之后的<b>第一次</b>启动，
     * prefs 里还没有 URL/token（旧版壳没有落盘机制），但日志尾部躺着现役引擎
     * 启动时打印的那一行。把它当<b>候选</b>取出来，再用 {@link #tokenAccepted}
     * 去问引擎 —— 只有当初打印它的那颗进程会回 303。
     *
     * <p>实测判据是硬的：拿本机日志里 6 枚<b>历史</b> token 逐个去问现役引擎，
     * 全部 401；只有现役引擎自己那枚回 303。所以「候选 + 验证」这套是安全的，
     * 日志本身不作为放行依据（它跨启动累积，单看它几乎恒为 true）。
     *
     * @return 形如 {@code http://127.0.0.1:3080/?token=…}；没有则 null
     */
    public static String lastLaunchUrl(File logFile) {
        if (logFile == null || !logFile.isFile()) {
            return null;
        }
        java.io.RandomAccessFile raf = null;
        try {
            long len = logFile.length();
            long from = Math.max(0, len - (64L << 10));
            raf = new java.io.RandomAccessFile(logFile, "r");
            raf.seek(from);
            byte[] buf = new byte[(int) Math.min(len - from, 64L << 10)];
            raf.readFully(buf);
            String tail = new String(buf, "UTF-8");
            int i = tail.lastIndexOf("http://127.0.0.1:");
            if (i < 0) {
                return null;
            }
            int j = i;
            while (j < tail.length()) {
                char c = tail.charAt(j);
                if (c == '\n' || c == '\r' || c == ' ' || c == '\t') {
                    break;
                }
                j++;
            }
            String url = tail.substring(i, j).trim();
            if (url.indexOf("token=") < 0 || !isEngineOrigin(url)) {
                return null;
            }
            return url;
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 严格校验是不是本引擎的 origin（照官方 {@code isEngineOrigin}）。 */
    public static boolean isEngineOrigin(String url) {
        if (url == null) {
            return false;
        }
        try {
            URL u = new URL(url);
            return "http".equals(u.getProtocol())
                    && HOST.equals(u.getHost())
                    && u.getPort() == PORT
                    && u.getUserInfo() == null;
        } catch (Throwable t) {
            return false;
        }
    }
}
