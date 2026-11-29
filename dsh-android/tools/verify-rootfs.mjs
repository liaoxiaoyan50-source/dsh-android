#!/usr/bin/env node
// rootfs 资产完整性校验：打包/发布前对 assets/rootfs.tar.gz 做关键内容断言。
// 用法：node tools/verify-rootfs.mjs   （工作目录任意；路径相对本脚本解析）
import { execFile as _execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { mkdtempSync, rmSync, writeFileSync, readFileSync, mkdirSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const execFile = promisify(_execFile);
const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');
const TARBALL = join(ROOT, 'assets', 'rootfs.tar.gz');

const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok, detail });
  console.log(`[${ok ? 'ok' : 'FAIL'}] ${name}${detail ? ' — ' + detail : ''}`);
};

if (!existsSync(TARBALL)) {
  console.error(`[FAIL] 找不到 ${TARBALL}`);
  process.exit(1);
}

const work = mkdtempSync(join(tmpdir(), 'verify-rootfs-'));
try {
  // 1) 列条目
  const { stdout: list } = await execFile('tar', ['tzf', TARBALL], { maxBuffer: 256 * 1024 * 1024 });
  const entries = list.split('\n').filter(Boolean);
  check('条目总数 > 20000', entries.length > 20000, `实际 ${entries.length}`);

  const must = [
    './opt/dsh/repair-profile.mjs',
    './root/.dsh/profiles/web/cordis.patch.yml',
    './root/.dsh/profiles/web/node_modules/@dsh-android/dsh-client-ui-responsive/package.json',
  ];
  for (const m of must) {
    check(`存在 ${m}`, entries.includes(m));
  }

  // 抽取辅助
  const extract = async (entry, dest) => {
    writeFileSync(dest, await execFile('tar', ['xzOf', TARBALL, entry], { maxBuffer: 256 * 1024 * 1024 }).then(r => r.stdout));
  };

  // 2) repair-profile.mjs 语法 + 补丁关键字
  const rpPath = join(work, 'repair-profile.mjs');
  await extract('./opt/dsh/repair-profile.mjs', rpPath);
  let syntaxOk = true, syntaxMsg = '';
  try {
    await execFile('node', ['--check', rpPath]);
  } catch (e) {
    syntaxOk = false; syntaxMsg = e.message.split('\n')[0];
  }
  check('repair-profile.mjs 语法可解析', syntaxOk, syntaxMsg);
  const rp = readFileSync(rpPath, 'utf8');
  check('repair-profile 含 BROWSER_FIXES', rp.includes('BROWSER_FIXES'));
  check('repair-profile 含 failOnStartupError: false 补丁', rp.includes("to: 'failOnStartupError: false'"));
  check('repair-profile 含 exclusive 还原补丁', rp.includes('exclusive: config.mode === "attach"'));
  check("repair-profile 不再写入 exclusive: true", !rp.includes("to: 'exclusive: true'"));

  // 3) profile patch：YAML + 行开关
  const patchPath = join(work, 'cordis.patch.yml');
  await extract('./root/.dsh/profiles/web/cordis.patch.yml', patchPath);
  const jyDir = join(work, 'js-yaml');
  await execFile('tar', ['xzf', TARBALL, '-C', work, './opt/dsh/node_modules/js-yaml']).catch(async () => {
    // 老 tar 需要逐条目
    mkdirSync(jyDir, { recursive: true });
  });
  const jyPkg = join(work, 'opt/dsh/node_modules/js-yaml/package.json');
  let patch = null, yamlErr = '';
  if (existsSync(jyPkg)) {
    try {
      const require2 = createRequire(jyPkg);
      const yaml = require2('js-yaml');
      patch = yaml.load(readFileSync(patchPath, 'utf8'));
    } catch (e) { yamlErr = e.message; }
  } else {
    yamlErr = 'tarball 内未找到 js-yaml';
  }
  check('cordis.patch.yml 可用 tarball 内 js-yaml 解析', patch !== null, yamlErr);
  if (patch) {
    const findRow = (id) => {
      for (const item of patch) {
        if (item && item.id === id) return item;
        if (item && Array.isArray(item.insert)) {
          const hit = item.insert.find(x => x && x.id === id);
          if (hit) return hit;
        }
      }
      return undefined;
    };
    for (const id of ['playwright-browser', 'computer-use']) {
      const row = findRow(id);
      check(`patch 行 ${id} disabled: true`, !!row && row.disabled === true, row ? `disabled=${JSON.stringify(row.disabled)}` : '缺行');
    }
    const ins = patch.find(x => x && Array.isArray(x.insert));
    check('patch 含 ui-responsive insert', !!ins && ins.insert.some(x => x && x.id === 'ui-responsive'));
  }

  // 4) @dsh-android 实体目录（非软链）
  const { stdout: verbose } = await execFile('tar', ['tzvf', TARBALL], { maxBuffer: 256 * 1024 * 1024 });
  const uiRows = verbose.split('\n').filter(l => l.includes('@dsh-android/'));
  const sample = uiRows.slice(0, 20);
  const linkRows = sample.filter(l => l.trim().startsWith('l'));
  check('@dsh-android 条目为实体文件（前 20 条无软链）', linkRows.length === 0, `样本 ${sample.length} 条，软链 ${linkRows.length} 条`);

  // 5) ROOTFS_VERSION 报告
  const svc = readFileSync(join(ROOT, 'java', 'ai', 'deepseek', 'dsh', 'DshService.java'), 'utf8');
  const m = svc.match(/ROOTFS_VERSION\s*=\s*"(\d+)"/);
  console.log(`[info] DshService ROOTFS_VERSION = ${m ? m[1] : '未找到'}`);
} finally {
  rmSync(work, { recursive: true, force: true });
}

const bad = results.filter(r => !r.ok);
console.log(`\n合计：${results.length - bad.length}/${results.length} 通过`);
process.exit(bad.length ? 1 : 0);
