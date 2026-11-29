# DSH Android 壳 — 两个新 bug 修复交接文档

> 交接对象：壳 APK 开发者
> 源码位置：`/root/android/xiangmu/dsh-android/`
> 报告日期：2026-09-21
> 现象来源：录屏 `Record_2026-09-21-02-25-58.mp4` + 用户补充描述
> 验证方式：源码审查 + 插件客户端代码追溯 + 壳 WebView 配置核对

---

## 一、结论速览

这两个问题根因相同：**壳的主 WebView 缺少两个关键 Client**。

| 现象 | 根因 | 缺什么 |
|---|---|---|
| 点「下载 Session 日志」→ 页面/侧栏整块变黑 | WebView 把下载 URL 当页面导航走了 | `DownloadListener` |
| 点「上传附件 / 上传图片」→ 毫无反应 | 系统文件选择器弹不出来 | `WebChromeClient.onShowFileChooser` |

两个都属于「WebView 标配功能没接」：**页面里的 JS 都对了（插件逻辑正常），但壳没接住这两个浏览器回调**。修法标准、改动量小，一次加完即可。

---

## 二、Bug A：点「下载 Session 日志」后页面变黑

### 现象
点会话右上角 ⋯ → 「下载 Session 日志」后，原本正常的侧栏/主界面变成一片纯黑（只剩四个图标），整个界面"废"了，只能重启。

### 完整因果链（已逐环验证）

1. DSH 客户端用 `<a download href="/api/session.export?sessionId=...">.click()` 触发下载
   （`dsh-session-log-export/lib/client.js` 的 `downloadUrl()`：创建 anchor、设 `href`+`download`、`click()`）
2. 这个 URL 是**同源** `http://127.0.0.1:3080/api/session.export`，含 `127.0.0.1`
3. 壳的 `shouldOverrideUrlLoading`（MainActivity.java:172-182）对含 `127.0.0.1` 的 URL 返回 `false`
   → **WebView 在当前页面直接导航到该下载 URL**
4. Host 返回的是 `Content-Disposition: attachment; filename=...zip` 的 ZIP 二进制流
5. 由于壳**没有注册 `DownloadListener`**：
   - WebView 不会把它存成文件
   - 它把 ZIP 当页面内容尝试渲染 → 渲染不出 → **WebView 显示空白/黑屏**
   - 原 SPA 已被导航离开，React 状态/侧栏全丢 → 界面"废"掉

### 关键代码现状

```java
// MainActivity.java —— 主 WebView 只设了 WebViewClient，没有任何 DownloadListener
webView.setWebViewClient(new WebViewClient() {
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        String url = request.getUrl().toString();
        if (url.contains("127.0.0.1") || url.contains("localhost")) return false;  // ← 同源下载被导航走
        ...
    }
});
// 全文 grep：setDownloadListener / WebChromeClient / onShowFileChooser → 0 处
```

### 修法：加 DownloadListener

在主 `webView` 上注册，拦截所有下载响应，存到 `Download/`：

```java
webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
    try {
        android.app.DownloadManager.Request req =
            new android.app.DownloadManager.Request(Uri.parse(url));
        req.setMimeType(mimetype);
        String name = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype);
        req.setTitle(name);
        req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
        // WebView 的 cookie / header 需要带上（同源 token 鉴权）
        String cookie = android.webkit.CookieManager.getInstance().getCookie(url);
        if (cookie != null) req.addRequestHeader("Cookie", cookie);
        req.setNotificationVisibility(
            android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        ((android.app.DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(req);
    } catch (Throwable t) {
        DshLog.throwable("[webview] download", t);
    }
});
```

> ⚠️ 注意 `guessFileName` 里用的是 DSH 传入的 `download` 文件名（`dsh-session-<id>.zip`）；token 在 URL query 里（`?token=...`），`DownloadManager` 直接带 URL 即可拿到。

---

## 三、Bug B：点「上传附件 / 上传图片」没反应

### 现象
点输入框旁的回形针，选「上传附件」或「上传图片」，**什么都没弹出来**，没有任何反应。

### 完整因果链（已逐环验证）

