// 启动前修复 profile（幂等）：
//   0) 一次性清理被 --link2symlink 搞坏的 pnpm store 并重装（.l2s.* 残留）
//   0.6) 按共享存储里的 plugins.txt 安装插件（<name>=<spec>，一行一个）
//   1) 把 profile 的 node_modules 顶层包软链到 dsh 安装目录（cordis loader 从那里解析）
//   1c) 自愈 link: 依赖（见下）
//   2) 声明仍解析不到 → pnpm install → 仍不行则剔除声明（@deepseek-ai/* 核心包永不剔除）
//   3) profile 下的 yml 递归剔除（同样保护核心包）
//   2.6) browser-use 会话创建补丁（failOnStartupError=false + 还原 exclusive，见下）
//   4) dump profile 到共享存储便于诊断
//
// ── 相对 rootfs 内 /opt/dsh 版本的改动（2026-09-22）─────────────────────────
//   A) 不再硬编码 /opt/dsh 作为 @dsh-android 的唯一来源；按候选目录探测。
//      原版在安装目录 != /opt/dsh 时仍从 /opt/dsh 拷贝，删掉 rc.2 后该分支会静默失效。
//   B) 新增 1c「link: 依赖自愈」——这是 bundle 被静默剔除的真正根因：
//      package.json 里的 link: 本地包目录还在，但 profile 的 node_modules 里没有软链，
//      于是 resolvable() 判 false，bundles 被 filter 掉，能力无声消失。
//      注意 cordis.patch.yml 刻意不重复声明 bundle 的 id（怕冲突），两边一起让路 = 全丢。
//   C) 剔除行为不再无声：被删的条目同时写一份审计文件，便于事后追查。
import { readFileSync, writeFileSync, readdirSync, existsSync, symlinkSync, lstatSync,
         rmSync, realpathSync, mkdirSync, renameSync, cpSync, readlinkSync } from 'node:fs';
import { createRequire } from 'node:module';
import { spawnSync } from 'node:child_process';
import { join, resolve, dirname } from 'node:path';
import yaml from 'js-yaml';

const home = process.env.DSH_HOME || '/root/.dsh';
const INSTALL_DIR = process.env.DSH_INSTALL_DIR || '/opt/dsh';
const profDir = `${home}/profiles/web`;
const pkgPath = `${profDir}/package.json`;
const DSH_NM = INSTALL_DIR + '/node_modules';
const PNPM_STORE = '/root/.local/share/pnpm/store';
const L2S_MARK = `${home}/.l2s-cleanup-v1`;
const SHARED = '/root/android/dsh-android';

const pnpmEnv = { ...process.env, PATH: '/usr/local/bin:/usr/bin:/bin:' + (process.env.PATH || '') };
function pnpm(args) {
  const r = spawnSync('pnpm', args, { cwd: profDir, timeout: 300000, encoding: 'utf8', env: pnpmEnv });
  console.error('[repair-profile] pnpm ' + args.join(' ') + ' status=' + r.status + (r.error ? ' err=' + r.error : ''));
  console.error('[repair-profile] pnpm out: ' + String(r.stdout || '').slice(-2500));
  console.error('[repair-profile] pnpm err: ' + String(r.stderr || '').slice(-2500));
  return r;
}
function readPkg() { try { return JSON.parse(readFileSync(pkgPath, 'utf8')); } catch { return null; } }

// 被剔除的条目写审计文件，避免"能力无声消失"
const dropped = [];
function audit(kind, name) {
  dropped.push(kind + ' ' + name);
  console.error('[repair-profile] drop ' + kind + ' ' + name);
}

try {
  const g = spawnSync('git', ['--version'], { encoding: 'utf8' });
  console.error('[repair-profile] git status=' + g.status + ' out=' + String(g.stdout || '').trim());
} catch (e) { console.error('[repair-profile] git check err ' + e); }

// 0) 一次性清理 link2symlink 造成的 store 损坏
if (!existsSync(L2S_MARK)) {
  console.error('[repair-profile] one-time l2s store cleanup');
  for (const p of [`${profDir}/node_modules`, `${home}/profiles/node_modules`, PNPM_STORE]) {
    try { rmSync(p, { recursive: true, force: true }); } catch {}
  }
  pnpm(['install', '--prefer-offline']);
  try { writeFileSync(L2S_MARK, '1'); } catch {}
}

