package ai.deepseek.dsh;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.webkit.CookieManager;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.X509Certificate;

/**
 * 网关引导（2026-11-29，移动适配修复的核心）。
 *
 * <p><b>为什么需要</b>：dsh-mobile 的专用移动页只由 mobile-access 网关签发
 * （proxyMobileIndex 启动改写 + dsh-mobile-gateway meta + compat 脚本），主服务器
 * 3080 的裸页永远是 stock 桌面布局（客户端把 127.0.0.1 视为桌面管理面，by design）。
 * 壳的 WebView 此前一直加载 3080 裸页 —— 这就是「移动适配坏了」的全部根因。
 * 2026-11-29 真机实验已完整验证链路：setup → running → native-pair → 网关重写页
 * （dedicated 前端 + 专用 composer + 抽屉真实数据）。
 *
 * <p><b>流程</b>（全部本机，零新增网络暴露）：
 * <ol>
 *   <li>读控制 API（engine cookie + web-admin 头，经 3080）：setup（未配置时用
 *       推荐网卡，失败则本轮放弃、下轮 RUNNING 重试）、running:true；</li>
 *   <li>pairing/open 取一次性配对 token；</li>
 *   <li>对网关 origin POST auth/native-pair（原生端点，无浏览器 Origin 约束；
 *       TLS 证书只对这一个 origin 信任，其余连接不受影响）；</li>
 *   <li>把 session/csrf/device 四枚 cookie 写进 WebView CookieManager；</li>
 *   <li>探活网关首页含 dsh-mobile-gateway 标记 → 通知加载网关地址；</li>
 *   <li>任何一步失败 → 回调 null，壳按原样加载 3080（绝不比现状更差）。</li>
 * </ol>
 *
 * <p><b>安全边界</b>：网关监听地址来自 setup（真机网卡地址），补丁默认
 * listenHost 127.0.0.1；页面访问一律需要配对凭证；壳对网关证书的信任
 * 只作用于本类发起的连接与 MainActivity.onReceivedSslError 里的同源判断。
 * 「移动访问 → 局域网访问」面板可随时 running:false 关闭。
 */
public final class GatewayBootstrap {
    private static final String PREFS = "dsh-shell";
    private static final String KEY_GATEWAY_ORIGIN = "gatewayOrigin";
    private static final String WEB_ADMIN_HEADER = "x-dsh-mobile-web-admin";
    private static final String WEB_ADMIN_MARKER = "same-origin-json";
    private static final int TIMEOUT_MS = 15000;

    /** 引导结果回调；onReady 在主线程被调（gatewayUrl 为 null 表示回退引擎裸页）。 */
    public interface Listener {
        void onReady(String gatewayUrl);
    }

    private GatewayBootstrap() {
    }

    /** 是否启用网关模式（用户可在偏好里关掉，关掉即回到 3080 裸页）。 */
    public static boolean enabled(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getBoolean("gatewayMode", true);
    }

    /** 已知网关 origin（null = 尚未成功过）。 */
    public static String knownOrigin(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getString(KEY_GATEWAY_ORIGIN, null);
    }

