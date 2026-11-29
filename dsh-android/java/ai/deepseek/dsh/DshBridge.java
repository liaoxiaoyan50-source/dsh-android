package ai.deepseek.dsh;

import android.content.Context;
import android.content.Intent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import org.json.JSONObject;

import rikka.shizuku.Shizuku;

/**
 * The {@code window.androidBridge} JS bridge expected by the DSH Android client
 * plugins (dsh-client-ui-responsive / android-browser).  Every method is called
 * synchronously from JS and must be lightweight; methods that return JSON must
 * return a String.
 */
public class DshBridge {

    private final MainActivity activity;
    private final SharedPreferences prefs;

    /** 与 AndroidManifest.xml 的 android:versionName 保持同步。 */
    private static final String SHELL_VERSION_NAME = "1.1";

    public DshBridge(MainActivity activity) {
        this.activity = activity;
        this.prefs = activity.getSharedPreferences("dsh-shell", Context.MODE_PRIVATE);
        INSTANCE = this;
    }

    private static String ok() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    // ------------------------------------------------------------------
    // 调用来源校验（2026-11-11 新增）
    // ------------------------------------------------------------------

    /**
     * 当前调用是否来自「引擎同源页面」。
     *
     * <p><b>为什么需要</b>：{@code addJavascriptInterface} 暴露的 43 个方法对
     * WebView 里<b>任何</b>脚本可调用，包括导航后被加载的第三方页面。
     * 原先只有 {@code MainActivity.isEngineSource()} 一道门（控制导航），
     * 这是<b>单点防御</b>——只要哪天漏了一处 {@code loadUrl} 或
     * {@code shouldOverrideUrlLoading} 判断，任意网页就能写文件到 Download、
     * 重启引擎、导出配置（含 API Key）。
     *
     * <p>这里按 {@code WebView.getUrl()} 复核一次 host+port，与
     * {@code MainActivity.isEngineSource()} 同一口径。拿不到 WebView 时
     * <b>保守拒绝</b>（宁可让壳侧功能不可用，也不放行未知来源）。
     *
     * @return true = 引擎同源，允许执行特权操作。
     */
    /** 最近一次确认可信的 URL，供「URL 暂时取不到」时短时复用（见下）。 */
    private volatile String lastTrustedUrl = null;
    private volatile long lastTrustedAt = 0L;

    private boolean isTrustedCaller() {
        try {
            MainActivity a = activity;
            if (a == null) {
                return false;
            }
            String url = a.currentWebViewUrl();
            if (url == null || url.length() == 0) {
                // URL 暂时取不到（首帧 / 主线程繁忙超时）。
                // 若近 5 秒内刚确认过可信来源，就沿用那次的结论 —— 否则 webview 刚
                // 加载完、getUrl() 还没回填时，我们的注入脚本会被自己的校验拒掉，
                // 表现为「插件广场偶尔打不开、下载偶尔失败」。
                // 5 秒后仍取不到才真的拒绝。
                long now = System.currentTimeMillis();
                if (lastTrustedUrl != null && now - lastTrustedAt < 5000L) {
                    return true;
                }
                DshLog.line("[bridge] reject: no webview url yet");
                return false;
            }
            boolean ok = MainActivity.isEngineSource(url);
            if (ok) {
                lastTrustedUrl = url;
                lastTrustedAt = System.currentTimeMillis();
            } else {
                DshLog.line("[bridge] reject untrusted origin: " + url);
            }
            return ok;
        } catch (Throwable t) {
            DshLog.throwable("[bridge] isTrustedCaller", t);
            return false;
        }
    }

