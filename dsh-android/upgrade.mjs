// 一次性钩子：把修复后的 inject.js 推进正在跑的 App WebView 无法直接做
// （WebView 调试端口未开），所以这里做的是【确认 + 准备】：把 inject.js 写到
// 共享存储，并输出当前 skillhub 里 plaza 的定位逻辑快照，便于对比修复前后。
//
// 真正的生效路径：重装 APK（assets/inject.js 打进包），或在 WebView 里重新注入。
import { readFileSync, writeFileSync, existsSync, realpathSync } from 'node:fs';

const SHARED = '/root/android/dsh-android';
const INSTALL = process.env.DSH_INSTALL_DIR || '/opt/dsh';
const HOME = process.env.DSH_HOME || '/root/.dsh';
const log = (m) => console.error('[plaza-check] ' + m);

const out = [];
out.push('# SkillHub 插件广场定位排查 ' + new Date().toISOString());

// 1) 确认 skillhub 用的是对话区 rect
const cands = [
  `${HOME}/profiles/web/node_modules/@cocofhu/skillhub/lib/client.js`,
  `${INSTALL}/node_modules/@cocofhu/skillhub/lib/client.js`,
];
let real = null;
for (const p of cands) { try { real = realpathSync(p); break; } catch {} }
if (!real) { log('skillhub client.js 未找到'); }
else {
  const src = readFileSync(real, 'utf8');
  out.push('client.js = ' + real);
  out.push('useConversationBox 出现: ' + (src.includes('useConversationBox') ? 'yes' : 'no'));
  out.push('PlazaView 用 box 定位: ' + (/function PlazaView[\s\S]{0,300}box\.top/.test(src) ? 'yes' : 'no'));
  out.push('sh-plaza-page z-index: ' + (() => {
    const m = /\.sh-plaza-page\{[^}]*z-index:(\d+)/.exec(src);
    return m ? m[1] : '(not found)';
  })());
  out.push('data-phase 选择器: ' + (/querySelector\("\[data-phase\]"\)/.test(src) ? 'yes' : 'no'));
}

// 2) 记录 inject.js 里新加的修复块是否存在
try {
  const inj = readFileSync('/root/android/xiangmu/dsh-android/assets/inject.js', 'utf8');
  out.push('inject.js 含 dsh-plaza-mobile: ' + (inj.includes('dsh-plaza-mobile') ? 'yes' : 'no'));
} catch (e) { out.push('inject.js 读取失败: ' + e.message); }

const text = out.join('\n') + '\n';
try { writeFileSync(`${SHARED}/plaza-check-report.txt`, text); } catch {}
console.log(text);
