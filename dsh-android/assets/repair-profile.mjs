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
import { readFileSync, writeFileSync, readdirSync, existsSync, symlinkSync, lstatSync, unlinkSync,
         rmSync, realpathSync, mkdirSync, renameSync, cpSync, readlinkSync, chmodSync } from 'node:fs';
import { createRequire } from 'node:module';
import { spawnSync } from 'node:child_process';
import { join, resolve, dirname } from 'node:path';
import yaml from 'js-yaml';

// 0) cordis.patch.yml 允许 !!js 标签（上游配置用 `workspaceRoot: !!js process.cwd()`）。
//    js-yaml 的默认 schema 不认这个标签，整份解析直接抛
//      YAMLException: unknown tag !<tag:yaml.org,2002:js>
//    后果不只是每次启动刷一段报错 —— 「补齐内置插件条目」那一步也整段跳过，
//    用户文件从此不再被自动补 row（日志实证：21:30:03 起每轮启动都 parse failed）。
//    这里只注册成普通标量：能读结构即可，不求执行。
const JS_TAG_SCHEMA = (() => {
  try {
    const t = new yaml.Type('tag:yaml.org,2002:js', {
      kind: 'scalar',
      resolve: () => true,
      construct: (d) => (d === null ? '' : String(d)),
    });
    return yaml.DEFAULT_SCHEMA.extend([t]);
  } catch (e) {
    console.error('[repair-profile] js tag schema err ' + e);
    return yaml.DEFAULT_SCHEMA;
  }
})();
/** 统一入口：所有 YAML 读取都走这里，避免有的地方又退回默认 schema。 */
function loadYaml(text) {
  return yaml.load(text, { schema: JS_TAG_SCHEMA });
}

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
// 与 audit 共用审计文件，但语义是"补齐"而非"剔除"：
// patch-seed / patch-merge 不是能力丢失，不该以 drop 前缀误导排查。
function record(kind, name) {
  dropped.push(kind + ' ' + name);
  console.error('[repair-profile] ' + kind + ' ' + name);
}

try {
  const g = spawnSync('git', ['--version'], { encoding: 'utf8' });
  console.error('[repair-profile] git status=' + g.status + ' out=' + String(g.stdout || '').trim());
} catch (e) { console.error('[repair-profile] git check err ' + e); }

// 0.4) 修复提取器丢掉的权限位（2026-10-14 实测新增）
//
// 设备端 TarGzExtractor 对 tar 的【硬链接】条目不还原权限位：tarball 里记的是
// 0755（hrwxr-xr-x），提取到设备上却变成 0600（-rw-------），该文件一执行就是
// "Permission denied"。对照实验：同为普通文件条目的 curl / 7z / node / dsh 都正常，
// 整包里 7 个硬链接条目全部中招 ——
//   /usr/bin/{unzip,uncompress,perl5.38.2}
//   /usr/local/lib/node_modules/pnpm/{pnpm,pn,pnpx,pnx}
// 其中 unzip 是 setup-toolchain.sh 的硬依赖，pnpm 更是 repair-profile 自己和
// plugin_manager 装插件的前提（症状：pnpm 存在但一执行就 Permission denied）。
//
// 治本要改 Java 侧的 TarGzExtractor（硬链接条目应当 link() 并复制源文件模式），
// 在那之前这里每次启动兜底 chmod；顺带扫一遍常见 bin 目录里「缺执行位的普通文件」，
// 这样以后包里再出现硬链接也能自愈。
try {
  const FIX_X = [
    '/usr/bin/unzip', '/usr/bin/uncompress', '/usr/bin/perl5.38.2',
    '/usr/local/lib/node_modules/pnpm/pnpm', '/usr/local/lib/node_modules/pnpm/pn',
    '/usr/local/lib/node_modules/pnpm/pnpx', '/usr/local/lib/node_modules/pnpm/pnx',
  ];
  const needX = (p) => {
    try { const st = lstatSync(p); return st.isFile() && (st.mode & 0o111) === 0; } catch { return false; }
  };
  let fixed = 0;
  for (const p of FIX_X) if (needX(p)) { try { chmodSync(p, 0o755); fixed++; } catch {} }
  for (const dir of ['/usr/local/bin', '/usr/bin', '/usr/sbin', '/bin', '/sbin']) {
    let names = [];
    try { names = readdirSync(dir); } catch { continue; }
    for (const n of names) {
      const p = dir + '/' + n;
      if (needX(p)) { try { chmodSync(p, 0o755); fixed++; } catch {} }
    }
  }
  console.error('[repair-profile] chmod self-heal: 修了 ' + fixed + ' 个文件');
} catch (e) { console.error('[repair-profile] chmod self-heal err ' + e); }

// 0.5) 清掉 pnpm 残留的 store 操作锁（2026-10-14 实测新增）
//
// 症状：启动时 repair-profile 的每次 pnpm 调用都失败，报
//   ERR_PNPM_STORE_DIR_OPEN_OPERATION_LOCK
//   Failed to open the store operation lock at "pnpm-store-operation-locks":
//   lock directory must be a real directory owned by the current user:
//   /tmp/pnpm-store-operation-locks-0
// 根因：pnpm 把该锁目录建在 /tmp，并且拒绝使用「不属于当前用户」的锁目录。
// 而本 App 有 root+chroot（跑成 uid 0）与 proot 回退（跑成 App uid）两种模式，
// /tmp 又在 rootfs 内跨启动保留 —— 上一次以另一种 uid 跑 pnpm 留下的锁目录
// （mode 0700，别人删不掉也认不了）会让下一次启动的 pnpm 直接失败。
// 后果：第 2 步把 dsh-codearts-auth 判为不可解析 → 剔除 → 插件永远装不上。
// /tmp 是 0777 且没有 sticky 位，所以这里可以直接清掉别人的残留。
try {
  const tmpDir = process.env.TMPDIR || '/tmp';
  let names = [];
  try { names = readdirSync(tmpDir); } catch {}
  let cleared = 0;
  for (const n of names) {
    if (n.indexOf('pnpm-store-operation-locks') === 0) {
      try { rmSync(join(tmpDir, n), { recursive: true, force: true }); cleared++; } catch {}
    }
  }
  if (cleared) console.error('[repair-profile] 清掉 ' + cleared + ' 个残留 pnpm 锁目录');
} catch (e) { console.error('[repair-profile] pnpm 锁清理 err ' + e); }

// 0) 一次性清理 link2symlink 造成的 store 损坏
if (!existsSync(L2S_MARK)) {
  console.error('[repair-profile] one-time l2s store cleanup');
  for (const p of [`${profDir}/node_modules`, `${home}/profiles/node_modules`, PNPM_STORE]) {
    try { rmSync(p, { recursive: true, force: true }); } catch {}
  }
  pnpm(['install', '--prefer-offline']);
  try { writeFileSync(L2S_MARK, '1'); } catch {}
}

