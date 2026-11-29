#!/bin/sh
# 把已构建的 dsh-codearts-auth 安装进运行中的 DSH web profile。
#
# 为什么不是 `dsh plugin add dsh-codearts-auth`：
#   * `dsh plugin` 只是把参数转发给 profile 目录里的 pnpm，而本机没有 pnpm
#     （报错：dsh: pnpm not found on PATH）。
#   * /root/android 是 FUSE 挂载且 noexec，pnpm/npm 的链接式安装在上面本就不可用。
#
# 关键设计：安装的是「拷贝」，且**刻意不带插件自带的 node_modules**。
#   插件的裸导入只有 @deepseek-ai/{cordis,dsh-credentials,dsh-llm,schemastery} 与 jose；
#   去掉自带 node_modules 后，Node 的常规向上查找会落到
#   /root/.dsh/profiles/node_modules —— 即安装自身的依赖闭包，从而与 host 共用
#   同一份 @deepseek-ai/* 模块实例。若带上自带 node_modules，插件会加载自己那份
#   cordis，造成双实例。
#
# 挂载点写在 profiles/web/cordis.patch.yml 里；该 profile 的 patchReload 为 live，
# 因此改补丁后 host 会热加载，无需重启。但**已打开的浏览器页面**需要刷新一次：
# window.__DSH_BOOT__ 在页面加载时注入，客户端半不会自动出现在旧页面里。
set -e

REPO="/root/android/插件安装/deepseek-harness-codearts"
PROFILE="/root/.dsh/profiles/web"
DST="$PROFILE/node_modules/dsh-codearts-auth"

[ -f "$REPO/lib/index.js" ] || { echo "!! 未找到构建产物 $REPO/lib/index.js，请先跑 rebuild-codearts.sh" >&2; exit 1; }
[ -f "$REPO/lib/client/jet-hub.js" ] || { echo "!! 未找到客户端产物 lib/client/jet-hub.js" >&2; exit 1; }

echo "==> 同步 $REPO -> $DST"
rm -rf "$DST"
mkdir -p "$DST"
cp -a "$REPO/package.json" "$REPO/cordis.patch.yml" "$DST/"
cp -a "$REPO/lib" "$DST/lib"

echo "==> 校验解析（插件裸导入必须落到安装自身的实例）"
cd "$PROFILE"
/usr/local/bin/node --input-type=module -e "
const m = await import('dsh-codearts-auth')
console.log('  import ok, name =', m.name, ', inject =', JSON.stringify(m.inject))
for (const s of ['@deepseek-ai/cordis','@deepseek-ai/dsh-credentials','@deepseek-ai/dsh-llm','@deepseek-ai/schemastery','jose'])
  console.log('  ', s.padEnd(32), '->', import.meta.resolve(s))
"

echo "==> 补丁中的挂载行"
# 注意 id 必须是 dsh-codearts-auth：codearts-auth 已被 dsh-providers-hub 占用当锚点
grep -n -A1 'id: dsh-codearts-auth' "$PROFILE/cordis.patch.yml" || {
  echo "!! cordis.patch.yml 里没有 dsh-codearts-auth 挂载行，请手工补：" >&2
  echo "   - insert:" >&2
  echo "       - id: dsh-codearts-auth" >&2
  echo "         name: 'dsh-codearts-auth'" >&2
  exit 1
}

echo "==> 完成。host 会热加载补丁；请刷新浏览器页面以加载客户端半。"
