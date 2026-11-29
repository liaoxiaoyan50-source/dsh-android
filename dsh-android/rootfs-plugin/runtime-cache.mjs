// ============================================================================
// DSH 运行时缓存路由插件（2026-10-15）
//
// 用途：把 /api/android/runtime-cache/{scan,execute} 注册进 dsh 引擎，
// 让移动插件开发者选项里的「清除运行时缓存」面板能读到真实数据。
//
// 来源：照搬官方 dsh-mobile-apk 的 plugins/dsh-android-linux-env/src/runtime-cache.ts
// （纯逻辑部分逐字保留，作者的安全纪律也在注释里）。
// 官方那份整个插件依赖 @dsh-android/dsh-android-bridge / dsh-shell-termux，
// 本环境没有这两个包，故只剥出 runtime-cache 的纯文件操作部分，
// 依赖仅 node:fs / node:os / node:path。
// ============================================================================

import { existsSync, lstatSync, readdirSync, rmdirSync, unlinkSync } from 'node:fs'
import { homedir } from 'node:os'
import { join, resolve } from 'node:path'

const MAX_LOG_GENERATIONS = 32

/** 当前代文件名（**绝不删**：壳侧 `tokenFromLog` 的唯一输入）。 */
export const CURRENT_ENGINE_LOG = 'engine.log'

/** 历史代文件名模式（`engine.log.1` .. `engine.log.N`）。 */
const ROTATED_LOG = /^engine\.log\.(\d+)$/

/**
 * `DSH_HOME/cache/**` 的子目录白名单：**逐子目录裁定**，只列「删掉后引擎能自行重建且不丢用户语义」
 * 且**在本仓有据可查**的子目录。
 *
 * 为什么整目录删不行：`cache/` 下既有可再生产物，也可能有引擎自管缓存（0.1.6-alpha.1 起
 * `cache/attachments/request-images` 是引擎自管的请求图片缓存，见
 * `docs/UPSTREAM-0.1.6-ALPHA2-DELTA-2026-09-17.md:257`）。整目录删会把它一起带走，而它是否
 * 可再生属上游语义——所以**未列入本表的子目录一律跳过并上报**（覆盖面随上游变化是有意为之）。
 *
 * **本版为空集，这是判定的结果而不是漏写**：本仓没有对任何 `cache/` 子目录给出「可安全再生」的
 * 依据（§4.3 的判据要求逐条成立才删；`pip` 之类看起来像工具缓存的目录名，在本仓无证据证明它就是
 * 那个缓存，照名字猜着删正是 §4.3⑤ 禁止的「猜测性删除」）。因此本版 `cache/**` **全部显式跳过**，
 * 并在结果里逐项上报 `not-allowlisted`；将来拿到上游/设备证据时只需往本表加名字。
 */
const CACHE_SUBDIR_ALLOW = new Set([])

/**
 * `DSH_HOME` 下**有据可查**的可再生缓存项（顶层名 → 依据）。
 *
 * 仅一项，且是三条独立证据的交汇：
 *  - `EngineManager.kt:1350`：`NODE_COMPILE_CACHE` 指向 `ensurePrivateDshData()/.node-compile-cache`
 *    ——即它就是 `DSH_HOME` 下的 V8 编译缓存目录，不是猜的；
 *  - `SnapshotUserData.kt:33` 把它列进 `preservedNames`（快照刷新不覆盖它）；
 *  - `docs/0.14.3-preview-PARALLEL-AGENT.md:654` 明确：它在保留名单里**不代表不可删**，
 *    属可再生产物（两项语义要分开）。
 *
 * 与 `cache/**` 的关系：`cache/` 整目录**永远不删**（见 `PRESERVED_TOP`），本表是独立的白名单项。
 */
const HOME_CACHE_ALLOW = new Map([
  ['.node-compile-cache', 'NODE_COMPILE_CACHE（EngineManager.kt:1350）+ 可再生产物（§12.2）'],
])

/** DSH_HOME 下**永不触碰**的顶层名（§4.3② 硬清单与 §12.2 的 preservedNames 同口径）。 */
const PRESERVED_TOP = [
  'sessions',
  'storages',
  'attachments',
  'workspaces',
  'undo-snapshots',
  'llm-deepseek',
  '.credentials.yaml',
  'settings.yaml',
  '.anonymous-user-id',
  '.private-layout',
  'models-store.json',
  'profiles',
  'cache',
] 



/** 显式跳过项（未识别/不存在/被硬清单拒绝），如实上报，不静默。 */

/** 扫描结果：可回收项 + 跳过项 + 汇总字节。 */

/** 单项执行结果（审计单位 = 一项）。 */

/** 执行结果总览。 */