// 0.6) plugins.txt 安装请求 —— 只进不退（2026-11-06 修复"静默降级"回环）
//
// 共享存储 /root/android/dsh-android/plugins.txt 是手写的安装请求，
// App 每次启动拷进 rootfs 的 /tmp/plugins.txt，本段原先无条件
// `pkg.dependencies[name] = spec` + `pnpm install`。后果：**界面里升好的插件被
// 请求文件里的旧 pin 静默按回去**。真机实测三次（dsh-log.txt）：
//   11-05 21:28  dsh-providers-hub 2.16.261105 → 2.11.261031
//   11-06 12:03  dsh-providers-hub 2.15.261104 → 2.11.261031
//   11-06 16:18  dsh-providers-hub 2.17.261106 → 2.11.261031
// 用户视角就是「插件版本没更新」，且每次重启都回退，极难察觉。
//
// 新契约：请求只能「装上」或「升上去」，永不降级。
//   已装 == 请求 / 已装满足请求范围 → 不动 package.json，也不跑 pnpm install
//   已装 >  请求（或请求范围上限低于已装）→ 记 skip-downgrade，保留已装
//   未装 或 可升级 → 才写入并 install
let semverLib = null;
try { semverLib = createRequire(DSH_NM + '/noop.js')('semver'); } catch {}
function installedVersion(name) {
  for (const base of [`${profDir}/node_modules`, DSH_NM]) {
    try {
      const v = JSON.parse(readFileSync(`${base}/${name}/package.json`, 'utf8')).version;
      if (v) return v;
    } catch {}
  }
  return null;
}
/** 判定一条安装请求：install（装/升）| satisfied（已满足）| downgrade（拒绝降级）。 */
function planInstall(name, spec, curSpec, have) {
  if (!spec) return { action: 'satisfied', why: 'no-spec' };
  if (!have) return { action: 'install', why: 'not-installed' };
  const S = semverLib;
  if (!S) return curSpec === spec ? { action: 'satisfied', why: 'spec-equal' } : { action: 'install', why: 'no-semver' };
  const exact = S.valid(spec);
  if (exact) {
    if (!S.valid(have)) return { action: 'install', why: 'have-unparsable' };
    if (S.eq(have, exact)) return { action: 'satisfied', why: 'same-version' };
    if (S.gt(have, exact)) return { action: 'downgrade', why: `installed ${have} > request ${exact}` };
    return { action: 'install', why: `upgrade ${have} -> ${exact}` };
  }
  const range = S.validRange(spec);
  if (range) {
    if (S.satisfies(have, range, { includePrerelease: true })) {
      return { action: 'satisfied', why: `${have} satisfies ${spec}` };
    }
    // 范围内最高版本无法离线求得：先看下限，下限都比已装高才算升级，否则宁可不动。
    const floor = S.minVersion(range, { includePrerelease: true });
    if (floor && S.valid(have) && S.gt(have, floor.version)) {
      return { action: 'downgrade', why: `installed ${have} > range floor ${floor.version}` };
    }
    return { action: 'install', why: `${have} unsatisfied by ${spec}` };
  }
  // 非版本规格（tag / file: / git / tarball URL）：声明一致就是已满足
  return curSpec === spec ? { action: 'satisfied', why: 'spec-equal' } : { action: 'install', why: 'opaque-spec' };
}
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
        const log = [];
        for (const line of lines) {
          let name = line, spec;
          const eq = line.indexOf('=');
          if (eq > 0) { name = line.slice(0, eq).trim(); spec = line.slice(eq + 1).trim(); }
          else {
            const sp = line.search(/\s/);
            if (sp > 0) { name = line.slice(0, sp).trim(); spec = line.slice(sp + 1).trim(); }
          }
          const have = installedVersion(name);
          const curSpec = pkg.dependencies[name];
          const plan = planInstall(name, spec, curSpec, have);
          log.push(`${name}: ${plan.action} (${plan.why})`);
          if (plan.action === 'install') {
            if (spec && curSpec !== spec) { pkg.dependencies[name] = spec; changed = true; }
            if (!bundles.includes(name)) { bundles.push(name); changed = true; }
          } else if (plan.action === 'downgrade') {
            // 明确拒绝：不动 package.json，也不动 bundles
            record('skip-downgrade', `${name} (${plan.why})`);
          }
        }
        console.error('[repair-profile] plugins.txt plan: ' + log.join(' | '));
        if (changed) {
          writeFileSync(pkgPath, JSON.stringify(pkg, null, 2) + '\n');
          console.error('[repair-profile] added plugins: ' + lines.join(' | '));
        } else {
          console.error('[repair-profile] plugins.txt: nothing to install (no downgrade applied)');
        }
        try {
          const ws = `${profDir}/pnpm-workspace.yaml`;
          let w = existsSync(ws) ? readFileSync(ws, 'utf8') : 'packages:\n  - .\n';
          if (!/scriptShell\s*:/.test(w)) w += '\nscriptShell: /bin/sh\n';
          writeFileSync(ws, w);
        } catch {}
        if (changed) pnpm(['install', '--prefer-offline']);
      }
    }
  }
} catch (e) { console.error('[repair-profile] plugins.txt err ' + e); }

