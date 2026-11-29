/**
 * DSH 运行时缓存路由插件（2026-10-15）。
 *
 * 用途：把 /api/android/runtime-cache/{scan,execute} 注册进 dsh 引擎，
 * 让移动插件（dsh-client-ui-responsive）开发者选项里的「清除运行时缓存」面板
 * 能读到真实数据——此前这两个端点在本机不存在，面板永远显示
 * 「运行时缓存可回收：读不到」。
 *
 * 做法照上游 dsh-mobile-apk 的 plugins/dsh-android-linux-env/src/index.ts：
 * 用 ctx.webServer.register({kind:'exact', path, handler}) 注册路由。
 * 官方那份整个插件还带 @dsh-android/dsh-android-bridge / dsh-shell-termux 两个依赖，
 * 本环境没有，故只保留 runtime-cache 这两个路由；纯逻辑在同目录 runtime-cache.mjs
 * （逐字来自官方 runtime-cache.ts，只做了 TS→JS 语法转换）。
 *
 * 安全纪律（与官方一致，逐条保留）：
 *  · 白名单制：只清理「有据可查的可再生产物」，不按名字猜着删；
 *  · DSH_HOME/cache/** 整目录永不删除，本版所有子目录都显式跳过并上报 not-allowlisted；
 *  · 硬清单（sessions/storages/attachments/profiles 等）永不触碰；
 *  · 扫描只用 lstat（不跟随符号链接，避免越界）；
 *  · execute 前重新扫描，体积以执行瞬间为准。
 */
import { planCleanup, executeCleanup, displayLabel } from './runtime-cache.mjs'

/** 只读扫描 → UI 载荷。 */
function cacheScanPayload(plan) {
  return {
    ok: true,
    reclaimableBytes: plan.reclaimableBytes,
    targets: plan.targets.map((target) => ({
      id: target.id,
      kind: target.kind,
      label: displayLabel(target.path, plan),
      bytes: target.bytes,
      files: target.files,
    })),
    skipped: plan.skipped.map((skip) => ({
      id: skip.id,
      label: displayLabel(skip.path, plan),
      reason: skip.reason,
    })),
  }
}

/** 执行清理 → UI 载荷（执行前重新扫描，体积以执行瞬间为准）。 */
function cacheExecutePayload(plan) {
  const report = executeCleanup(plan)
  return {
    ok: true,
    reclaimableBytes: report.reclaimableBytes,
    removedBytes: report.removedBytes,
    items: report.items.map((item) => ({
      id: item.id,
      label: displayLabel(item.path, plan),
      action: item.action,
      bytes: item.bytes,
      reason: item.reason ?? '',
    })),
  }
}

/**
 * 路由鉴权（照官方 authorizeMobileRoute 的口径精简）。
 *
 * 官方那条要同时适配「connection 的 Host/Origin/browser-session」与
 * 「回环 Host + 壳侧实时 controlToken」。本环境是 chroot 内引擎 + 本机 WebView，
 * 没有壳侧 token 通道，所以这里采用与 dsh 其它 /api 路由一致的判定：
 * 只接受来自回环地址的请求。删文件是不可逆操作，宁可严一点。
 */
function isLoopback(req) {
  try {
    const ra = req.socket && req.socket.remoteAddress ? req.socket.remoteAddress : ''
    return ra === '127.0.0.1' || ra === '::1' || ra === '::ffff:127.0.0.1'
  } catch {
    return false
  }
}

function sendJson(res, code, payload) {
  res.writeHead(code, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
  })
  res.end(JSON.stringify(payload))
}

/**
 * 插件入口。
 * @param ctx - cordis 上下文。
 */
export function apply(ctx) {
  ctx.inject(['webServer'], (webCtx) => {
    const wsvc = webCtx.webServer
    if (wsvc === undefined || typeof wsvc.register !== 'function') {
      console.error('[runtime-cache] webServer.register 不可用，路由未注册')
      return
    }

    // GET /api/android/runtime-cache/scan —— 只读，挂载即调用
    webCtx.effect(() => wsvc.register({
      kind: 'exact',
      path: '/api/android/runtime-cache/scan',
      handler: async (req, res) => {
        if (!isLoopback(req)) {
          sendJson(res, 403, { ok: false, error: 'loopback only' })
          return
        }
        if (req.method !== 'GET') {
          res.writeHead(405, {
            'content-type': 'application/json; charset=utf-8',
            'cache-control': 'no-store',
            allow: 'GET',
          })
          res.end(JSON.stringify({ ok: false, error: 'GET only' }))
          return
        }
        try {
          sendJson(res, 200, cacheScanPayload(planCleanup()))
        } catch (error) {
          console.error('[runtime-cache] scan failed: ' + error)
          sendJson(res, 500, { ok: false, error: 'scan-failed' })
        }
      },
    }), 'runtime-cache: scan route')

    // POST /api/android/runtime-cache/execute —— 执行清理（不可逆）
    webCtx.effect(() => wsvc.register({
      kind: 'exact',
      path: '/api/android/runtime-cache/execute',
      handler: async (req, res) => {
        if (!isLoopback(req)) {
          sendJson(res, 403, { ok: false, error: 'loopback only' })
          return
        }
        if (req.method !== 'POST') {
          res.writeHead(405, {
            'content-type': 'application/json; charset=utf-8',
            'cache-control': 'no-store',
            allow: 'POST',
          })
          res.end(JSON.stringify({ ok: false, error: 'POST only' }))
          return
        }
        try {
          sendJson(res, 200, cacheExecutePayload(planCleanup()))
        } catch (error) {
          console.error('[runtime-cache] execute failed: ' + error)
          sendJson(res, 500, { ok: false, error: 'execute-failed' })
        }
      },
    }), 'runtime-cache: execute route')

    console.error('[runtime-cache] 两个路由已注册')
  })
}