/**
 * 解析引擎实际使用的 DSH_HOME。
 *
 * 优先级与上游 `resolveDshHome`（`dsh/packages/util/home-paths/src/index.ts:87`）逐条一致：
 * `$DSH_HOME` 优先（壳侧 `EngineManager.kt:1314` 注入 `ensurePrivateDshData()`），未注入才回落
 * `~/.dsh`。空/纯空白视为未设置——绝不把 home 解析成当前工作目录。
 *
 * 为什么不直接 import 上游 `@deepseek-ai/dsh-home-paths`：本插件走 `tsc` 直译、不做打包，
 * 该包不在注入集（`scripts/plugin-dirs.json`）的依赖闭合里，加进去会让快照装配期
 * `ERR_MODULE_NOT_FOUND`。语义与上游等价，且本函数只被本文件消费。
 * @param configured - 显式覆盖（当前无调用方；为测试与将来的 config 字段保留）。
 * @param env - 环境映射（默认真实环境）。
 * @returns 归一化的绝对路径。
 */

export function resolveHarnessHome(
  configured,
  env = process.env,
) {
  const fromEnv = env.DSH_HOME
  const selected = configured ?? (fromEnv !== undefined && fromEnv.trim() !== '' ? fromEnv : join(homedir(), '.dsh'))
  return resolve(selected)
}

/**
 * 解析日志根目录。
 *
 * 真源 = 壳侧注入的 `$DSH_FILES_DIR`（`EngineManager.kt:1316` 的 `context.filesDir`），引擎
 * `engine.log` 就落在它下面（`EngineManager.kt:836`）。
 * @param env - 环境映射。
 * @returns 绝对路径；未注入时返回 `''`（调用方据此显式跳过，不猜路径）。
 */
export function engineLogRoot(env = process.env) {
  const dir = env.DSH_FILES_DIR
  return dir !== undefined && dir.trim() !== '' ? dir : ''
}

/**
 * 判定一名顶层条目是否属硬清单（永不触碰）。
 * @param name - `DSH_HOME` 下的顶层名。
 * @returns `true` = 保留。
 */
export function isPreserved(name) {
  return PRESERVED_TOP.includes(name)
}

/** 递归求目录/文件的字节与项数；符号链接按链接本身体积计（不跟随，避免越界）。 */
function measure(path) {
  const stat = lstatSync(path)
  if (!stat.isDirectory()) return { bytes: stat.isFile() ? stat.size : 0, files: 1 }
  let bytes = 0
  let files = 0
  for (const name of readdirSync(path)) {
    try {
      const inner = measure(join(path, name))
      bytes += inner.bytes
      files += inner.files
    } catch {
      /* 不可读子项不计入体积：执行阶段该项会失败并如实上报，不阻断其余项 */
    }
  }
  return { bytes, files }
}

/** 递归删一个白名单命中的目录：逐文件取消链接，目录自底向上 rmdir。 */
function removeTree(path) {
  const stat = lstatSync(path)
  if (!stat.isDirectory()) {
    unlinkSync(path)
    return
  }
  for (const name of readdirSync(path)) {
    const child = join(path, name)
    if (lstatSync(child).isDirectory()) removeTree(child)
    else unlinkSync(child)
  }
  rmdirSync(path)
}

/**
 * 枚举白名单候选（**唯一删除依据**）。
 * @param dshHome - 已解析的 `DSH_HOME`。
 * @param logRoot - 已解析的日志根目录（`''` = 不可用）。
 * @returns 命中项与跳过项。
 */