// 1a) 内置插件软链进 profile
//
// ⚠️ 2026-10-18 修复（能力静默消失的第二个根因）：
// dsh-runtime-cache-route 之前【只】由 build-rootfs.sh 拷进
// profiles/web/node_modules/@dsh-android/，却从不写进 package.json 的 dependencies。
// pnpm install 把它当 extraneous 依赖，每次 `repair-profile` 第 2 步的
// `pnpm install --prefer-offline` 都会把这个目录卷走。证据（dsh-log.txt）：
//   16:53  [runtime-cache] 两个路由已注册      ← 正常
//   17:06  rootfs v27 解压 + pnpm install ×2
//   17:07  runtime-cache-route ... failed to import
// cordis.patch.yml 的 insert 行本身没错，是它指向的包被 pnpm 删了。
// 同时 /opt/dsh 在每次 rootfs 解压时被整体清空，所以不能只靠"文件已存在"判断，
// 必须两个来源都尝试：安装目录 → 工程 rootfs-plugin/。
const BUILTIN_LINKS = [
  ['dsh-client-ui-responsive', `${DSH_NM}/@dsh-android/dsh-client-ui-responsive`],
  ['dsh-runtime-cache-route', `${DSH_NM}/@dsh-android/dsh-runtime-cache-route`],
];
for (const [name, seed] of BUILTIN_LINKS) {
  const dst = `${profDir}/node_modules/@dsh-android/${name}`;
  try {
    // ⚠️ 2026-11-11 修复「悬空软链无法自愈」：
    //   原注释写「悬空软链 existsSync 返回 false，正好触发重建」—— 前半句对，后半句错。
    //   existsSync 对悬空链确实返回 false（所以会进重建分支），但 symlinkSync 对
    //   【已存在的软链】一律抛 EEXIST（不管它指的东西在不在），于是重建必然失败、
    //   被 catch 吞掉，软链永久停在坏指向上。真机后果：rootfs 重解压后 /opt/dsh 被
    //   清空重建，profile 里这些软链短暂悬空 → 自愈失败 → resolvable() 判 false →
    //   bundle 被剔除 → 能力静默消失（用户感觉「插件时好时坏」）。
    //   实测：existsSync(dangling)=false → symlinkSync → EEXIST → 指向仍是旧路径。
    //   修法：只要 dst 存在（含悬空链，用 lstatSync 探），先删再建。
    if (existsSync(seed) && !existsSync(dst)) {
      const stale = lstatSync(dst, { throwIfNoEntry: false });
      if (stale) {
        // ⚠️ 必须用 unlinkSync，不能用 rmSync：
        //   Node 的 rmSync({recursive:true}) 对【悬空软链】静默不删
        //   （实测：rmSync 不抛错、existsSync 变 false，但 lstatSync 仍返回 true，
        //     于是后面的 symlinkSync 照样 EEXIST）。unlinkSync 才是对的。
        try { unlinkSync(dst); } catch (e) { try { rmSync(dst, { recursive: true, force: true }); } catch {} }
      }
      mkdirSync(`${profDir}/node_modules/@dsh-android`, { recursive: true });
      symlinkSync(seed, dst);
      console.error('[repair-profile] seeded ' + name + ' into profile node_modules'
        + (stale ? ' (replaced dangling link)' : ''));
    } else if (!existsSync(seed) && name === 'dsh-runtime-cache-route') {
      // 安装目录里没有 → 从工程源码补一份（build-rootfs.sh 只处理 rootfs，不管已装机）。
      const cands = [
        '/root/android/xiangmu/dsh-android/rootfs-plugin',
        '/root/android/dsh-android/rootfs-plugin',
      ];
      const src = cands.find((c) => existsSync(c));
      if (src === undefined) {
        console.error('[repair-profile] WARN ' + name + ' missing and no source dir; runtime-cache routes will not register');
      } else {
        mkdirSync(seed, { recursive: true });
        cpSync(src, seed, { recursive: true, force: true });
        chmodSync(seed, 0o755);
        for (const f of readdirSync(seed)) {
          try { chmodSync(join(seed, f), 0o644); } catch {}
        }
        mkdirSync(`${profDir}/node_modules/@dsh-android`, { recursive: true });
        symlinkSync(seed, dst);
        console.error('[repair-profile] restored ' + name + ' from ' + src);
      }
    }
  } catch (e) { console.error('[repair-profile] seed ' + name + ' err ' + e); }
}

// 1a-2) 预置社区移动适配插件 dsh-mobile（2026-11-06 起替代 ui-responsive）
// 它随 rootfs 放在 /opt/dsh/node_modules/dsh-mobile（依赖树内嵌在包内，已裁 bin/），
// 这里只负责两件事：① 在 profile node_modules 建软链；② 登记到 dsh.profile.bundles。
// 不做 pnpm install —— 依赖已内嵌，装它反而会把 50 多个包平铺进 profile。
try {
  const dmSeed = `${DSH_NM}/dsh-mobile`;
  const dmDst = `${profDir}/node_modules/dsh-mobile`;
  if (existsSync(dmSeed)) {
    if (!existsSync(dmDst)) {
      // 同 1a 段：悬空软链 existsSync=false 但 symlinkSync 抛 EEXIST，必须先删再建。
      const stale = lstatSync(dmDst, { throwIfNoEntry: false });
      // 同 1a 段：悬空软链必须 unlinkSync（rmSync 对它是静默空转）。
      if (stale) { try { unlinkSync(dmDst); } catch (e) { try { rmSync(dmDst, { recursive: true, force: true }); } catch {} } }
      mkdirSync(`${profDir}/node_modules`, { recursive: true });
      try {
        symlinkSync(dmSeed, dmDst);
        console.error('[repair-profile] seeded dsh-mobile into profile node_modules'
          + (stale ? ' (replaced dangling link)' : ''));
      } catch (e) { console.error('[repair-profile] dsh-mobile link err ' + e); }
    }
    const p = readPkg();
    if (p) {
      p.dsh = p.dsh || {};
      p.dsh.profile = p.dsh.profile || {};
      if (!Array.isArray(p.dsh.profile.bundles)) {
        // ⚠️ 2026-11-26 修「全新安装引擎起不来」：全新安装时 pnpm/引擎会凭空生成
        // npm 模板 package.json（无 dsh 字段），这里若初始化成空数组，bundles 就只剩
        // 本段随后 push 的 dsh-mobile —— 核心 bundle dsh-base / dsh-web-app
        // （webServer/commands/connection 服务的提供者）永远不被登记，整个 profile
        // 启动失败：mobile-access 永久 pending、引擎不打印 URL、壳侧 90s 超时报
        // 「引擎 90 秒内没有输出启动地址」。真机全新安装 2026-11-26 00:15 复现，
        // 连续三轮全挂；老安装 profile 自带完整 bundles 走增量维护，从未触发。
        // 初始化基线必须带上核心 bundles（与 0.6 段 plugins.txt 的默认值同源）。
        p.dsh.profile.bundles = ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'];
      }
      if (!p.dsh.profile.bundles.includes('dsh-mobile')) {
        p.dsh.profile.bundles.push('dsh-mobile');
        writeFileSync(pkgPath, JSON.stringify(p, null, 2) + '\n');
        console.error('[repair-profile] registered bundle dsh-mobile');
      }
    }
  } else {
    console.error('[repair-profile] WARN dsh-mobile missing in install dir; mobile layout falls back');
  }
} catch (e) { console.error('[repair-profile] dsh-mobile seed err ' + e); }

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

