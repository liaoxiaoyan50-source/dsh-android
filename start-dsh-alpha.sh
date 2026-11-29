#!/bin/sh
# 重启 DSH 0.1.6-alpha.2 测试实例（端口 3081，DSH_HOME=/root/.dsh-alpha）
# 全程不碰 /opt/dsh 与生产 3080。
#
# 两个必须处理的点：
#   1) chroot 里 /dev/pts 是空的（dsh-root.sh 用 `mount -o bind /dev` 而非 --rbind，
#      嵌套挂载没带进来），不补挂 devpts 则 forkpty(3) 失败 → 终端不可用。
#   2) 重启前必须确认旧进程真的退出，否则 EADDRINUSE。$! 在本环境不可靠，
#      因此按端口反查 PID。
set -e
PORT=3081
LOG=/tmp/dsh-alpha-3081.log

echo "==> 停掉旧实例 (port $PORT)"
for p in $(ps aux | grep "dsh/lib/bin.js" | grep -v grep | grep -- "--port $PORT" | awk '{print $2}'); do
  echo "    kill $p"; kill "$p" 2>/dev/null || true
done
# 等端口真正释放
i=0
while [ $i -lt 15 ]; do
  if ! ps aux | grep "dsh/lib/bin.js" | grep -v grep | grep -q -- "--port $PORT"; then break; fi
  sleep 1; i=$((i+1))
done
for p in $(ps aux | grep "dsh/lib/bin.js" | grep -v grep | grep -- "--port $PORT" | awk '{print $2}'); do
  echo "    强制 kill -9 $p"; kill -9 "$p" 2>/dev/null || true
done
sleep 2

echo "==> 补挂 devpts（终端必需）"
if [ "$(ls -A /dev/pts 2>/dev/null | wc -l)" -eq 0 ]; then mount -t devpts devpts /dev/pts 2>/dev/null || true; fi
if [ "$(ls -A /dev/pts 2>/dev/null | wc -l)" -eq 0 ]; then
  echo "!! /dev/pts 仍为空，PTY 会失败" >&2; exit 1
fi
echo "    /dev/pts OK"

echo "==> 启动"
cd /root/.dsh-alpha/profiles/web
nohup env HOME=/root USER=root DSH_HOME=/root/.dsh-alpha \
  PATH=/usr/local/bin:/usr/bin:/bin TERM=xterm-256color LANG=C.UTF-8 LC_ALL=C.UTF-8 \
  /usr/local/bin/node /root/dsh-alpha/node_modules/@deepseek-ai/dsh/lib/bin.js \
  web --no-open --host 127.0.0.1 --port "$PORT" > "$LOG" 2>&1 &
sleep 25

if grep -qE "EADDRINUSE|failed to load" "$LOG"; then
  echo "!! 启动失败：" >&2; tail -5 "$LOG" >&2; exit 1
fi

URL=$(grep -o "http://127.0.0.1:$PORT/?token=[A-Za-z0-9_-]*" "$LOG" | tail -1)
if [ -z "$URL" ]; then echo "!! 未拿到 URL，日志：" >&2; cat "$LOG" >&2; exit 1; fi

PID=$(ps aux | grep "dsh/lib/bin.js" | grep -v grep | grep -- "--port $PORT" | awk '{print $2}' | head -1)
echo "$PID" > /tmp/dsh-alpha-3081.pid
echo
echo "================ 打开这个地址（每次重启 token 会变）================"
echo "$URL"
echo "==================================================================="
