/*
 * 壳注入到 dsh 页面的脚本（由 MainActivity.onPageFinished 读取并执行）。
 * 独立成文件是为了避免 Java 字符串转义问题，也便于后续修改。
 */
(function () {
  'use strict';

  var EXPORT_PREFIXES = [
    '正在导出 Session', 'Session 导出', 'Exporting Session', 'Session download', 'Session export'
  ];
  // 下载已开始/失败后，点掉这个（被我们隐藏的）弹窗，让 data-dsh-modal-open 自然清除
  var DONE_PREFIXES = [
    'Session 导出已开始下载', 'Session download started', 'Session 导出失败', 'Session export failed'
  ];

  function addStyle(id, css) {
    if (document.getElementById(id)) return;
    var el = document.createElement('style');
    el.id = id;
    el.textContent = css;
    (document.head || document.documentElement).appendChild(el);
  }

  function log(msg) {
    try {
      if (window.androidBridge && window.androidBridge.debugLog) {
        window.androidBridge.debugLog(String(msg));
      }
    } catch (e) { /* ignore */ }
  }

  function startsWithAny(text, list) {
    for (var i = 0; i < list.length; i++) {
      if (text.indexOf(list[i]) === 0) return true;
    }
    return false;
  }

  /** 当前是否存在"上游 session-log-export"弹窗（按 aria-label 前缀识别）。 */
  function exportDialog() {
    for (var i = 0; i < EXPORT_PREFIXES.length; i++) {
      var el = document.querySelector('[role="dialog"][aria-label^="' + EXPORT_PREFIXES[i] + '"]');
      if (el) return el;
    }
    return null;
  }

  // 0) 壳适配层：把「新版上游自带的移动端抽屉」和「壳侧适配插件自绘的抽屉」分开。
  //
  // 背景（2026-11-05，对比两版 rootfs 内 dsh-client-ui-layout 实证）：
  //   0.2.1-rc.5 里 data-sidebar-drawer 出现 0 次；0.2.2-rc.1 里出现 19 次。
  //   即新版上游自己实现了移动端抽屉（sidebarCol 改为 position:absolute + translate，
  //   自带 z-index 70 的遮罩、抽屉内「收起侧边栏」按钮），而壳侧适配插件仍在自绘：
  //     · 往 conversation.header.leading 注入 [data-dsh-sidebar-toggle] → 展开时两个开合按钮
  //     · 自绘 [data-dsh-mobile-mask] → 与上游遮罩叠加，点击被上层吃掉
  //   两套并存时抽屉与设置页都会出问题，所以这里用「上游有没有」做判据，有就让位给上游。
  //
  // 判据只认 data-sidebar-drawer 这一个属性，不认类名/DOM 深度 —— 上游以后再改结构也不会失效。
  var NATIVE_DRAWER = 'data-dsh-native-drawer';

  function syncNativeDrawer() {
    try {
      var html = document.documentElement;
      var has = !!document.querySelector('[data-sidebar-drawer]');
      if (has === html.hasAttribute(NATIVE_DRAWER)) return has;
      if (has) html.setAttribute(NATIVE_DRAWER, '');
      else html.removeAttribute(NATIVE_DRAWER);
      log('native-drawer=' + has);
      return has;
    } catch (e) { log('native-drawer err ' + e); return false; }
  }

  // 仅在上游自带抽屉时生效；rc.5 及更早 NATIVE_DRAWER 不在场，这些规则一条都不匹配。
  try {
    addStyle('dsh-native-drawer',
      // 真机实测（0.2.2-rc.1 + 适配插件 0.3.3，412×960）：
      //   收起态 上游 [Open sidebar] @x=12 + 插件 [Open navigation] @x=20 → 并排两个汉堡
      //   展开态 上游 [Open sidebar] @x=12 + 插件 [Close navigation] @x=20 + 抽屉内 [Open sidebar] @x=244
      // 上游自带开/合两套入口，壳侧这个按钮纯属重复，整只隐藏。
      'html[data-dsh-native-drawer] [data-dsh-sidebar-toggle]{display:none!important;}'
      // 上游自带遮罩（layout 里 z-index:70 的 mask），插件那张重复的会挡住点击
      + 'html[data-dsh-native-drawer] [data-dsh-mobile-mask]{display:none!important;}'
      // 设置弹窗必须压在上游抽屉(71)与遮罩(70)之上，否则整块被盖住点不动
      + 'html[data-dsh-native-drawer] [data-dsh-settings-dialog]{z-index:95!important;}'
      // 适配插件有一条 `html[data-dsh-settings-open] ... { transform: none }`：它本意是
      // 「设置面板在抽屉子树里，别把祖先位移走」，那是 0.2.1 的布局。rc.1 的抽屉由上游
      // 自己按 data-sidebar-collapsed 控制（收起时还叠了 visibility:hidden），这条规则会
      // 把已收起的抽屉强行拉回屏幕、盖住设置面板。这里只在上游抽屉且处于收起态时把它压回去。
      + 'html[data-dsh-native-drawer][data-dsh-settings-open] [data-dsh-frame][data-sidebar-drawer][data-sidebar-collapsed] > [class*="sidebarCol"]{transform:translateX(-100%)!important;}');
  } catch (e) { log('native-drawer css err ' + e); }

  // 0a-3) SkillHub 插件广场在移动端被挤成一条窄缝（2026-11-06，真机实测）
  //
  // 现象（用户反复报障）：点侧栏底部「插件广场」，面板确实创建了，但只从右边
  //   露出一条 ~134px 的窄缝 ——「已验证 / 安装」只看到一半，卡片完全不可读，
  //   点不准，于是“广场用不了、装不了插件”。
  //
  // 真因（读源码 + 真机几何双确认，**不是**壳的适配层引入的）：
  //   skillhub 的 PlazaView 把【对话区容器的 rect】直接当自己的定位：
  //       const box = useConversationBox(open);   // box = [data-phase].getBoundingClientRect()
  //       style = { top: box.top, left: box.left, width: box.width, height: box.height }
  //   那是「桌面端侧栏是静态列、对话区占满剩余宽度」的假设。
  //   在 DSH 0.2.2 的移动抽屉里，抽屉展开时对话区被推到右侧、宽度只剩一小条，
  //   广场面板就跟着缩成那一小条。再叠加 .sh-plaza-page 的 z-index:40
  //   （移动抽屉是 70），于是既窄又被压。
  //
  // 修法：窄屏下不看对话区几何，直接把广场铺满视口；同时抬到抽屉之上、
  //       低于它自己的 .sh-overlay。桌面宽屏不匹配媒体查询，行为零变化。
  try {
    addStyle('dsh-plaza-mobile',
      '@media (max-width: 768px){'
        + '.sh-plaza-page{'
        + 'z-index:120!important;'
        + 'top:0!important;left:0!important;'
        + 'width:100vw!important;height:100vh!important;'
        + 'max-width:100vw!important;max-height:100vh!important;}'
        + '}'
      // 桌面/宽屏也要压过抽屉：只抬层级，不改几何
      + '.sh-plaza-page{z-index:120!important;}');
  } catch (e) { log('plaza mobile css err ' + e); }

  try {
    new MutationObserver(syncNativeDrawer).observe(document.documentElement, {
      childList: true, subtree: true,
      attributes: true, attributeFilter: ['data-sidebar-drawer', 'data-sidebar-collapsed']
    });
    syncNativeDrawer();
  } catch (e) { log('native-drawer observer err ' + e); }

  // 0b) 插件市场导航图标去重。
  //
  // dshmarket 用 [data-dsh-market-nav-icon] > svg{display:none} 藏掉上游图标、再用自己的
  // ::before 画一个。0.2.2-rc.1 把行 DOM 改深（button > span.panelGlyph > div > svg）后
  // 直接子选择器失效 → 上游 svg 没被藏住，与 ::before 叠加成一行两个图标。
  // 这里不猜 DOM 深度：只在「该容器确实有 ::before 图标」时才藏掉里面的 svg。
  function fixMarketIcons(root) {
    try {
      var nodes = (root || document).querySelectorAll('[data-dsh-market-nav-icon]:not([data-dsh-icon-fixed])');
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        var before = '';
        try { before = getComputedStyle(el, '::before').content; } catch (e) { before = ''; }
        if (!before || before === 'none' || before === 'normal') continue;
        el.setAttribute('data-dsh-icon-fixed', '');
        var svgs = el.querySelectorAll('svg');
        for (var j = 0; j < svgs.length; j++) svgs[j].style.setProperty('display', 'none', 'important');
        if (svgs.length) log('market-icon dedup: hid ' + svgs.length + ' svg');
      }
    } catch (e) { log('market-icon err ' + e); }
  }

  try {
    new MutationObserver(function () { fixMarketIcons(document); }).observe(document.documentElement, {
      childList: true, subtree: true
    });
    fixMarketIcons(document);
    // ::before 要等插件样式表到位才算得出来，补两次延迟重试（幂等，命中过就跳过）
    setTimeout(function () { fixMarketIcons(document); }, 1500);
    setTimeout(function () { fixMarketIcons(document); }, 4000);
  } catch (e) { log('market-icon observer err ' + e); }

  // 1) 视口 1:1 + 兜底禁止双指缩放
  try {
    var m = document.querySelector('meta[name=viewport]');
    if (!m) {
      m = document.createElement('meta');
      m.setAttribute('name', 'viewport');
      (document.head || document.documentElement).appendChild(m);
    }
    m.setAttribute('content', 'width=device-width, initial-scale=1, maximum-scale=1, minimum-scale=1, user-scalable=no');
    addStyle('dsh-noscale', 'html,body{touch-action:pan-x pan-y !important;}');
  } catch (e) { log('viewport err ' + e); }

  // 2) 隐藏上游导出弹窗（alpha 的 Modal 没有 role=presentation 包装，插件的 :has() 规则匹配不上。
  //    插件自己的弹窗用 aria-labelledby，不会被误伤。）
  try {
    var sel = [];
    for (var i = 0; i < EXPORT_PREFIXES.length; i++) {
      sel.push('[role="dialog"][aria-label^="' + EXPORT_PREFIXES[i] + '"]');
      sel.push(':has(>[role="dialog"][aria-label^="' + EXPORT_PREFIXES[i] + '"])');
    }
    addStyle('dsh-hide-upstream-export', sel.join(',') + '{display:none !important;}');
  } catch (e) { log('hide-export err ' + e); }

  // 3) 仅在"导出弹窗存在"时抑制抽屉（插件 CSS 里"有弹窗就把抽屉拉出来"的规则本意是给设置弹窗用的），
  //    并在下载开始/失败后点掉该弹窗 → data-dsh-modal-open 清除 → 抽屉恢复可用（汉堡正常）。
  try {
    addStyle('dsh-suppress-drawer',
      'html[data-dsh-suppress-drawer] [data-dsh-frame]>[class*="sidebarCol"]{transform:translateX(-100%) !important;}'
      + 'html[data-dsh-suppress-drawer] [data-dsh-mobile-mask]{display:none !important;}');
  } catch (e) { log('suppress css err ' + e); }

  var dismissScheduled = false;
  function syncExport() {
    try {
      var dlg = exportDialog();
      var html = document.documentElement;
      if (!dlg) {
        html.removeAttribute('data-dsh-suppress-drawer');
        dismissScheduled = false;
        return;
      }
      html.setAttribute('data-dsh-suppress-drawer', '');
      var label = dlg.getAttribute('aria-label') || '';
      if (startsWithAny(label, DONE_PREFIXES) && !dismissScheduled) {
        dismissScheduled = true;
        // 下载已开始（或已失败）：点关闭，卸载弹窗，属性随之清除
        setTimeout(function () {
          try {
            var btn = null;
            var all = dlg.querySelectorAll('button');
            for (var i = 0; i < all.length; i++) {
              var txt = (all[i].textContent || '').trim();
              if (txt === '关闭' || txt === 'Close') { btn = all[i]; break; }
            }
            if (!btn && all.length > 0) { btn = all[all.length - 1]; }
            if (btn) { btn.click(); log('dismissed upstream export dialog via "' + (btn.textContent || '').trim() + '"'); }
            else { log('dismiss: no button found'); }
          } catch (e) { log('dismiss err ' + e); }
        }, 600);
      }
    } catch (e) { /* ignore */ }
  }

  try {
    new MutationObserver(syncExport).observe(document.documentElement, {
      childList: true, subtree: true, attributes: true, attributeFilter: ['aria-label']
    });
    setInterval(syncExport, 1000);
    syncExport();
  } catch (e) { log('observer err ' + e); }

  // 4) 诊断：状态变化时打到 App 日志 —— 【默认关闭，见 DIAG】
  //
  // 这段是排查壳侧布局问题时用的：每 1.5 秒采样一次 DOM，只要比较 key 变了就写一行
  // App 日志。即使把动画中的 colT 从 key 里剔除（消除了"判定恒为真"），UI 属性本身
  // 仍会频繁真实变化（data-sidebar-collapsed / data-rightbar-fullscreen 等），
  // 实测生产上仍约每 3 秒一行（旧日志 10760 行里 2015 行是它，占 19%）。
  // 需要排查时把 DIAG 改成 true 重新打包即可。
  var DIAG = false;

  try {
    if (DIAG && !window.__dshDiag) {
      window.__dshDiag = 1;
      log('diag-injected bridge=' + (typeof window.androidBridge));
      var last = '';
      var attrNames = function (el) {
        if (!el) return null;
        var a = [];
        for (var i = 0; i < el.attributes.length; i++) a.push(el.attributes[i].name);
        return a.join('|');
      };
      setInterval(function () {
        try {
          var frame = document.querySelector('[data-dsh-frame]');
          var col = frame ? frame.querySelector('[class*="sidebarCol"]') : null;
          var mask = document.querySelector('[data-dsh-mobile-mask]');
          var dlgs = document.querySelectorAll('[role="dialog"][aria-label]');
          var names = [];
          for (var i = 0; i < dlgs.length; i++) names.push(dlgs[i].getAttribute('aria-label'));
          var o = {
            html: attrNames(document.documentElement),
            frame: attrNames(frame),
            colT: col ? getComputedStyle(col).transform : null,
            mask: mask ? (getComputedStyle(mask).display + '/open=' + mask.getAttribute('data-open')) : null,
            dlgs: names.join(','),
            css1: !!document.getElementById('dsh-suppress-drawer'),
            css2: !!document.getElementById('dsh-hide-upstream-export')
          };
          var j = JSON.stringify(o); // 仅用于输出；"变了才记"的判定见下一行，改用排除 colT 的 key
          // ⚠️ 比较用的 key 必须【排除 colT】：colT 是 sidebarCol 在动画中间态的
          // transform 矩阵，几乎每 tick 都在变（实测 -288.333 → -288.327 这种抖动），
          // 把它算进"变了才记"会让判定恒为真 → 每 1.5 秒写一行，日志被刷爆。
          var key = [o.html, o.frame, o.mask, o.dlgs, o.css1, o.css2].join('||'); if (key !== last) { last = key; log(j); }
        } catch (e) { /* ignore */ }
      }, 1500);
    }
  } catch (e) { log('diag err ' + e); }

  // 5) blob: 下载桥（2026-10-19 修复缺陷 2）
  //
  // 上游导出用 <a download href="blob:…"> 触发下载。Android 的 DownloadManager
  // 只接受 http/https，blob URL 送进去会抛 IllegalArgumentException，且异常被
  // 壳吞掉、用户没有任何提示（设备日志 17:28:03 / 20:01:45 两次实证）。
  //
  // 这里接管 blob 下载：把 blob 读成 base64 分块，交给壳的
  // androidBridge.dshBlobDownload{Begin,Append,Finish} 落盘到 下载/ 目录。
  // 非 blob 的 http/https 下载不拦截，继续走壳原有的 DownloadManager 通路。
  var BLOB_CHUNK = 512 * 1024; // 512KB 原始字节 ≈ 683KB base64，安全低于桥上限

  function bridgeHas(name) {
    try {
      return !!(window.androidBridge && typeof window.androidBridge[name] === 'function');
    } catch (e) { return false; }
  }

  function saveBlobViaBridge(blob, filename) {
    return new Promise(function (resolve, reject) {
      if (!bridgeHas('dshBlobDownloadBegin')) {
        reject(new Error('bridge missing dshBlobDownloadBegin'));
        return;
      }
      var begin;
      try {
        begin = JSON.parse(window.androidBridge.dshBlobDownloadBegin(filename || 'download.bin'));
      } catch (e) { reject(e); return; }
      if (!begin || !begin.ok) {
        reject(new Error('begin failed: ' + (begin && begin.error)));
        return;
      }
      var offset = 0;

      function next() {
        if (offset >= blob.size) {
          try {
            var fin = JSON.parse(window.androidBridge.dshBlobDownloadFinish());
            if (fin && fin.ok) { log('blob saved ' + fin.name + ' ' + fin.size + 'B'); resolve(fin); }
            else { reject(new Error('finish failed: ' + (fin && fin.error))); }
          } catch (e) { reject(e); }
          return;
        }
        var slice = blob.slice(offset, Math.min(offset + BLOB_CHUNK, blob.size));
        offset += BLOB_CHUNK;
        var reader = new FileReader();
        reader.onload = function () {
          try {
            // readAsDataURL 给出 "data:<mime>;base64,<payload>"，只取 payload
            var s = String(reader.result);
            var comma = s.indexOf(',');
            var payload = comma >= 0 ? s.slice(comma + 1) : s;
            var res = JSON.parse(window.androidBridge.dshBlobDownloadAppend(payload));
            if (res && res.ok) { next(); }
            else { reject(new Error('append failed: ' + (res && res.error))); }
          } catch (e) { reject(e); }
        };
        reader.onerror = function () { reject(reader.error || new Error('read error')); };
        reader.readAsDataURL(slice);
      }
      next();
    });
  }

  // 在捕获阶段拦 <a download> 的点击，抢在 WebView 发起 blob 导航之前接管
  try {
    document.addEventListener('click', function (ev) {
      try {
        var el = ev.target;
        while (el && el !== document.body && el.tagName !== 'A') { el = el.parentElement; }
        if (!el || el.tagName !== 'A') return;
        var href = el.getAttribute('href') || '';
        if (href.indexOf('blob:') !== 0) return; // 非 blob 交给壳的原有通路
        var name = el.getAttribute('download') || el.getAttribute('data-filename') || 'download.bin';
        ev.preventDefault();
        ev.stopPropagation();
        log('blob download intercepted: ' + name);

        // blob: URL 必须在同一上下文里 fetch 才能拿到内容
        fetch(href).then(function (r) { return r.blob(); }).then(function (b) {
          return saveBlobViaBridge(b, name);
        }).catch(function (e) {
          log('blob download failed: ' + e);
          try {
            if (window.androidBridge && window.androidBridge.debugLog) {
              window.androidBridge.debugLog('blob-download-failed ' + name + ' ' + e);
            }
          } catch (e2) { /* ignore */ }
        });
      } catch (e) { log('blob click handler err ' + e); }
    }, true);
  } catch (e) { log('blob listen err ' + e); }
})();

