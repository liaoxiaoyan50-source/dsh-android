#!/bin/sh
# 修复 rootfs 内的域名解析与 GitHub 可达性。
#
# 问题 1：/etc/resolv.conf 把境外解析器排在前面
#   原值: nameserver 1.1.1.1 / 8.8.8.8 / 223.5.5.5
#   本网络下 1.1.1.1 与 8.8.8.8 会间歇性整次超时（实测 5.1s，正是 glibc 默认
#   timeout:5 的一次完整超时），且返回被劫持的境外答案：
#     codearts.huaweicloud.com -> 103.198.200.211（正确应为 117.187.133.x）
#     copilot.tencent.com      -> 43.159.104.94  （国内为 183.230.68.151）
#   后果不只是慢：插件要连的 20 个域名里有 8 个因此连不通。
#   实测 30 次解析 p90 5112ms -> 89ms，>1s 次数 6 -> 0；
#   插件域名 443 可达 12/20 -> 20/20。
#
# 问题 2：github.com 的 A 记录只有 20.205.243.166，本链路对该 IP 实测 0/6 可达
#   （其余 GitHub 域名 raw/codeload/objects/api 均正常）。改用官方 IP 后 4/4 可达，
#   普通 fetch 连测 3/3 返回 200。
#
# 注意：这两个文件都可能由 Android App 在启动时写入，App 重启后如失效，
# 重新执行本脚本即可。
set -e

[ -f /etc/resolv.conf ] || { echo "!! /etc/resolv.conf 不存在" >&2; exit 1; }
[ -f /etc/hosts ] || { echo "!! /etc/hosts 不存在" >&2; exit 1; }

if ! ls /etc/resolv.conf.bak-* >/dev/null 2>&1; then
  cp -a /etc/resolv.conf "/etc/resolv.conf.bak-$(date +%Y%m%d-%H%M%S)"
  echo "==> 已备份原 resolv.conf"
fi

cat > /etc/resolv.conf <<'EOF'
nameserver 223.5.5.5
nameserver 119.29.29.29
nameserver 8.8.8.8
nameserver 1.1.1.1
options timeout:1 attempts:2
EOF
echo "==> resolv.conf:"; sed 's/^/    /' /etc/resolv.conf

if ! grep -q 'github.com' /etc/hosts; then
  if ! ls /etc/hosts.bak-* >/dev/null 2>&1; then
    cp -a /etc/hosts "/etc/hosts.bak-$(date +%Y%m%d-%H%M%S)"
  fi
  cat >> /etc/hosts <<'EOF'

# github.com 的 A 记录 20.205.243.166 在本链路实测 0/6 可达；下列官方 IP 实测 4/4。
140.82.121.3 github.com
4.237.22.38 github.com
EOF
  echo "==> 已钉入 github.com IP"
else
  echo "==> /etc/hosts 已有 github.com 条目，跳过"
fi

echo "==> 复测"
/usr/local/bin/node -e "
const dns=require('dns');
const names=['codearts.huaweicloud.com','www.workbuddy.ai','api.deepseek.com','registry.npmmirror.com'];
(async()=>{const all=[];let slow=0;
for(let i=0;i<12;i++){const n=names[i%names.length];const t=Date.now();
  await new Promise(r=>dns.lookup(n,()=>r()));const ms=Date.now()-t;all.push(ms);if(ms>1000)slow++;}
all.sort((a,b)=>a-b);
console.log('    解析 12 次: min='+all[0]+'ms p50='+all[6]+'ms max='+all[11]+'ms  >1s:'+slow);
for(const u of ['https://github.com/','https://registry.npmjs.org/']){
  const t=Date.now();
  try{const r=await fetch(u,{signal:AbortSignal.timeout(15000),redirect:'manual'});console.log('    '+u+' -> HTTP '+r.status+' '+(Date.now()-t)+'ms')}
  catch(e){console.log('    '+u+' -> ERR '+((e.cause&&e.cause.code)||e.name))}}
})()"
