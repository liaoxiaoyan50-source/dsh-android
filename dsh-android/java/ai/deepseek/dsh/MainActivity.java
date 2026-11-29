package ai.deepseek.dsh;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StrictMode;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebChromeClient;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

public class MainActivity extends Activity implements DshRuntime.Listener {

    private WebView webView;
    private LinearLayout overlay;
    private TextView statusText;
    private TextView logText;
    private ProgressBar progressBar;
    private ScrollView logScroll;
    private boolean urlLoaded = false;

    // ---- AI browser host (second WebView) ----
    private WebView browserView;
    private boolean browserVisible = false;
    private String browserUrl = "about:blank";
    private String browserTitle = "";
    private int browserGeneration = 0;
    private boolean browserAtTop = true;
    private int browserScrollDir = 0;
    private String browserViewportId = "device";
    private int browserViewportW = 0;
    private int browserViewportH = 0;
    private String browserIdentity = "android-real";
    private String browserOwnerSession = "";
    private int browserLeft = 0;
    private int browserTop = 0;
    private int browserWidth = 0;
    private int browserHeight = 0;

    /**
     * 本次「打开」周期里是否已收到插件上报的真实 bounds。
     *
     * <p>为 false 时 {@link #browserShow} 不立刻把 browserView 设成 VISIBLE——默认矩形
     * 是 320×480dp 锚在 (0,0)，先显示会糊在界面左上角，可能正好盖住面板自己的
     * 标题栏和关闭按钮（真机反馈「输完地址就点不到关闭」）。等插件上报 bounds 再显示。
     */
    private boolean browserBoundsReceived = false;

    /**
     * 用户是否已用返回键把原生浏览器关掉。
     *
     * <p>置位后 {@link #browserSetBounds} 忽略插件继续上报的 {@code visible:true}，
     * 否则返回键关掉之后，插件下一次布局上报（滚动/旋转/键盘弹出）会立刻把它重新显示出来，
     * 表现为「关了一下又自己弹回来」。只有插件重新发起 {@code open} 才清掉此标志。
     */
    private boolean browserUserHidden = false;

    /** 插件未上报 bounds 时的兜底显示延时（毫秒）。 */
    private static final long BROWSER_BOUNDS_FALLBACK_MS = 800L;