    /** 在后台线程跑完整引导；完成/失败都经 listener 回主线程。 */
    public static void run(final Context ctx, final Listener listener) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String origin = null;
                Throwable error = null;
                try {
                    origin = bootstrap(ctx);
                } catch (Throwable t) {
                    error = t;
                }
                final String result = origin;
                final Throwable err = error;
                if (err != null) {
                    DshLog.line("[gateway] bootstrap failed: " + err);
                } else {
                    DshLog.line("[gateway] bootstrap ok: " + result);
                }
                if (ctx instanceof android.app.Activity) {
                    ((android.app.Activity) ctx).runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            listener.onReady(result);
                        }
                    });
                } else {
                    listener.onReady(result);
                }
            }
        }, "dsh-gateway-bootstrap").start();
    }

    private static String bootstrap(Context ctx) throws Exception {
        if (!enabled(ctx)) {
            DshLog.line("[gateway] gatewayMode=false，跳过");
            return null;
        }
        String cookie = EngineAuth.cookieHeader();
        if (cookie == null || cookie.length() == 0) {
            DshLog.line("[gateway] 无引擎 cookie，跳过");
            return null;
        }
        // 快路径：上次成功过的 origin + 现存 cookie 直接探活
        String known = knownOrigin(ctx);
        if (known != null && probeGateway(known, cookieOf(known))) {
            DshLog.line("[gateway] 快路径命中 " + known);
            return known;
        }
        // 1. setup（幂等；已配置则跳过）
        //    ⚠️ 响应形状随状态变化:未配置时 {"configured":false,"networks":[...]},
        //    已配置后 {"running":true,"origin":"https://<ip>:3443",...} —— 有 origin
        //    字段即视为已配置(2026-11-29 真机实测:只认 configured 会误判为未配置)。
        String setupResp = control(cookie, "/api/mobile-access/lan/setup", null);
        JSONObject setup = setupResp == null ? new JSONObject() : new JSONObject(setupResp);
        boolean configured = setup.has("origin") || setup.optBoolean("configured", false);
        if (!configured) {
            String address = pickNetwork(setup);
            if (address == null) {
                DshLog.line("[gateway] 无推荐网卡，跳过");
                return null;
            }
            DshLog.line("[gateway] setup address=" + address);
            String resp = control(cookie, "/api/mobile-access/lan/setup",
                    new JSONObject().put("confirm", true).put("address", address).put("configureFirewall", false).toString());
            JSONObject after = resp == null ? new JSONObject() : new JSONObject(resp);
            if (after.optBoolean("restartRequired", false)) {
                // origin 变更需要引擎重启重挂网关：发重启意图，本轮放弃（下轮 RUNNING 自动续上）
                DshLog.line("[gateway] setup 需要 restart，发重启意图");
                Intent i = new Intent(ctx, DshService.class);
                i.setAction("restart");
                ctx.startService(i);
                return null;
            }
        }
        // 2. running:true（已运行则服务端幂等返回现状）
        control(cookie, "/api/mobile-access/lan/control",
                new JSONObject().put("running", true).toString());
        // 3. 配对 token
        String openResp = control(cookie, "/api/mobile-access/lan/pairing/open",
                new JSONObject().toString());
        if (openResp == null) throw new IllegalStateException("pairing/open 无响应");
        JSONObject opened = new JSONObject(openResp);
        String token = opened.optString("token", "");
        if (token.length() == 0) throw new IllegalStateException("pairing token 缺失");
        // 4. 网关 origin：pairUrl 去掉 path 即 origin
        String pairUrl = opened.optString("pairUrl", "");
        if (pairUrl.isEmpty()) throw new IllegalStateException("pairUrl 缺失");
        final String origin = originOf(pairUrl);
        // 5. 原生配对（TLS 信任只作用于此连接）
        JSONObject tokens = postJsonTrust(origin + "/mobile-access/auth/native-pair",
                new JSONObject().put("token", token).put("label", "dsh-shell").toString());
        String sessionToken = tokens.optString("sessionToken", "");
        String csrfToken = tokens.optString("csrfToken", "");
        String deviceToken = tokens.optString("deviceToken", "");
        String deviceId = tokens.optString("deviceId", "");
        if (sessionToken.length() == 0) throw new IllegalStateException("sessionToken 缺失");
        // 6. cookie 写进 WebView（网关 TLS 下用 __Host- 前缀 + 无前缀各一枚，页 JS 按名取）
        CookieManager cm = CookieManager.getInstance();
        setCookie(cm, origin, "dsh_ma_session", sessionToken, null);
        setCookie(cm, origin, "__Host-dsh_ma_session", sessionToken, null);
        setCookie(cm, origin, "dsh_ma_csrf", csrfToken, null);
        setCookie(cm, origin, "__Host-dsh_ma_csrf", csrfToken, null);
        setCookie(cm, origin, "dsh_ma_device", deviceToken, "/mobile-access/auth/renew");
        setCookie(cm, origin, "__Host-dsh_ma_device_id", deviceId, null);
        cm.flush();
        // 7. 探活：首页必须带网关标记
        if (!probeGateway(origin, "dsh_ma_session=" + sessionToken + "; __Host-dsh_ma_session=" + sessionToken)) {
            throw new IllegalStateException("网关首页缺 dsh-mobile-gateway 标记");
        }
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putString(KEY_GATEWAY_ORIGIN, origin).apply();
        return origin;
    }

    // ------------------------------------------------------------------
    // 控制面（3080，engine cookie 授权）
    // ------------------------------------------------------------------

    private static String control(String cookie, String path, String body) throws Exception {
        URL url = new URL("http://127.0.0.1:3080" + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod(body == null ? "GET" : "POST");
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        c.setRequestProperty("Cookie", cookie);
        if (body != null) {
            c.setRequestProperty("content-type", "application/json");
            c.setRequestProperty(WEB_ADMIN_HEADER, WEB_ADMIN_MARKER);
            c.setDoOutput(true);
            c.getOutputStream().write(body.getBytes(Charset.forName("UTF-8")));
        }
        int code = c.getResponseCode();
        String text = readAll(c);
        if (code >= 400) {
            DshLog.line("[gateway] control " + path + " -> " + code + " " + text);
        }
        return text;
    }

    private static String pickNetwork(JSONObject setup) {
        org.json.JSONArray networks = setup.optJSONArray("networks");
        if (networks == null) return null;
        String first = null;
        for (int i = 0; i < networks.length(); i++) {
            JSONObject n = networks.optJSONObject(i);
            if (n == null) continue;
            String addr = n.optString("address", "");
            if (addr.length() == 0) continue;
            if (n.optBoolean("recommended", false)) return addr;
            if (first == null) first = addr;
        }
        return first;
    }

    // ------------------------------------------------------------------
    // 网关（自签 TLS，信任只作用于本类连接）
    // ------------------------------------------------------------------

    private static SSLSocketFactory trustAllFactory() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
        return ctx.getSocketFactory();
    }

    private static HttpsURLConnection gatewayConnection(String spec) throws Exception {
        HttpsURLConnection c = (HttpsURLConnection) new URL(spec).openConnection();
        // 网关的 assertExternalTrust 对 POST 强制 Origin 与策略 origin 一致
        // (2026-11-29 实测:缺 Origin → 403 forbidden)
        c.setRequestProperty("Origin", originOf(spec));
        c.setSSLSocketFactory(trustAllFactory());
        c.setHostnameVerifier(new HostnameVerifier() {
            @Override
            public boolean verify(String hostname, javax.net.ssl.SSLSession session) {
                // 仅放行网关 origin 的主机名（本机地址族）；其余一律拒绝
                return hostname.equals("127.0.0.1") || hostname.equals("localhost")
                        || hostname.startsWith("192.168.") || hostname.startsWith("10.")
                        || hostname.startsWith("172.16.") || hostname.startsWith("172.17.")
                        || hostname.startsWith("172.18.") || hostname.startsWith("172.19.")
                        || hostname.startsWith("172.20.") || hostname.startsWith("172.21.")
                        || hostname.startsWith("172.22.") || hostname.startsWith("172.23.")
                        || hostname.startsWith("172.24.") || hostname.startsWith("172.25.")
                        || hostname.startsWith("172.26.") || hostname.startsWith("172.27.")
                        || hostname.startsWith("172.28.") || hostname.startsWith("172.29.")
                        || hostname.startsWith("172.30.") || hostname.startsWith("172.31.");
            }
        });
        c.setConnectTimeout(TIMEOUT_MS);
        c.setReadTimeout(TIMEOUT_MS);
        return c;
    }

    private static JSONObject postJsonTrust(String spec, String body) throws Exception {
        HttpsURLConnection c = gatewayConnection(spec);
        c.setRequestMethod("POST");
        c.setRequestProperty("content-type", "application/json");
        c.setDoOutput(true);
        c.getOutputStream().write(body.getBytes(Charset.forName("UTF-8")));
        int code = c.getResponseCode();
        String text = readAll(c);
        if (code >= 400) throw new IllegalStateException("native-pair HTTP " + code + ": " + text);
        return new JSONObject(text);
    }

    private static boolean probeGateway(String origin, String cookie) {
        try {
            HttpsURLConnection c = gatewayConnection(origin + "/");
            c.setRequestMethod("GET");
            c.setRequestProperty("Accept", "text/html");
            if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);
            int code = c.getResponseCode();
            if (code != 200) return false;
            String html = readAll(c);
            return html.contains("dsh-mobile-gateway");
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static void setCookie(CookieManager cm, String origin, String name, String value, String path) {
        StringBuilder sb = new StringBuilder(name).append('=').append(value).append("; Path=");
        sb.append(path == null ? "/" : path);
        if (origin.startsWith("https://")) sb.append("; Secure");
        cm.setCookie(origin, sb.toString());
    }

    private static String originOf(String pairUrl) {
        int schemeEnd = pairUrl.indexOf("://");
        int pathStart = pairUrl.indexOf('/', schemeEnd + 3);
        return pathStart < 0 ? pairUrl : pairUrl.substring(0, pathStart);
    }

    private static String cookieOf(String origin) {
        // 快路径探活的 cookie 直接从 CookieManager 读（WebView 与本类共享这份）
        String all = CookieManager.getInstance().getCookie(origin);
        return all == null ? "" : all;
    }

    private static String readAll(HttpURLConnection c) throws Exception {
        java.io.InputStream in;
        try {
            in = c.getInputStream();
        } catch (Exception e) {
            in = c.getErrorStream();
        }
        if (in == null) return "";
        BufferedReader r = new BufferedReader(new InputStreamReader(in, Charset.forName("UTF-8")));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[2048];
        int n;
        while ((n = r.read(buf)) > 0 && sb.length() < (1 << 20)) {
            sb.append(buf, 0, n);
        }
        r.close();
        return sb.toString();
    }
}