// 0.6) plugins.txt 安装请求
try {
  let REQ = '/tmp/plugins.txt';
  if (!existsSync(REQ)) REQ = `${SHARED}/plugins.txt`;
  console.error('[repair-profile] plugins.txt exists=' + existsSync(REQ) + ' (' + REQ + ')');
  if (existsSync(REQ)) {
    const lines = readFileSync(REQ, 'utf8').split('\n').map((x) => x.trim()).filter((x) => x && !x.startsWith('#'));
    if (lines.length) {
      const pkg = readPkg();
      if (pkg) {
        pkg.dependencies = pkg.dependencies || {};
        pkg.dsh = pkg.dsh || {};
        pkg.dsh.profile = pkg.dsh.profile || {};
        const bundles = (pkg.dsh.profile.bundles =
          pkg.dsh.profile.bundles || ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app']);
        let changed = false;
        for (const line of lines) {
          let name = line, spec;
          const eq = line.indexOf('=');
          if (eq > 0) { name = line.slice(0, eq).trim(); spec = line.slice(eq + 1).trim(); }
          else {
            const sp = line.search(/\s/);
            if (sp > 0) { name = line.slice(0, sp).trim(); spec = line.slice(sp + 1).trim(); }
          }
          if (spec && pkg.dependencies[name] !== spec) { pkg.dependencies[name] = spec; changed = true; }
          if (!bundles.includes(name)) { bundles.push(name); changed = true; }
        }
        if (changed) {
          writeFileSync(pkgPath, JSON.stringify(pkg, null, 2) + '\n');
          console.error('[repair-profile] added plugins: ' + lines.join(' | '));
        }
        try {
          const ws = `${profDir}/pnpm-workspace.yaml`;
          let w = existsSync(ws) ? readFileSync(ws, 'utf8') : 'packages:\n  - .\n';
          if (!/scriptShell\s*:/.test(w)) w += '\nscriptShell: /bin/sh\n';
          writeFileSync(ws, w);
        } catch {}
        pnpm(['install', '--prefer-offline']);
      }
    }
  }
} catch (e) { console.error('[repair-profile] plugins.txt err ' + e); }

// 1a) 内置插件软链进 profile
try {
  const seed = `${DSH_NM}/@dsh-android/dsh-client-ui-responsive`;
  const dst = `${profDir}/node_modules/@dsh-android/dsh-client-ui-responsive`;
  if (existsSync(seed) && !existsSync(dst)) {
    mkdirSync(`${profDir}/node_modules/@dsh-android`, { recursive: true });
    symlinkSync(seed, dst);
    console.error('[repair-profile] seeded ui-responsive into profile node_modules');
  }
} catch (e) { console.error('[repair-profile] seed err ' + e); }

// 1b) profile 包软链到 dsh 安装目录
function linkInto(src, dst) {
  try { if (existsSync(dst) || lstatSync(dst)) return; } catch {}
  try { symlinkSync(src, dst); } catch {}
}
for (const nm of [`${profDir}/node_modules`, `${home}/profiles/node_modules`]) {
  let names = [];
  try { names = readdirSync(nm); } catch { continue; }
  for (const name of names) {
    if (name.startsWith('.')) continue;
    const src = join(nm, name);
    if (name.startsWith('@')) {
      let subs = [];
      try { subs = readdirSync(src); } catch { continue; }
      try { if (!existsSync(join(DSH_NM, name))) symlinkSync(src, join(DSH_NM, name)); } catch {}
      for (const sub of subs) linkInto(join(src, sub), join(DSH_NM, name, sub));
    } else {
      linkInto(src, join(DSH_NM, name));
    }
  }
}

// 1c) 自愈 link: 依赖 —— 本地包目录仍在，只是 node_modules 里缺软链时补上。
//     根因修复：不补的话 resolvable() 判 false，下一步会把 bundle 静默删掉。
try {
  const pkgL = readPkg();
  const deps = (pkgL && pkgL.dependencies) || {};
  for (const [name, spec] of Object.entries(deps)) {
    if (typeof spec !== 'string' || !spec.startsWith('link:')) continue;
    const target = resolve(profDir, spec.slice('link:'.length));
    if (!existsSync(target)) {
      console.error('[repair-profile] link dep target missing: ' + name + ' -> ' + target);
      continue;
    }
    const dst = join(profDir, 'node_modules', name);
    let present = false;
    try { present = existsSync(dst) || !!lstatSync(dst); } catch {}
    if (present) continue;
    try {
      mkdirSync(dirname(dst), { recursive: true });
      symlinkSync(realpathSync(target), dst);
      console.error('[repair-profile] self-healed link dep ' + name + ' -> ' + target);
    } catch (e) { console.error('[repair-profile] self-heal ' + name + ' err ' + e); }
  }
} catch (e) { console.error('[repair-profile] link self-heal err ' + e); }

// 若安装目录不是 /opt/dsh：让 profile 从该安装解析（清单 2.2.1 第 1 步），并给它补 @dsh-android
if (INSTALL_DIR !== '/opt/dsh') {
  // 维护 profiles/node_modules 为"指向该安装"的软链农场（不能是目录软链）：
  // dsh 的 healProfilesModuleFallback 用 lstat 逐包核对，每项必须是软链或 dsh proxy；
  // 目录软链穿透后看见真实目录会直接抛错退出（2026-09-22 启动故障的根因）。
  try {
    const pnm = home + '/profiles/node_modules';
    const farmPointsTo = (dir) => {
      let sawLink = false;
      let names = [];
      try { names = readdirSync(dir); } catch { return false; }
      for (const name of names) {
        if (name.startsWith('.')) continue;
        const f = join(dir, name);
        let st; try { st = lstatSync(f); } catch { continue; }
        if (st.isSymbolicLink()) {
          sawLink = true;
          if (!readlinkSync(f).startsWith(DSH_NM + '/')) return false;
        } else if (st.isDirectory() && name.startsWith('@')) {
          for (const sub of readdirSync(f)) {
            const sf = join(f, sub);
            let ss; try { ss = lstatSync(sf); } catch { continue; }
            if (!ss.isSymbolicLink()) return false;
            sawLink = true;
            if (!readlinkSync(sf).startsWith(DSH_NM + '/')) return false;
          }
        }
      }
      return sawLink;
    };
    let isLink = false;
    try { isLink = lstatSync(pnm).isSymbolicLink(); } catch {}
    // 必须用 isLink || ：farmPointsTo() 内部 readdirSync 会穿透目录软链，
    // 当 pnm 恰好是"内容看似正确的目录软链"时会误判为健康而不重置。
    if (existsSync(DSH_NM) && (isLink || !farmPointsTo(pnm))) {
      if (existsSync(pnm)) {
        if (isLink) rmSync(pnm, { force: true });
        else {
          const bak = `${pnm}.opt-dsh-bak`;
          try { if (!existsSync(bak)) renameSync(pnm, bak); else rmSync(pnm, { recursive: true, force: true }); } catch {}
        }
      }
      mkdirSync(pnm, { recursive: true });
      let n = 0;
      for (const name of readdirSync(DSH_NM)) {
        if (name === '.bin' || name === '.package-lock.json' || name === '.modules.yaml' || name === '.pnpm') continue;
        const src = join(DSH_NM, name);
        let st; try { st = lstatSync(src); } catch { continue; }
        if (name.startsWith('@') && st.isDirectory() && !st.isSymbolicLink()) {
          mkdirSync(join(pnm, name), { recursive: true });
          for (const sub of readdirSync(src)) {
            try { symlinkSync(join(src, sub), join(pnm, name, sub)); n++; } catch {}
          }
        } else {
          try { symlinkSync(src, join(pnm, name)); n++; } catch {}
        }
      }
      console.error('[repair-profile] rebuilt farm -> ' + DSH_NM + ' (' + n + ' links)');
    }
  } catch (e) { console.error('[repair-profile] profile nm switch err ' + e); }
  // 改动 A：按候选目录探测来源，不再写死 /opt/dsh
  try {
    const dstD = `${DSH_NM}/@dsh-android/dsh-client-ui-responsive`;
    if (!existsSync(dstD)) {
      for (const cand of ['/opt/dsh', INSTALL_DIR, `${home}/profiles/web/node_modules/@dsh-android`]) {
        const srcD = cand.endsWith('@dsh-android')
          ? `${cand}/dsh-client-ui-responsive`
          : `${cand}/node_modules/@dsh-android/dsh-client-ui-responsive`;
        if (!existsSync(srcD)) continue;
        mkdirSync(`${DSH_NM}/@dsh-android`, { recursive: true });
        cpSync(srcD, dstD, { recursive: true, force: true });
        console.error('[repair-profile] copied @dsh-android into ' + DSH_NM + ' from ' + cand);
        break;
      }
    }
  } catch (e) { console.error('[repair-profile] copy @dsh-android err ' + e); }
}

const bases = [pkgPath, `${home}/profiles/package.json`];
const reqs = bases.map((b) => { try { return createRequire(b); } catch { return null; } });
function isCore(name) { return typeof name === 'string' && name.startsWith('@deepseek-ai/'); }
// 改动 D（真正的根因修复）：与 dsh 自身的 resolveBundleDir 语义对齐。
// dsh 解析 bundle 时只探测「该目录下有 package.json」，明确不要求包导出
// main/exports/index.js（见 dsh-app-boot/lib/index.js 的 packageDirFromAnchor）。
// 原版 resolvable() 用 require.resolve()，对「配置型 bundle」——
// @local/dsh-tier3 / @local/dsh-mcp-demo 恰好没有 main/exports/index.js ——
// 必然误判为不可解析，于是每次启动都把它们的 bundle 声明删掉。
// 这就是 tier3 / mcp-demo 能力无声消失、且反复复发的真正原因。
function dirResolvable(name) {
  for (const b of bases) {
    let paths = [];
    try { paths = createRequire(b).resolve.paths(name) ?? []; } catch { continue; }
    for (const sp of paths) {
      if (existsSync(join(sp, name, 'package.json'))) return true;
    }
  }
  return false;
}
function resolvable(name) {
  if (typeof name !== 'string' || name.length === 0) return true;
  if (name.startsWith('.') || name.startsWith('/') || name.startsWith('cordis:')) return true;
  for (const r of reqs) { if (r) { try { r.resolve(name); return true; } catch {} } }
  if (dirResolvable(name)) return true;
  if (isCore(name)) {
    console.error('[repair-profile] WARN core package unresolved, keep entry: ' + name);
    return true;
  }
  return false;
}

// 2) 仍缺 → 装一次 → 再不行则剔除（核心包除外）
const pkg0 = readPkg();
if (pkg0) {
  const names = [...Object.keys(pkg0.dependencies || {}),
    ...(((pkg0.dsh || {}).profile || {}).bundles || [])];
  if (names.some((n) => !resolvable(n))) pnpm(['install', '--prefer-offline']);
}
const pkg = readPkg();
if (pkg) {
  let changed = false;
  if (pkg.dependencies) {
    for (const n of Object.keys(pkg.dependencies)) {
      if (!resolvable(n)) { delete pkg.dependencies[n]; audit('dep', n); changed = true; }
    }
  }
  const prof = pkg.dsh && pkg.dsh.profile;
  if (prof && Array.isArray(prof.bundles)) {
    const kept = prof.bundles.filter((b) => resolvable(b));
    if (kept.length !== prof.bundles.length) {
      for (const b of prof.bundles.filter((b) => !resolvable(b))) audit('bundle', b);
      prof.bundles = kept;
      changed = true;
    }
  }
  if (changed) writeFileSync(pkgPath, JSON.stringify(pkg, null, 2) + '\n');
}

// 3) yml 递归剔除（核心包除外）
function prune(node) {
  if (Array.isArray(node)) return node.map(prune).filter((x) => x !== null);
  if (node && typeof node === 'object') {
    if (typeof node.name === 'string' && !resolvable(node.name)) return null;
    for (const k of Object.keys(node)) {
      const v = prune(node[k]);
      if (v === null) delete node[k]; else node[k] = v;
    }
    return node;
  }
  return node;
}
let files = [];
try { files = readdirSync(profDir).filter((f) => /\.(ya?ml)$/i.test(f)); } catch {}
for (const f of files) {
  const p = join(profDir, f);
  try {
    const raw = readFileSync(p, 'utf8');
    const orig = yaml.load(raw);
    const pruned = prune(orig);
    if (JSON.stringify(pruned) !== JSON.stringify(orig)) {
      writeFileSync(p, yaml.dump(pruned, { lineWidth: -1 }));
      audit('row-in', f);
    }
  } catch (e) { console.error('[repair-profile] ' + f + ' err ' + e); }
}

// 2.6) browser-use 会话创建补丁（2026-09-25 修正，幂等）：
//
//   原始缺陷：mountSessionMcp 给每个会话挂 MCP 时把工具注册进【全局】作用域 →
//   第 2 个及之后的会话报 “tool ... is already registered”，而 runtime 写死
//   failOnStartupError: true 把注册失败升级为【整个 session/create 失败】。
//
//   ⚠️ 2026-09-24 的上一版补丁把 exclusive 改成 true，**这是错的**：
//   exclusive=true 会让第 2 个会话进入 blocked 分支，其中
//   createScope(ctx, agent).ctx.tools.restrict(...) 的 ctx 不被 dsh-tools 认作
//   agent 作用域 → 抛 “tools.restrict() requires a scoped context”
//   → 任何 session/create（新建对话、打开历史对话）全部失败。
//   已还原为上游原式 config.mode === "attach"。
//
//   现行策略：
//   a) runtime: failOnStartupError: true → false（唯一的补丁，保留）
//      MCP 启动/注册失败只降级为「无浏览器工具」，不拖垮会话创建。
//   b) 还原 exclusive: true → config.mode === "attach"（撤销旧补丁）
//   c) playwright-browser / computer-use 两行由 profile patch 统一关闭
//      （见 build-rootfs.sh 的 cordis.patch.yml；重提取后仍是关闭态）
//
//   pnpm install 可能把文件还原成上游版本，故每次启动都补；文件缺失/版本变化
//   时只告警不报错（上游修复后本段可删）。
const BROWSER_FIXES = [
  {
    label: 'playwright-mcp exclusive revert',
    files: [`${profDir}/node_modules/@deepseek-ai/dsh-experimental-browser-use-playwright-mcp/lib/index.js`],
    from: /exclusive:\s*true/,
    to: 'exclusive: config.mode === "attach"',
  },
  {
    label: 'browser-use-runtime failOnStartupError',
    files: [
      `${profDir}/node_modules/@deepseek-ai/dsh-experimental-browser-use-runtime/lib/types/mcp.js`,
      `${profDir}/node_modules/@deepseek-ai/dsh-experimental-browser-use-runtime/lib/mcp.js`,
    ],
    from: /failOnStartupError:\s*true/,
    to: 'failOnStartupError: false',
  },
];
for (const fix of BROWSER_FIXES) {
  let done = false;
  for (const file of fix.files) {
    if (!existsSync(file)) continue;
    try {
      const src = readFileSync(file, 'utf8');
      if (fix.from.test(src)) {
        const bak = file + '.bak-browser-fix';
        if (!existsSync(bak)) cpSync(file, bak);
        writeFileSync(file, src.replace(fix.from, fix.to));
        console.error('[repair-profile] browser-fix applied ' + fix.label + ' -> ' + fix.to);
      } else if (src.includes(fix.to)) {
        console.error('[repair-profile] browser-fix ok (already) ' + fix.label);
      } else {
        console.error('[repair-profile] browser-fix WARN pattern not found: ' + fix.label);
      }
      done = true;
      break;
    } catch (e) { console.error('[repair-profile] browser-fix err ' + fix.label + ': ' + e); }
  }
  if (!done) console.error('[repair-profile] browser-fix skip (missing) ' + fix.label);
}

// 改动 C：审计落盘
try {
  if (dropped.length) {
    writeFileSync(`${SHARED}/repair-dropped.txt`,
      '# repair-profile 剔除记录 ' + new Date().toISOString() + '\n' + dropped.join('\n') + '\n');
  }
} catch {}

// 4) dump
try {
  let dump = 'installDir=' + INSTALL_DIR + '\n';
  for (const n of ['dsh-codearts-auth', '@dsh-android/dsh-client-ui-responsive']) {
    let real = '(unresolved)';
    try { real = realpathSync(join(`${home}/profiles/node_modules`, n)); } catch {}
    dump += `${n} -> ${real}\n`;
  }
  // 改动：profile 内指向 /opt/dsh 的残留软链一并记录，便于确认 rc.2 是否还被引用
  try {
    for (const n of ['@dsh-android/dsh-client-ui-responsive']) {
      let real = '(unresolved)';
      try { real = realpathSync(join(`${profDir}/node_modules`, n)); } catch {}
      dump += `web/${n} -> ${real}\n`;
    }
  } catch {}
  if (dropped.length) dump += 'dropped=' + JSON.stringify(dropped) + '\n';
  const list = (dir, depth) => {
    if (depth > 1) return;
    let ents = [];
    try { ents = readdirSync(dir, { withFileTypes: true }); } catch { return; }
    for (const e of ents) {
      const p = join(dir, e.name);
      dump += (e.isDirectory() ? '[d] ' : '[f] ') + p + '\n';
      if (e.isDirectory() && !e.name.startsWith('.')) list(p, depth + 1);
    }
  };
  list(profDir, 0);
  writeFileSync(`${SHARED}/profile-dump.txt`, dump);
} catch {}