    // 文件上传（<input type="file">）回调
    private static final int RC_FILE_CHOOSER = 1001;
    private ValueCallback<Uri[]> filePathCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // N2: 允许向其它 App 传递 file:// URI（本壳已 root、targetSdk 28）
        StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder().build());
        DshLog.addSink(new java.io.File(new java.io.File("/storage/emulated/0/dsh-android"), "dsh-log.txt"));
        // D5: 恢复调试日志开关
        DshLog.setDevLog(getSharedPreferences("dsh-shell", MODE_PRIVATE).getBoolean("devlog", false));
        DshLog.line("[activity] onCreate");
        try {
            setContentView(buildUi());
        } catch (Throwable t) {
            DshLog.throwable("[activity] buildUi failed", t);
            throw t;
        }

        DshRuntime rt = DshRuntime.get();
        rt.addListener(this);

        requestStoragePermissions();
        requestIgnoreBatteryOptimizations();

        Intent intent = new Intent(this, DshService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }

        // D7: 恢复上次的沉浸模式
        applyImmersive(getSharedPreferences("dsh-shell", MODE_PRIVATE)
                .getBoolean("immersive", false));

        render();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        DshLog.line("[activity] permission result code=" + requestCode);
        DshLog.addSink(new java.io.File(new java.io.File("/storage/emulated/0/dsh-android"), "dsh-log.txt"));
        DshRuntime.get().flushToLogFile();
    }

    @Override
    protected void onDestroy() {
        DshLog.line("[activity] onDestroy");
        DshRuntime.get().removeListener(this);
        if (browserView != null) {
            browserView.destroy();
            browserView = null;
        }
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    @Override
    public void onChanged() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                render();
            }
        });
    }

    @Override
    public void onBackPressed() {
        // ⚠️ 原生浏览器面板浮在主 UI 之上（root 里 browserView 晚于 webView 加入，
        // 见 buildUi 的 addView 顺序），只要它 VISIBLE 就吃掉矩形范围内全部触摸。
        // 返回键必须先关它：否则用户在浏览器里输完地址想退出时，按返回只会让
        // 背后的主 UI 前进/后退、或直接退出 App，浏览器那层纹丝不动（真机「关不掉」）。
        if (browserVisible) {
            dismissBrowserByUser();
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    // ------------------------------------------------------------------

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0f1115"));

        webView = new WebView(this) {
            @Override
            public boolean onTouchEvent(MotionEvent event) {
                // 从源头吃掉多指事件：双指不再缩放页面
                if (event.getPointerCount() > 1
                        || event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN
                        || event.getActionMasked() == MotionEvent.ACTION_POINTER_UP) {
                    return true;
                }
                return super.onTouchEvent(event);
            }
        };
        // ── WebView 设置（2026-10-15 改为对齐官方 WebViewShim.applyBaseline）──
        //
        // 官方把「版本敏感面」收在 WebViewShim 一处，并分两档：
        //   · applyBaseline  —— 引擎主页/控制台（可信的本机页面）
        //   · applyIsolation —— BrowserHost 加载的外部不可信页面（额外关掉 content/file 访问）
        // 本壳只有可信的引擎页，故照 baseline 对齐。
        //
        // ⚠️ 关键一条：baseline **不设** allowContentAccess（保持 Android 默认 true）。
        // 上一版本壳里写了 setAllowContentAccess(false)，直接把「上传图片/附件」废掉：
        // 点回形针 → SAF 选择器 → 返回 content:// URI（日志 rc=-1 results=1，一直是成功的）
        // → WebView 的 JS 读 file 内容 → POST /api/session/uploadFileBinary。
        // 第 4 步要求 WebView 能解析 content://，被那行禁止 → 表现为「选完文件没反应」。
        // 官方只在 applyIsolation 里关它（那个 WebView 载外部页面，本壳没有对应面）。
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);              // baseline
        settings.setDomStorageEnabled(true);              // baseline
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);               // baseline：file:// 方案全关
        // allowContentAccess：刻意不设 = 官方 baseline 的语义（默认 true），上传依赖它
        // mixedContentMode：官方用 NEVER_ALLOW。页面是本机 http://127.0.0.1，
        // 混内容对它无意义，收紧不会有副作用。
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // cacheMode：官方用 LOAD_NO_CACHE——杜绝 WebView 命中旧 index/旧 bundle 造成
        // 「卡 loading 且无诊断层」（作者在荣耀/MagicUI 上实测过）。
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        // 官方显式钉 true：值与平台默认一致，钉死才免疫厂商 ROM 改默认值的漂移。
        settings.setMediaPlaybackRequiresUserGesture(true);
        // dsh 端按 1:1 渲染，不做任何缩放。
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        // textZoom 刻意不设：官方 WebViewShim 注明「0.13.3 起持久化退役，
        // 上游 ui-theme 的 fontSize 原生管内容字号；新增调用点不要自行加回」。
        // （2026-11-29 更正：本壳 inject.js 从未有「主题桥」——深色跟随由 WebView
        //   默认与上游 ui-theme 负责；旧注释提到的不存在的机制已删，避免误导排查。）

        // ⚠️ 2026-10-15 恢复：这一整块 WebViewClient 在上一轮替换 WebView 设置时被误删
        // （替换区间从 WebSettings 一直吃到 setWebChromeClient，把中间的它一起吃掉了）。
        // 后果（用户实测）：主 WebView 失去导航裁决 → 任何跳转都交给系统浏览器，
        // 连引擎页自身的 ?token= 重定向也被弹出去 →「一打开应用就跳到手机浏览器」。
        // 同时丢失的还有下载拦截与 inject.js 注入（后者是移动适配插件生效的前提）。
        // 官方口径（MainActivity.configureWebView）：
        //   · 引擎同源页面留在 WebView（特权桥 + 下载能力仅对引擎可信）；
        //   · 外部链接交给系统浏览器，防止不可信页面获得桥能力；
        //   · 下载类请求不导航，改走壳自己的下载通路。
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl() == null ? "" : request.getUrl().toString();
                String lower = url.toLowerCase(java.util.Locale.ROOT);
                // P0: 下载类请求交给壳的下载通路并阻止 WebView 导航
                //（否则整页被替换成 ZIP 二进制 → 界面崩坏 / Activity 重建）
                if (lower.contains("/api/session.export")
                        || lower.contains("/api/export")
                        || lower.contains("contentdisposition=attachment")
                        || lower.contains("/download")) {
                    DshLog.line("[webview] intercept download nav: " + url);
                    startDownload(url, null, null);
                    return true;
                }
                // 移动适配 v2:网关 origin 与引擎同源同等对待(这是专用移动页自己)
                String gatewayOrigin = GatewayBootstrap.knownOrigin(MainActivity.this);
                if (gatewayOrigin != null && url.startsWith(gatewayOrigin)) {
                    return false;
                }
                // 引擎同源页面：留在 WebView 内（这是主 UI 自己）
                if (isEngineSource(url)) {
                    return false;
                }
                // 其它一律交给系统浏览器，绝不给外部页面桥能力
                DshLog.line("[webview] external nav -> system browser: " + url);
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Throwable ignored) {
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 注入脚本放在 assets/inject.js（避免 Java 转义地狱，也便于单独修改）
                String js = loadAsset("inject.js");
                if (js == null || js.length() == 0) {
                    DshLog.line("[inject] inject.js missing");
                    return;
                }
                view.evaluateJavascript(js, null);
                DshLog.line("[inject] injected " + js.length() + " bytes");
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler,
                                           android.net.http.SslError error) {
                // 移动适配 v2:网关是自签 TLS(非 loopback 监听强制 TLS)。
                // 只对已知网关 origin 放行,其余一律取消(维持默认安全姿态)。
                String gatewayOrigin = GatewayBootstrap.knownOrigin(MainActivity.this);
                String errUrl = error.getUrl() == null ? "" : error.getUrl();
                if (gatewayOrigin != null && errUrl.startsWith(gatewayOrigin)) {
                    DshLog.line("[gateway] ssl self-signed accepted for gateway origin");
                    handler.proceed();
                    return;
                }
                handler.cancel();
            }
        });
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Bug A: 拦截下载，否则 WebView 会把 ZIP 当页面导航 → 整页黑屏
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                startDownload(url, contentDisposition, mimetype);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                return showFileChooser(callback, params);
            }
        });

        // 注入 JS 桥：插件通过 window.androidBridge 调用壳能力
        webView.addJavascriptInterface(new DshBridge(this), "androidBridge");

        // Shizuku 主动握手（2026-10-15；2026-10-15 晚改为反射调用）。
        //
        // 为什么必须主动做：Shizuku 的 ShizukuProvider 是被动 ContentProvider——
        // 【只有应用主动调用 <包名>.shizuku 请求 binder 时，Shizuku 才会登记该应用】，
        // 之后授权列表里才会出现它。
        //
        // ⚠️ 为什么改成反射（实测崩溃修复）：
        // 上一版直接写 `rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(...)`，
        // 真机日志每次 onCreate 都抛：
        //   NoClassDefFoundError: Failed resolution of: Lmoe/shizuku/server/IShizukuApplication$Stub
        // 原因：Shizuku 的 api/provider jar 里**不含**它内部依赖的服务端 AIDL 类
        // （moe.shizuku.server.*），而这些引用在**方法体验证阶段**就要解析——
        // 此时 try/catch 尚未生效，所以 catch (Throwable) 拦不住。
        // 反射把类查找推迟到运行期，找不到就安静跳过（本机没装 Shizuku，也不影响 root/vd 通道）。
        try {
            Class<?> shizuku = Class.forName("rikka.shizuku.Shizuku");
            Class<?> listenerCls = Class.forName("rikka.shizuku.Shizuku$OnBinderReceivedListener");
            Object listener = java.lang.reflect.Proxy.newProxyInstance(
                    listenerCls.getClassLoader(),
                    new Class<?>[]{listenerCls},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                            try {
                                if ("onBinderReceived".equals(method.getName())) {
                                    Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
                                    Object ver = sk.getMethod("getVersion").invoke(null);
                                    Object uid = sk.getMethod("getUid").invoke(null);
                                    DshLog.line("[shizuku] binder received, version=" + ver + " uid=" + uid);
                                }
                            } catch (Throwable t) {
                                DshLog.throwable("[shizuku] binder info", t);
                            }
                            return null;
                        }
                    });
            shizuku.getMethod("addBinderReceivedListenerSticky", listenerCls).invoke(null, listener);
            DshLog.line("[shizuku] binder listener registered (reflective)");
        } catch (ClassNotFoundException cnfe) {
            // 正常路径：本机没装 Shizuku（或未引入其 AIDL 依赖）→ 安静跳过，不刷崩溃栈
            DshLog.line("[shizuku] SDK absent, skip handshake");
        } catch (Throwable t) {
            DshLog.throwable("[shizuku] addBinderReceivedListenerSticky", t);
        }


        // AI 浏览器宿主：第二个 WebView，浮在主 UI 之上、overlay 之下
        browserView = new WebView(this) {
            @Override
            protected void onScrollChanged(int l, int t, int oldl, int oldt) {
                super.onScrollChanged(l, t, oldl, oldt);
                // D11: 上报滚动方向 / 是否在顶部（插件据此折叠控件条）
                browserScrollDir = Integer.signum(t - oldt);
                browserAtTop = t <= 0;
            }
        };
        WebSettings bs = browserView.getSettings();
        bs.setJavaScriptEnabled(true);
        bs.setDomStorageEnabled(true);
        bs.setDatabaseEnabled(true);
        bs.setUseWideViewPort(true);
        bs.setLoadWithOverviewMode(false);
        bs.setSupportZoom(true);
        bs.setBuiltInZoomControls(true);
        bs.setDisplayZoomControls(false);
        browserView.setBackgroundColor(Color.WHITE);
        browserView.setVisibility(View.GONE);
        browserView.setLayoutParams(new FrameLayout.LayoutParams(dp(320), dp(480)));
        browserView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                browserUrl = url;
                browserGeneration++;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                browserUrl = url;
                browserTitle = view.getTitle();
                browserAtTop = view.getScrollY() <= 0;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
        });
        // AI 浏览器里的文件上传同样要接住
        browserView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                return showFileChooser(callback, params);
            }
        });
        // AI 浏览器里的下载同样要接住（此前只有主 UI WebView 挂了监听）。
        // 不接的后果：下载响应会被 WebView 当成页面导航，整页变成空白/黑屏——
        // 正是主 UI 早期那个 bug 的同源问题，只是发生在第二个 WebView 上。
        // 复用主 UI 同一个 startDownload()，它内部已做 scheme 分流
        // （blob: 走 JS 桥另存，http/https 才交给 DownloadManager）与失败 toast。
        browserView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                startDownload(url, contentDisposition, mimetype);
            }
        });
        root.addView(browserView);

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(Color.parseColor("#0f1115"));
        overlay.setPadding(dp(28), dp(40), dp(28), dp(40));

        TextView title = new TextView(this);
        title.setText("DeepSeek Harness");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setGravity(Gravity.CENTER);
        overlay.addView(title);

        statusText = new TextView(this);
        statusText.setTextColor(Color.parseColor("#9fb3c8"));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusParams.topMargin = dp(14);
        overlay.addView(statusText, statusParams);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progressParams.topMargin = dp(18);
        overlay.addView(progressBar, progressParams);

        logScroll = new ScrollView(this);
        logScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        logParams.topMargin = dp(18);
        logText = new TextView(this);
        logText.setTextColor(Color.parseColor("#7d8b99"));
        logText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logText.setTypeface(android.graphics.Typeface.MONOSPACE);
        logScroll.addView(logText);
        overlay.addView(logScroll, logParams);

        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    private void render() {
        DshRuntime rt = DshRuntime.get();
        int state = rt.getState();

        statusText.setText(rt.getMessage());

        if (state == DshRuntime.STATE_EXTRACTING && rt.getProgress() >= 0) {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(false);
            progressBar.setProgress(rt.getProgress());
        } else if (state == DshRuntime.STATE_STARTING || state == DshRuntime.STATE_EXTRACTING) {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(true);
        } else {
            progressBar.setVisibility(View.GONE);
        }

        if (state == DshRuntime.STATE_ERROR || state == DshRuntime.STATE_STOPPED) {
            logScroll.setVisibility(View.VISIBLE);
            logText.setText(rt.getLog());
            logScroll.post(new Runnable() {
                @Override
                public void run() {
                    logScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        } else {
            logScroll.setVisibility(View.GONE);
        }

        String url = rt.getUrl();
        if (state == DshRuntime.STATE_RUNNING && url != null) {
            overlay.setVisibility(View.GONE);
            webView.setVisibility(View.VISIBLE);
            if (!urlLoaded) {
                urlLoaded = true;
                // 移动适配 v2（2026-11-29）：优先走 dsh-mobile 的 mobile-access 网关
                // （专用移动页只由网关签发，3080 裸页永远是 stock 桌面布局）。
                // 引导任何一步失败都回调 null → 原样加载 3080，绝不比现状更差。
                final String engineUrl = url;
                GatewayBootstrap.run(this, new GatewayBootstrap.Listener() {
                    @Override
                    public void onReady(String gatewayUrl) {
                        if (!urlLoaded) return; // 引导期间状态又刷新过：以最新一次为准
                        webView.loadUrl(gatewayUrl != null ? gatewayUrl : engineUrl);
                        if (gatewayUrl != null) {
                            DshLog.line("[gateway] WebView -> " + gatewayUrl);
                        }
                    }
                });
            }
        } else {
            overlay.setVisibility(View.VISIBLE);
        }
    }

    private void requestStoragePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            boolean read = checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            if (!read) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, 1);
            }
        }
    }

    // ------------------------------------------------------------------
    // window.androidBridge backing methods
    // ------------------------------------------------------------------

    public String browserStatusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("available", true);
            o.put("created", browserView != null);
            o.put("visible", browserVisible);
            o.put("url", browserUrl == null ? "about:blank" : browserUrl);
            o.put("title", browserTitle == null ? "" : browserTitle);
            o.put("pageGeneration", browserGeneration);
            o.put("viewportId", browserViewportId);
            o.put("viewportWidth", browserViewportW);
            o.put("viewportHeight", browserViewportH);
            o.put("identityId", browserIdentity);
            o.put("ownerSessionId", browserOwnerSession == null ? "" : browserOwnerSession);
            o.put("atTop", browserAtTop);
            o.put("scrollDirection", browserScrollDir);
            o.put("reason", "");
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"available\":false,\"created\":false,\"visible\":false,"
                    + "\"url\":\"about:blank\",\"reason\":\"bridge-error\"}";
        }
    }

    // ------------------------------------------------------------------
    // 移动插件 0.3.3 的 browserHostCommand 适配层（2026-10-15）
    //
    // 背景：插件通过 window.androidBridge.browserHostCommand(JSON) 驱动原生浏览器面板，
    // 入参 {action, session, tabId?, uiTabId?}，action ∈ tabs|status|select|close。
    // 本壳原先没有这个方法 → 插件回落 "browser-command-unavailable"，
    // 面板显示「Android 浏览器不可用」（这就是用户截图里的现象）。
    //
    // 本壳只有【单个】browserView，因此这里如实汇报「最多一个页签」：
    // tabs[] 里要么 0 项、要么 1 项，tabId 固定为 "native-1"。
    // 多开页签时插件会拿到 ok=false + reason，由它自己决定怎么提示——
    // 不假装支持多页签（那会让插件侧状态机进入它无法收敛的分支）。
    //
    // 插件侧 parseNativeBrowserSnapshot 的硬性要求（逐条核对过）：
    //   · tabId 必须存在且唯一
    //   · url 与 title 必须存在（缺失即整份判无效）
    //   · session/ownerSessionId 若出现必须等于请求的 session，否则整份失效
    //   · 顶层 session 若给出必须匹配
    // ------------------------------------------------------------------

    /** 本壳原生浏览器页签的固定 id（只有一个 browserView）。 */
    private static final String NATIVE_TAB_ID = "native-1";

    private boolean browserTabLive() {
        return browserView != null && browserUrl != null
                && !"about:blank".equals(browserUrl) && browserUrl.length() > 0;
    }

    public String browserCommand(String payload) {
        JSONObject out = new JSONObject();
        try {
            JSONObject req = new JSONObject(payload == null ? "{}" : payload);
            String action = req.optString("action", "");
            String session = req.optString("session", "");
            String uiTabId = req.optString("uiTabId", null);
            String tabId = req.optString("tabId", null);

            // 非本会话拥有的页签一律不可见/不可操作：插件会把不匹配当成整份失效，
            // 所以这里主动只汇报属于该 session 的页签。
            String owner = browserOwnerSession == null ? "" : browserOwnerSession;
            boolean mine = owner.length() == 0 || owner.equals(session);

            out.put("ok", true);
            out.put("available", true);
            out.put("session", session);
            out.put("reason", "");
            out.put("profileAvailable", true);
            out.put("profileReason", "");

            JSONObject tab = null;
            if (mine && browserTabLive()) {
                tab = new JSONObject();
                tab.put("tabId", NATIVE_TAB_ID);
                if (uiTabId != null && uiTabId.length() > 0) {
                    tab.put("uiTabId", uiTabId);
                }
                tab.put("session", session);
                tab.put("url", browserUrl);
                tab.put("title", browserTitle == null ? "" : browserTitle);
                tab.put("pageGeneration", browserGeneration);
                tab.put("loadState", browserVisible ? "complete" : "loading");
                tab.put("canGoBack", false);
                tab.put("canGoForward", false);
                tab.put("identityId", browserIdentity == null ? "" : browserIdentity);
                tab.put("viewportWidth", browserViewportW);
                tab.put("viewportHeight", browserViewportH);
                tab.put("profileAvailable", true);
                tab.put("profileReason", "");
                tab.put("reason", "");
            }

            if ("tabs".equals(action)) {
                org.json.JSONArray arr = new org.json.JSONArray();
                if (tab != null) {
                    arr.put(tab);
                }
                out.put("tabs", arr);
            } else if ("open".equals(action)) {
                // 打开（或复用）本壳唯一的原生页签并导航到 url。
                // 插件在 action==="open" 时会用返回的 tabId 建立 uiTabId↔tabId 绑定，
                // 因此这里必须回一份「已经能看到该页签」的快照。
                String url = req.optString("url", "");
                if (url.length() == 0) {
                    out.put("ok", false);
                    out.put("available", false);
                    out.put("reason", "missing-url");
                    out.put("tabs", new org.json.JSONArray());
                } else {
                    browserOwnerSession = session;
                    browserShow(url);
                    return browserSnapshotFor(session, uiTabId);
                }
            } else if ("back".equals(action) || "forward".equals(action) || "reload".equals(action)) {
                if (tab == null) {
                    out.put("ok", false);
                    out.put("available", false);
                    out.put("reason", "unknown-tab");
                    out.put("tabs", new org.json.JSONArray());
                } else {
                    browserNav(action);
                    out.put("tabs", new org.json.JSONArray().put(tab));
                }
            } else if ("status".equals(action)) {
                if (tab == null) {
                    // 没有属于该会话的页签：如实回不可用，让插件走它自己的降级分支。
                    out.put("ok", false);
                    out.put("available", false);
                    out.put("reason", "no-tab-for-session");
                    out.put("tabs", new org.json.JSONArray());
                } else {
                    // 单个页签的字段同时提到顶层（插件对 tabId 直属对象的写法也接受）。
                    for (java.util.Iterator<String> it = tab.keys(); it.hasNext(); ) {
                        String k = it.next();
                        out.put(k, tab.get(k));
                    }
                    out.put("tabs", new org.json.JSONArray().put(tab));
                }
            } else if ("select".equals(action)) {
                if (tab == null || (tabId != null && tabId.length() > 0 && !NATIVE_TAB_ID.equals(tabId))) {
                    out.put("ok", false);
                    out.put("available", false);
                    out.put("reason", "unknown-tab");
                }
                out.put("tabs", tab == null ? new org.json.JSONArray()
                        : new org.json.JSONArray().put(tab));
            } else if ("close".equals(action)) {
                if (tab == null) {
                    out.put("ok", false);
                    out.put("available", false);
                    out.put("reason", "unknown-tab");
                }
                // ⚠️ 无论 tab 是否命中都彻底关掉（视图 + 原生页签身份）。
                // 旧实现只在 tab != null 时调 hideBrowser()，于是 tab 为空（例如
                // session 不匹配、browserUrl 还是 about:blank）时只回 ok=false，
                // 插件侧抛 browser-close-failed 且不会销毁页签 —— 那块不透明的
                // WebView 就一直盖在 UI 最上层，用户在界面上无处可点（真机「关不掉」）。
                // 现在走 closeBrowserTab()：连 browserUrl 一起复位，否则插件会拿
                // 「还有一枚存活原生页签」把它重新建出来。关页签是幂等操作，多关一次无害。
                closeBrowserTab();
                out.put("tabs", new org.json.JSONArray());
            } else {
                // 未实现的 action（如新建页签）：如实拒绝，不含糊其辞。
                out.put("ok", false);
                out.put("available", false);
                out.put("reason", "unsupported-action");
            }
            return out.toString();
        } catch (Throwable t) {
            DshLog.throwable("[bridge] browserCommand", t);
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("available", false);
                err.put("reason", "bridge-error");
                return err.toString();
            } catch (Throwable ignored) {
                return "{\"ok\":false,\"available\":false,\"reason\":\"bridge-error\"}";
            }
        }
    }

    private void hideBrowser() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                browserVisible = false;
                if (browserView != null) {
                    browserView.setVisibility(View.GONE);
                }
            }
        });
    }

    /**
     * 彻底关掉原生浏览器页签：清空身份 + 卸掉页面 + 隐藏。
     *
     * <p><b>为什么必须清身份（这是「AI 浏览器关不掉」的真正根因）</b>：
     * 插件 {@code @dsh-android/dsh-client-ui-responsive} 自己【不常驻】一个浏览器页签，
     * 它是拿壳上报的原生页签列表反向建 UI 页签的——
     * <pre>
     *   插件 client.js:12029  若 snapshot.tabs 里有原生页签且没有对应 UI 页签 → openTabIn() 新建
     *   插件 client.js:11999  若 UI 页签绑定的原生 tabId 已不在 snapshot.tabs → closeIn() 自动关闭
     * </pre>
     * 而原生页签「还在不在」由 {@link #browserTabLive()} 判定，判据是
     * {@code browserUrl} 非空且不等于 about:blank。
     * <p>
     * 旧实现关闭时【只】把 View 设成 GONE，{@code browserUrl} 原封不动 → 状态里始终有一枚
     * 存活的原生页签 → 插件每轮 reconcile 都把 UI 页签重新建出来，表现为
     * 「关掉又自己弹回来」「侧栏永远挂着一个关不干净的 AI 浏览器」。
     * <p>
     * 因此这里必须把 browserUrl 复位成 about:blank：此后 status/tabs 报告零页签，
     * 插件按 11999 行主动 closeIn() 收掉 UI 页签，原生侧也不再被复活。
     */
    private void closeBrowserTab() {
        browserUrl = "about:blank";
        browserTitle = "";
        browserOwnerSession = "";
        browserBoundsReceived = false;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                browserVisible = false;
                if (browserView != null) {
                    // 卸载页面：停掉脚本/媒体/网络，回收内存，下次 open 重新加载。
                    browserView.loadUrl("about:blank");
                    browserView.setVisibility(View.GONE);
                }
            }
        });
    }

    /**
     * 用户主动关闭（返回键）：彻底关闭并压制插件后续的 visible:true 上报。
     *
     * <p>除了 {@link #closeBrowserTab()}，还要置位 {@link #browserUserHidden}：
     * 插件按 DOM 占位区几何持续上报 bounds（滚动/旋转/键盘弹出都触发），
     * 在它收到「原生页签已消失」并收掉 UI 页签之前的那几帧里，
     * 仍可能带着 visible:true 打进来，把视图重新显示出来。
     * 插件真正重新发起 {@code open}（用户主动再打开）时才清除该标志。
     */
    private void dismissBrowserByUser() {
        browserUserHidden = true;
        closeBrowserTab();
    }

    /** action==="open" 之后立即回一份「已能看到该页签」的快照（loadUrl 本身是异步的）。 */
    private String browserSnapshotFor(String session, String uiTabId) {
        try {
            JSONObject out = new JSONObject();
            JSONObject tab = new JSONObject();
            tab.put("tabId", NATIVE_TAB_ID);
            if (uiTabId != null && uiTabId.length() > 0) {
                tab.put("uiTabId", uiTabId);
            }
            tab.put("session", session);
            tab.put("url", browserUrl == null ? "about:blank" : browserUrl);
            tab.put("title", browserTitle == null ? "" : browserTitle);
            tab.put("pageGeneration", browserGeneration);
            tab.put("loadState", "loading");
            tab.put("canGoBack", false);
            tab.put("canGoForward", false);
            tab.put("identityId", browserIdentity == null ? "" : browserIdentity);
            tab.put("viewportWidth", browserViewportW);
            tab.put("viewportHeight", browserViewportH);
            tab.put("profileAvailable", true);
            tab.put("profileReason", "");
            tab.put("reason", "");

            out.put("ok", true);
            out.put("available", true);
            out.put("session", session);
            out.put("reason", "");
            out.put("profileAvailable", true);
            out.put("profileReason", "");
            out.put("tabId", NATIVE_TAB_ID);
            out.put("tabs", new org.json.JSONArray().put(tab));
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"available\":false,\"reason\":\"bridge-error\"}";
        }
    }

    /** back / forward / reload：转给 browserView（必须在 UI 线程）。 */
    private void browserNav(final String action) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (browserView == null) {
                    return;
                }
                try {
                    if ("back".equals(action)) {
                        if (browserView.canGoBack()) {
                            browserView.goBack();
                        }
                    } else if ("forward".equals(action)) {
                        if (browserView.canGoForward()) {
                            browserView.goForward();
                        }
                    } else if ("reload".equals(action)) {
                        browserView.reload();
                    }
                } catch (Throwable t) {
                    DshLog.throwable("[bridge] browserNav " + action, t);
                }
            }
        });
    }

    public void browserShow(String url) {
        final String target = normalizeUrl(url);
        // 新的一次打开：清掉「用户已关闭」压制，重置 bounds 到达标记。
        browserUserHidden = false;
        browserBoundsReceived = false;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (browserView == null) {
                    return;
                }
                if (target != null) {
                    browserView.loadUrl(target);
                }
                // ⚠️ 这里【不】立刻 VISIBLE。
                // browserView 的初始矩形是 320×480dp 且锚在 (0,0)（见 buildUi），
                // 抢先显示会先糊在屏幕左上角，正好压住插件自己画的标题栏/地址栏/关闭按钮，
                // 于是用户「输完地址就点不到关闭」。等插件上报真实 bounds 再显示。
                // 兜底：若插件始终不上报（旧版插件/异常），延时后按默认矩形显示，
                // 避免地址栏能输但页面区永久空白。
                browserView.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (browserView == null) {
                            return;
                        }
                        if (browserBoundsReceived || browserUserHidden) {
                            return;
                        }
                        browserVisible = true;
                        browserView.setVisibility(View.VISIBLE);
                    }
                }, BROWSER_BOUNDS_FALLBACK_MS);
            }
        });
    }

    /**
     * 当前主 WebView 的 URL（供 {@code DshBridge} 做调用来源校验）。
     *
     * <p>必须在 UI 线程读 {@code WebView.getUrl()}，而 JS 桥的回调线程不是 UI 线程，
     * 所以这里用 {@code runOnUiThread} + {@code CountDownLatch} 同步取回。
     * 超时（200ms）返回 null —— 调用方据此保守拒绝，绝不阻塞 JS 线程太久。
     *
     * @return 当前 URL；取不到返回 null。
     */
    String currentWebViewUrl() {
        final WebView wv = webView;
        if (wv == null) {
            return null;
        }
        final String[] out = new String[]{null};
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        try {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        out[0] = wv.getUrl();
                    } catch (Throwable ignored) {
                    } finally {
                        latch.countDown();
                    }
                }
            });
            if (!latch.await(200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
        return out[0];
    }

    /**
     * 是否为本机引擎源（照官方 isEngineSource 的口径）。
     *
     * <p>只有引擎同源页面才允许留在 WebView 里——特权桥（androidBridge）与下载能力
     * 只对引擎可信页面开放。官方注释写得很直接：外部链接交给系统浏览器，
     * 「防止不可信页面获得桥能力（社工/通知轰炸/任意下载）」。
     *
     * <p>判定按 host + 端口，不靠字符串 contains（旧实现用
     * {@code url.contains("127.0.0.1")}，会把 {@code http://evil.com/?x=127.0.0.1}
     * 这类也误判成引擎源）。
     *
     * @param url 待判定的 URL。
     * @return true = 引擎同源，可留在 WebView。
     */
    static boolean isEngineSource(String url) {
        if (url == null || url.length() == 0) {
            return false;
        }
        try {
            java.net.URI uri = new java.net.URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            scheme = scheme.toLowerCase(java.util.Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            host = host.toLowerCase(java.util.Locale.ROOT);
            if (!("127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host))) {
                return false;
            }
            int port = uri.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
            return port == 3080;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 浏览器面板的导航策略（2026-10-15 照官方 BrowserHostNavigationPolicy 对齐）。
     *
     * <p>旧实现只查「有没有 ://」，漏掉了官方策略里全部关键判定。其中两条是真实风险：
     * <ul>
     *   <li><b>回环地址</b>：允许输入 {@code http://127.0.0.1:3080} 就会把<b>引擎页</b>
     *       加载进浏览器面板那个 WebView（它没有特权桥，属于未定义状态）；</li>
     *   <li><b>本地服务</b>：更糟的是可以打 {@code http://127.0.0.1:3070/api/stop}
     *       之类的本机端点，等于给页面一个操作本地服务的入口。</li>
     * </ul>
     * 官方把这些收在 canonicalHost + destination 两层里，判定顺序与本实现一致。
     *
     * @param raw 用户输入的地址。
     * @return 可加载的 URL；被策略拒绝时返回 null（调用方不加载）。
     */
    private static String normalizeUrl(String raw) {
        if (raw == null) {
            return null;
        }
        final String text = raw.trim();
        if (text.length() == 0) {
            return null;
        }
        if ("about:blank".equals(text)) {
            return text;
        }
        // 1) 危险 scheme 一律拒绝（官方同款正则；显式不安全 scheme 绝不能被当成 host）
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        String[] denied = {"javascript:", "file:", "content:", "data:", "blob:",
                "intent:", "about:", "mailto:", "tel:", "ws:", "wss:"};
        for (String d : denied) {
            if (lower.startsWith(d)) {
                return null;
            }
        }
        // 2) 裸域名补 https（官方口径：没有 :// 就当 https）
        String candidate = text.contains("://") ? text : ("https://" + text);
        try {
            java.net.URI uri = new java.net.URI(candidate);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return null;
            }
            scheme = scheme.toLowerCase(java.util.Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return null;
            }
            // 3) userinfo 一律拒绝（http://evil@good.example 这类混淆）
            if (uri.getUserInfo() != null || uri.getRawAuthority() == null
                    || uri.getRawAuthority().indexOf('@') >= 0) {
                return null;
            }
            String authority = uri.getRawAuthority();
            // 4) 畸形 host：编码字符、反斜杠、控制字符（各解析器语义不一致）
            for (int i = 0; i < authority.length(); i++) {
                char c = authority.charAt(i);
                if (c == '%' || c == '\\' || c <= ' ' || c == '\u007f') {
                    return null;
                }
            }
            // 5) 端口校验 + host 提取（含 IPv6 方括号形式）
            String host;
            int port = -1;
            if (authority.startsWith("[")) {
                int end = authority.indexOf(']');
                if (end < 0) {
                    return null;
                }
                host = authority.substring(1, end);
                String suffix = authority.substring(end + 1);
                if (suffix.length() > 0) {
                    if (!suffix.startsWith(":")) {
                        return null;
                    }
                    String p = suffix.substring(1);
                    port = parsePort(p);
                    if (port < 0) {
                        return null;
                    }
                }
            } else {
                int colon = authority.indexOf(':');
                if (colon >= 0 && authority.indexOf(':', colon + 1) >= 0) {
                    return null; // 多个冒号且非 IPv6 形式
                }
                host = colon >= 0 ? authority.substring(0, colon) : authority;
                if (colon >= 0) {
                    port = parsePort(authority.substring(colon + 1));
                    if (port < 0) {
                        return null;
                    }
                }
            }
            if (host.length() == 0) {
                return null;
            }
            // 6) 回环/本机地址一律拒绝（官方：loopback 需要隔离档才放行；
            //    本壳的浏览器面板不是隔离档，故全拒——同时挡住引擎源与本地服务）
            if (isLoopbackHost(host)) {
                DshLog.line("[webview] navigate rejected (loopback): " + host);
                return null;
            }
            return uri.toASCIIString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static int parsePort(String p) {
        if (p == null || p.length() == 0) {
            return -1;
        }
        for (int i = 0; i < p.length(); i++) {
            if (p.charAt(i) < '0' || p.charAt(i) > '9') {
                return -1;
            }
        }
        try {
            int v = Integer.parseInt(p);
            return (v >= 1 && v <= 65535) ? v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 回环地址判定（照官方 canonicalHost 的口径修正，2026-10-15）。
     *
     * <p>⚠️ 与上一版的差别（自查时发现的两处偏差）：
     * <ul>
     *   <li><b>IPv6 ULA（fc00::/7）不再当成回环</b>：官方只拒 link-local（fe80::/10）
     *       与 unspecified，ULA 是可用地址。上一版把整个 {@code fc}/{@code fd}
     *       前缀都拦了，属于过度拦截。</li>
     *   <li><b>支持 {@code *.localhost}</b>：官方注明「Chromium treats *.localhost as
     *       loopback too」，于是 {@code foo.localhost} 也要拦。</li>
     * </ul>
     * 本壳不做 DNS 解析（官方同样"never resolve a domain on this hot path"），
     * 只按字面 host 判定。
     */
    private static boolean isLoopbackHost(String host) {
        if (host == null) {
            return true;
        }
        String h = host.toLowerCase(java.util.Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        h = trimTrailingDots(h);
        if (h.length() == 0) {
            return true;
        }
        // 名字形态：localhost 及其子域（Chromium 同款）
        if ("localhost".equals(h) || h.endsWith(".localhost")) {
            return true;
        }
        // IPv6 字面量
        if (h.indexOf(':') >= 0) {
            if ("::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)) {
                return true;   // loopback
            }
            if ("::".equals(h)) {
                return true;   // unspecified
            }
            if (h.startsWith("fe80:")) {
                return true;   // link-local
            }
            // IPv4-mapped IPv6（::ffff:127.0.0.1）
            if (h.startsWith("::ffff:")) {
                return isLoopbackHost(h.substring(7));
            }
            return false;      // 公网 IPv6 与 ULA 都放行（官方同口径）
        }
        // IPv4
        if ("0.0.0.0".equals(h)) {
            return true;       // unspecified
        }
        if (h.startsWith("127.")) {
            return true;       // 127.0.0.0/8
        }
        return false;
    }

    private static String trimTrailingDots(String h) {
        int end = h.length();
        while (end > 0 && h.charAt(end - 1) == '.') {
            end--;
        }
        return end == h.length() ? h : h.substring(0, end);
    }



    public void browserHide() {
        // 桥侧「隐藏」语义：只把视图藏起来，保留原生页签身份（插件可能只是临时收起）。
        // 与 closeBrowserTab() 的差别就在这里——那边会连 browserUrl 一起复位，
        // 从而让插件按「原生页签已消失」收掉 UI 页签。
        // 注：当前插件版本从不调用本方法（client.js 里 0 处 browserHostHide），
        // 实际隐藏走的是 browserHostBounds 的 visible:false。
        hideBrowser();
    }

    public void browserReload() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (browserView != null) {
                    browserView.reload();
                }
            }
        });
    }

    public void browserSetBounds(String payload) {
        if (payload == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject(payload);
            final float density = getResources().getDisplayMetrics().density;
            final int left = Math.round((float) o.optDouble("left", 0) * density);
            final int top = Math.round((float) o.optDouble("top", 0) * density);
            final int width = Math.round((float) o.optDouble("width", 0) * density);
            final int height = Math.round((float) o.optDouble("height", 0) * density);
            final boolean visible = o.optBoolean("visible", false);
            browserOwnerSession = o.optString("session", browserOwnerSession);
            browserViewportW = o.optInt("viewportWidth", browserViewportW);
            browserViewportH = o.optInt("viewportHeight", browserViewportH);
            browserLeft = left;
            browserTop = top;
            browserWidth = width;
            browserHeight = height;
            // 插件已给出真实几何：browserShow 的兜底定时器据此让位。
            browserBoundsReceived = true;
            // 用户用返回键关掉后，忽略插件继续上报的 visible:true，
            // 否则下一次布局变化（滚动/旋转/键盘）就会把浏览器重新弹回来。
            // 只有插件重新发起 open（browserShow 清标志）才恢复显示。
            final boolean show = visible && width > 1 && height > 1 && !browserUserHidden;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (browserView == null) {
                        return;
                    }
                    FrameLayout.LayoutParams lp =
                            (FrameLayout.LayoutParams) browserView.getLayoutParams();
                    lp.leftMargin = left;
                    lp.topMargin = top;
                    lp.width = width;
                    lp.height = height;
                    browserView.setLayoutParams(lp);
                    browserVisible = show;
                    browserView.setVisibility(show ? View.VISIBLE : View.GONE);
                }
            });
        } catch (Throwable t) {
            DshLog.throwable("[bridge] browserHostBounds", t);
        }
    }

    public void browserSetViewport(String payload) {
        try {
            JSONObject o = new JSONObject(payload);
            browserViewportId = o.optString("id", browserViewportId);
            browserViewportW = o.optInt("width", browserViewportW);
            browserViewportH = o.optInt("height", browserViewportH);
            // D10: 让视口真正生效（PC 预设 1280 宽 vs 手机 device-width）
            final String vp = ("device".equals(browserViewportId) || browserViewportW <= 0)
                    ? "width=device-width, initial-scale=1"
                    : ("width=" + browserViewportW + ", initial-scale=1");
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (browserView == null) {
                        return;
                    }
                    browserView.evaluateJavascript(
                            "(function(){var m=document.querySelector('meta[name=viewport]');"
                                    + "if(!m){m=document.createElement('meta');m.setAttribute('name','viewport');document.head.appendChild(m);}"
                                    + "m.setAttribute('content'," + JSONObject.quote(vp) + ");})()", null);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public void browserSetIdentity(String payload) {
        try {
            JSONObject o = new JSONObject(payload);
            browserIdentity = o.optString("profile", browserIdentity);
            final String ua = o.optString("ua", "");
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (browserView == null) {
                        return;
                    }
                    WebSettings s = browserView.getSettings();
                    if ("linux-desktop".equals(browserIdentity) && ua.length() > 0) {
                        s.setUserAgentString(ua);
                    } else {
                        s.setUserAgentString(null);
                    }
                    // D12: 切换身份后立即重载，使 UA 生效
                    browserView.reload();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public void applyImmersive(final boolean on) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                View decor = getWindow().getDecorView();
                int flags = decor.getSystemUiVisibility();
                int immersive = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                if (on) {
                    flags |= immersive;
                } else {
                    flags &= ~immersive;
                }
                decor.setSystemUiVisibility(flags);
            }
        });
    }

    public boolean isSystemDark() {
        try {
            int mode = getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable t) {
            return false;
        }
    }

    public String openPathChooser(String path, String mode) {
        try {
            String mapped = mapRootfsPath(path);
            if (mapped == null) {
                return "{\"ok\":false,\"reason\":\"bad-path\"}";
            }
            java.io.File target = new java.io.File(mapped);
            if (!target.exists()) {
                return "{\"ok\":false,\"reason\":\"not-found\"}";
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            if ("folder".equals(mode) && target.isDirectory()) {
                Uri data = (mapped.startsWith("/storage/") || mapped.startsWith("/sdcard/"))
                        ? Uri.fromFile(target)
                        : Uri.parse("content://" + DshFileProvider.AUTHORITY + mapped);
                // N7: MT 等文件管理器只注册 text/image/audio/video/application，
                // 不注册目录类 MIME（resource/folder、vnd.android.document/directory
                // 在本机都没有候选）。必须用 */* 才能让 MT 出现在「打开方式」里。
                i.setDataAndType(data, "*/*");
            } else {
                i.setDataAndType(Uri.parse("content://" + DshFileProvider.AUTHORITY + mapped),
                        mimeOf(mapped));
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(Intent.createChooser(i, "打开方式"));
            return "{\"ok\":true}";
        } catch (android.content.ActivityNotFoundException e) {
            return "{\"ok\":false,\"reason\":\"no-handler\"}";
        } catch (SecurityException e) {
            DshLog.throwable("[bridge] openPathChooser denied", e);
            return "{\"ok\":false,\"reason\":\"denied\"}";
        } catch (Throwable t) {
            DshLog.throwable("[bridge] openPathChooser", t);
            return "{\"ok\":false,\"reason\":\"not-allowed\"}";
        }
    }

    /** D1: 插件传的是 rootfs 内路径，这里映射成 Android 侧真实路径。 */
    private String mapRootfsPath(String path) {
        if (path == null || path.length() == 0) {
            return null;
        }
        if (path.equals("/root/android") || path.startsWith("/root/android/")) {
            return "/storage/emulated/0" + path.substring("/root/android".length());
        }
        if (path.startsWith("/storage/") || path.startsWith("/sdcard/")) {
            return path;
        }
        if (path.startsWith("/")) {
            return new java.io.File(getFilesDir(), "rootfs" + path).getAbsolutePath();
        }
        return null;
    }

    static String mimeOf(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".zip")) return "application/zip";
        if (p.endsWith(".7z")) return "application/x-7z-compressed";
        if (p.endsWith(".tar.gz") || p.endsWith(".tgz")) return "application/gzip";
        if (p.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".txt") || p.endsWith(".log") || p.endsWith(".md")) return "text/plain";
        if (p.endsWith(".json")) return "application/json";
        return "*/*";
    }

    public void reloadWebUi() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) {
                    webView.reload();
                }
            }
        });
    }

    public void showOverlay() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                overlay.setVisibility(View.VISIBLE);
                logScroll.setVisibility(View.VISIBLE);
                logText.setText(DshRuntime.get().getLog());
            }
        });
    }

    public void restartEngine() {
        Intent i = new Intent(this, DshService.class);
        i.setAction("restart");
        startService(i);
    }

    public void shutdownToGuide() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                overlay.setVisibility(View.VISIBLE);
                // 引擎已与 App 解耦（setsid + 输出落 engine.log），服务销毁不再顺带杀死它，
                // 所以这里必须先显式下「stop」命令真杀引擎，否则「关闭引擎」只会关掉界面。
                Intent stop = new Intent(MainActivity.this, DshService.class);
                stop.setAction("stop");
                startService(stop);
                stopService(new Intent(MainActivity.this, DshService.class));
                DshRuntime.get().reset();
            }
        });
    }

    /** D4: 插件契约是 {ok, path} / {ok:false, error}。 */
    public String exportConfig() {
        try {
            String exported = exportSettingsDocument();
            if (exported == null || exported.length() == 0) {
                return "{\"ok\":false,\"error\":\"settings.yaml not found\"}";
            }
            return "{\"ok\":true,\"path\":" + JSONObject.quote(exported) + "}";
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"io\"}";
        }
    }

    /**
     * D2: 把 profile 的 settings.yaml 复制到选择器白名单允许的目录，返回副本路径。
     * 刻意不暴露 .dsh 目录本身（那里有 .credentials.yaml）。
     */
    public String exportSettingsDocument() {
        try {
            java.io.File src = new java.io.File(getFilesDir(), "rootfs/root/.dsh/settings.yaml");
            java.io.File dir = new java.io.File("/storage/emulated/0/Documents/dshdata/exports/config");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return "";
            }
            java.io.File dst = new java.io.File(dir, "settings.yaml");
            // 1) 直接读：proot 模式下文件属主就是 app uid
            try {
                copyFile(src, dst);
                if (dst.exists() && dst.length() > 0) {
                    return dst.getAbsolutePath();
                }
            } catch (Throwable direct) {
                DshLog.line("[bridge] direct read failed: " + direct);
            }
            // 2) N4: chroot 模式下文件是 root:600，用 su 复制到共享存储
            if (rootCopy(src, dst)) {
                return dst.getAbsolutePath();
            }
            DshLog.line("[bridge] exportSettingsDocument: no readable source");
            return "";
        } catch (Throwable t) {
            DshLog.throwable("[bridge] exportSettingsDocument", t);
            return "";
        }
    }

    private static String findSu() {
        String[] candidates = {"/system/bin/su", "/system/xbin/su", "/sbin/su",
                "/debug_ramdisk/su", "/su/bin/su", "/product/bin/su"};
        for (String c : candidates) {
            if (new java.io.File(c).exists()) {
                return c;
            }
        }
        return "su";
    }

    /** N4: 以 root 读取 chroot 内 root:600 的文件并写到目标（含 chmod 644）。 */
    private boolean rootCopy(java.io.File src, java.io.File dst) {
        try {
            java.io.File parent = dst.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            String cmd = "cp '" + src.getAbsolutePath() + "' '" + dst.getAbsolutePath()
                    + "' && chmod 644 '" + dst.getAbsolutePath() + "'";
            Process p = new ProcessBuilder(findSu(), "-c", cmd)
                    .redirectErrorStream(true).start();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
            p.waitFor();
            DshLog.line("[bridge] rootCopy exit=" + p.exitValue() + " " + sb.toString().trim());
            return dst.exists() && dst.length() > 0;
        } catch (Throwable t) {
            DshLog.throwable("[bridge] rootCopy", t);
            return false;
        }
    }

    /** D3/N1: 无参导入。默认与导出同目录（“导出→改→导入”闭环），并兼容 imports/。 */
    public String importConfig() {
        try {
            java.io.File src = new java.io.File(
                    "/storage/emulated/0/Documents/dshdata/exports/config/settings.yaml");
            if (!src.exists()) {
                src = new java.io.File(
                        "/storage/emulated/0/Documents/dshdata/imports/config/settings.yaml");
            }
            if (!src.exists()) {
                return "{\"ok\":false,\"error\":\"no import file\"}";
            }
            java.io.File dst = new java.io.File(getFilesDir(), "rootfs/root/.dsh/settings.yaml");
            if (dst.exists()) {
                java.io.File backup = new java.io.File(dst.getAbsolutePath() + ".import-backup");
                try {
                    copyFile(dst, backup);
                } catch (Throwable t) {
                    rootCopy(dst, backup);
                }
            }
            // 写回：chroot 模式下目标文件是 root:600，直接写会失败 → 用 su
            try {
                copyFile(src, dst);
                return "{\"ok\":true}";
            } catch (Throwable direct) {
                DshLog.line("[bridge] direct write failed: " + direct);
                if (rootCopy(src, dst)) {
                    return "{\"ok\":true}";
                }
                return "{\"ok\":false,\"error\":\"write denied\"}";
            }
        } catch (Throwable t) {
            DshLog.throwable("[bridge] importConfig", t);
            return "{\"ok\":false,\"error\":\"io\"}";
        }
    }

    private static void copyFile(java.io.File src, java.io.File dst) throws java.io.IOException {
        java.io.File parent = dst.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    public boolean setOverlayEnabled(boolean enabled) {
        if (!enabled) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (!Settings.canDrawOverlays(this)) {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Throwable ignored) {
                }
                return false;
            }
        }
        return true;
    }

    /**
     * 无障碍通道状态（2026-10-15 改为真实查询）。
     * <p>
     * 旧实现是写死的 {@code {"enabled":false}}，从没真正检查过——所以不管用户
     * 有没有开启，界面永远显示「未开启」，而且当时根本没有服务可开（见
     * {@link DshAccessibilityService} 的说明）。
     * <p>
     * 字段对齐插件 readA11y 的期望：{@code enabled / hint / restrictedSettingsApplies}。
     * 「受限设置」是 Android 13+ 对侧载应用的限制（不能自开无障碍），
     * 所以这里按 SDK 版本如实汇报。
     */
    public String a11yStatusJson() {
        try {
            // 三条正交证据，互不污染（实测教训，2026-10-16）：
            //   live        —— 本进程此刻真的握着服务实例（能执行动作的唯一硬证据）；
            //   systemOn    —— 系统设置里用户确实勾着本服务（用户意图 / 事实镜像）；
            //   heartbeat   —— 上次服务连接的时间戳（诊断用，能区分「刚被重启」与「真没开」）。
            //
            // ⚠️ 为什么不能只看 live：ColorOS 以 o-stop(40) 反复 force-stop 本应用
            //（dumpsys activity exit-info 连续 4 条同一死因），进程重启后系统**不会**立刻
            // 重发 onServiceConnected，live 遂为 false，而系统侧其实一切正常
            //（dumpsys accessibility 的 Bound/Enabled 段都列着本服务）。
            // 此时报「未开启」是撒谎 → 用户每次开 App 都得去重勾一次 = 「老是掉」。
            final boolean live = DshAccessibilityService.isConnected();
            final boolean systemOn = DshAccessibilityService.systemEnabled(this);
            final long hb = DshAccessibilityService.heartbeat(this);
            final boolean enabled = live || systemOn;
            final boolean restricted = Build.VERSION.SDK_INT >= 33;
            // live 时刷心跳，让诊断时间戳反映最近一次真实连接。
            DshAccessibilityService.touch(this);

            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("enabled", enabled);
            o.put("label", "DSH 设备控制");
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("restrictedSettingsApplies", restricted);
            // 附加证据（插件目前只读 enabled/hint/restrictedSettingsApplies，多余的字段安全）
            o.put("live", live);
            o.put("systemEnabled", systemOn);
            o.put("heartbeat", hb);

            String hint;
            if (live) {
                hint = "无障碍服务已就绪：可以读取屏幕内容并执行点击、滑动、输入。";
            } else if (systemOn) {
                // 系统里勾着、系统也已绑定，但本进程尚未收到回调：如实说明，能自愈就不再打扰用户。
                hint = "系统里已开启（服务已绑定）。本进程刚被重启、通道还没接上，"
                        + "通常会自行恢复；若手机控制仍无响应，可回到这里刷新或重新打开应用。";
            } else {
                hint = "未开启：到 系统设置 → 无障碍 → 已下载的服务 里开启「DSH 设备控制」。"
                        + (restricted ? "（Android 13+ 可能还需要在应用详情页允许「受限设置」）" : "");
            }
            o.put("hint", hint);
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"enabled\":false,\"label\":\"\",\"restrictedSettingsApplies\":false}";
        }
    }

    public void openA11ySettings() {
        try {
            // 优先直达本应用的无障碍详情页（存在时），用户不用在长列表里翻找。
            try {
                Intent direct = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                direct.putExtra(":settings:fragment_args_key",
                        getPackageName() + "/" + DshAccessibilityService.class.getName());
                direct.putExtra(":settings:show_fragment_args", "");
                direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(direct);
                return;
            } catch (Throwable ignored) {
            }
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 虚拟副屏状态（2026-10-15 改为真实查询）。
     * <p>
     * 旧实现是写死的 {@code {"ok":true,"available":false,"reason":"unsupported"}}——
     * 但本机其实一直有一块真实的虚拟屏（agent_mobile_use 模块的 AgentVirtualDisplay，
     * vd 那套 tree/tap/type 就在上面跑）。因为壳汇报"不支持"，插件面板永远显示不可用。
     * <p>
     * 现在改为查询 vd_server 的 HTTP 接口（127.0.0.1:3070/api/status），
     * 把它的 status/display_id 映射成插件期望的四态：
     * <ul>
     *   <li>{@code active}：虚拟屏在跑且有目标应用（mode=foreground/background 且 display_id &gt;= 0）</li>
     *   <li>{@code ready}：虚拟屏在跑但未定向（idle）</li>
     *   <li>{@code disabled}：服务在但虚拟屏已注销（stopped）</li>
     *   <li>{@code blocked}：读不到（服务不在/超时）——如实报不可读，不冒充可用</li>
     * </ul>
     * 查询走本地回环、超时 800ms，绝不阻塞 UI 线程（由调用方决定线程）。
     */
    /** 虚拟屏状态缓存（后台线程写、桥方法/主线程读）。 */
    private volatile String vdisplayCacheJson = null;
    private volatile boolean vdisplayProbing = false;

    /**
     * 触发一次后台探测并返回<b>最近一次</b>的结果。
     *
     * <p>⚠️ 2026-10-15 修正：{@code vdisplayStatus} 是 {@code @JavascriptInterface} 桥方法，
     * 它在 WebView 的主线程上执行，而上一版直接在这里发 HTTP 探测 3070 ——
     * Android 抛 {@code NetworkOnMainThreadException}，被 catch 吞掉后恒返回 blocked。
     * 也就是说「虚拟屏状态」此前从未真正读到过。现在探测放后台线程，
     * 桥方法只读缓存；首帧未就绪时如实回 probing（而不是假装 blocked）。
     */
    private String vdisplayStatusCached() {
        if (!vdisplayProbing) {
            vdisplayProbing = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        vdisplayCacheJson = buildVdisplayStatusJson();
                    } finally {
                        vdisplayProbing = false;
                    }
                }
            }, "dsh-vdisplay-probe");
            t.setDaemon(true);
            t.start();
        }
        String cached = vdisplayCacheJson;
        if (cached != null) {
            return cached;
        }
        return "{\"ok\":false,\"state\":\"blocked\",\"code\":\"vdisplay-status-probing\","
                + "\"guidance\":\"正在读取虚拟屏状态…\",\"displayId\":-1,\"available\":false}";
    }

    /**
     * 桥方法入口（{@code @JavascriptInterface} 在主线程调用，因此只读缓存）。
     * 首帧会触发一次后台探测并临时返回 probing 态。
     */
    public String vdisplayStatusJson() {
        return vdisplayStatusCached();
    }

    /** 实际的探测与 JSON 构造（只在后台线程调用）。 */
    private String buildVdisplayStatusJson() {
        try {
            JSONObject o = new JSONObject();
            String body = httpGetLocal(3070, "/api/status", 800);
            if (body == null || body.length() == 0) {
                // 读不到：如实报 blocked，不冒充可用（与插件「不用安全默认值冒充事实」同纪律）
                o.put("ok", false);
                o.put("state", "blocked");
                o.put("code", "vdisplay-status-unavailable");
                o.put("guidance", "虚拟屏服务（127.0.0.1:3070）无响应。"
                        + "本机的虚拟屏由 agent_mobile_use 模块提供；"
                        + "若该模块未安装或未启动，手机控制不可用。");
                o.put("displayId", -1);
                o.put("available", false);
                return o.toString();
            }
            JSONObject r = new JSONObject(body);
            String status = r.optString("status", "stopped");
            int displayId = r.optInt("display_id", -1);
            String mode = r.optString("mode", "idle");
            String state;
            String code;
            String guidance;
            if ("running".equals(status) && displayId >= 0) {
                if ("idle".equals(mode)) {
                    state = "ready";
                    code = "";
                    guidance = "虚拟屏就绪（Display " + displayId + "）。定向启动一个应用后即可操作。";
                } else {
                    state = "active";
                    code = "";
                    guidance = "虚拟屏运行中（Display " + displayId + "，mode=" + mode + "）。";
                }
            } else if ("running".equals(status)) {
                state = "disabled";
                code = "vdisplay-no-display";
                guidance = "服务在运行但虚拟屏未创建。";
            } else {
                state = "disabled";
                code = "vdisplay-stopped";
                guidance = "虚拟屏已注销（stopped）——在「手机控制」里点启动即可。";
            }
            o.put("ok", true);
            o.put("state", state);
            o.put("code", code);
            o.put("guidance", guidance);
            o.put("displayId", displayId);
            o.put("available", !"blocked".equals(state));
            o.put("width", r.optInt("width", 0));
            o.put("height", r.optInt("height", 0));
            o.put("dpi", r.optInt("dpi", 0));
            return o.toString();
        } catch (Throwable t) {
            DshLog.throwable("[vdisplay] status", t);
            return "{\"ok\":false,\"state\":\"blocked\",\"code\":\"vdisplay-status-unavailable\","
                    + "\"guidance\":\"虚拟屏状态读取异常。\",\"displayId\":-1,\"available\":false}";
        }
    }

    /**
     * 极简本地 HTTP GET（只用于查询本机回环服务，如 vd_server 的 3070）。
     * 不使用外部依赖；超时上限由调用方给出，避免卡住调用线程。
     */
    private static String httpGetLocal(int port, String path, int timeoutMs) {
        java.net.HttpURLConnection c = null;
        try {
            java.net.URL u = new java.net.URL("http://127.0.0.1:" + port + path);
            c = (java.net.HttpURLConnection) u.openConnection(java.net.Proxy.NO_PROXY);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            if (code != 200) {
                return null;
            }
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // WebView 标配回调：下载 / 文件上传 / 生命周期
    // ------------------------------------------------------------------

    /**
     * 判断 URL 是否可交给系统 DownloadManager 处理。
     *
     * <p><b>为什么需要它</b>（2026-10-19 修复）：原先本方法直接
     * {@code new DownloadManager.Request(Uri.parse(url))}，<b>从不校验 scheme</b>。
     * Web 端改成 {@code <a download href="blob:…">} 触发导出后，{@code onDownloadStart}
     * 把 blob URL 直送 DownloadManager → 构造 Request 时抛
     * {@code IllegalArgumentException: Can only download HTTP/HTTPS URIs}。
     * 该异常被本方法末尾的 {@code catch (Throwable)} 吞掉、只留一行日志，
     * 而"已保存到 下载/"的 Toast 注册在异常点<b>之后</b>，用户因此看不到任何失败提示。
     * 设备日志实证：{@code 17:28:03} 与 {@code 20:01:45} 两次。
     *
     * <p>DownloadManager 只接受 http/https；blob: 由 JS 侧经
     * {@code dshBlobDownload} 桥转 base64 落盘，其余 scheme 一律拒绝并提示。
     */
    private static boolean isDownloadableScheme(String url) {
        if (url == null || url.length() == 0) return false;
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    /** 统一的"下载失败"用户可见提示（原先失败是静默的）。 */
    private void toastDownloadFailed(String reason) {
        try {
            Toast.makeText(MainActivity.this, reason, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
    }

    private void startDownload(String url, String contentDisposition, String mimetype) {
        // P0: 非 http/https 绝不能进 DownloadManager（会抛异常且用户无感知）。
        if (!isDownloadableScheme(url)) {
            String scheme = url == null ? "(null)" : (url.indexOf(':') > 0
                    ? url.substring(0, url.indexOf(':')) : "(none)");
            DshLog.line("[webview] download refused, unsupported scheme=" + scheme
                    + " url=" + (url == null ? "null" : url.substring(0, Math.min(80, url.length()))));
            toastDownloadFailed("该下载类型暂不支持（" + scheme + "）");
            return;
        }
        try {
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            if (mimetype != null && mimetype.length() > 0) {
                req.setMimeType(mimetype);
            }
            final String name = URLUtil.guessFileName(url, contentDisposition, mimetype);
            req.setTitle(name);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            String cookie = CookieManager.getInstance().getCookie(url);
            if (cookie != null) {
                req.addRequestHeader("Cookie", cookie);
            }
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (dm != null) {
                // P1: 优先不弹通知；但 VISIBILITY_HIDDEN(2) 在部分 ROM 上会抛
                // SecurityException("Invalid value for visibility: 2") → 回退为可见
                try {
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN);
                    dm.enqueue(req);
                } catch (Throwable t) {
                    DshLog.line("[webview] hidden visibility rejected (" + t + "), retry visible");
                    DownloadManager.Request req2 = new DownloadManager.Request(Uri.parse(url));
                    if (mimetype != null && mimetype.length() > 0) {
                        req2.setMimeType(mimetype);
                    }
                    req2.setTitle(name);
                    req2.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                    if (cookie != null) {
                        req2.addRequestHeader("Cookie", cookie);
                    }
                    req2.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
                    dm.enqueue(req2);
                }
                DshLog.line("[webview] download enqueued (hidden): " + name);
                registerReceiver(new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        Toast.makeText(MainActivity.this,
                                "已保存到 下载/" + name, Toast.LENGTH_LONG).show();
                        try {
                            unregisterReceiver(this);
                        } catch (Throwable ignored) {
                        }
                    }
                }, new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE));
            }
        } catch (Throwable t) {
            // 原先这里只记日志，用户完全看不到失败（缺陷 2 的"静默"部分）
            DshLog.throwable("[webview] download", t);
            toastDownloadFailed("下载启动失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 文件/图片选择（2026-10-15 重写，修「上传图片勾了照片但输入框没图」）。
     *
     * <p><b>根因</b>：旧实现直接用 {@code params.createIntent()}，它内部是
     * {@code ACTION_GET_CONTENT} + setType(accept)。当 accept 为 {@code image/*}
     * 时系统会打开**图库**，而图库返回的 Intent 数据格式与
     * {@code FileChooserParams.parseResult()} 期望的不一致 → 实测 {@code results=0}
     * （日志：{@code chooser launched} 后紧跟 {@code onActivityResult ... results=0}）。
     * 附件之所以正常，是因为 {@code accept 为通配符时走的是文件管理器，格式对得上。
     *
     * <p><b>修法</b>：不再依赖 createIntent，按 accept 类型显式分流——
     * <ul>
     *   <li>有 accept 且全是 image/ 开头 → {@code ACTION_OPEN_DOCUMENT} + {@code image/*}
     *       （用 OPEN_DOCUMENT 而非 GET_CONTENT：前者返回稳定可读的 content URI，
     *       且 parseResult 能正确解出；这是 Android 官方推荐的文档/媒体选择方式）；</li>
     *   <li>其它 → {@code ACTION_OPEN_DOCUMENT} + {@code 星号斜杠星号}（或原 accept）并且
     *       {@code EXTRA_ALLOW_MULTIPLE} 按 mode 设置。</li>
     * </ul>
     * 两条都加 {@code CATEGORY_OPENABLE}——保证返回的是「可打开的文件」而不是
     * 目录或不可读条目（这正是图库 URI 被 parseResult 丢弃的常见原因之一）。
     */
    private boolean showFileChooser(ValueCallback<Uri[]> callback,
                                    WebChromeClient.FileChooserParams params) {
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
        }
        filePathCallback = callback;
        try {
            String[] accept = null;
            try {
                accept = params.getAcceptTypes();
            } catch (Throwable ignored) {
            }
            boolean imageOnly = false;
            StringBuilder mime = new StringBuilder();
            if (accept != null && accept.length > 0) {
                boolean allImage = true;
                for (String a : accept) {
                    if (a == null || a.length() == 0) {
                        continue;
                    }
                    if (mime.length() > 0) {
                        mime.append(',');
                    }
                    mime.append(a);
                    if (!a.startsWith("image/")) {
                        allImage = false;
                    }
                }
                imageOnly = allImage && mime.length() > 0;
            }

            // 选择器 Intent：优先官方 SDK 的 createIntent()，失败/无结果再退回自建 Intent。
            //
            // 2026-10-15 二次修正（真机对比）：
            //   · 自建 ACTION_OPEN_DOCUMENT 在 PJE110(Android 15) 上 results=1（可用），
            //     但在 PLR110(Android 16) 上 imageOnly/附件都 results=0；
            //   · 说明"哪一种 Intent 对"依 ROM 而定，写死单一形态必然在其中一台失败。
            //   因此改为【双形态】：先用 WebView 给的 createIntent()（它按 accept 生成
            //   GET_CONTENT，是 Google 推荐、兼容性最好的形态），把自建形态作为兜底路径保留。
            //
            // 关键增益：createIntent() 会自动带上 setType(accept)，且它是各 ROM 测过最多的路径。
            Intent i = null;
            try {
                i = params.createIntent();
            } catch (Throwable t) {
                DshLog.throwable("[webview] createIntent", t);
            }
            if (i == null) {
                i = new Intent(Intent.ACTION_GET_CONTENT);
            }
            // 统一加固：只要结果可读 + 只返回可打开项
            try {
                i.addCategory(Intent.CATEGORY_OPENABLE);
            } catch (Throwable ignored) {
            }
            if (mime.length() > 0 && (i.getType() == null || i.getType().isEmpty())) {
                i.setType(imageOnly ? "image/*" : "*/*");
            }
            if (params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);

            DshLog.line("[webview] chooser launched mode=" + params.getMode()
                    + " imageOnly=" + imageOnly + " mime=" + mime
                    + " action=" + i.getAction() + " type=" + i.getType());
            startActivityForResult(i, RC_FILE_CHOOSER);

            // 兜底：回调永久悬空会导致后续点击全部失效
            final ValueCallback<Uri[]> pending = callback;
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (filePathCallback == pending) {
                        DshLog.line("[webview] fileChooser timeout -> released");
                        filePathCallback.onReceiveValue(null);
                        filePathCallback = null;
                    }
                }
            }, 120000);
            return true;
        } catch (Throwable t) {
            DshLog.throwable("[webview] fileChooser", t);
            filePathCallback = null;
            return false;
        }
    }


    /**
     * 文件选择结果提取（2026-10-15 三修）—— chooser-diag 日志揭示的真实根因：
     *
     * <pre>
     * 图片（results=0）: diag: action=null data=null clip=2 items flags=0x41
     * 附件（results=1）: diag: action=null data=content://... clip=null
     * </pre>
     *
     * 即：{@code mime=image/*} 时 Android 13+ 打开的是<b>系统照片选择器</b>（photo picker），
     * 它把结果放在 <b>ClipData</b>（{@code data=null}）；而本机 WebView 的
     * {@code FileChooserParams.parseResult()} 对这种形态<b>返回 null</b> ——
     * 这就是"勾了照片输入框却没图"的直接原因。{@code mime} 为通配符时走 DocumentsUI，
     * 结果在 {@code data} 里，所以附件一直是好的。
     *
     * <p>解析三层兜底：① parseResult（官方路径）→ ② data.getData() →
     * ③ ClipData 逐项取 {@code getUri()}（为空再试 {@code getIntent().getData()}，
     * 有些选择器把结果包在 Item 的 intent 里）。
     */
    private static Uri[] extractFileChooserResults(int resultCode, Intent data) {
        Uri[] r = null;
        try {
            r = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
        } catch (Throwable t) {
            DshLog.throwable("[webview] parseResult", t);
        }
        if (r != null && r.length > 0) {
            return r;
        }
        if (data == null) {
            return null;
        }
        java.util.ArrayList<Uri> out = new java.util.ArrayList<>();
        if (data.getData() != null) {
            out.add(data.getData());
        }
        android.content.ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                android.content.ClipData.Item item = clip.getItemAt(i);
                if (item == null) {
                    continue;
                }
                Uri u = item.getUri();
                if (u == null && item.getIntent() != null) {
                    u = item.getIntent().getData();
                }
                if (u != null) {
                    out.add(u);
                }
            }
        }
        if (out.isEmpty()) {
            return null;
        }
        return out.toArray(new Uri[0]);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == RC_FILE_CHOOSER && filePathCallback != null) {
            Uri[] results = extractFileChooserResults(resultCode, data);
            DshLog.line("[webview] onActivityResult rc=" + resultCode
                    + " data=" + (data != null) + " results=" + (results != null ? results.length : 0));
            // 诊断（2026-10-15）：无 root 那台（PLR110/Android 16）在选择器里选中文件后
            // 仍返回 results=0，而同样的代码在 PJE110 上 results=1。为了不再猜，
            // 把 Intent 的真实内容记下来——看它到底把结果放在哪个字段：
            //   · getData()      —— 单选（ACTION_OPEN_DOCUMENT 的常规形式）
            //   · getClipData()  —— 多选
            //   · EXTRA_OUTPUT   —— 部分厂商相机/图库用这个回传
            // 只记录，不改变行为（parseResult 的结果照旧）。
            try {
                if (data == null) {
                    DshLog.line("[webview] chooser-diag: data=null");
                } else {
                    StringBuilder sb = new StringBuilder();
                    sb.append("chooser-diag: action=").append(data.getAction());
                    sb.append(" data=").append(data.getData());
                    sb.append(" clip=").append(data.getClipData() == null ? "null"
                            : (data.getClipData().getItemCount() + " items"));
                    sb.append(" flags=0x").append(Integer.toHexString(data.getFlags()));
                    java.util.Set<String> keys = data.getExtras() == null
                            ? java.util.Collections.<String>emptySet() : data.getExtras().keySet();
                    sb.append(" extras=").append(keys);
                    sb.append(" type=").append(data.getType());
                    DshLog.line("[webview] " + sb);
                }
            } catch (Throwable t) {
                DshLog.throwable("[webview] chooser-diag", t);
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        DshLog.line("[activity] onNewIntent action=" + (intent != null ? intent.getAction() : null));
        // singleTask 下，选择器若被调度回本 task，结果从这里回来（而非 onActivityResult）
        if (filePathCallback != null) {
            Uri[] results = extractFileChooserResults(Activity.RESULT_OK, intent);
            DshLog.line("[webview] chooser result via onNewIntent results="
                    + (results != null ? results.length : 0));
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
        if (browserView != null) {
            browserView.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.onPause();
        }
        if (browserView != null) {
            browserView.onPause();
        }
        super.onPause();
    }

    /**
     * 回前台：虚拟屏浮窗让位（照官方 MainActivity.onStart → {@code vdisplayFloat.hide()}）。
     *
     * <p>2026-10-16 补上。此前本壳根本没有 onStart/onStop 覆写，用户勾了「虚拟屏浮窗
     * （退后台自动显示）」后<b>没有任何时机显示</b>——插件文案承诺的行为从未实现，
     * 这就是「勾了也没显示」的第二个根因（第一个是虚拟屏处于 stopped 时 fail-closed）。
     */
    @Override
    protected void onStart() {
        super.onStart();
        try {
            DshVdisplayFloat.requestHide(this);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 退后台：按开关显示虚拟屏只读浮窗
     *（照官方 MainActivity.onStop → {@code vdisplayFloat.show()}，前置条件同样是「开关已开」）。
     *
     * <p>fail-closed 语义保持在服务内：开关关闭、无悬浮窗权限、无虚拟屏时不显示，
     * 不抛错、不假装显示。
     */
    @Override
    protected void onStop() {
        try {
            SharedPreferences prefs = getSharedPreferences("dsh-shell", MODE_PRIVATE);
            if (prefs.getBoolean("vdisplayFloat", false)) {
                DshVdisplayFloat.requestShow(this);
            } else {
                DshVdisplayFloat.requestHide(this);
            }
        } catch (Throwable ignored) {
        }
        super.onStop();
    }

    /** P0-2: 引导加入电池优化白名单，降低被 ColorOS 等 ROM 后台回收的概率。 */
    private void requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        try {
            SharedPreferences prefs = getSharedPreferences("dsh-shell", MODE_PRIVATE);
            if (prefs.getBoolean("askedBattery", false)) {
                return;
            }
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                return;
            }
            prefs.edit().putBoolean("askedBattery", true).apply();
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            DshLog.line("[power] request ignore battery failed: " + t);
        }
    }

    /** 读取 assets 下的文本文件。 */
    private String loadAsset(String name) {
        java.io.InputStream in = null;
        try {
            in = getAssets().open(name);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            DshLog.throwable("[inject] loadAsset " + name, t);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }
}
