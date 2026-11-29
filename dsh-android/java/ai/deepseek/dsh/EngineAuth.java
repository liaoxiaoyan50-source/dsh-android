package ai.deepseek.dsh;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;

/**
 * 引擎鉴权（EngineAuth）——壳侧的凭据持有者（2026-10-15 新建）。
 *
 * <p><b>为什么需要它</b>：引擎（dsh web，127.0.0.1:3080）不是裸 HTTP 服务，
 * 它对每个请求做鉴权（dsh-client-connection 的 connection 栅栏）：
 * <ul>
 *   <li>拿启动 URL 里的 <b>launchToken</b> 做一次 {@code GET /?token=xxx}
 *       → 引擎回 <b>303 + Set-Cookie: dsh-auth-&lt;hash&gt;=v1.…</b>；</li>
 *   <li>那枚 cookie 是 <b>HMAC 签名</b>的，客户端无法自己伪造，只能由引擎下发；</li>
 *   <li>之后的每次请求（包括 WebSocket 的 {@code /api/remote.mux} 升级）
 *       都必须带上它，否则 401。</li>
 * </ul>
 *
 * <p>而本壳原先的"鉴权"只有一行：从引擎日志里抓出 {@code ?token=…} 那条 URL
 * 交给 WebView 用（DshService.pump 的 sawUrl 分支）。WebView 会自己完成
 * token→cookie 的兑换（它就是浏览器），但<b>壳自己发起的请求没有 cookie</b>，
 * 于是任何壳侧直连（悬浮球面板要连的 remote.mux、vdisplay 状态轮询等）
 * 都会 401 —— 这正是"面板做出来却是空的"的根因。
 *
 * <p>本类补上这一环：抓到 launchToken 后主动兑换并缓存 cookie，
 * 之后所有壳侧 HTTP/WS 请求都能带上它。
 *
 * <p><b>cookie 的寿命比引擎进程长（2026-10-15 实证，落盘由此而来）</b>：
 * 引擎侧 {@code dsh-client-connection} 的 {@code BrowserAuth} 把签名密钥
 * <b>持久化</b>在 {@code $DSH_HOME/.credentials.yaml} 的
 * {@code client-connection/browser-session} 记录里（源码注释原文：
 * <i>"create its durable signing secret when this Harness home has none"</i>），
 * 而 launchToken 只是进程内随机数（{@code PROCESS_LAUNCH_TOKENS} map，
 * 进程重启即换）。所以：
 * <ul>
 *   <li>引擎<b>重启前</b>兑换的 cookie，在引擎<b>重启后</b>依然通过签名校验
 *       （密钥没变、authority 没变、过期时间默认 30 天）；</li>
 *   <li>这意味着 App 重启时若旧引擎还活着，我们<b>不必</b>先杀它再等新 token
 *       —— 直接带上旧 cookie 用即可（实测：仅带 cookie GET / → 200，
 *       41385 字节，title 为 DeepSeek Harness）。</li>
 * </ul>
 * 本版据此把 cookie 落盘（SharedPreferences {@code dsh-shell}，
 * 键 {@code engineCookie}），并在进程启动时回填——这样冷启动的第一批
 * 壳侧请求就能直接用，不必等 token 兑换（真机实测那一步曾让面板白等约 10 秒：
 * 兑换读超时 2s → 401 → 退避已翻到上限 10s）。
 *
 * <p>失效处理（照官方 EngineAuth 的口径）：请求收到 401/403 时丢弃缓存并
 * 用最近一次 launchToken 重新兑换一次——引擎重启后旧 cookie 会失效，
 * 而壳每次启动都会从新日志里拿到新 token。
 */
public final class EngineAuth {

    /** cookie 名前缀（引擎侧 COOKIE_PREFIX）。 */
    private static final String COOKIE_PREFIX = "dsh-auth-";

    /** 引擎 host:port（cookie 的 authority 参与签名，必须与请求 Host 一致）。 */
    private static final String AUTHORITY = "127.0.0.1:3080";
    private static final String BASE = "http://" + AUTHORITY;

    /** 偏好文件名（与 DshBridge / DshService / EngineProbe 共用）。 */
    private static final String PREFS = "dsh-shell";
    private static final String KEY_COOKIE = "engineCookie";
    private static final String KEY_COOKIE_EXPIRES = "engineCookieExpiresAt";
    private static final String KEY_TOKEN = "engineLaunchToken";