// 1a) 钉版对齐运行时版本（2026-11-06）
// 升级 dsh 运行时后，profile 里钉死的 @deepseek-ai/dsh-* 插件版本会与新运行时
// 不兼容，引擎直接 "skipping profile bundle …" 跳过该 bundle ——
// 能力【静默消失】，日志里只有一行 warning。
// 实测：rootfs 升到 dsh 0.2.2-rc.1 后，
//   @deepseek-ai/dsh-subagent-codex / dsh-subagent-claude-code 仍钉 0.2.1-rc.5
//   → 每次启动都被跳过（dsh-log.txt 累计 14 次）；dsh-attachment 同样钉旧版。
// 这三个包都随 dsh 运行时发版（npm 上 0.2.2-rc.1 均存在），所以正确做法是
// 【对齐】而不是删除。只处理这三个已知包，绝不动用户自装的第三方插件。
// 失败即还原，绝不留下半成品 package.json。
const PIN_ALIGN = [
  '@deepseek-ai/dsh-attachment',
  '@deepseek-ai/dsh-subagent-codex',
  '@deepseek-ai/dsh-subagent-claude-code',
];
function runtimeDshVersion() {
  try {
    return JSON.parse(readFileSync(`${DSH_NM}/@deepseek-ai/dsh/package.json`, 'utf8')).version || null;
  } catch {
    return null;
  }
}
try {
  const rtVer = runtimeDshVersion();
  const p0 = readPkg();
  if (rtVer && p0 && p0.dependencies) {
    const before = { ...p0.dependencies };
    let changed = false;
    for (const n of PIN_ALIGN) {
      if (p0.dependencies[n] && p0.dependencies[n] !== rtVer) {
        p0.dependencies[n] = rtVer;
        changed = true;
      }
    }
    if (changed) {
      writeFileSync(pkgPath, JSON.stringify(p0, null, 2) + '\n');
      console.error('[repair-profile] pin-align -> ' + rtVer + ' (' + PIN_ALIGN.join(', ') + ')');
      const r = pnpm(['install', '--prefer-offline']);
      if (r.status !== 0) {
        writeFileSync(pkgPath, JSON.stringify({ ...p0, dependencies: before }, null, 2) + '\n');
        console.error('[repair-profile] pin-align pnpm install failed, package.json reverted');
      }
    }
  }
} catch (e) {
  console.error('[repair-profile] pin-align err ' + e);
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
//
// ⚠️ 2026-11-06 两处重修（真机端到端测试现场抓到，危害是【用户配置被吃】）：
//
// ① 原地改写使变更判定失真：prune() 直接改传入的对象（`delete node[k]` / 新建数组），
//    于是 `orig` 与 `pruned` 是同一份数据，`JSON.stringify` 对比永远相等 →
//    平时静默不生效；可一旦【顶层行】少了，判定又突然为真，把这次累积的所有
//    "不可解析 name" 一并删掉。修法：prune 前 `structuredClone`，判定只看真实差异。
//
// ② 递归进 `config` 找 `name`，把内容当插件行：
//    llm-pi-ai 的 `config.providers.code.models[]` 每项都有 `id` + `name`
//    （如 `name: Kimi-K3.1-Pro`），旧逻辑按"包名解析不到"把它们判为失效行。
//    实测后果：一旦触发剔除，5 个模型定义（cn:kimi-k3.1-pro / cn:deepseek-v4.1-flash /
//    cn:glm-5.3 / cn:glm-5.3-flash / global:deepseek-v4.1-flash）会被整段删掉，
//    模型列表直接消失，而日志只有一行 `drop row-in`。
//    修法：只有【不在 config 子树里】的对象才把 `name` 当包名判定。
//
// 另外：原先任何一行被剔除就用 `yaml.dump` 回写【整个文件】，用户 300+ 行里的注释、
// 引号风格、`!!js` 排版全部丢失，与 2.5 段「绝不整文件覆盖」的契约自相矛盾。
// 现在改【文本级删行】：只摘掉失效行（连同其子行与空掉的 `- insert:`），
// 其余字节原样保留；动手前留 .bak-prune-<ts> 备份，写前自证能解析、id 集合符合预期。
function prune(node, gone, inConfig = false) {
  if (Array.isArray(node)) return node.map((x) => prune(x, gone, inConfig)).filter((x) => x !== null);
  if (node && typeof node === 'object') {
    if (!inConfig && typeof node.name === 'string' && !resolvable(node.name)) {
      if (typeof node.id === 'string') gone.add(node.id);
      return null;
    }
    for (const k of Object.keys(node)) {
      const v = prune(node[k], gone, inConfig || k === 'config');
      if (v === null) delete node[k]; else node[k] = v;
    }
    return node;
  }
  return node;
}
/** 文本级删除：返回新文本；定位不到或有风险时返回 null（调用方保持文件原样）。 */
function dropRowsFromText(text, gone) {
  const lines = text.split('\n');
  const kill = new Set();
  // 1) 逐个"被剔除的 id"找到它的 item 块（- id: X 到缩进回落为止）
  for (let i = 0; i < lines.length; i++) {
    const m = /^(\s*)-\s+id\s*:\s*(['"]?)(.+?)\2\s*$/.exec(lines[i]);
    if (!m || !gone.has(m[3])) continue;
    const indent = m[1].length;
    kill.add(i);
    for (let j = i + 1; j < lines.length; j++) {
      const t = lines[j];
      if (t.trim() === '') { kill.add(j); continue; }
      const ind = t.length - t.trimStart().length;
      if (ind > indent) { kill.add(j); continue; }
      break;
    }
  }
  if (!kill.size) return null;
  // 2) 顶层 `- insert:` 若子项被清空，整块一起摘掉（否则 insert: null 会被引擎拒绝）
  for (let i = 0; i < lines.length; i++) {
    if (!/^-\s+insert\s*:\s*$/.test(lines[i])) continue;
    let j = i + 1, live = 0;
    for (; j < lines.length; j++) {
      const t = lines[j];
      if (t.trim() === '') continue;
      if (!/^\s/.test(t)) break;                     // 下一个顶层项
      if (/^\s*#/.test(t)) continue;                 // 注释不算活内容
      if (!kill.has(j)) live++;
    }
    if (live === 0) for (let k = i; k < j; k++) kill.add(k);
  }
  // 3) 按行号删除，保留其余字节
  const next = lines.filter((_, i) => !kill.has(i)).join('\n');
  // 4) 自证：必须能解析，且被剔除的 id 已不在 id 集合里
  try {
    const doc = loadYaml(next);
    const ids = new Set();
    const walk = (n) => {
      if (Array.isArray(n)) return n.forEach(walk);
      if (n && typeof n === 'object') {
        if (typeof n.id === 'string') ids.add(n.id);
        Object.values(n).forEach(walk);
      }
    };
    walk(doc);
    for (const id of gone) if (ids.has(id)) return null;
    return next;
  } catch { return null; }
}
let files = [];
try { files = readdirSync(profDir).filter((f) => /\.(ya?ml)$/i.test(f)); } catch {}
for (const f of files) {
  const p = join(profDir, f);
  try {
    const raw = readFileSync(p, 'utf8');
    const orig = loadYaml(raw);
    const gone = new Set();
    // 必须传副本：prune 会原地删键/换数组，直接比对 orig 会得到"没变化"（见上方①）
    const pruned = prune(structuredClone(orig), gone);
    if (JSON.stringify(pruned) === JSON.stringify(orig)) continue;
    const next = gone.size ? dropRowsFromText(raw, gone) : null;
    if (next === null) {
      console.error('[repair-profile] ' + f + ': 需要剔除 ' + [...gone].join(',')
        + ' 但文本定位/自证未通过，文件保持原样（请人工核对）');
      continue;
    }
    try { writeFileSync(`${p}.bak-prune-${Date.now()}`, raw, { mode: 0o600 }); } catch {}
    writeFileSync(p, next, { mode: 0o600 });
    for (const id of gone) audit('row-in', f + '#' + id);
  } catch (e) { console.error('[repair-profile] ' + f + ' err ' + e); }
}

// 2.5) 内置插件挂载条目：seed + 增量补齐（绝不整文件覆盖）
//
// 背景（2026-10-18 追 0.2.1-rc.2 时发现的事故级隐患）：
// 从前 build-rootfs.sh 直接把模板写成 rootfs/root/.dsh/profiles/web/cordis.patch.yml
// 并打进 rootfs.tar.gz。那是【用户数据】——插件管理器把用户装的每个插件配置都追加
// 在这个文件里（实测设备上 333 行 / 22 个顶层 - id:，从 ui-settings 到 agency-agents）。
// tar 里带这个条目，每次 ROOTFS_VERSION 变更后解压就会把它覆盖回 22 行模板：
// TarGzExtractor.writeStreamToFile 遇到不可写的文件会先 f.delete() 再重建，
// 文件自身 root:600 挡不住（父目录 0777 允许 unlink）。用户所有插件配置静默消失。
//
// 现在的契约：
//   - 模板放 /opt/dsh/cordis.patch.seed.yml（随 /opt/dsh 每次解压整体更新）
//   - 本文件缺失 → 用 seed 生成
//   - 本文件存在 → 只 append 缺失的内置条目，用户的内容一字不改
//   （不 yaml.dump 回写：那会抹掉用户 300 多行里的全部注释与排版）
const PATCH_PATH = `${profDir}/cordis.patch.yml`;
const PATCH_SEED = `${INSTALL_DIR}/cordis.patch.seed.yml`;
function patchIds(doc) {
  const ids = new Set();
  if (!Array.isArray(doc)) return ids;
  for (const row of doc) {
    if (!row || typeof row !== 'object') continue;
    if (typeof row.id === 'string') ids.add(row.id);
    if (Array.isArray(row.insert)) {
      for (const sub of row.insert) if (sub && typeof sub.id === 'string') ids.add(sub.id);
    }
  }
  return ids;
}
try {
  if (existsSync(PATCH_SEED)) {
    mkdirSync(profDir, { recursive: true });
    const seedText = readFileSync(PATCH_SEED, 'utf8');
    const seedDoc = loadYaml(seedText);
    if (!existsSync(PATCH_PATH)) {
      writeFileSync(PATCH_PATH, seedText, { mode: 0o600 });
      record('patch-seed', 'cordis.patch.yml');
      console.error('[repair-profile] seeded cordis.patch.yml from /opt/dsh');
    } else {
      const text = readFileSync(PATCH_PATH, 'utf8');
      let curDoc = null;
      let parsed = true;
      try { curDoc = loadYaml(text); } catch { parsed = false; }
      const have = parsed ? patchIds(curDoc) : null;
      if (!parsed) {
        // 用户文件已经是坏的：不碰它，只告警（引擎自己会报 YAML 错误）
        console.error('[repair-profile] cordis.patch.yml parse failed, left untouched');
      } else if (!Array.isArray(curDoc) || curDoc.length === 0) {
        // 空数组 / 空文件：等价于没有用户内容，直接用 seed
        writeFileSync(PATCH_PATH, seedText, { mode: 0o600 });
        record('patch-seed', 'cordis.patch.yml (was empty)');
        console.error('[repair-profile] cordis.patch.yml was empty -> seeded');
      } else {
        const missing = [];
        for (const row of Array.isArray(seedDoc) ? seedDoc : []) {
          if (!row || typeof row !== 'object') continue;
          if (Array.isArray(row.insert)) {
            // 只补能解析的：上一步 prune() 刚把不可解析的 insert 删掉，
            // 这里若无条件补回来就是与 prune 对着干（每次启动一删一加）。
            const lost = row.insert.filter((s) => s && typeof s.id === 'string'
              && !have.has(s.id) && (!s.name || resolvable(s.name)));
            if (lost.length) missing.push({ insert: lost });
          } else if (typeof row.id === 'string' && !have.has(row.id)) {
            missing.push(row);
          }
        }
        if (missing.length) {
          const add = yaml.dump(missing, { lineWidth: -1, noRefs: true });
          const backup = `${PATCH_PATH}.bak-seed-${Date.now()}`;
          writeFileSync(backup, text, { mode: 0o600 });
          const sep = text.endsWith('\n') ? '' : '\n';
          const merged = text + sep + '\n# ── 内置插件挂载条目（由 repair-profile 自动补齐）──\n' + add;
          // 写前先自证：合并结果必须能解析，且原有 id 全部还在
          let ok = false;
          try { ok = patchIds(loadYaml(merged)).size >= have.size; } catch { ok = false; }
          if (ok) {
            writeFileSync(PATCH_PATH, merged, { mode: 0o600 });
            record('patch-merge', missing.map((r) => (r.insert ? r.insert.map((s) => s.id).join(',') : r.id)).join(','));
            console.error('[repair-profile] cordis.patch.yml: appended ' + missing.length + ' missing row(s)');
          } else {
            console.error('[repair-profile] cordis.patch.yml merge self-check failed, left untouched');
          }
        }
      }
    }
  } else {
    console.error('[repair-profile] no cordis.patch.seed.yml (old rootfs?) -> skip patch seed');
  }
} catch (e) { console.error('[repair-profile] patch seed err ' + e); }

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
  // 0.2.1-rc.2 起上游已删除 browser-use 整条产品线（dsh-experimental-browser-use-*
  // 全部不在安装树里），本段成为历史兼容空转。缺文件属预期，不再打 skip 噪声；
  // 保留代码是为了兼容仍装着 0.2.0-rc.2 的旧 rootfs。
  if (!done && existsSync(`${profDir}/node_modules/@deepseek-ai/dsh-experimental-browser-use-runtime`)) {
    console.error('[repair-profile] browser-fix skip (missing) ' + fix.label);
  }
}

// 2.7) 第三方插件契约补丁（2026-11-06，幂等）
//
// skillhub 0.2.16（npm 最新版，无更新可用）仍在调用 `ctx.settings.register(...)`，
// 而 DSH 0.1.7 起 `ctx.settings` 已换成 SettingsForms —— register 被整个移除。
// 后果：每次启动刷两条
//     [skillhub] TypeError: settings.register is not a function
// 且 SkillHub 设置页永远不出现（技能搜索/安装不受影响）。
// 同类插件都有守卫（dsh-mcp-connector / dshmarket / dsh-providers-hub），
// 只有 skillhub 是裸调用。
//
// 为什么必须放在这里而不是构建期：skillhub 是用户装的 npm 包，住 profile 的
// node_modules；每次启动的 `pnpm install` 会按 store 原始内容把文件还原，
// 所以补丁必须在 install 之后重打（本节位于 0.6/2 的 install 之后）。
// 判据用 MARKER 幂等：已打过就跳过。
try {
  const MARK = 'dsh-android patch: settings-register-guard';
  const HOSTS = [
    `${profDir}/node_modules/@cocofhu/skillhub/lib/host.js`,
    `${DSH_NM}/@cocofhu/skillhub/lib/host.js`,
  ];
  const TARGET = "        settings.register('skillhub', Config, { base: config });";
  const replacement = [
    '        /* ' + MARK,
    '         * DSH 0.1.7+ 的 ctx.settings 是 SettingsForms，没有 register()。',
    '         * 裸调用会抛 TypeError（每次启动刷两条日志），并让设置页永远不出现。',
    '         * 新契约下直接跳过；技能搜索/安装功能不受影响。',
    '         * 恢复设置页需把配置迁到 profile 条目 config（另议）。',
    '         */',
    "        if (typeof settings?.register !== 'function') return;",
    TARGET,
  ].join('\n');
  const done = new Set();
  for (const p of HOSTS) {
    let real; try { real = realpathSync(p); } catch { continue; }   // 悬空/未装则跳过
    if (done.has(real)) continue;                                    // 软链可能指向同一文件
    done.add(real);
    try {
      const src = readFileSync(real, 'utf8');
      if (src.includes(MARK)) continue;                              // 已打过
      if (!src.includes(TARGET)) {
        console.error('[repair-profile] skillhub 目标行未匹配（版本变了？），跳过 ' + real);
        continue;
      }
      writeFileSync(real, src.replace(TARGET, replacement));
      record('patch', 'skillhub settings-register-guard');
    } catch (e) { console.error('[repair-profile] skillhub patch err ' + e); }
  }
} catch (e) { console.error('[repair-profile] patch section err ' + e); }

// 2.7b) skillhub 安装链路的 raw.githubusercontent.com 兜底（2026-11-06，幂等）
//
// 真机实测（OnePlus PJE110 / Android 15）：raw.githubusercontent.com 被按 SNI
// 重置 —— TCP 能连、TLS 握手被 RST，curl 与 node fetch 全部 000/超时。
// 用手机宿主的 /bin/curl 测同样 000，所以不是 chroot/DNS，是设备所在网络对
// 这一个域名的阻断。
//
// 后果：skillhub 的 installMarketPlugin() 在真正 pnpm add 之前要拉
//   https://raw.githubusercontent.com/<owner>/<repo>/cordis.patch.yml
// 做 loader id 冲突预检（lib/plugin-market.js 的 fetchPatchIdsFromSource），
// 而该函数【只对 HTTP 404 容错，超时/连接失败一律 throw】，于是：
//   广场里点「安装」→ 面板关闭 → 20 秒后 {"ok":false,"error":"timeout 20000ms ..."}
// 用户侧完全看不出真实原因，表现就是「插件广场装不了东西」。
//
// 实测三条可用替代通道（同一台设备、同一个 commit）：
//   raw.githubusercontent.com         000（TLS RST）
//   ghproxy.net/<原 URL>              200，但 node fetch 走双栈要 29s，超 20s 时限
//   api.github.com/.../contents/...   200，837ms  ← 选它
// 另外 ghproxy.net 有 AAAA 而本机 IPv6 不通，node 的 happy-eyeballs 会先卡死，
// 所以镜像方案天然不稳；api.github.com 无此问题。
//
// 修法：把该处 URL 换成「GitHub Contents API + accept: raw」，拿到的内容与
// raw 域完全一致。只改这一处 URL 与请求头，不动安装/校验语义。
try {
  const MARK7B = 'dsh-android patch: raw-gh-via-api';
  const TARGET7B = '    const url = `https://raw.githubusercontent.com/${pin[1]}/${pin[2]}/cordis.patch.yml`;';
  const REPL7B = [
    '    /* ' + MARK7B,
    '     * 设备网络按 SNI 阻断 raw.githubusercontent.com（TCP 通、TLS reset），',
    '     * 而下面的 fetchBytes 只对 404 容错、超时会直接抛 → 广场安装必然失败。',
    '     * 改走 GitHub Contents API（accept: raw），内容一致，实测 837ms。\n     * 注意 GITHUB_PIN 只有两组：pin[1]=owner/repo, pin[2]=sha。',
    '     */',
    '    const url = `https://api.github.com/repos/${pin[1]}/contents/cordis.patch.yml?ref=${pin[2]}`;',
  ].join('\n');
  const HOSTS7B = [
    `${profDir}/node_modules/@cocofhu/skillhub/lib/plugin-market.js`,
    `${DSH_NM}/@cocofhu/skillhub/lib/plugin-market.js`,
  ];
  const done7b = new Set();
  for (const p of HOSTS7B) {
    let real; try { real = realpathSync(p); } catch { continue; }
    if (done7b.has(real)) continue;
    done7b.add(real);
    try {
      const src = readFileSync(real, 'utf8');
      if (src.includes(MARK7B)) continue;
      // 先把上一版（ghproxy 镜像）还原成上游原样，避免两版叠加
      let base = src;
      if (base.includes('dsh-android patch: raw-gh-mirror-fallback')) {
        base = base
          .replace(/    \/\* dsh-android patch: raw-gh-mirror-fallback[\s\S]*?const url = RAW_GH;\n/, TARGET7B + '\n')
          .replace(/        let body;\n[\s\S]*?if \(lastErr\) throw lastErr;\n/, '        const { body } = await fetchBytesImpl(url, fetchOpts(cfg));\n');
      }
      if (!base.includes(TARGET7B)) {
        console.error('[repair-profile] raw-gh api: 目标行未匹配（版本变了？），跳过 ' + real);
        continue;
      }
      let out = base.replace(TARGET7B, REPL7B);
      // 给 fetch 带上 accept: raw，否则 API 返回 base64 JSON
      const FETCH_OLD = '        const { body } = await fetchBytesImpl(url, fetchOpts(cfg));';
      // http.js 写死 accept: */*，拿不到 raw —— Contents API 会返回 base64 JSON，本地解
      const FETCH_NEW = "        const { body } = await fetchBytesImpl(url, fetchOpts(cfg));\n        const j = JSON.parse(body.toString('utf8'));\n        const raw = typeof j.content === 'string' ? Buffer.from(j.content, j.encoding === 'base64' ? 'base64' : 'utf8').toString('utf8') : body.toString('utf8');";
      if (!out.includes(FETCH_OLD)) {
        console.error('[repair-profile] raw-gh api: fetch 行未匹配，跳过 ' + real);
        continue;
      }
      out = out.replace(FETCH_OLD, FETCH_NEW);
      // 返回语句改成用解出来的 raw
      out = out.replace("        return patchEntryIds(body.toString('utf8'));",
                        "        return patchEntryIds(raw);");
      if (!existsSync(real + '.bak-gh-api')) cpSync(real, real + '.bak-gh-api');
      writeFileSync(real, out);
      record('patch', 'skillhub raw-gh-via-api');
    } catch (e) { console.error('[repair-profile] raw-gh api err ' + e); }
  }
} catch (e) { console.error('[repair-profile] raw-gh api section err ' + e); }

// 2.7c) 把 skillhub 的两处补丁登记成 pnpm patchedDependencies（2026-11-11）
//
// 背景（真机实测的循环缺陷）：2.7/2.7b 是【改文件】式补丁，而 pnpm 的 store
// 才是唯一真源 —— 用户每装一个新插件，`pnpm add` 就会把
// @cocofhu/skillhub/lib/{host,plugin-market}.js 还原成上游原版，补丁随之丢失：
//   · host.js 丢失 → 每次启动刷 TypeError，设置页消失
//   · plugin-market.js 丢失 → 下一次装插件时 fetchPatchIdsFromSource 又走
//     raw.githubusercontent.com（本机被 SNI 阻断）→ "fetch failed"
// 实测复现：pnpm add 前补丁在，pnpm add 后补丁=0；随后装插件立即失败。
//
// 修法：登记到 pnpm 原生的 patchedDependencies —— pnpm 在每次安装后自动重放，
// 不依赖启动时机。patch 文件与 pnpm-workspace.yaml 都由本段生成/维护（幂等）。
// 原来的 2.7/2.7b 保留：它们负责「pnpm 尚未跑过」的首启场景，两者互补。
try {
  const PDIR = `${profDir}/patches`;
  // ⚠️ 2026-11-11 修复「硬编码版本号」：原先是字面量 @cocofhu__skillhub@0.2.16，
  // skillhub 一升级，patchedDependencies 的 key 就匹配不上 → pnpm 抛
  //   ERR_PNPM_UNUSED_PATCH: The following patches were not used: @cocofhu/skillhub@0.2.99
  // 于是【每次启动的 pnpm install 都失败】。实测确认 pnpm 会报错（不是静默），
  // 但失败会让后续装插件全部无法进行。
  // 现在从已装包动态取版本；取不到就跳过本段（交给 2.7/2.7b 的改文件式补丁）。
  const shVer = installedVersion('@cocofhu/skillhub');
  const PNAME = shVer ? `@cocofhu__skillhub@${shVer}.patch` : null;
  const PPATH = PNAME ? `${PDIR}/${PNAME}` : null;
  // 内容来自 `pnpm patch-commit` 产出（已由 pnpm 自校验过格式）
  const PATCH_TEXT = "diff --git a/lib/host.js b/lib/host.js\nindex ea752db77216ee8a767e8c5bf1718715d86c5421..a730bff88a85560ae9da85ef0ba664ab76371f62 100644\n--- a/lib/host.js\n+++ b/lib/host.js\n@@ -236,6 +236,11 @@ export function apply(ctx, config) {\n     // 不登记 skillhub 的话，客户端卡片永远不会被 dispatch。\n     ctx.inject(['settings'], (c) => {\n         const settings = c.settings;\n+        /* dsh-android patch: settings-register-guard\n+         * DSH 0.1.7+ 的 ctx.settings 是 SettingsForms，没有 register()。\n+         * 裸调用抛 TypeError，且设置页永不出现。\n+         */\n+        if (typeof settings?.register !== 'function') return;\n         settings.register('skillhub', Config, { base: config });\n     });\n     // 启动自检:验证「还有吗」offset 分页不再重复返回已展示卡片(D1 回归保护)。\ndiff --git a/lib/plugin-market.js b/lib/plugin-market.js\nindex c02c077632796a024f1c3ccb6071f2d31bc65af8..bd16141d7fd3e1d6ded8980cbbba54645e6a6599 100644\n--- a/lib/plugin-market.js\n+++ b/lib/plugin-market.js\n@@ -184,10 +184,18 @@ export async function fetchPatchIdsFromSource(source, cfg, fetchBytesImpl = fetc\n     const pin = GITHUB_PIN.exec(String(source || '').trim());\n     if (!pin)\n         return [];\n-    const url = `https://raw.githubusercontent.com/${pin[1]}/${pin[2]}/cordis.patch.yml`;\n+    /* dsh-android patch: raw-gh-via-api\n+     * 设备网络按 SNI 阻断 raw.githubusercontent.com（TCP 通、TLS reset），\n+     * fetchBytes 只对 404 容错、超时直接抛 → 广场安装必然失败。\n+     * 改走 GitHub Contents API（返回 base64 JSON，本地解），实测 <1s。\n+     * GITHUB_PIN 只有两组：pin[1]=owner/repo, pin[2]=sha。\n+     */\n+    const url = `https://api.github.com/repos/${pin[1]}/contents/cordis.patch.yml?ref=${pin[2]}`;\n     try {\n         const { body } = await fetchBytesImpl(url, fetchOpts(cfg));\n-        return patchEntryIds(body.toString('utf8'));\n+        const j = JSON.parse(body.toString('utf8'));\n+        const raw = typeof j.content === 'string' ? Buffer.from(j.content, j.encoding === 'base64' ? 'base64' : 'utf8').toString('utf8') : body.toString('utf8');\n+        return patchEntryIds(raw);\n     }\n     catch (err) {\n         if (err instanceof HttpError && /^HTTP 404/.test(err.message))\n";
  // 只有 patch 文件与登记都存在、且 pnpm 已经重放过，才算完成 —— 否则交给 2.7/2.7b
  if (!PNAME) {
    console.error('[repair-profile] skillhub 版本取不到，跳过 pnpm-patch 登记（2.7/2.7b 仍会打补丁）');
  } else if (existsSync(`${profDir}/node_modules/@cocofhu/skillhub/package.json`)) {
    try { mkdirSync(PDIR, { recursive: true }); } catch {}
    const cur = existsSync(PPATH) ? readFileSync(PPATH, 'utf8') : '';
    if (!cur.includes('dsh-android patch: raw-gh-via-api')) {
      writeFileSync(PPATH, PATCH_TEXT, { mode: 0o600 });
      record('patch', 'skillhub pnpm-patch 文件');
    }
    try {
      const ws = `${profDir}/pnpm-workspace.yaml`;
      let w = existsSync(ws) ? readFileSync(ws, 'utf8') : 'packages:\n  - .\n';
      // 已登记但【整行】与期望不一致 → 重写。
      // ⚠️ 只比 key 不够：实测把路径改成 patches/NONEXISTENT.patch 后 key 仍匹配，
      // 正则放行 → pnpm 拿到坏路径 → 启动即失败。必须连同文件名一起比。
      const wantKey = `'@cocofhu/skillhub@${shVer}': patches/${PNAME}`;
      const hasSame = w.indexOf(wantKey) >= 0;
      if (!hasSame) {
        // 去掉旧的 patchedDependencies 段（版本已变），再追加新的
        w = w.replace(/\npatchedDependencies:\n(?:  .*\n)*/g, '\n');
        w += `\npatchedDependencies:\n  ${wantKey}\n`;
        writeFileSync(ws, w);
        record('patch', 'skillhub pnpm-patch 登记 (' + shVer + ')');
        // ⚠️ 2026-11-11 修复「返回码未检查」：pnpm 失败（如 patch 应用不上）会让
        // 后续所有装插件失效，而脚本原先照常往下跑，日志里只有一段 pnpm 报错。
        const r = pnpm(['install', '--prefer-offline']);
        if (r.status !== 0) {
          console.error('[repair-profile] WARN pnpm install 失败（status=' + r.status
            + '），skillhub patch 可能未生效；2.7/2.7b 的改文件式补丁仍会兜底');
          record('warn', 'pnpm-patch install failed status=' + r.status);
        }
      }
    } catch (e) { console.error('[repair-profile] pnpm-patch 登记失败 ' + e); }
  }
} catch (e) { console.error('[repair-profile] pnpm-patch section err ' + e); }

// 2.8) 插件体检（2026-11-06 新增）：把「装上了却用不了」变成一条可读清单
//
// 症状：插件在界面里显示已安装，实际根本没生效。引擎侧只留一行
//   dsh: skipping profile bundle "@deepseek-ai/dsh-subagent-codex": ...
//         is incompatible with dsh 0.2.2-rc.1: requirements {...}
// 或者被 cordis.patch.yml 里的 disabled 静默关掉，用户完全无从察觉。
//
// 这里在启动前，用【引擎自己的判据】把所有插件预检一遍：直接 import
// @deepseek-ai/dsh-app-boot 的 evaluatePluginCompatibility()，
// 与 dsh 启动时是同一份逻辑、同一条 includePrerelease 规则，不会出现
// 「自检说没事、引擎说跳过」的两套标准。
// 结果写共享存储 plugin-health.txt（每行一条），日志里只打一行摘要。
try {
  const SHARED_HEALTH = `${SHARED}/plugin-health.txt`;
  const lines = [];
  let skip = 0, off = 0, miss = 0, okc = 0;
  let appBoot = null;
  try { appBoot = await import('file://' + DSH_NM + '/@deepseek-ai/dsh-app-boot/lib/index.js'); }
  catch (e) { console.error('[repair-profile] health: app-boot import failed: ' + e); }
  if (appBoot && typeof appBoot.evaluatePluginCompatibility === 'function') {
    const rt = appBoot.getDshRuntimeVersion();
    const pkg0 = readPkg() || {};
    const bundles = (pkg0.dsh && pkg0.dsh.profile && pkg0.dsh.profile.bundles) || [];
    const deps = Object.keys(pkg0.dependencies || {});
    const rowInfo = new Map();
    try {
      const rows = loadYaml(readFileSync(`${profDir}/cordis.patch.yml`, 'utf8')) || [];
      for (const r of Array.isArray(rows) ? rows : []) {
        const list = (r && Array.isArray(r.insert)) ? [...r.insert, r] : [r];
        for (const x of list) {
          if (x && typeof x.name === 'string' && !/^[a-z][a-z0-9+.-]*:/i.test(x.name) && x.name !== 'cordis:group') {
            rowInfo.set(x.name, { id: x.id, disabled: x.disabled === true });
          }
        }
      }
    } catch (e) { console.error('[repair-profile] health: patch rows unreadable: ' + e); }
    const names = [...new Set([...bundles, ...deps, ...rowInfo.keys()])].sort();
    for (const name of names) {
      const info = rowInfo.get(name);
      const tag = info ? (info.id ? info.id : '') : '';
      // 清单里可能有子路径导出（@deepseek-ai/dsh-plugin-manager/tools），逐段回退找 package.json
      let manifest = null, where = '';
      const cands = [
        `${profDir}/node_modules/${name}/package.json`,
        `${DSH_NM}/${name}/package.json`,
        `${profDir}/node_modules/${name.split('/').slice(0, 2).join('/')}/package.json`,
        `${DSH_NM}/${name.split('/').slice(0, 2).join('/')}/package.json`,
      ];
      for (const c of cands) { try { manifest = JSON.parse(readFileSync(c, 'utf8')); where = c; break; } catch {} }
      if (info && info.disabled) {
        off++;
        lines.push(`[DISABLED] ${name}${manifest ? '@' + manifest.version : ''}  在 cordis.patch.yml 里 disabled` + (tag ? ` (id: ${tag})` : ''));
        continue;
      }
      if (!manifest) {
        miss++;
        lines.push(`[MISSING]  ${name}  解析不到 package.json（没装好，或包名写错）` + (tag ? ` (id: ${tag})` : ''));
        continue;
      }
      let issue = null;
      try { issue = appBoot.evaluatePluginCompatibility(manifest, {}, rt); }
      catch (e) { lines.push(`[UNKNOWN]  ${name}@${manifest.version}  体检抛错: ${e && e.message}`); continue; }
      if (issue) {
        skip++;
        lines.push(`[WILL-SKIP] ${name}@${issue.version}  引擎会跳过：不满足 ${JSON.stringify(issue.requirements)}`);
      } else okc++;
    }
    const head = [
      `# DSH 插件体检  ${new Date().toISOString()}`,
      `# 运行时 dsh ${rt}   通过 ${okc} / 会被跳过 ${skip} / 已禁用 ${off} / 未安装 ${miss}`,
      '# [WILL-SKIP] 引擎启动时会整包跳过（能力静默消失）',
      '# [DISABLED]  被 profile patch 显式停用',
      '# [MISSING]   声明了但解析不到包',
      '',
    ];
    try { writeFileSync(SHARED_HEALTH, head.concat(lines).join('\n') + '\n'); } catch {}
    console.error(`[repair-profile] plugin health: pass=${okc} skip=${skip} disabled=${off} missing=${miss} -> ${SHARED_HEALTH}`);
    for (const l of lines) console.error('[repair-profile] health ' + l);
  }
} catch (e) { console.error('[repair-profile] plugin health err ' + e); }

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