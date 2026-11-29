#!/usr/bin/env node
// 会话数据体检与孤儿挂载工具（通过本机运行中的 DSH web API）。
// 默认 dry-run：只读，输出 blank 会话统计、孤儿会话清单、工作区概况。
// --apply：把「cwd 能匹配到工作区」的孤儿会话挂载回对应工作区（session/create）。
// 绝不删除任何会话。
//
// 用法：node tools/session-hygiene.mjs [--apply] [--base http://127.0.0.1:3080]
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const argv = process.argv.slice(2);
const APPLY = argv.includes('--apply');
const baseIdx = argv.indexOf('--base');
const BASE = baseIdx >= 0 ? argv[baseIdx + 1] : 'http://127.0.0.1:3080';
const LOG = '/storage/emulated/0/dsh-android/dsh-log.txt';

const say = (s) => console.log(s);
const die = (msg, code = 1) => { console.error(msg); process.exit(code); };

// ── 认证：从 dsh-log.txt 取最新 token，换 HttpOnly cookie ──────────────────
function latestToken() {
  let text = '';
  try { text = readFileSync(LOG, 'utf8'); } catch { die(`读不到日志 ${LOG}`); }
  const all = text.match(/token=[A-Za-z0-9_-]+/g) || [];
  if (!all.length) die('日志里没有 token=');
  return all[all.length - 1].slice('token='.length);
}

async function loginCookie() {
  for (let i = 0; i < 2; i++) {
    const token = latestToken();
    const res = await fetch(`${BASE}/?token=${encodeURIComponent(token)}`, { redirect: 'manual' });
    const setCookie = res.headers.getSetCookie ? res.headers.getSetCookie() : [res.headers.get('set-cookie') || ''];
    const pair = setCookie.map(c => c.split(';')[0]).find(c => c.includes('dsh-auth-'));
    if (res.ok || res.status === 303 || pair) {
      if (pair) return pair;
    }
    await new Promise(r => setTimeout(r, 1500)); // token 可能刚轮换，重取
  }
  die('无法取得 dsh-auth cookie（token 失效或服务未启动）');
}

let COOKIE;
async function api(path, body) {
  const res = await fetch(`${BASE}${path}`, {
    method: body ? 'POST' : 'GET',
    headers: { cookie: COOKIE, ...(body ? { 'content-type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) throw new Error(`${path} → HTTP ${res.status}`);
  return res.json();
}
const rpc = (method, args, argKey = '_request') =>
  api(`/api/${method.split('/')[0]}/${method.split('/')[1]}`, {
    type: 'client-request',
    rpcId: crypto.randomUUID(),
    method,
    payload: { args: { [argKey]: args } },
  });
const fileApi = (p) => api(`/api/file?path=${encodeURIComponent(p)}`);

// ── 主流程 ──────────────────────────────────────────────────────────────────
COOKIE = await loginCookie();
say(`# DSH 会话体检 ${APPLY ? '(--apply)' : '(dry-run)'} @ ${BASE}\n`);

const listRes = await rpc('session/list', {}, '_request');
if (!listRes?.result?.ok) die(`session/list 失败: ${JSON.stringify(listRes?.result?.error || listRes).slice(0, 300)}`);
const items = listRes.result.value.items || [];
say(`会话总数：${items.length}`);

// (a) blank 会话统计
const blanks = items.filter(i => i.blank);
const byDay = new Map();
for (const b of blanks) {
  const day = new Date(b.updatedAt).toISOString().slice(0, 10);
  byDay.set(day, (byDay.get(day) || 0) + 1);
}
say(`\n## (a) blank 会话：${blanks.length} 个（UI 会隐藏它们，不删除）`);
for (const [d, n] of [...byDay.entries()].sort()) say(`  ${d}  ${n}`);

// 工作区注册表
let registry;
try {
  const raw = await fileApi('/root/.dsh/storages/workspace.json');
  registry = typeof raw === 'string' ? JSON.parse(raw) : raw;
} catch (e) {
  die(`读不到 workspace.json：${e.message}`);
}
const workspaces = Object.values(registry?.tables?.workspaces || {});

say(`\n## (c) 工作区：${workspaces.length} 个`);
for (const w of workspaces) say(`  ${w.path}  会话 ${w.sessionIds.length}`);

// (b) 孤儿会话
const owned = new Set(workspaces.flatMap(w => w.sessionIds));
const orphans = items.filter(i => !i.blank && !owned.has(i.sessionId));
say(`\n## (b) 孤儿会话（非blank 且不在任何工作区）：${orphans.length} 个`);
for (const o of orphans) {
  const t = new Date(o.updatedAt).toISOString().replace('T', ' ').slice(0, 16);
  say(`  ${t}  ${o.sessionId}  cwd=${o.cwd}${o.parentSessionId ? '  parent=' + o.parentSessionId : ''}`);
}

if (!APPLY) {
  say('\n（dry-run 结束；加 --apply 可把 cwd 能匹配工作区的孤儿挂载回去）');
  process.exit(0);
}

say('\n## 挂载（--apply）');
let fail = 0;
for (const o of orphans) {
  const ws = workspaces.find(w => w.path === o.cwd);
  if (!ws) { say(`  跳过（无 cwd=${o.cwd} 的工作区） ${o.sessionId}`); continue; }
  try {
    const res = await rpc('session/create', { workspaceId: ws.id || Object.keys(registry.tables.workspaces).find(k => registry.tables.workspaces[k].path === ws.path), sessionId: o.sessionId }, 'request');
    const ok = res?.result?.ok;
    say(`  ${ok ? '✅' : '❌'} ${o.sessionId}`);
    if (!ok) { fail++; say(`     ${JSON.stringify(res?.result?.error || res).slice(0, 200)}`); }
  } catch (e) { fail++; say(`  ❌ ${o.sessionId}  ${e.message}`); }
}
say(`\n挂载完成，失败 ${fail} 个`);
process.exit(fail ? 1 : 0);