    /** 上下文（用于 cookie 落盘/回填）；可能为 null（未初始化时退回纯内存模式）。 */
    private static volatile android.content.Context appContext = null;
    private static volatile boolean restored = false;

    private static volatile String launchToken = null;
    private static volatile String cookie = null;
    private static volatile long cookieExpiresAt = 0L;
    private static volatile long lastAttemptAt = 0L;
    /** 兑换失败后的自适应退避间隔（0 = 未失败过，可直接尝试）。 */
    private static volatile long retryDelayMs = 0L;

    private EngineAuth() {
    }

    /**
     * 初始化：绑定上下文并把上次落盘的 cookie / token 回填进内存。
     *
     * <p>回填是关键——它让<b>进程刚起来的第一批壳侧请求</b>就能带上有效凭据。
     * 照上面「cookie 寿命比引擎进程长」的实证，旧 cookie 在引擎没重启时直接可用；
     * 万一引擎真的换了签名密钥，请求会 401，届时 {@link #invalidate()} 会清掉
     * 重新兑换一次（不会卡死）。
     *
     * @param ctx 任意 Context（内部只留 application context）
     */
    public static void init(android.content.Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            appContext = ctx.getApplicationContext();
        } catch (Throwable t) {
            appContext = ctx;
        }
        if (restored) {
            return;
        }
        restored = true;
        try {
            android.content.SharedPreferences sp =
                    appContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
            String c = sp.getString(KEY_COOKIE, null);
            long exp = sp.getLong(KEY_COOKIE_EXPIRES, 0L);
            String t = sp.getString(KEY_TOKEN, null);
            long now = System.currentTimeMillis();
            if (t != null && t.length() > 0) {
                launchToken = t;
            }
            if (c != null && c.length() > 0 && exp > now) {
                cookie = c;
                cookieExpiresAt = exp;
                DshLog.line("[auth] cookie restored from prefs (expires in "
                        + ((exp - now) / 1000) + "s)");
            } else if (c != null && c.length() > 0) {
                DshLog.line("[auth] stored cookie already expired, will re-exchange");
            }
        } catch (Throwable t) {
            DshLog.throwable("[auth] init/restore", t);
        }
    }

    /** 落盘当前 cookie（含过期时间）。 */
    private static void persistCookie() {
        if (appContext == null) {
            return;
        }
        try {
            android.content.SharedPreferences.Editor e =
                    appContext.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit();
            if (cookie != null && cookie.length() > 0) {
                e.putString(KEY_COOKIE, cookie);
                e.putLong(KEY_COOKIE_EXPIRES, cookieExpiresAt);
            } else {
                e.remove(KEY_COOKIE);
                e.remove(KEY_COOKIE_EXPIRES);
            }
            if (launchToken != null && launchToken.length() > 0) {
                e.putString(KEY_TOKEN, launchToken);
            }
            e.apply();
        } catch (Throwable t) {
            DshLog.throwable("[auth] persistCookie", t);
        }
    }

    /**
     * 记录引擎启动 URL 里的 token（由 DshService 在解析到 URL 时调用）。
     * @param url 形如 {@code http://127.0.0.1:3080/?token=xxx}。
     */
    public static void setLaunchUrl(String url) {
        try {
            if (url == null) {
                return;
            }
            int i = url.indexOf("token=");
            if (i < 0) {
                return;
            }
            String t = url.substring(i + "token=".length()).trim();
            // 截掉可能跟随的 & 参数
            int amp = t.indexOf('&');
            if (amp > 0) {
                t = t.substring(0, amp);
            }
            if (t.length() == 0) {
                return;
            }
            boolean changed = !t.equals(launchToken);
            launchToken = t;
            if (changed) {
                // 新 token（引擎重启）：旧 cookie 必然失效，清掉
                cookie = null;
                cookieExpiresAt = 0L;
                DshLog.line("[auth] launch token updated");
            }
            persistCookie();
        } catch (Throwable tr) {
            DshLog.throwable("[auth] setLaunchUrl", tr);
        }
    }

    public static boolean hasToken() {
        return launchToken != null;
    }

    /** 当前持有的 launch token（没有返回 null）。启动复用要用它验证「这颗引擎是不是我们的」。 */
    public static String launchToken() {
        return launchToken;
    }

    /**
     * 当前可用的 Cookie 头值；没有就返回空串。
     *
     * <p>过期或缺失时自动兑换一次。失败后的重试间隔是<b>自适应退避</b>而非固定 30 秒
     * （2026-10-15 改）：原先的 30 秒节流在真机上让面板白等了约 10 秒才连上——
     * 兑换撞上引擎冷启动的读超时（2s）失败一次，之后 30 秒内谁都拿不到 cookie，
     * 而 remote.mux 此时正以翻倍退避重连（已到上限 10s），两者叠加。
     * 现在：失败后 800ms 起退避、翻倍、上限 5s，成功即归零。
     */
    public static String cookieHeader() {
        try {
            if (cookie != null && System.currentTimeMillis() < cookieExpiresAt) {
                return cookie;
            }
            if (launchToken == null) {
                return "";
            }
            long now = System.currentTimeMillis();
            if (retryDelayMs > 0 && now - lastAttemptAt < retryDelayMs) {
                return "";   // 刚失败过：按自适应退避等一会儿
            }
            lastAttemptAt = now;
            exchange();
            if (cookie == null) {
                retryDelayMs = retryDelayMs <= 0 ? 800L : Math.min(retryDelayMs * 2, 5000L);
            } else {
                retryDelayMs = 0L;
            }
            return cookie == null ? "" : cookie;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 丢弃缓存并在下次请求时重新兑换（用于收到 401/403 之后）。 */
    public static void invalidate() {
        cookie = null;
        cookieExpiresAt = 0L;
        lastAttemptAt = 0L;   // 允许立刻重试
        retryDelayMs = 0L;
        persistCookie();
        DshLog.line("[auth] cookie invalidated");
    }

    /**
     * 用 launchToken 兑换 cookie。
     * <p>照引擎契约：必须是 {@code GET /} 且 token 只出现一次；引擎回 303 + Set-Cookie。
     * 这里 <b>不自动跟随重定向</b>，直接读 303 响应头里的 Set-Cookie。
     */
    private static synchronized void exchange() {
        HttpURLConnection c = null;
        try {
            URL u = new URL(BASE + "/?token=" + launchToken);
            c = (HttpURLConnection) u.openConnection(java.net.Proxy.NO_PROXY);
            c.setInstanceFollowRedirects(false);   // 关键：要读 303 的 Set-Cookie
            // 超时放宽到 5s（2026-10-15）：真机日志里出现过
            //   [auth] exchange: java.net.SocketTimeoutException: timeout
            // 那是引擎刚 bind 上端口、还没准备好应答时的读超时；2s 太短，
            // 一次失败就把 cookie 推迟到下一轮重试（面板随之白等）。
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            if (code != 303) {
                DshLog.line("[auth] token exchange unexpected status=" + code);
                return;
            }
            Map<String, List<String>> headers = c.getHeaderFields();
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                String k = e.getKey();
                if (k == null || !"set-cookie".equalsIgnoreCase(k)) {
                    continue;
                }
                for (String v : e.getValue()) {
                    if (v == null || !v.startsWith(COOKIE_PREFIX)) {
                        continue;
                    }
                    // 只取 name=value 部分（丢掉属性），并解析 Max-Age
                    String pair = v;
                    int semi = pair.indexOf(';');
                    if (semi > 0) {
                        pair = pair.substring(0, semi);
                    }
                    cookie = pair.trim();
                    long maxAge = parseMaxAge(v);
                    cookieExpiresAt = System.currentTimeMillis()
                            + (maxAge > 0 ? (maxAge - 60) * 1000L : 6L * 3600_000L);
                    DshLog.line("[auth] cookie obtained (expires in " + (maxAge > 0 ? maxAge : 21600) + "s)");
                    persistCookie();   // 落盘：下次进程启动直接回填，无需再等兑换
                    return;
                }
            }
            DshLog.line("[auth] no dsh-auth cookie in 303 response");
        } catch (Throwable t) {
            DshLog.throwable("[auth] exchange", t);
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static long parseMaxAge(String v) {
        try {
            for (String seg : v.split(";")) {
                String s = seg.trim();
                if (s.regionMatches(true, 0, "Max-Age=", 0, 8)) {
                    return Long.parseLong(s.substring(8).trim());
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }
}