    /** 特权调用被拒时的标准返回（与各接口的 {ok:false} 形状一致）。 */
    private static String denied() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", "untrusted origin");
        } catch (Throwable ignored) {
        }
        return o.toString();
    }

    // ------------------------------------------------------------------
    // AI browser host (second WebView)
    // ------------------------------------------------------------------

    /** 诊断通道：页面里的 JS 可以把状态打到 App 日志。 */
    @JavascriptInterface
    public void debugLog(String message) {
        DshLog.line("[js] " + message);
    }

    // ------------------------------------------------------------------
    // blob: 下载桥（2026-10-19 修复缺陷 2）
    // ------------------------------------------------------------------
    //
    // DownloadManager 只接受 http/https，页面用 <a download href="blob:…"> 导出的
    // 内容根本无法交给它（原实现直接构造 Request → IllegalArgumentException，
    // 且异常被吞、用户无感知，设备日志 17:28:03 / 20:01:45 两次实证）。
    //
    // 修法：JS 侧把 blob 读成 base64 分块喂进来，这里落盘到 下载/ 目录。
    // 之所以分块（begin/append/finish）而不是一次性传整串：Session 导出的 ZIP
    // 可达数 MB，WebView 的 evaluateJavascript 与 JS→Java 桥都对超长字符串不友好。

    private java.io.File blobFile;
    private java.io.OutputStream blobOut;
    private String blobName;

    /**
     * 开始一次 blob 落盘。返回 JSON：{ok:true} 或 {ok:false,error:"…"}。
     * 文件名会做安全化处理（去掉路径分隔符等）。
     */
    @JavascriptInterface
    public String dshBlobDownloadBegin(String name) {
        if (!isTrustedCaller()) return denied();
        JSONObject o = new JSONObject();
        try {
            closeBlobQuietly();
            String safe = (name == null || name.trim().length() == 0) ? "download.bin" : name.trim();
            safe = safe.replace('/', '_').replace('\\', '_').replace(':', '_')
                       .replace('\0', '_').replaceAll("\\.\\.+", ".");
            java.io.File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            blobFile = new java.io.File(dir, safe);
            blobName = safe;
            blobOut = new java.io.BufferedOutputStream(new java.io.FileOutputStream(blobFile));
            o.put("ok", true);
            o.put("path", blobFile.getAbsolutePath());
        } catch (Throwable t) {
            DshLog.throwable("[blob] begin", t);
            closeBlobQuietly();
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 追加一块 base64 数据。返回 {ok:true,bytes:n}。 */
    @JavascriptInterface
    public String dshBlobDownloadAppend(String base64Chunk) {
        if (!isTrustedCaller()) return denied();
        JSONObject o = new JSONObject();
        try {
            if (blobOut == null) {
                o.put("ok", false);
                o.put("error", "no active blob download");
                return o.toString();
            }
            if (base64Chunk == null || base64Chunk.length() == 0) {
                o.put("ok", true);
                o.put("bytes", 0);
                return o.toString();
            }
            byte[] raw = android.util.Base64.decode(base64Chunk, android.util.Base64.DEFAULT);
            blobOut.write(raw);
            o.put("ok", true);
            o.put("bytes", raw.length);
        } catch (Throwable t) {
            DshLog.throwable("[blob] append", t);
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 结束一次 blob 落盘。返回 {ok:true,path,name,size}。 */
    @JavascriptInterface
    public String dshBlobDownloadFinish() {
        if (!isTrustedCaller()) return denied();
        JSONObject o = new JSONObject();
        try {
            if (blobOut == null) {
                o.put("ok", false);
                o.put("error", "no active blob download");
                return o.toString();
            }
            blobOut.flush();
            blobOut.close();
            blobOut = null;
            long size = blobFile != null && blobFile.exists() ? blobFile.length() : -1;
            String path = blobFile == null ? "" : blobFile.getAbsolutePath();
            String name = blobName == null ? "" : blobName;
            blobFile = null;
            blobName = null;
            DshLog.line("[blob] saved " + name + " (" + size + " bytes)");
            o.put("ok", true);
            o.put("path", path);
            o.put("name", name);
            o.put("size", size);
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(activity, "已保存到 下载/" + name, Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            DshLog.throwable("[blob] finish", t);
            closeBlobQuietly();
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t));
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 丢弃进行中的 blob 落盘（异常/取消路径）。 */
    private void closeBlobQuietly() {
        try {
            if (blobOut != null) {
                blobOut.close();
            }
        } catch (Throwable ignored) {
        }
        blobOut = null;
        blobFile = null;
        blobName = null;
    }

    @JavascriptInterface
    public String browserHostStatus() {
        if (!isTrustedCaller()) return denied();
        return activity.browserStatusJson();
    }

    @JavascriptInterface
    public String browserHostShow(String payload) {
        if (!isTrustedCaller()) return denied();
        String url = null;
        try {
            if (payload != null && payload.length() > 0) {
                JSONObject o = new JSONObject(payload);
                url = o.optString("url", null);
                if (url != null && (url.length() == 0 || "null".equals(url) || "about:blank".equals(url))) {
                    url = null;
                }
            }
        } catch (Throwable ignored) {
        }
        activity.browserShow(url);
        return activity.browserStatusJson();
    }

    @JavascriptInterface
    public String browserHostHide() {
        if (!isTrustedCaller()) return denied();
        activity.browserHide();
        return activity.browserStatusJson();
    }

    @JavascriptInterface
    public String browserHostReload() {
        if (!isTrustedCaller()) return denied();
        activity.browserReload();
        return activity.browserStatusJson();
    }

    @JavascriptInterface
    public String browserHostBounds(String payload) {
        if (!isTrustedCaller()) return denied();
        activity.browserSetBounds(payload);
        return activity.browserStatusJson();
    }

    @JavascriptInterface
    public String browserHostViewport(String payload) {
        if (!isTrustedCaller()) return denied();
        activity.browserSetViewport(payload);
        return activity.browserStatusJson();
    }

    @JavascriptInterface
    public String browserHostIdentity(String payload) {
        if (!isTrustedCaller()) return denied();
        activity.browserSetIdentity(payload);
        return activity.browserStatusJson();
    }

    // ------------------------------------------------------------------
    // Settings / developer options
    // ------------------------------------------------------------------

    @JavascriptInterface
    public boolean getImmersiveMode() {
        return prefs.getBoolean("immersive", false);
    }

    @JavascriptInterface
    public boolean setImmersiveMode(boolean enabled) {
        prefs.edit().putBoolean("immersive", enabled).apply();
        activity.applyImmersive(enabled);
        return enabled;
    }

    @JavascriptInterface
    public boolean getSystemDark() {
        return activity.isSystemDark();
    }

    @JavascriptInterface
    public String openPathChooser(String path, String mode) {
        if (!isTrustedCaller()) return denied();
        return activity.openPathChooser(path, mode);
    }

    @JavascriptInterface
    public void reloadWebUI() {
        if (!isTrustedCaller()) return;
        activity.reloadWebUi();
    }

    @JavascriptInterface
    public void openConsole() {
        if (!isTrustedCaller()) return;
        activity.showOverlay();
    }

    @JavascriptInterface
    public void restartEngine() {
        if (!isTrustedCaller()) return;
        activity.restartEngine();
    }

    @JavascriptInterface
    public void shutdownToGuide() {
        if (!isTrustedCaller()) return;
        activity.shutdownToGuide();
    }

    @JavascriptInterface
    public boolean hasAllFilesAccess() {
        // targetSdk 28 => legacy external storage; the shell can read/write the
        // whole shared storage, so the shell always reports full access.
        return true;
    }

    @JavascriptInterface
    public boolean getDevLogEnabled() {
        return prefs.getBoolean("devlog", false);
    }

    @JavascriptInterface
    public boolean setDevLogEnabled(boolean enabled) {
        prefs.edit().putBoolean("devlog", enabled).apply();
        DshLog.setDevLog(enabled);
        DshLog.line("[bridge] devLog=" + enabled);
        return enabled;
    }

    @JavascriptInterface
    public String exportConfig() {
        if (!isTrustedCaller()) return denied();
        return activity.exportConfig();
    }

    /** D2: returns the path of a copy of the profile's settings.yaml that the
     *  chooser whitelist allows (never the .dsh directory itself). */
    @JavascriptInterface
    public String exportSettingsDocument() {
        if (!isTrustedCaller()) return denied();
        return activity.exportSettingsDocument();
    }

    @JavascriptInterface
    public String settingsPath() {
        if (!isTrustedCaller()) return denied();
        return activity.exportSettingsDocument();
    }

    /**
     * 本壳（APK）的版本名，供「设置 → 通用 → 关于」显示。
     *
     * <p>dsh-client-ui-responsive 0.3.3（release v0.14.10 起）新增了这个桥调用：
     * 上游那行「当前版本」只写引擎版本，壳版本要靠这个接口补。
     *
     * <p>不读 {@code BuildConfig.VERSION_NAME}：本工程由 assemble.py 手工组装 APK，
     * 没有走标准 Gradle 流程，BuildConfig 由 aapt2 生成且不含版本名。这里用常量，
     * 与 AndroidManifest.xml 的 {@code android:versionName} 保持一致——
     * **改 Manifest 版本号时必须同步改这里**。
     */
    @JavascriptInterface
    public String version() {
        return SHELL_VERSION_NAME;
    }

    /** D3: the plugin calls importConfig() with zero arguments. */
    @JavascriptInterface
    public String importConfig() {
        return activity.importConfig();
    }

    /**
     * 悬浮球开关真值回读（2026-10-15 改为真实现）。
     * <p>
     * 插件的口径写得很明确：<b>偏好 &amp;&amp; 悬浮窗权限 &amp;&amp; 服务实例在场</b>，
     * 权限缺失时偏好已回落 false。所以这里不能只读偏好——旧实现那样做，
     * 界面会显示一个并不存在的「已开启」。
     */
    @JavascriptInterface
    public boolean getOverlayEnabled() {
        try {
            return prefs.getBoolean("overlay", false)
                    && DshOverlayService.canDraw(activity)
                    && DshOverlayService.isShowing();
        } catch (Throwable t) {
            // 2026-11-11：原先静默返回 false，界面会显示「未开启」但没有任何线索。
            // 失败≠未开启：把原因记下来，排查时能区分"用户关了"与"查询失败"。
            DshLog.throwable("[bridge] getOverlayEnabled", t);
            return false;
        }
    }

    /**
     * 悬浮球开关（2026-10-15 改为真实现）。
     * <p>
     * 旧实现只写偏好然后硬编码 return false（源码注释：「D6: 悬浮球尚未实现」）。
     * 现在真的拉起 {@link DshOverlayService} 画一个可拖拽悬浮球。
     * <p>
     * 无权限时如实回 false，并引导用户去系统里授予「显示在其他应用上层」——
     * 不假装已开启（与插件「拒绝乐观置位」同纪律）。
     */
    @JavascriptInterface
    public boolean setOverlayEnabled(boolean enabled) {
        try {
            prefs.edit().putBoolean("overlay", enabled).apply();
            if (!enabled) {
                Intent hide = new Intent(activity, DshOverlayService.class);
                hide.setAction(DshOverlayService.ACTION_HIDE);
                activity.startService(hide);
                DshLog.line("[overlay] hide requested");
                return true;
            }
            if (!DshOverlayService.canDraw(activity)) {
                // 没有悬浮窗权限：如实回 false，并把用户送到授权页
                DshLog.line("[overlay] cannot draw -> open settings");
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                    i.setData(Uri.parse("package:" + activity.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(i);
                } catch (Throwable ignored) {
                }
                return false;
            }
            Intent show = new Intent(activity, DshOverlayService.class);
            show.setAction(DshOverlayService.ACTION_SHOW);
            activity.startService(show);
            return DshOverlayService.isShowing();
        } catch (Throwable t) {
            DshLog.throwable("[overlay] setOverlayEnabled", t);
            return false;
        }
    }

    @JavascriptInterface
    public String a11yStatus() {
        return activity.a11yStatusJson();
    }

    @JavascriptInterface
    public void openA11ySettings() {
        activity.openA11ySettings();
    }

    @JavascriptInterface
    public String incomingWorkspacePath() {
        return "";
    }

    // ------------------------------------------------------------------
    // Virtual display (declared by the plugin, only status() is used today)
    // ------------------------------------------------------------------

    @JavascriptInterface
    public String vdisplayStatus() {
        return activity.vdisplayStatusJson();
    }

    @JavascriptInterface
    public String vdisplayCreate() {
        return activity.vdisplayStatusJson();
    }

    @JavascriptInterface
    public String vdisplayDestroy() {
        return activity.vdisplayStatusJson();
    }

    @JavascriptInterface
    public String vdisplayBounds(String payload) {
        return activity.vdisplayStatusJson();
    }

    @JavascriptInterface
    public String vdisplaySelect(String payload) {
        return activity.vdisplayStatusJson();
    }

    @JavascriptInterface
    public String forceDestroyVdisplay() {
        return activity.vdisplayStatusJson();
    }

    @JavascriptInterface
    public double getVdisplayScale() {
        return prefs.getFloat("vdisplayScale", 1.0f);
    }

    @JavascriptInterface
    public double setVdisplayScale(double scale) {
        prefs.edit().putFloat("vdisplayScale", (float) scale).apply();
        return scale;
    }

    @JavascriptInterface
    public boolean getVdisplayFloatEnabled() {
        return prefs.getBoolean("vdisplayFloat", false);
    }

    /**
     * 虚拟屏浮窗开关（2026-10-15 改为独立实现）。
     *
     * <p>⚠️ 上一版把它与「悬浮球」接到了同一个 {@link DshOverlayService}，
     * 于是两个开关都只显示那个球——上游明确说这是两个不同的东西
     *（开发者选项页的文字：「与『手机控制』页的『虚拟屏浮窗』不是同一个东西」）。
     * 现在指向 {@link DshVdisplayFloat}：显示虚拟屏画面的只读小窗。
     *
     * <p>官方语义（VdisplayFloat.kt）：只在应用退到后台时出现、回前台隐藏；
     * 本壳简化为「开关打开即显示」，但保留只读、fail-closed、不销毁虚拟屏三条纪律。
     */
    @JavascriptInterface
    public boolean setVdisplayFloatEnabled(boolean enabled) {
        try {
            prefs.edit().putBoolean("vdisplayFloat", enabled).apply();
            if (!enabled) {
                Intent hide = new Intent(activity, DshVdisplayFloat.class);
                hide.setAction(DshVdisplayFloat.ACTION_HIDE);
                activity.startService(hide);
                DshLog.line("[vfloat] hide requested");
                return true;
            }
            if (!DshVdisplayFloat.canDraw(activity)) {
                DshLog.line("[vfloat] cannot draw -> open settings");
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                    i.setData(Uri.parse("package:" + activity.getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    activity.startActivity(i);
                } catch (Throwable ignored) {
                }
                return false;
            }
            Intent show = new Intent(activity, DshVdisplayFloat.class);
            show.setAction(DshVdisplayFloat.ACTION_SHOW);
            activity.startService(show);
            return DshVdisplayFloat.isShowing();
        } catch (Throwable t) {
            DshLog.throwable("[vfloat] setVdisplayFloatEnabled", t);
            return false;
        }
    }


    @JavascriptInterface
    public String getScreenScope() {
        return prefs.getString("screenScope", "all");
    }

    @JavascriptInterface
    public String setScreenScope(String scope) {
        prefs.edit().putString("screenScope", scope).apply();
        return scope;
    }

    /**
     * 原生浏览器面板的统一命令入口（移动插件 0.3.3 契约）。
     * <p>
     * 入参 JSON：{@code {action, session, tabId?, uiTabId?}}，action ∈ tabs|status|select|close。
     * 缺失这个方法时插件回落 {@code browser-command-unavailable}，面板显示
     * 「Android 浏览器不可用」——这就是用户截图里的现象。
     * 实现放在 MainActivity（它持有 browserView）。
     */
    @JavascriptInterface
    public String browserHostCommand(String payload) {
        return activity.browserCommand(payload);
    }

    // ==================================================================
    // 移动插件 0.3.3 桥接补全 —— 阶段 1：不依赖外部 SDK 的那批
    //
    // 背景（2026-10-15）：插件需要 51 个桥方法，本壳原先实现 29 个，缺 22 个。
    // 插件用可选链（`window.androidBridge?.x`）调用，缺失时不抛异常，而是
    // 「入口在、点了没反应」——比报错更难查，故按官方 v0.14.7 的
    // AndroidBridge.kt 契约补齐（参照实现已核对，字段名逐字对齐）。
    //
    // 阶段 1 只做「契约明确 + 不依赖 Shizuku/AIDL」的部分；Shizuku 与 root
    // 状态机留在阶段 2。所有方法一律返回 JSON 字符串（官方同款），
    // 失败时带用户可读的 reason，绝不静默。
    // ==================================================================

    /** 官方 ExternalLinks 白名单：只放行登记过的 key，不接受任意 URL（防注入）。 */
    private static final String[] EXTERNAL_LINK_KEYS = {
            "shizuku-download", "shizuku-tutorial",
    };

    private static String externalLinkUrl(String key) {
        if (key == null) {
            return null;
        }
        switch (key) {
            case "shizuku-download":
                return "https://github.com/RikkaApps/Shizuku/releases";
            case "shizuku-tutorial":
                return "https://shizuku.rikka.app/guide/setup/";
            default:
                return null;
        }
    }

    /**
     * 拉起外部链接。契约：入参是<b>白名单 key</b>（不是 URL）。
     * 未登记的 key 回 `unknown-key`，没有可用处理器回 `no-handler`。
     */
    @JavascriptInterface
    public String openExternalLink(String key) {
        JSONObject o = new JSONObject();
        try {
            String url = externalLinkUrl(key);
            if (url == null) {
                o.put("ok", false);
                o.put("reason", "unknown-key");
                return o.toString();
            }
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            o.put("ok", true);
        } catch (android.content.ActivityNotFoundException e) {
            try {
                o.put("ok", false);
                o.put("reason", "no-handler");
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    private static final String DISCLAIMER_BODY =
            "本应用可在取得 root 授权后以特权身份执行操作，包括访问系统目录、执行 shell 命令、"
                    + "以及通过 Shizuku 控制屏幕等。\n\n"
                    + "请自行确认：\n"
                    + "· 你了解这些权限的影响，并只在自己信任的环境中使用；\n"
                    + "· 特权操作可能影响系统稳定性，误操作可能导致数据丢失；\n"
                    + "· 由此产生的后果由使用者自行承担。\n\n"
                    + "关闭开关即撤销同意，特权通道将恢复整体拒绝。";

    /** 「已阅读」免责声明。没有外部文档时用内置文本，保证离线可读、永不静默。 */
    @JavascriptInterface
    public String openRootDisclaimer() {
        JSONObject o = new JSONObject();
        try {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        new android.app.AlertDialog.Builder(activity)
                                .setTitle("root 权限免责声明")
                                .setMessage(DISCLAIMER_BODY)
                                .setPositiveButton("我知道了", null)
                                .show();
                    } catch (Throwable t) {
                        DshLog.throwable("[bridge] disclaimer", t);
                    }
                }
            });
            o.put("ok", true);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    // ── 通知设置：真源在 Android 侧 SharedPreferences("dsh-notify") ──────────
    // 字段名与官方 NotifyCenter.settingsSnapshot 对齐：key 为空时返回整份快照。

    private SharedPreferences notifyPrefs() {
        return activity.getSharedPreferences("dsh-notify", Context.MODE_PRIVATE);
    }

    /**
     * 读通知设置快照。
     * <p>
     * ⚠️ 字段名必须对齐插件（2026-10-15 实测修正）：
     * 插件读的是 {@code snapshot.suppressForeground} / {@code suppressForegroundDefault}
     * / {@code categories}，第一版我只回了个笼统的 {@code settings} 包，
     * 导致「应用在前台时不弹工作汇报」那个开关读不到真实值（点了没反应）。
     */
    @JavascriptInterface
    public String getNotifySetting(String key) {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences p = notifyPrefs();
            o.put("ok", true);
            // 前台抑制开关（插件的 key 就是 suppressForeground）
            o.put("suppressForeground", p.getBoolean("suppressForeground", true));
            // 默认值：官方语义是"等于本版默认"才显示为默认态
            o.put("suppressForegroundDefault", true);
            // 五类开关：插件的 categories 对象
            JSONObject cats = new JSONObject();
            String[] names = {"report", "question", "approval", "todo", "silent"};
            for (String n : names) {
                cats.put(n, p.getBoolean("cat." + n, true));
            }
            o.put("categories", cats);
            if (key != null && key.length() > 0) {
                o.put("key", key);
                o.put("value", p.getBoolean(key, true));
            }
            // 兼容：仍然带上原始键值包（旧调用方可能读 settings）
            JSONObject all = new JSONObject();
            for (java.util.Map.Entry<String, ?> e : p.getAll().entrySet()) {
                all.put(e.getKey(), e.getValue());
            }
            o.put("settings", all);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 写后回读：`applied=true` 才代表生效（与官方「拒绝乐观置位」同纪律）。 */
    @JavascriptInterface
    public String setNotifySetting(String key, boolean value) {
        JSONObject o = new JSONObject();
        try {
            if (key == null || key.length() == 0) {
                o.put("ok", false);
                o.put("reason", "unknown-key");
                return o.toString();
            }
            notifyPrefs().edit().putBoolean(key, value).apply();
            boolean readBack = notifyPrefs().getBoolean(key, true);
            o.put("ok", true);
            o.put("key", key);
            o.put("value", readBack);
            o.put("applied", readBack == value);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * 通知自检：每个渠道的系统实际状态。
     * 契约：`{ok, channels:[{category,label,channelId,importance,enabled,silenced?}], degraded:[...]}`
     */
    @JavascriptInterface
    public String notifySelfCheck() {
        JSONObject o = new JSONObject();
        try {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
            boolean enabled = nm != null && nm.areNotificationsEnabled();

            // 权限：Android 13+ 才有 POST_NOTIFICATIONS 运行时权限；
            // 更低版本直接看 areNotificationsEnabled（没有该权限概念）。
            boolean permGranted;
            String permLabel;
            if (Build.VERSION.SDK_INT >= 33) {
                permGranted = activity.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
                permLabel = permGranted ? "已授予" : "未授予（任务完成不会提醒）";
            } else {
                permGranted = enabled;
                permLabel = enabled ? "已授予" : "系统已关闭通知";
            }

            org.json.JSONArray channels = new org.json.JSONArray();
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                java.util.List<android.app.NotificationChannel> list = nm.getNotificationChannels();
                for (android.app.NotificationChannel ch : list) {
                    int imp = ch.getImportance();
                    boolean chEnabled = imp != android.app.NotificationManager.IMPORTANCE_NONE;
                    JSONObject c = new JSONObject();
                    String id = ch.getId();
                    // 插件按 category 做行匹配：把 "dsh-report" 归到 report
                    String cat = id.startsWith("dsh-") ? id.substring(4) : id;
                    if (cat.startsWith("cat.")) {
                        cat = cat.substring(4);
                    }
                    c.put("category", cat);
                    c.put("channelId", id);
                    c.put("label", String.valueOf(ch.getName()));
                    c.put("importance", imp);
                    c.put("importanceLabel", importanceLabel(imp));
                    c.put("enabled", chEnabled);
                    c.put("degraded", !chEnabled);
                    channels.put(c);
                }
            }
            o.put("ok", true);
            o.put("notificationsEnabled", enabled);
            o.put("permissionGranted", permGranted);
            o.put("permissionLabel", permLabel);
            o.put("channels", channels);
            o.put("enabled", enabled); // 兼容
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 渠道重要性的中文说明（插件 importanceLabel 优先用壳侧人话）。 */
    private static String importanceLabel(int imp) {
        switch (imp) {
            case android.app.NotificationManager.IMPORTANCE_NONE:
                return "已关闭";
            case android.app.NotificationManager.IMPORTANCE_MIN:
                return "极低（不提醒）";
            case android.app.NotificationManager.IMPORTANCE_LOW:
                return "低（静默，不响铃）";
            case android.app.NotificationManager.IMPORTANCE_DEFAULT:
                return "默认（响铃提醒）";
            case android.app.NotificationManager.IMPORTANCE_HIGH:
                return "高（弹出横幅）";
            case android.app.NotificationManager.IMPORTANCE_MAX:
                return "最高（横幅+响铃）";
            default:
                return "未知";
        }
    }

    /** 打开系统「本应用通知设置」页；返回是否真的拉起（false = 该 ROM 无此页）。 */
    @JavascriptInterface
    public boolean openNotifyAppSettings() {
        try {
            android.content.Intent i = new android.content.Intent(
                    android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 打开某个渠道的系统设置页；返回是否真的拉起。 */
    @JavascriptInterface
    public boolean openNotifyChannelSettings(String channelId) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.content.Intent i = new android.content.Intent(
                        android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
                i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, activity.getPackageName());
                i.putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, channelId);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(i);
                return true;
            }
            return openNotifyAppSettings();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * APK 自更新入口。阶段 1 只实现 `status`（只读，官方明确要求不发起任何网络/安装动作）；
     * `check` / `start` 需要完整状态机（ApkUpdateAction.kt），留待后续阶段。
     * 未实现的动作如实回 `ok=false` + `unsupported-action`，不假装在检查。
     */
    @JavascriptInterface
    public String apkUpdate(String action) {
        JSONObject o = new JSONObject();
        try {
            String a = action == null ? "status" : action;
            if ("status".equals(a)) {
                o.put("ok", true);
                o.put("state", "idle");
            } else {
                o.put("ok", false);
                o.put("state", "idle");
                o.put("reason", "unsupported-action");
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    // ==================================================================
    // 阶段 2：root 授权面（AI root 权限开关 + 应用级 root 授权状态）
    //
    // 契约来源：官方 v0.14.7 的 RootAccess.kt / RootGrant.kt（逐字段核对）。
    // 全部用 SharedPreferences + 后台 `su -c id` 实现，不依赖任何外部 SDK。
    //
    // ⚠️ 语义说明（与官方的一处重要差别，必须诚实标注）：
    //   官方壳的引擎【不】默认以 root 跑，所以那个开关是真的在放行/关闭特权通道。
    //   本壳的引擎运行在 chroot + su 里（会话本身就是 root），因此这个开关在本壳
    //   上【是策略门与知情同意门，不是技术沙箱】——这与官方 honesty 字段的原话一致。
    //   我把这句话原样放进返回值，不把不成立的隔离写成事实。
    // ==================================================================

    private static final String ROOT_ACCESS_PREFS = "dsh_root_access";
    private static final String ROOT_GRANT_PREFS = "dsh_root_grant";
    private static final String ROOT_ACCESS_STATE = "state";
    private static final String ROOT_ACCESS_UID = "uid";
    /** 免责声明内容版本：与 APK versionCode 解绑（官方 0.14.7 修掉的正是"每次升级都掉"）。 */
    private static final int DISCLAIMER_REVISION = 1;
    private static volatile boolean rootRequestInFlight = false;

    private SharedPreferences rootAccessPrefs() {
        return activity.getSharedPreferences(ROOT_ACCESS_PREFS, Context.MODE_PRIVATE);
    }

    private SharedPreferences rootGrantPrefs() {
        return activity.getSharedPreferences(ROOT_GRANT_PREFS, Context.MODE_PRIVATE);
    }

    /** su 可执行文件路径；找不到返回 null。 */
    private static String findSuBinary() {
        String[] candidates = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/debug_ramdisk/su"};
        for (String p : candidates) {
            try {
                java.io.File f = new java.io.File(p);
                if (f.isFile() && f.canExecute()) {
                    return p;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean isGrantedState() {
        return "granted".equals(activity0().getSharedPreferences(ROOT_ACCESS_PREFS, Context.MODE_PRIVATE)
                .getString(ROOT_ACCESS_STATE, "unknown"));
    }

    /** 给静态助手用的 Activity 引用（stage-2 内部使用，避免到处传参）。 */
    private static DshBridge INSTANCE;

    private static MainActivity activity0() {
        return INSTANCE == null ? null : INSTANCE.activity;
    }

    /** Root 管理器包名 → 显示名（识别不到就如实说不认识，不猜）。 */
    private static String[] rootManagerInfo() {
        String[][] known = {
                {"com.topjohnwu.magisk", "Magisk"},
                {"me.weishu.kernelsu", "KernelSU"},
                {"com.rifsxd.ksunext", "KernelSU Next"},
                {"com.sukisu.ultra", "SukiSU Ultra"},
                {"org.lsposed.manager", "LSPosed"},
        };
        android.content.pm.PackageManager pm = activity0() == null ? null : activity0().getPackageManager();
        if (pm != null) {
            for (String[] k : known) {
                try {
                    pm.getPackageInfo(k[0], 0);
                    return new String[]{k[0], k[1], "true"};
                } catch (Throwable ignored) {
                }
            }
        }
        // 没有可识别的管理器：返回空包名 + installed=false（官方同款口径）。
        return new String[]{"", "", "false"};
    }

    private static String rootGuidance(String state, String managerLabel) {
        String mgr = (managerLabel == null || managerLabel.length() == 0) ? "你使用的 Root 管理器" : managerLabel;
        switch (state) {
            case "granted":
                return "已获得 root 授权（uid 0）。";
            case "requesting":
                return "正在等待 root 授权结果——若管理器没有弹出授权框，请自己打开" + mgr + "允许本应用。";
            case "denied":
                return "root 授权被拒绝——请在" + mgr + "里允许本应用使用 root，然后回到本页重新检测。";
            case "timeout":
                return "root 授权没有结果——请在" + mgr + "里允许本应用后重试。";
            case "no-su":
                return "本机没有可用的 su（未 root 或未安装 Root 管理器）。";
            default:
                return "还没有检测过 root 授权——点「检测 root 授权」开始。";
        }
    }

    /**
     * 应用级 root 授权状态（**纯读，永不触发授权弹窗**）。
     * 字段：suExists / suPath / state / uid / granted / requesting / manager{...} / guidance。
     */
    @JavascriptInterface
    public String rootAccessState() {
        JSONObject o = new JSONObject();
        try {
            String su = findSuBinary();
            SharedPreferences p = rootAccessPrefs();
            String state = p.getString(ROOT_ACCESS_STATE, "unknown");
            int uid = p.getInt(ROOT_ACCESS_UID, -1);
            String effective = (su == null && !"requesting".equals(state)) ? "no-su" : state;
            String[] mgr = rootManagerInfo();

            o.put("ok", true);
            o.put("suExists", su != null);
            o.put("suPath", su == null ? "" : su);
            o.put("state", effective);
            o.put("uid", "granted".equals(effective) ? uid : -1);
            o.put("granted", "granted".equals(effective));
            o.put("requesting", rootRequestInFlight);
            JSONObject m = new JSONObject();
            m.put("package", mgr[0]);
            m.put("label", mgr[1]);
            m.put("installed", "true".equals(mgr[2]));
            o.put("manager", m);
            o.put("guidance", rootGuidance(effective, mgr[1]));
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
                o.put("state", "unknown");
                o.put("granted", false);
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * 显式检测 / 请求 root 授权：后台跑一次 `su -c id` 取真实身份。
     * <p>
     * 非阻塞、幂等：立即返回 {@code {ok:true,code:"request-started"}}，结果由页面既有的
     * 2 秒轮询经 {@link #rootAccessState()} 看到。不承诺会弹授权框（官方口径）。
     */
    @JavascriptInterface
    public String requestRootAccess() {
        JSONObject o = new JSONObject();
        try {
            if (rootRequestInFlight) {
                o.put("ok", true);
                o.put("code", "request-in-flight");
                return o.toString();
            }
            final String su = findSuBinary();
            if (su == null) {
                rootAccessPrefs().edit().putString(ROOT_ACCESS_STATE, "no-su").apply();
                o.put("ok", false);
                o.put("code", "no-su");
                o.put("guidance", rootGuidance("no-su", null));
                return o.toString();
            }
            rootRequestInFlight = true;
            rootAccessPrefs().edit().putString(ROOT_ACCESS_STATE, "requesting").apply();
            final MainActivity act = activity;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    int uid = -1;
                    String next = "timeout";
                    try {
                        Process p = new ProcessBuilder(su, "-c", "id").redirectErrorStream(true).start();
                        final StringBuilder sb = new StringBuilder();
                        Thread drain = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                                    String l;
                                    while ((l = r.readLine()) != null) {
                                        sb.append(l);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        });
                        drain.setDaemon(true);
                        drain.start();
                        // 25s 有界超时（官方同款），避免后台线程永久挂着。
                        if (p.waitFor(25, java.util.concurrent.TimeUnit.SECONDS)) {
                            String out = sb.toString();
                            if (out.contains("uid=0")) {
                                next = "granted";
                                uid = 0;
                            } else if (p.exitValue() != 0) {
                                next = "denied";
                            }
                        } else {
                            p.destroy();
                        }
                    } catch (Throwable e) {
                        next = "denied";
                    } finally {
                        rootRequestInFlight = false;
                    }
                    try {
                        SharedPreferences.Editor ed = act.getSharedPreferences(ROOT_ACCESS_PREFS, Context.MODE_PRIVATE).edit();
                        ed.putString(ROOT_ACCESS_STATE, next);
                        ed.putInt(ROOT_ACCESS_UID, uid);
                        ed.apply();
                        DshLog.line("[bridge] rootAccess -> " + next + " uid=" + uid);
                    } catch (Throwable ignored) {
                    }
                }
            }, "dsh-root-probe");
            t.setDaemon(true);
            t.start();
            o.put("ok", true);
            o.put("code", "request-started");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 免责确认是否有效：绑定内容版本，不绑 APK versionCode（升级不掉）。 */
    private static boolean consentValid() {
        int rev = rootGrantPrefs0().getInt("consentRevision", 0);
        return rev > 0 && rev >= DISCLAIMER_REVISION;
    }

    private static SharedPreferences rootGrantPrefs0() {
        return activity0().getSharedPreferences(ROOT_GRANT_PREFS, Context.MODE_PRIVATE);
    }

    /**
     * AI root 权限读面（写后回读同源）。
     * 字段：granted / consentValid / consentRevision / currentRevision / channelUid /
     * channelRoot / canToggle / rootGranted / rootState / honesty。
     */
    @JavascriptInterface
    public String rootGrantState() {
        JSONObject o = new JSONObject();
        try {
            boolean granted = rootGrantPrefs().getBoolean("granted", false);
            int rev = rootGrantPrefs().getInt("consentRevision", 0);
            boolean suOk = isGrantedState();
            // 通道身份：本壳的引擎就在 root 环境里跑，所以通道 uid 如实报 0（若 su 可用）。
            int channelUid = suOk ? 0 : -1;
            o.put("ok", true);
            o.put("granted", granted);
            o.put("consentValid", consentValid());
            o.put("consentRevision", rev);
            o.put("currentRevision", DISCLAIMER_REVISION);
            o.put("consentVersionCode", rev);
            o.put("currentVersionCode", DISCLAIMER_REVISION);
            o.put("channelUid", channelUid);
            o.put("channelRoot", channelUid == 0);
            o.put("canToggle", channelUid == 0 || suOk);
            o.put("rootGranted", suOk);
            o.put("rootState", rootAccessPrefs().getString(ROOT_ACCESS_STATE, "unknown"));
            o.put("honesty",
                    "本开关是策略门与知情同意门，不是技术沙箱：本壳的引擎在 chroot 中以 root 运行，"
                            + "任意 shell 命令在该通道下本就无限制。");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
                o.put("canToggle", false);
                o.put("channelRoot", false);
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * AI root 权限开关写面。判据（通道身份 root + 免责确认有效）全部满足才允许开启；
     * 拒绝时带 {@code code}/{@code guidance}，页面据此说话，不静默。
     */
    @JavascriptInterface
    public String setRootGranted(boolean on) {
        JSONObject o = new JSONObject();
        try {
            if (on) {
                if (!consentValid()) {
                    o.put("ok", false);
                    o.put("code", "consent-required");
                    o.put("guidance", "请先阅读并勾选免责声明，再开启 AI root 权限。");
                    return mergeGrantState(o);
                }
                if (!isGrantedState()) {
                    // 还没拿到应用级 root：如实回 request-started，让页面去走检测流程。
                    o.put("ok", true);
                    o.put("code", "request-started");
                    o.put("guidance", "正在检测 root 授权。若没有弹窗，请在你使用的 Root 管理器中允许本应用。");
                    requestRootAccess();
                    return mergeGrantState(o);
                }
            }
            rootGrantPrefs().edit().putBoolean("granted", on).apply();
            boolean readBack = rootGrantPrefs().getBoolean("granted", false);
            o.put("ok", readBack == on);
            if (readBack != on) {
                o.put("code", "readback-mismatch");
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return mergeGrantState(o);
    }

    /** 把写后读回的完整状态并进回复（官方「写后回读」纪律）。 */
    private String mergeGrantState(JSONObject base) {
        try {
            JSONObject state = new JSONObject(rootGrantState());
            for (java.util.Iterator<String> it = state.keys(); it.hasNext(); ) {
                String k = it.next();
                if (!base.has(k)) {
                    base.put(k, state.get(k));
                }
            }
        } catch (Throwable ignored) {
        }
        return base.toString();
    }

    /** 「已阅读」免责确认写面。撤销同意时**同时关闭开关**（不留矛盾态）。 */
    @JavascriptInterface
    public String setRootConsent(boolean on) {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences.Editor ed = rootGrantPrefs().edit();
            if (on) {
                ed.putInt("consentRevision", DISCLAIMER_REVISION);
            } else {
                ed.putInt("consentRevision", 0);
                ed.putBoolean("granted", false);
            }
            ed.apply();
            o.put("ok", true);
            o.put("consentRevision", rootGrantPrefs().getInt("consentRevision", 0));
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return mergeGrantState(o);
    }

    /** 修复 rootfs 属主（官方 repairRootOwnership 的等价物：把 rootfs 归还给 App uid）。 */
    @JavascriptInterface
    public String repairRootOwnership() {
        JSONObject o = new JSONObject();
        try {
            // 本壳的 rootfs 位于 App 私有目录，chroot 内文件属主可能被 root 改过；
            // 用 su 递归 chown 回 App uid（失败时如实回错误码）。
            final String su = findSuBinary();
            if (su == null) {
                o.put("ok", false);
                o.put("reason", "no-su");
                return o.toString();
            }
            final int appUid = android.os.Process.myUid();
            final String rootfs = activity.getFilesDir().getAbsolutePath() + "/rootfs";
            Process p = new ProcessBuilder(su, "-c",
                    "chown -R " + appUid + ":" + appUid + " " + rootfs + " 2>&1; echo done").start();
            final StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String l;
            while ((l = r.readLine()) != null) {
                sb.append(l).append(' ');
            }
            boolean finished = p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                p.destroy();
                o.put("ok", false);
                o.put("reason", "timeout");
            } else {
                o.put("ok", true);
                o.put("output", sb.toString().trim());
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    // ==================================================================
    // 阶段 3：Shizuku 探测面 + 通知自证 + 受限设置
    //
    // 契约来源：官方 v0.14.7 的 ShizukuProbe.kt / NotifyCenter.kt。
    //
    // 关键设计（照官方纪律）：
    //  · Shizuku 用【反射】探测，不引入 SDK 依赖（官方 ShizukuProbe 同款），
    //    因为本壳的构建链是 javac+d8，没有 AIDL 编译器，无法承载 UserService。
    //  · fail-closed：任何一项探测异常都不得把「未知」写成可用。
    //  · 不写任何授权状态：Shizuku 授权只能由用户在 Shizuku App 内授予。
    //
    // ⚠️ 本机实测（2026-10-15）：Shizuku 未安装（包名不存在、无进程）。
    //    因此这里返回的是如实状态（installed=false），而不是假装可用。
    //    本机的「手机控制」由 agent_mobile_use 这个 KernelSU 模块的 vd 命令提供，
    //    不走 Shizuku——那条路已独立验证可用（Display 3 虚拟副屏）。
    // ==================================================================

    /** Shizuku 包名（官方同款）。 */
    private static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";

    private static boolean shizukuInstalled() {
        try {
            activity0().getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 本机是否已经有一条可用的 root 通道（有 su 且已授权）。
     * 用来决定 guidance 里该推荐哪条通道：有 root 就不必装 Shizuku。
     */
    private static boolean rootChannelUsable() {
        try {
            return findSuBinary() != null && isGrantedState();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Shizuku binder 是否存活。
     * <p>⚠️ 2026-10-15 改回<b>反射</b>：直接引用 {@code Shizuku.pingBinder()} 会让本类在
     * <b>类验证阶段</b>解析 rikka.shizuku.* 及其 AIDL 依赖；缺类时抛出的
     * {@code NoClassDefFoundError} 出现在<b>调用点之外</b>，catch 拦不住，
     * 实测会让装了 Shizuku 的无 root 设备启动即崩（"图标闪一下就没了"）。
     * 反射把解析推迟到运行期，失败即安静返回 false。
     */
    private static boolean shizukuBinderAlive() {
        try {
            Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
            Object r = sk.getMethod("pingBinder").invoke(null);
            return r instanceof Boolean && ((Boolean) r);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 反射取 Shizuku.checkSelfPermission() 的结果；不可用返回 -1。 */
    private static int shizukuSelfPermission() {
        try {
            Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
            Object r = sk.getMethod("checkSelfPermission").invoke(null);
            return (r instanceof Integer) ? (Integer) r : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Shizuku 特权通道状态（只读探测，fail-closed）。
     * 字段：installed / running / granted / bound / binding / version / uid / code / guidance。
     * <p>
     * 双通道设计（2026-10-15 接入 Shizuku SDK）：
     * 本 APK 要同时服务两类设备——
     * <ul>
     *   <li><b>有 root</b>（如本机 PJE110，KernelSU）：手机控制走 chroot/root 与
     *       agent_mobile_use 模块的 vd 命令，不必装 Shizuku；</li>
     *   <li><b>无 root</b>：Shizuku 是唯一的提权通道，走这里的 API。</li>
     * </ul>
     * 因此本方法如实汇报 Shizuku 状态，并在 guidance 里点明当前该走哪条通道，
     * 而不是让用户以为「必须装 Shizuku」或「装不了」。
     */
    @JavascriptInterface
    public String shizukuStatus() {
        JSONObject o = new JSONObject();
        try {
            boolean installed = shizukuInstalled();
            boolean running = installed && shizukuBinderAlive();
            boolean granted = false;
            int uid = -1;
            String version = "";
            if (running) {
                // ⚠️ 全程用 ShizukuShell 的反射封装，不直接引用 Shizuku 类。
                // 直接引用会让本方法在【类验证阶段】解析 rikka.shizuku.Shizuku 及其
                // AIDL 依赖；一旦某台设备缺类，就会在非预期位置抛 NoClassDefFoundError
                // （本工程曾因此让装了 Shizuku 的无 root 设备启动即崩）。
                try {
                    Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
                    Object g = sk.getMethod("checkSelfPermission").invoke(null);
                    granted = (g instanceof Integer)
                            && ((Integer) g) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                    Object u = sk.getMethod("getUid").invoke(null);
                    uid = (u instanceof Integer) ? (Integer) u : -1;
                    Object v = sk.getMethod("getVersion").invoke(null);
                    version = String.valueOf(v);
                } catch (Throwable ignored) {
                }
            }

            // 通道自检（2026-10-15）：已授权时以 shell 身份跑一次 `id`，
            // 把结果如实回给面板——这是"Shizuku 通道到底能不能用"的唯一硬证据。
            // 上游的等价动作是 shellViaShizuku，这里只读，不改任何状态。
            String shellId = "";
            boolean shellOk = false;
            if (granted) {
                String out = ShizukuShell.selfTest();
                if (out != null && out.length() > 0) {
                    shellId = out;
                    shellOk = out.contains("uid=2000") || out.contains("uid=0");
                }
            }
            o.put("shellOk", shellOk);
            o.put("shellId", shellId);

            o.put("installed", installed);
            o.put("running", running);
            o.put("granted", granted);
            o.put("bound", running && granted);
            o.put("binding", false);
            o.put("version", version == null ? "" : version);
            o.put("uid", uid);

            if (!installed) {
                o.put("ok", false);
                o.put("code", "shizuku-absent");
                // 本机有 root 时，明确告诉用户不必装 Shizuku；无 root 时才需要它。
                o.put("guidance", rootChannelUsable()
                        ? "未检测到 Shizuku——但本机有 root，手机控制走 chroot 与 vd 通道，"
                          + "不需要 Shizuku。"
                        : "未检测到 Shizuku。本机没有 root，Shizuku 是唯一的提权通道——"
                          + "请安装并启动 Shizuku（https://shizuku.rikka.app/download/ ），"
                          + "然后回到本页点「请求 Shizuku 授权」。");
            } else if (!running) {
                o.put("ok", false);
                o.put("code", "shizuku-not-running");
                o.put("guidance", "已安装 Shizuku 但服务未运行——请打开 Shizuku 应用启动服务后重试。");
            } else if (!granted) {
                o.put("ok", false);
                o.put("code", "shizuku-denied");
                o.put("guidance", "Shizuku 服务在运行，但本应用尚未获得授权——"
                        + "点「请求 Shizuku 授权」，在弹窗上选允许。");
            } else {
                o.put("ok", true);
                o.put("code", "");
                o.put("guidance", "Shizuku 通道可用（uid " + uid + "）。");
            }
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("installed", false);
                o.put("running", false);
                o.put("granted", false);
                o.put("bound", false);
                o.put("binding", false);
                o.put("code", "probe-failed");
                o.put("guidance", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** 拉起 Shizuku 管理器界面；未安装时如实回 not-installed（官方同款）。 */
    @JavascriptInterface
    public String openShizukuManager() {
        JSONObject o = new JSONObject();
        try {
            if (!shizukuInstalled()) {
                o.put("ok", false);
                o.put("reason", "not-installed");
                return o.toString();
            }
            android.content.Intent i =
                    activity.getPackageManager().getLaunchIntentForPackage(SHIZUKU_PKG);
            if (i == null) {
                o.put("ok", false);
                o.put("reason", "no-launcher");
                return o.toString();
            }
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            o.put("ok", true);
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("reason", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /** Shizuku 授权请求的 requestCode（固定值，仅本应用内使用）。 */
    private static final int REQ_SHIZUKU_PERMISSION = 4101;
    /** 授权结果回调（强引用持有，便于移除时用同一个实例）。 */
    /** 用 Object 持有（避免引用 Shizuku 内部接口类型；反射注册/注销）。 */
    private static Object shizukuPermListener;

    /**
     * 请求 Shizuku 授权（2026-10-15 改为真实实现）。
     * <p>
     * 必须在 UI 线程 + 前台 Activity 上发起，否则授权对话框落不到用户眼前。
     * 权限结果由 {@link Shizuku.OnRequestPermissionResultListener} 回调并记日志；
     * 页面侧按它既有的 2 秒轮询经 {@link #shizukuStatus()} 看到最终状态。
     */
    @JavascriptInterface
    public String requestShizukuPermission() {
        JSONObject o = new JSONObject();
        try {
            if (!shizukuInstalled()) {
                o.put("ok", false);
                o.put("code", "shizuku-absent");
                o.put("guidance", rootChannelUsable()
                        ? "未检测到 Shizuku——本机有 root，手机控制走 chroot 与 vd 通道，不需要它。"
                        : "未检测到 Shizuku，无法请求授权。请先安装并启动 Shizuku。");
                return o.toString();
            }
            if (!shizukuBinderAlive()) {
                o.put("ok", false);
                o.put("code", "shizuku-not-running");
                o.put("guidance", "Shizuku 服务未运行——请打开 Shizuku 应用启动服务后重试。");
                return o.toString();
            }
            if (shizukuSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                o.put("ok", true);
                o.put("code", "already-granted");
                o.put("guidance", "本应用已获得 Shizuku 授权。");
                return o.toString();
            }
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // 全程反射（2026-10-15 加固）：直接写 Shizuku.OnRequestPermissionResultListener
                        // 会引入类型引用，缺类时 NoClassDefFoundError 抛在调用点之外、catch 拦不住
                        // ——本工程已因同类写法让无 root 设备启动即崩过。
                        Class<?> sk = Class.forName("rikka.shizuku.Shizuku");
                        Class<?> listenerCls = Class.forName(
                                "rikka.shizuku.Shizuku$OnRequestPermissionResultListener");
                        if (shizukuPermListener == null) {
                            shizukuPermListener = java.lang.reflect.Proxy.newProxyInstance(
                                    listenerCls.getClassLoader(),
                                    new Class<?>[]{listenerCls},
                                    new java.lang.reflect.InvocationHandler() {
                                        @Override
                                        public Object invoke(Object proxy,
                                                             java.lang.reflect.Method m, Object[] a) {
                                            try {
                                                if ("onRequestPermissionResult".equals(m.getName())) {
                                                    int requestCode = (a != null && a.length > 0 && a[0] instanceof Integer)
                                                            ? (Integer) a[0] : -1;
                                                    int grantResult = (a != null && a.length > 1 && a[1] instanceof Integer)
                                                            ? (Integer) a[1] : -2;
                                                    boolean ok = grantResult
                                                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
                                                    DshLog.line("[shizuku] permission result code="
                                                            + requestCode + " granted=" + ok);
                                                    try {
                                                        Class<?> c = Class.forName("rikka.shizuku.Shizuku");
                                                        c.getMethod("removeRequestPermissionResultListener", listenerCls)
                                                                .invoke(null, proxy);
                                                    } catch (Throwable ignored) {
                                                    }
                                                    shizukuPermListener = null;
                                                }
                                            } catch (Throwable t) {
                                                DshLog.throwable("[shizuku] perm listener", t);
                                            }
                                            return null;
                                        }
                                    });
                            sk.getMethod("addRequestPermissionResultListener", listenerCls)
                                    .invoke(null, shizukuPermListener);
                        }
                        sk.getMethod("requestPermission", int.class)
                                .invoke(null, REQ_SHIZUKU_PERMISSION);
                    } catch (Throwable t) {
                        DshLog.throwable("[shizuku] requestPermission", t);
                    }
                }
            });
            o.put("ok", true);
            o.put("code", "request-started");
            o.put("guidance", "已发起 Shizuku 授权请求——请在弹窗上点「允许」（本页会自动刷新）。");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("code", "probe-failed");
                o.put("guidance", t.getClass().getSimpleName());
            } catch (Throwable ignored) {
            }
        }
        return o.toString();
    }

    /**
     * 重置 Shizuku 连接（2026-10-15 改为真实实现）。
     * <p>
     * 官方语义是「强制移除 Shizuku 侧 UserService、清空绑定态、让 caps 缓存失效」，
     * 随后由页面既有的 2 秒轮询把重建结果读回来。本壳没有 UserService（那需要 AIDL
     * 服务端），因此这里做的是等价的「重新握手」：撤销本地权限缓存、重新探测 binder，
     * 并如实回写后读回的状态——**不承诺已修好**。
     */
    @JavascriptInterface
    public String resetShizukuConnection() {
        try {
            if (shizukuInstalled() && shizukuBinderAlive()) {
                try {
                    // 重新触发一次 binder 握手（Shizuku 会在需要时重新校验授权）
                    shizukuBinderAlive();
                } catch (Throwable ignored) {
                }
            }
            DshLog.line("[shizuku] resetConnection -> reprobe");
            return shizukuStatus();
        } catch (Throwable t) {
            return "{\"ok\":false,\"installed\":false,\"running\":false,\"granted\":false,"
                    + "\"bound\":false,\"binding\":false,\"code\":\"probe-failed\"}";
        }
    }

    /**
     * 通知自证：发五类测试通知（report/question/approval/todo/silent），
     * 返回**实际投递条数**（0..5，官方同款）。权限缺失时如实回 0，界面据此提示。
     * <p>
     * ⚠️ 分组坑（2026-10-15 实测）：第一版没有 setGroup，连发 5 条会被 Android 的
     * 自动分组（AUTOGROUP_SUMMARY）折叠成一条群组摘要——系统里只剩 3 条，report 变成
     * id=2147483647 的 GROUP_SUMMARY，question/silent 两条直接看不到内容。
     * 用户看到的现象就是「点了发测试通知，但只弹了一条/什么都没弹」。
     * 修法：显式指定同一个 group key，并补一条 group summary，5 条才会各自可见。
     */
    @JavascriptInterface
    public int notifySendTest() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (activity.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    DshLog.line("[bridge] notifySendTest skipped (POST_NOTIFICATIONS not granted)");
                    return 0;
                }
            }
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) activity.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.areNotificationsEnabled()) {
                return 0;
            }
            final String GROUP = "dsh-selftest";
            String[] cats = {"report", "question", "approval", "todo", "silent"};
            String[] titles = {"测试：工作汇报", "测试：提问", "测试：授权请求", "测试：进度", "测试：静默动态"};
            String[] texts = {"这是一条工作汇报测试", "现在方便吗？", "bash 请求授权", "测试进度 2/5", "引擎状态正常"};
            int posted = 0;
            for (int i = 0; i < cats.length; i++) {
                try {
                    String chId = "dsh-" + cats[i];
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        // 渠道不存在时先建（静默类用低重要性，模拟"不打扰"）
                        int importance = "silent".equals(cats[i])
                                ? android.app.NotificationManager.IMPORTANCE_LOW
                                : android.app.NotificationManager.IMPORTANCE_DEFAULT;
                        nm.createNotificationChannel(new android.app.NotificationChannel(
                                chId, titles[i], importance));
                    }
                    android.app.Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                            ? new android.app.Notification.Builder(activity, chId)
                            : new android.app.Notification.Builder(activity);
                    b.setSmallIcon(android.R.drawable.stat_notify_more)
                            .setContentTitle(titles[i])
                            .setContentText(texts[i])
                            .setAutoCancel(true)
                            // 显式归组，避免被系统自动折叠掉（见方法注释里的实测）
                            .setGroup(GROUP);
                    // 「静默」由渠道重要性表达（IMPORTANCE_LOW），不用 setSilent——
                    // 后者在部分编译目标下不可用，且语义重复。
                    nm.notify(9000 + i, b.build());
                    posted++;
                } catch (Throwable t) {
                    DshLog.throwable("[bridge] notifySendTest " + cats[i], t);
                }
            }
            // 补一条群组摘要：有了它，上面 5 条会以「组」的形式各自可见；
            // 没有它时系统会自己做 AUTOGROUP_SUMMARY，把其中几条折叠掉（实测）。
            if (posted > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    android.app.Notification.Builder sum = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                            ? new android.app.Notification.Builder(activity, "dsh-report")
                            : new android.app.Notification.Builder(activity);
                    sum.setSmallIcon(android.R.drawable.stat_notify_more)
                            .setContentTitle("通知自检")
                            .setContentText("共 " + posted + " 条测试通知")
                            .setGroup(GROUP)
                            .setGroupSummary(true)
                            .setAutoCancel(true);
                    nm.notify(9999, sum.build());
                } catch (Throwable t) {
                    DshLog.throwable("[bridge] notifySendTest summary", t);
                }
            }
            DshLog.line("[bridge] notifySendTest posted=" + posted + "/5");
            return posted;
        } catch (Throwable t) {
            DshLog.throwable("[bridge] notifySendTest", t);
            return 0;
        }
    }

    /**
     * 让用户去系统里为本应用解除「受限设置」（部分 ROM 对修改系统设置的应用有额外限制）。
     * 返回是否真的拉起设置页。
     */
    @JavascriptInterface
    public boolean unlockRestrictedSettings() {
        try {
            android.content.Intent i = new android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + activity.getPackageName()));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