1. 安卓插件 `@dsh-android/dsh-client-ui-responsive` 拦截回形针，弹「上传附件/上传图片」菜单
2. 用户点菜单项后，插件**临时设置 accept 过滤，然后调用那个隐藏的 `<input type="file">.click()`**
   （插件注释原文：`clicks it in the menu item's user gesture`，即 `input.click()`）
3. **Android WebView 对 `<input type="file">.click()` 默认什么都不做** ——
   必须由壳实现 `WebChromeClient.onShowFileChooser()` 才能拉起系统文件选择器
4. 壳的主 WebView **没有设置任何 `WebChromeClient`**
   → 系统选择器永远弹不出 → **点了没反应**

### 关键代码现状

```java
// MainActivity.java —— 两个 WebView 都只 setWebViewClient，没有 setWebChromeClient
webView.setWebViewClient(new WebViewClient() { ... });
// grep setWebChromeClient → 0 处
```

> 设备日志佐证：全文搜 `onShowFileChooser / 选择器 / attachment / upload` → **0 条**，即系统从未收到文件选择请求。

### 修法：加 WebChromeClient.onShowFileChooser

需要覆写 `onActivityResult` 回传结果。在 `MainActivity` 加：

```java
private android.webkit.ValueCallback<Uri[]> filePathCallback;

// buildUi() 里，主 webView 上：
webView.setWebChromeClient(new android.webkit.WebChromeClient() {
    @Override
    public boolean onShowFileChooser(WebView view,
            android.webkit.ValueCallback<Uri[]> callback,
            FileChooserParams params) {
        if (filePathCallback != null) { filePathCallback.onReceiveValue(null); }
        filePathCallback = callback;
        try {
            Intent i = params.createIntent();
            // 允许拍照/多选（按 params 的能力）
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            startActivityForResult(i, RC_FILE_CHOOSER);
        } catch (Throwable t) {
            filePathCallback = null;
            return false;
        }
        return true;
    }
});

// 覆写 onActivityResult：
@Override
protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode == RC_FILE_CHOOSER && filePathCallback != null) {
        Uri[] results = android.webkit.WebChromeClient.FileChooserParams
            .parseResult(resultCode, data);
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }
}
// 常量：private static final int RC_FILE_CHOOSER = 1001;
```

**要点**：
- `parseResult()` 会自动处理单选/多选/相机结果，直接用即可
- 取消时回传 `null`，插件有 `cancel` 事件兜底恢复 accept 过滤
- **第二个 WebView（AI 浏览器）也建议加**——网页里也可能有文件上传（同样的 client 可复用）

---

## 四、附带建议（可选，非必需）

主 WebView 也**没有处理生命周期回调**。退到后台再回来、或内存压力下 WebView 可能暂停渲染/丢状态。建议在 `MainActivity` 补上：

```java
@Override protected void onResume() { super.onResume(); if (webView != null) webView.onResume(); }
@Override protected void onPause()  { if (webView != null) webView.onPause();  super.onPause(); }
```

这能避免另一大类"黑屏/页面假死"的偶发问题，与本次两个 bug 独立但同源（都是 WebView 标配没接）。

---

## 五、验证方法

改完后：

1. **Bug A（下载）**：会话 ⋯ →「下载 Session 日志」→ 应弹出系统下载通知，**页面保持原样不变黑**；下载完成后在「文件 → 下载」里能看到 `dsh-session-<id>.zip`
2. **Bug B（上传）**：点回形针 →「上传附件」→ 应弹出系统文件选择器；「上传图片」→ 应弹出图片选择器（含拍照选项）；选完后文件出现在输入框上方的附件栏
3. **回归**：chroot 启动正常、3080 可访问、聊天/浏览器/侧栏开合不受影响

---

## 附：相关代码位置

| 项 | 位置 |
|---|---|
| 主 WebView client 设置 | `MainActivity.java:170` |
| 第二个 WebView client 设置 | `MainActivity.java:226` |
| 下载触发（插件侧，无需改） | `dsh-session-log-export/lib/client.js` `downloadUrl()` |
| 上传触发（插件侧，无需改） | `@dsh-android/dsh-client-ui-responsive` 回形针 enhancer |
| 需新增 | `setDownloadListener`、`setWebChromeClient`、`onActivityResult`、（可选）生命周期回调 |