export function scanTargets(dshHome, logRoot) {
  const targets = []
  const skipped = []

  // ── 引擎日志历史代：保留当前代 ──────────────────────────────────────────────
  if (logRoot === '') {
    skipped.push({ id: 'engine-log-root', path: '$DSH_FILES_DIR', reason: 'log-root-unresolved' })
  } else {
    if (!existsSync(join(logRoot, CURRENT_ENGINE_LOG))) {
      // 当前代不在场不阻止清理历史代（引擎可能尚未启动），但如实上报这一事实。
      skipped.push({ id: 'engine-log-current', path: join(logRoot, CURRENT_ENGINE_LOG), reason: 'current-generation-absent' })
    }
    for (let generation = 1; generation <= MAX_LOG_GENERATIONS; generation += 1) {
      const candidate = join(logRoot, CURRENT_ENGINE_LOG + '.' + String(generation))
      if (!existsSync(candidate)) continue
      try {
        const measured = measure(candidate)
        targets.push({
          id: 'engine-log-' + String(generation),
          kind: 'engine-log-generation',
          path: candidate,
          bytes: measured.bytes,
          files: measured.files,
        })
      } catch {
        skipped.push({ id: 'engine-log-' + String(generation), path: candidate, reason: 'unreadable' })
      }
    }
  }

  // ── DSH_HOME/cache/**：只按子目录分别裁定（整目录删被禁） ────────────────────
  const cacheRoot = join(dshHome, 'cache')
  if (!existsSync(cacheRoot)) {
    skipped.push({ id: 'cache-root', path: cacheRoot, reason: 'absent' })
  } else {
    let entries
    try {
      entries = readdirSync(cacheRoot)
    } catch {
      skipped.push({ id: 'cache-root', path: cacheRoot, reason: 'unreadable' })
      entries = []
    }
    for (const name of entries.sort()) {
      const candidate = join(cacheRoot, name)
      if (!CACHE_SUBDIR_ALLOW.has(name)) {
        // 未列入白名单的子目录（含引擎自管的 request-images 一类）：显式跳过并上报，不静默。
        skipped.push({ id: 'cache-' + name, path: candidate, reason: 'not-allowlisted' })
        continue
      }
      if (isPreserved(name)) {
        skipped.push({ id: 'cache-' + name, path: candidate, reason: 'preserved' })
        continue
      }
      try {
        const measured = measure(candidate)
        targets.push({
          id: 'cache-' + name,
          kind: 'cache-subdirectory',
          path: candidate,
          bytes: measured.bytes,
          files: measured.files,
        })
      } catch {
        skipped.push({ id: 'cache-' + name, path: candidate, reason: 'unreadable' })
      }
    }
  }

  // ── DSH_HOME 下有名有据的缓存目录（依据见 HOME_CACHE_ALLOW） ────────────────
  for (const name of [...HOME_CACHE_ALLOW.keys()].sort()) {
    const candidate = join(dshHome, name)
    if (!existsSync(candidate)) {
      skipped.push({ id: 'home-cache-' + name, path: candidate, reason: 'absent' })
      continue
    }
    try {
      const measured = measure(candidate)
      targets.push({
        id: 'home-cache-' + name,
        kind: 'home-cache-directory',
          path: candidate,
        bytes: measured.bytes,
        files: measured.files,
      })
    } catch {
      skipped.push({ id: 'home-cache-' + name, path: candidate, reason: 'unreadable' })
    }
  }
  return { targets, skipped }
}

/**
 * 扫描一条完整清理计划（只读，无副作用）。
 * @param env - 环境映射（默认 `process.env`；`DSH_HOME`/`DSH_FILES_DIR` 的真源）。
 * @returns 计划：可回收项、跳过项、可回收字节。
 */
export function planCleanup(env = process.env) {
  const dshHome = resolveHarnessHome(undefined, env)
  const logRoot = engineLogRoot(env)
  const { targets, skipped } = scanTargets(dshHome, logRoot)
  const allowed = targets.filter((target) => insideAllowedScope(target.path, dshHome, logRoot))
  for (const target of targets) {
    if (!allowed.includes(target)) skipped.push({ id: target.id, path: target.path, reason: 'scope-rejected' })
  }
  return {
    dshHome,
    logRoot,
    targets,
    skipped,
    reclaimableBytes: allowed.reduce((sum, target) => sum + target.bytes, 0),
  }
}

/**
 * 执行清理计划：**逐项删、每项后落审计回调、单项失败不中断其余项**。
 *
 * 调用方必须先展示 `plan.reclaimableBytes` 并由用户确认（§4.3③「先给出可回收体积再执行」）。
 * @param plan - `planCleanup` 的产物。
 * @param options - `audit` 每项完成后的审计回调；`shouldStop` 返回 true 时在**当前项之后**停止
 *   （执行可中断：已完成项保持已删除，未开始项一律不动，不留半删状态）；`remove` 为删除动作的
 *   测试接缝（缺省 = `removeTree`；仅用于**故障注入**断言「单项失败不改坏其余项」）。
 * @returns 逐项结果与汇总。
 */
export function executeCleanup(
  plan,
  options = {},
) {
  const remove = options.remove ?? removeTree
  const items = []
  for (const target of plan.targets) {
    if (options.shouldStop?.() === true) {
      // 中断：剩余项标 skipped（未触碰），而不是默默丢掉——调用方据此如实上报。
      items.push({ id: target.id, path: target.path, status: 'skipped', bytes: 0, reason: 'aborted' })
      continue
    }
    let result
    try {
      // 执行前对每一项再复核作用域：扫描与执行之间若有任何状态漂移，拒绝而非误删。
      if (!insideAllowedScope(target.path, plan.dshHome, plan.logRoot)) {
        result = { id: target.id, path: target.path, status: 'skipped', bytes: 0, reason: 'scope-rejected' }
      } else if (!existsSync(target.path)) {
        result = { id: target.id, path: target.path, status: 'skipped', bytes: 0, reason: 'vanished' }
      } else {
        remove(target.path)
        result = { id: target.id, path: target.path, status: 'removed', bytes: target.bytes }
      }
    } catch (error) {
      // 失败一律捕获如实上报：不为「清干净」强删/降权/改权限。
      result = {
        id: target.id,
        path: target.path,
        status: 'failed',
        bytes: 0,
        // P3-1：`reason` 一律是稳定码；OS 错误串进 `detail`（审计与 data-detail 可读），
        // 不上屏——旧实现把 `EBUSY: ...` 原样塞进 reason，页面只好照抄给用户。
        reason: 'remove-failed',
        detail: String(error?.message ?? error),
      }
    }
    items.push(result)
    if (options.audit !== undefined) {
      try {
        options.audit(result)
      } catch {
        /* 审计面不可用不改变删除结果（该项已 settled） */
      }
    }
  }
  const removedItems = items.filter((item) => item.status === 'removed')
  return {
    items,
    removedBytes: removedItems.reduce((sum, item) => sum + item.bytes, 0),
    removed: removedItems.length,
    failed: items.filter((item) => item.status === 'failed').length,
  }
}

/**
 * 面向 UI/审计的展示标签：绝不把应用私有目录的绝对路径下发到页面。
 * @param path - 绝对路径。
 * @param plan - 提供 `dshHome` 与 `logRoot` 的计划。
 * @returns `$DSH_HOME/...` 或 `$DSH_FILES_DIR/...` 形式的标签；不在两个根下时返回 `<unknown>`。
 */
export function displayLabel(path, plan) {
  if (plan.logRoot !== '') {
    const underLog = relativeUnder(path, plan.logRoot)
    if (underLog !== undefined && underLog !== '') return '$DSH_FILES_DIR/' + underLog
  }
  const underCache = relativeUnder(path, join(plan.dshHome, 'cache'))
  if (underCache !== undefined && underCache !== '') return '$DSH_HOME/cache/' + underCache
  const underHome = relativeUnder(path, plan.dshHome)
  if (underHome !== undefined && underHome !== '') return '$DSH_HOME/' + underHome
  return '<unknown>'
}

/** 统一成 `/` 分隔后比较：Windows 上 `join()` 产出 `\`，两侧混杂会漏判（本仓跨平台单测实测）。 */
function toPosix(path) {
  return path.replace(/\\/g, '/')
}

/**
 * 判断 `path` 是否落在 `root` 之下，返回相对片段（`undefined` = 不在其下）。
 * 按 `posix` 归一化两侧，避免 Windows 反斜杠与 `/` 混用导致漏判。
 */
function relativeUnder(path, root){
  const normalizedPath = toPosix(path)
  const normalizedRoot = toPosix(root).replace(/\/+$/, '')
  if (normalizedPath === normalizedRoot) return ''
  if (!normalizedPath.startsWith(normalizedRoot + '/')) return undefined
  return normalizedPath.slice(normalizedRoot.length + 1)
}

/**
 * 断言一条删除路径在白名单作用域内（执行前的防御性复核）。
 *
 * 三段独立判定，任一段不成立即拒绝。这是与 `scanTargets()` **相互独立**的第二道闸门：即便扫描面
 * 被改坏（把 `cache/attachments`、`sessions/` 之类塞进了计划），执行面仍然拒绝。
 *  1. `DSH_HOME/cache/<seg>`：`<seg>` **必须**再次命中 `CACHE_SUBDIR_ALLOW`（本版为空集 → 全拒）；
 *     两端以路径分隔符对齐，避免 `cache` 前缀匹配到 `cachefoo`；
 *  2. `DSH_HOME/<name>`：`<name>` 必须在 `HOME_CACHE_ALLOW` 且不在硬清单里；
 *  3. 日志根的 `engine.log.<N>` 一族（当前代 `engine.log` 与任何其它名字都拒绝）。
 * @param path - 待删的绝对路径。
 * @param dshHome - 已解析的 `DSH_HOME`。
 * @param logRoot - 已解析的日志根（`''` = 不可用）。
 * @returns `true` = 在白名单作用域内。
 */
export function insideAllowedScope(path, dshHome, logRoot) {
  const underCache = relativeUnder(path, join(dshHome, 'cache'))
  if (underCache !== undefined && underCache !== '') {
    const segment = underCache.split('/')[0] ?? ''
    return CACHE_SUBDIR_ALLOW.has(segment) && !isPreserved(segment)
  }
  const underHome = relativeUnder(path, dshHome)
  if (underHome !== undefined && underHome !== '' && !underHome.includes('/')) {
    return HOME_CACHE_ALLOW.has(underHome) && !isPreserved(underHome)
  }
  if (logRoot === '') return false
  const underLog = relativeUnder(path, logRoot)
  return underLog !== undefined && underLog !== '' && ROTATED_LOG.test(underLog)
}
