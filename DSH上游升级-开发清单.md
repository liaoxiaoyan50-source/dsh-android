# DSH 上游升级 · 开发清单（转交开发者）

> 目标：把本机 DSH 从 **0.1.5-rc.2** 升级到上游 **0.1.6-alpha.2**，
> 从而获得官方内置交互终端（`dsh-client-ui-sidebar-terminal` + `dsh-api-terminal-controller`）。
>
> **⚠️ 本文档的核心不是「怎么升级」，而是「这台机器上升级为什么容易翻车」。**
> 本机不是普通 Linux，是 **Android APK + chroot rootfs**。第 2 节必须读完再动手。

---

## 0. 一句话结论

升级本身是 `npm i`，**风险不在 npm，在这几件事**：

1. **🔴 `chroot` 里 `/dev/pts` 是空的 → 终端必然 `forkpty(3) failed`**（已实测复现并定位）
   —— **这是终端的硬前提，不修的话升级到 alpha 也拿不到能用的终端。**
2. **`/opt/dsh` 位于 APK 的 chroot rootfs 内**，rootfs 重新提取时会被覆盖 → 升级可能"自己消失"
3. **`repair-profile.mjs` 每次启动都会改写 profile 配置**，且它**会剔除解析不到的包** → 升级后插件可能被静默删掉
4. ~~**`dsh-codearts-auth` 的 peer 依赖跨版本** → 你的 WorkBuddy/CodeArts 账号池可能挂掉~~
   → ✅ **已实测排除**：插件在 alpha 上**原样可用、无需改一行**，模型路由端到端跑通（**第 11 节**）

> **📌 第 1 项是本次实测新发现，且优先级最高**，详见第 0.5 节。
>
> **📌 可行性已确认**：终端 + 插件 + 账号池 + 模型路由**全部在 3081 验证通过**（第 10、11 节）。
> **唯一剩下的硬前提是第 1 项**（修 `devpts`），外加一个纯 UX 决策（第 12 节的两个浏览器）。

---

## 0.5 🔴 必须先修：`/dev/pts` 缺失导致 PTY 无法创建

### 0.5.1 现象（已复现）

升级到 `0.1.6-alpha.2` 后，`node-pty` 模块**能加载**，但一 spawn 就失败：

```
node-pty OK, spawn = function        ← 模块加载通过
Error: forkpty(3) failed.            ← 真正创建 PTY 时失败
    at new UnixTerminal (node-pty/lib/unixTerminal.js:94:24)
```

**关键对照**：用 `/opt/dsh`（0.1.5-rc.2）里的**旧版 node-pty** 测，报**一模一样的错**。
→ **这不是版本问题，是环境本身缺东西。** 也就是说，**即使不升级，这台机器上的任何 PTY 功能都不可能工作。**

### 0.5.2 根因

```
Android 侧:  devpts on /dev/pts type devpts (rw,...,mode=600,ptmxmode=000)   ← 是独立挂载
chroot 内:   /dev/pts 条目数 = 0                                            ← 空的
```

`dsh-root.sh` 第 6 行：

```sh
mount -o bind /dev "$ROOTFS/dev"     # ← 非 --rbind
```

**`mount -o bind` 不会带上嵌套在 `/dev` 下的子挂载**（`/dev/pts`、`/dev/shm`）。
所以 chroot 里 `/dev/pts` 只是个空目录，`forkpty(3)` 找不到 `ptmx`，直接失败。

### 0.5.3 验证：补挂后立刻可用

```bash
mount -t devpts devpts /dev/pts
```

补挂后实测 PTY 完全正常：

```
root@localhost:~# echo TERMINAL_WORKS; tty; echo COLORS=$(tput colors); echo 中文测试
TERMINAL_WORKS
/dev/pts/3          ← tty 正常分配
COLORS=256          ← 256 色可用
中文测试             ← 中文正常
```

### 0.5.4 持久修复方案（**交给开发者，改 APK 侧**）

> ⚠️ **本次未代为修改** —— 改的是 APK 侧文件，且 App 更新可能覆盖，
> 需要开发者确认后自行实施。运行时临时挂载的绕法见 0.5.4.3。

临时 `mount` 在 App 重启 / rootfs 重提后会丢失。**持久修复必须落到 APK 侧的
`/data/user/0/ai.deepseek.dsh/files/dsh-root.sh`**（唯一被 `su` 执行的那个启动脚本）。

#### 0.5.4.1 先备份

```sh
# 该文件由 App 在每次启动时写入，先确认现状
cp -a /data/user/0/ai.deepseek.dsh/files/dsh-root.sh \
      /data/user/0/ai.deepseek.dsh/files/dsh-root.sh.bak
```

#### 0.5.4.2 二选一

**方案 1（推荐）：把 `/dev` 改成递归绑定**

```sh
# 原（第 6 行）:
mount -o bind /dev "$ROOTFS/dev" 2>/dev/null
# 改为:
mount -o rbind /dev "$ROOTFS/dev" 2>/dev/null
```

**方案 2：显式补挂 devpts**（不想动 `bind` 时用）

```sh
mount -o bind /dev "$ROOTFS/dev" 2>/dev/null
mkdir -p "$ROOTFS/dev/pts"
mount -t devpts devpts "$ROOTFS/dev/pts" 2>/dev/null
```

> 两方案等价。**方案 1 更彻底**（连 `/dev/shm` 一起解决，见 0.5.5），
> **方案 2 更保守**（只补 `pts`，改动面最小）。任选其一。

#### 0.5.4.3 运行时绕法（本次测试实例用的就是这个）

改不了 APK 时可以**每次启动前补挂**，无需改文件：

```sh
# 幂等：只在为空时挂，避免重复叠加成多层
if [ "$(ls -A /dev/pts 2>/dev/null | wc -l)" -eq 0 ]; then
  mount -t devpts devpts /dev/pts
fi
```

已封装进 `start-dsh-alpha.sh`。**代价：每次 App 重启后都要重跑一次**，
终端才会恢复 —— 所以这只是过渡，不能替代 0.5.4.2。

#### 0.5.4.4 验证修复是否生效

```sh
# 1) /dev/pts 不再是空的
ls -A /dev/pts            # 期望至少看到 ptmx

# 2) forkpty 真的能过（这是最终判据）
cd /root/dsh-alpha && node --input-type=module -e "
import pty from 'node-pty';
const p=pty.spawn('/bin/bash',['-lc','echo PTY_OK; tty'],{name:'xterm-256color',cols:80,rows:24});
let o='';p.onData(d=>o+=d);
p.onExit(({exitCode})=>{console.log(exitCode, JSON.stringify(o));process.exit(0)});
"
# 期望: 0 "PTY_OK\r\n/dev/pts/N\r\n"
```

#### 0.5.4.5 必读的三条注意事项

1. **要 root**：该文件属 `ai.deepseek.dsh`，需 `su`。
2. **App 更新可能覆盖它**：该文件由 App 在启动时生成/更新，
   **升级 APK 后必须重新确认**方案是否还在。建议把本方案纳入 App 的
   发布检查清单，或直接改在 App 的生成逻辑里（更根本）。
3. **不要只改 `run.sh`**：`/opt/dsh/run.sh` **不是** App 实际执行的入口，
   真正生效的是这个 `dsh-root.sh`（见 1.2 的启动链）。改错文件会"看起来做了但没用"。

### 0.5.5 顺带确认：`/dev/shm` 可能同样缺失

`bind`（非 `rbind`）同样不会带 `/dev/shm`。若遇到共享内存相关报错，按同样思路补挂：

```sh
mount -t tmpfs tmpfs "$ROOTFS/dev/shm"
```

### 0.5.6 实测已验证的结论（2026-09-21）

在 `/root/dsh-alpha`（0.1.6-alpha.2）+ 3081 实例上已完整验证：

| 验证项 | 结果 |
|---|---|
| `node-pty` / `koffi` 在 aarch64 加载 | ✅ 均通过 |
| PTY 创建（补挂 devpts 后） | ✅ `state: "running"` |
| tty 分配 | ✅ `/dev/pts/3` |
| 256 色 | ✅ `COLORS=256` |
| 中文 | ✅ 正常 |
| 终端 UI 出现在 3081 的模块图里 | ✅ 含 `sidebar-terminal` + xterm |
| 合并 bundle 可取 | ✅ 4.97 MB，含 xterm |
| 控制器 RPC（`terminal/environment`/`shells`/`create`/`list`） | ✅ 全部 200 并返回真实数据 |
| shell 发现 | ✅ `/bin/bash -i`、`/usr/bin/bash -i` |

**唯一遗留**：`terminal/write` 需要 `attachmentId`，而该 id 由 `follow`（stream Remote）绑定 ——
`write` 返回 `control-unavailable / read-only` 是**正常的附件互斥语义**（HTTP 轮询不是合法的附件持有者），
**不是故障**。真实浏览器客户端会通过 stream carrier 持有附件，故不受影响。

**结论：补挂 devpts 后，alpha 的官方终端在本机可正常工作。**

---

## 1. 环境事实（已实测）

### 1.1 版本现状

```
本机 DSH        = 0.1.5-rc.2      ← 没有终端
npm latest      = 0.1.5-rc.2      ← dist-tag latest 还停在 rc.2
npm alpha       = 0.1.6-alpha.2   ← 有终端，2026-09-17 发布
Node            = v24.9.0
npm             = 11.6.0
架构            = aarch64
```

**⚠️ 陷阱**：直接 `npm i @deepseek-ai/dsh` 装到的还是 `0.1.5-rc.2`（latest tag 没动）。
**必须显式写 `@0.1.6-alpha.2`，或 `@alpha`。**

### 1.2 这台机器的真实结构（**最关键**）

不是普通 Linux，是 **Android App + chroot**：

```
Android APK (ai.deepseek.dsh, 进程 10427)
  └─ su -c sh /data/user/0/ai.deepseek.dsh/files/dsh-root.sh
       ├─ chroot /data/user/0/ai.deepseek.dsh/files/rootfs
       ├─ 先跑: node /opt/dsh/repair-profile.mjs     ← 每次启动都跑
       └─ 再跑: node /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js web --port 3080
```

**`/opt/dsh` 就在 rootfs 里**（已用 inode 验证是同一个目录）：

```
inode 714890  /opt/dsh
inode 714890  /proc/1/root/data/user/0/ai.deepseek.dsh/files/rootfs/opt/dsh
```

启动脚本 `dsh-root.sh` 全文（在 `/data/user/0/ai.deepseek.dsh/files/dsh-root.sh`）：

```sh
ROOTFS='/data/user/0/ai.deepseek.dsh/files/rootfs'
for d in proc sys dev root/android tmp; do mkdir -p "$ROOTFS/$d"; done
mount -o bind /proc "$ROOTFS/proc" 2>/dev/null
mount -o bind /sys "$ROOTFS/sys" 2>/dev/null
mount -o bind /dev "$ROOTFS/dev" 2>/dev/null
mount -o bind /storage/emulated/0 "$ROOTFS/root/android" 2>/dev/null
pkill -f 'dsh/lib/bin.js' 2>/dev/null
sleep 1
chroot "$ROOTFS" /usr/bin/env -i HOME=/root PATH=/usr/local/bin:/usr/bin:/bin DSH_HOME=/root/.dsh \
  /usr/local/bin/node /opt/dsh/repair-profile.mjs 2>&1
cd "$ROOTFS"
exec chroot "$ROOTFS" /usr/bin/env -i HOME=/root ... DSH_HOME=/root/.dsh ... \
  /usr/local/bin/node --expose-internals /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js web --no-open --host 127.0.0.1 --port 3080
```

**注意 `/root` 是「用户数据，会被保留」**（日志原文：`overlay; user data in /root is kept`），
而 `/opt/dsh` **不是** —— 它属于 rootfs，随 rootfs 提取被覆盖。

### 1.3 rootfs 提取行为（实测）

日志里 `extracting rootfs ... (overlay; user data in /root is kept)` 出现 **7 次**，
`========== launch` 出现 **20 次** —— 说明**不是每次启动都提取**，只在 rootfs 版本变化时提取。

- 当前 `/.dsh-rootfs-version` = **13**
- 日志最后一次提取是 `rootfs extracted (version 10)`

**推论**：`/opt/dsh` 的改动**在下一次 rootfs 提取时会被冲掉**。这是升级必须解决的第一问题。

### 1.4 工具链

| 工具 | 状态 |
|---|---|
| `node` | ✅ `/usr/local/bin/node` v24.9.0 |
| `npm` | ✅ v11.6.0，registry = `https://registry.npmjs.org/`，**ping 通** |
| `npx` | ✅ |
| `pnpm` | ❌ **PATH 里没有**（但日志显示 04:59 时用过 pnpm v12.5.1 —— 见 2.3） |
| `corepack` | ❌ |
| `git` | ❌ **ENOENT**（日志实测 `spawnSync git ENOENT`） |

**`/opt` 可写、可执行**（已实测：`/opt` 下放二进制能跑）。

### 1.5 本地定制（升级会碰到的）

| 定制 | 位置 | 升级风险 |
|---|---|---|
| 安卓移动端适配插件 | `@dsh-android/dsh-client-ui-responsive`（在 `/opt/dsh/node_modules/`） | 中 |
| CodeArts 认证插件 | `/root/.dsh/profiles/web/node_modules/dsh-codearts-auth`（拷贝，不带自身 node_modules） | **高** |
| jet-hub 账号池 | `/root/.dsh/settings.yaml` | 低 |
| 自定义模型路由 | `settings.yaml` 的 `llm-pi-ai` / `agent-default-model` | 低 |
| DNS/hosts 修复 | `/etc/resolv.conf`、`/etc/hosts`（`fix-dns.sh`） | **中**（rootfs 覆盖后失效） |
| 会话历史 | `/root/.dsh/sessions/` | 低（但要备份） |

`dsh-codearts-auth` 的 peer 依赖：

```json
{
  "@deepseek-ai/cordis": "^4.0.2",
  "@deepseek-ai/dsh-credentials": "^0.1.2-rc.1",
  "@deepseek-ai/dsh-commands": "^0.1.2-rc.1",
  "@deepseek-ai/dsh-llm": "^0.1.2-rc.1",
  "@deepseek-ai/schemastery": "^3.18.0"
}
```

`^0.1.2-rc.1` 这种 prerelease 范围**是否匹配 `0.1.6-alpha.2` 取决于 semver 规则**（同 major.minor=0.1 下 prerelease 的比较很微妙）。**升级后必须实测**，不能靠推断。

### 1.6 `repair-profile.mjs` 的行为（**升级的第二大坑**）

它每次启动都跑，会：

1. 清理 pnpm store（一次性）
2. 按 `plugins.txt` 装插件（本机**没有**这个文件，已确认 `exists=false`）
3. 把 profile 的 node_modules 软链到 `/opt/dsh/node_modules`
4. **`pnpm install --prefer-offline`**
5. **剔除解析不到的依赖和 bundle** ← **危险**
6. **把 patch yml 里解析不到的条目 prune 掉** ← **危险**

日志里就有它"剔东西"的实证：

```
[repair-profile] drop bundles @deepseek-ai/dsh-base,@deepseek-ai/dsh-web-app
```

**含义**：如果升级后某个包解析不到，`repair-profile` 会**静默把它从 profile 配置里删掉**，而不是报错。这会让"升级失败"表现成"功能莫名消失"。

**还有一个已发生过的故障**（日志 04:59）：

```
Error: dsh: plugin tree failed to load: dsh: 1 entry did not activate
dsh-codearts-auth: pending (waiting for services: credentials, commands, llm)
```

那次是 `drop bundles` 把 base/web-app 剔掉后，`credentials/commands/llm` 服务没起来，
`dsh-codearts-auth` 永久 pending → **整个 profile 启动失败**。升级时必须盯这个。

---

## 2. 升级方案

### 2.1 核心矛盾

`/opt/dsh` 在 rootfs 里 → 升级它，下次 rootfs 提取就没了。
`/root` 被保留 → 适合放"升级后的安装"。

**所以推荐方案是：把新版 DSH 装到 `/root/` 下，改启动脚本指向它，而不是原地覆盖 `/opt/dsh`。**

### 2.1.1 这次升级的实质：整体替换，不是"覆盖安装"

> **一句话**：运行时**整个 DSH 栈都换成 alpha**（250 个包版本锁步），
> 但**磁盘上不覆盖 `/opt/dsh`** —— 换的是"进程从哪个目录读"。
> 这就是「回滚只要改一行，而升级却是全量」的原因。

#### 规模（已实测对比）

```
@deepseek-ai 包：  /opt/dsh (rc.2) 241 个  →  /root/dsh-alpha 261 个
同名包 237 个里：  版本变化 228 个；版本未变仅 9 个
alpha 内部：       250 个包锁步在 0.1.6-alpha.2
                   4 个包消失，24 个新增
```

**228 / 237 的包都换了版本** —— 这些包**版本锁步**，无法挑着升。

#### 换掉什么 / 保留什么

| | 换掉 | 保留 |
|---|---|---|
| `@deepseek-ai/dsh-*`（250 个） | ✅ 全部换成 0.1.6-alpha.2 | |
| 前端 bundle | ✅ 换成 alpha 的（UI 因此多了终端、浏览器标签） | |
| `node-pty` 等原生依赖 | ✅ 换成 alpha 的版本 | |
| **`/opt/dsh` 上的 rc.2** | | ✅ **原样保留**，作回滚目标 |
| **`/root/.dsh` 用户数据** | | ✅ 会话 / `settings.yaml` / `.credentials.yaml` |
| **`dsh-codearts-auth` 插件** | | ✅ 已实测原样可用（第 11 节） |
| **你的 `cordis.patch.yml`** | | ✅ 保留，但由 alpha 重新解释 |

> **"整体替换"是运行时语义**：进程里跑的 100% 是 alpha，无 rc.2 残留。
> **磁盘语义上 rc.2 还在**（`/opt/dsh` 未被改动）。

#### 因此：做不到"只升级终端"

版本锁步 + 全量替换意味着：

- 想要 alpha 的终端 → **必须换掉整个 250 包的栈**
- 想"只换前端拿终端 UI" → 正是 2.2.1 与 3.3 反复警告的**混版本失败模式**

> **这也是第 11 节那些验证之所以必需的原因**：既然是全量替换，
> 就得确认**所有东西**在新版本上都能跑，而不是只确认终端能开。

#### 全量替换的必然代价

有 4 个包在 alpha 中消失，其中最需要注意的是 `dsh-code-runtime-worker-thread`
（**它在 rc.2 里是默认启用的一行**）—— 详见 **5.5**。

### 2.2 方案 A：装到 `/root/dsh-alpha`（**推荐，已实测跑通**）

**优点**：`/root` 跨 rootfs 提取保留；`/opt/dsh` 原样不动，随时可回滚。
**代价**：要改 APK 的 `dsh-root.sh`（在 Android 侧，需 root 权限）。

> **✅ 本节已于 2026-09-21 实测执行成功**，测试实例跑在 3081，生产 3080 未受影响。
> 结果见第 0.5.6 节。启动脚本：`/root/android/插件安装/start-dsh-alpha.sh`。

```bash
# ── 第 0 步：备份（必做）──
cp -a /root/.dsh /root/.dsh.bak-$(date +%Y%m%d-%H%M)
cp -a /opt/dsh /root/opt-dsh-backup-$(date +%Y%m%d-%H%M)      # 236MB，确保有空间
```

```bash
# ── 第 1 步：装新版到 /root（不碰 /opt/dsh）──
mkdir -p /root/dsh-alpha && cd /root/dsh-alpha
cat > package.json <<'EOF'
{ "name": "dsh-alpha", "private": true, "type": "module" }
EOF
npm i @deepseek-ai/dsh@0.1.6-alpha.2 --include=optional --no-audit --no-fund
```

```bash
# ── 第 2 步：验证原生依赖在本机 aarch64 能加载（最关键）──
cd /root/dsh-alpha
node -e "const p=require('node-pty'); console.log('node-pty OK', typeof p.spawn)"
node -e "const k=require('koffi'); console.log('koffi OK', typeof k.load)"
```

> 已确认两个包都有 linux-arm64 构建：
> - `node-pty@1.2.0-beta.15` → `prebuilds/linux-arm64/pty.node` 存在
> - `koffi@3.3.1` → 有 `@koromix/koffi-linux-arm64` 可选依赖
>
> 但**必须在本机实测加载**，prebuild 存在不等于能加载（glibc/ABI 可能不匹配）。

```bash
# ── 第 3 步：用独立 HOME + 独立端口起测试实例（完全不影响 3080）──
DSH_HOME=/root/.dsh-alpha \
  node /root/dsh-alpha/node_modules/@deepseek-ai/dsh/lib/bin.js \
  web --no-open --host 127.0.0.1 --port 3081
```

**这一步先不要装任何插件**，确认裸 DSH 能起来、终端标签页出现。

```bash
# ── 第 4 步：浏览器验证终端 ──
# 打开 http://127.0.0.1:3081 ，右侧栏找「终端」标签
```

**验收清单（终端）**：

- [ ] 右侧栏出现「终端」标签（guide 页也应有入口）
- [ ] 能开多个终端（`maxTerminals: 8`）
- [ ] **有 ANSI 颜色**（`ls --color=always`、`git diff`）
- [ ] **能跑全屏 TUI**（`top` / `htop`）
- [ ] **窗口缩放时自适应**（`addon-fit`）
- [ ] **关页面再打开，终端能恢复**（screen recovery）
- [ ] 中文不乱码
- [ ] `Ctrl-C` 能中断前台命令

> 这几个正是 alpha 新终端相对旧 PTY 栈的核心优势，**逐个验，别只看"能打开"**。

```bash
# ── 第 5 步：把本地插件迁到测试实例，验证不炸 ──
# 5a) ui-responsive
cp -a /opt/dsh/node_modules/@dsh-android /root/.dsh-alpha/profiles/web/node_modules/ 2>/dev/null

# 5b) codearts-auth（从源码重新构建，见第 3 节）
```

**这一步是全流程的成败点。** 必须确认：

- [ ] `dsh-codearts-auth` 能加载（启动日志无 `did not activate` / `pending`）
- [ ] **模型列表里有 WorkBuddy / CodeArts / Qoder / Trae / LobsterAI**
- [ ] 能实际发一条消息拿到回复（**真跑通，不只看模型列表**）
- [ ] `ui-responsive` 的移动端适配还在（侧栏抽屉、☰ 按钮、安全区）
- [ ] jet-hub 账号池完整（`settings.yaml` 的 `jet-hub.accounts`）

```bash
# ── 第 6 步：切换生产 ──
# 改 APK 的启动脚本，把 /opt/dsh 换成 /root/dsh-alpha
# 位置: /data/user/0/ai.deepseek.dsh/files/dsh-root.sh （Android 侧，需 root）
```

改这两行（其余不动）：

```sh
# 原:
#   /usr/local/bin/node /opt/dsh/repair-profile.mjs
#   /usr/local/bin/node --expose-internals /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js web ...
# 改为:
#   /usr/local/bin/node /root/dsh-alpha/repair-profile.mjs   ← 若沿用 repair 逻辑
#   /usr/local/bin/node --expose-internals /root/dsh-alpha/node_modules/@deepseek-ai/dsh/lib/bin.js web ...
```

> **`repair-profile.mjs` 要不要跟着走，需要决策**（见 2.5）。它大量写死了 `/opt/dsh/node_modules`。

### 2.2.1 ⬅ 最容易漏的一步：从测试实例切到生产（3081 → 3080）

> **⚠️ 切换 ≠ 把入口路径从 `/opt/dsh` 改成 `/root/dsh-alpha`。**
> 只改路径会得到「**host 跑 alpha、profile 却加载 rc.2**」的混版本 ——
> 症状是插件莫名 pending、服务对不上、报错指向不存在的包。
> **第 1 步和第 3 步不常被想到，但缺了就是白做。**

#### 为什么不能只改路径

测试实例能跑通，靠的不只是换入口，而是**当时把 profile 的解析也指到了 alpha**：

```
测试（已跑通）：
  /root/.dsh-alpha/profiles/node_modules -> /root/dsh-alpha/node_modules    ← 软链，指向 alpha

生产（现状）：
  /root/.dsh/profiles/node_modules/          实体目录（482 个软链 + 23 个纯 scope 目录）
    @deepseek-ai/dsh-base    -> /opt/dsh/node_modules/@deepseek-ai/dsh-base      ← 指向 rc.2！
    @deepseek-ai/dsh-web-app -> /opt/dsh/node_modules/@deepseek-ai/dsh-web-app   ← 指向 rc.2！
    （全部 482 个软链都指向 /opt/dsh）
```

即生产是「**profile 从 `/opt/dsh` 解析**」。只换入口的结果：

| | 从哪加载 | 实际版本 |
|---|---|---|
| host 进程（`bin.js`） | `/root/dsh-alpha` | **0.1.6-alpha.2** |
| profile 的 bundle（`dsh-base` / `dsh-web-app`） | `/opt/dsh` | **0.1.5-rc.2** |

**→ 混版本。必须两处都切。**

#### 切换五步

**第 0 步：备份**

```sh
cp -a /root/.dsh /root/.dsh.bak-cutover-$(date +%Y%m%d-%H%M)
```

**第 1 步：让 profile 从 alpha 解析**

已核实 `profiles/node_modules` 里**没有任何真实包内容**
（482 个软链 + 23 个纯 scope 目录，如 `@deepseek-ai/`），所以可整体替换，**不会丢东西**：

```sh
mv /root/.dsh/profiles/node_modules /root/.dsh/profiles/node_modules.opt-dsh-bak
ln -s /root/dsh-alpha/node_modules /root/.dsh/profiles/node_modules
```

> 这与测试实例的做法**完全一致** —— 测试实例就是这样跑通的。

**第 2 步：把 `@dsh-android` 提供给 alpha**

alpha 安装里**没有** `@dsh-android`（本机特有），而生产 profile 依赖它：

```sh
mkdir -p /root/dsh-alpha/node_modules/@dsh-android
cp -a /opt/dsh/node_modules/@dsh-android/dsh-client-ui-responsive \
      /root/dsh-alpha/node_modules/@dsh-android/

# 生产 profile 里那个是指向 /opt/dsh 的软链，改为指向 alpha
ln -sfn /root/dsh-alpha/node_modules/@dsh-android/dsh-client-ui-responsive \
        /root/.dsh/profiles/web/node_modules/@dsh-android/dsh-client-ui-responsive
```

**第 3 步：处置 `repair-profile.mjs`（不做这步会被"悄悄拉回去"）**

它**写死了** `const DSH_NM = '/opt/dsh/node_modules'`，每次启动都会：

- 把 profile 的包软链**指回 `/opt/dsh`**（← 直接抵消第 1 步）
- 从 `/opt/dsh` 播种 `ui-responsive`
- **剔除解析不到的包和 patch 条目**（静默删配置）

所以**切换后不能再跑 `/opt/dsh/repair-profile.mjs`**。二选一：

```sh
# 方案 a：拷一份到 alpha 侧并改掉常量
cp /opt/dsh/repair-profile.mjs /root/dsh-alpha/repair-profile.mjs
sed -i 's#/opt/dsh/node_modules#/root/dsh-alpha/node_modules#g' \
       /root/dsh-alpha/repair-profile.mjs

# 方案 b（推荐，见 2.5）：验证阶段干脆不跑它，手工维护 profile
#   它的 prune 行为会让排障变难 —— 失败时是"配置被删"而不是"报错"
```

**第 4 步：改 `dsh-root.sh`**

文件：`/data/user/0/ai.deepseek.dsh/files/dsh-root.sh`（Android 侧，需 root）。三处改动：

```sh
# ① 补 devpts（0.5.4 节，终端硬前提）—— 原来的 mount -o bind 换成 rbind
mount -o rbind /dev "$ROOTFS/dev" 2>/dev/null

# ② repair-profile 指向 alpha 侧那份（若采用第 3 步方案 a）
#    /usr/local/bin/node /root/dsh-alpha/repair-profile.mjs

# ③ 入口换成 alpha 的 bin.js
#    /usr/local/bin/node --expose-internals \
#      /root/dsh-alpha/node_modules/@deepseek-ai/dsh/lib/bin.js \
#      web --no-open --host 127.0.0.1 --port 3080
```

> **两个「不要改」**：
> - **端口仍是 `3080`**（不是 3081）
> - **`DSH_HOME` 仍是 `/root/.dsh`**（不是 `/root/.dsh-alpha`）——
>   生产 home 里才有真实会话、`settings.yaml`、`.credentials.yaml`
>
> **好处**：正因为沿用 `/root/.dsh`，**切换时不需要像测试实例那样拷
> `.credentials.yaml`** —— 11.6 节那个坑在真实切换时不存在。

**第 5 步：验证解析确实指向 alpha**

```sh
cd /root/.dsh/profiles/web
node -e "
console.log('dsh-base    ->', require.resolve('@deepseek-ai/dsh-base'));
console.log('dsh-web-app ->', require.resolve('@deepseek-ai/dsh-web-app'));
"
# ✅ 期望 /root/dsh-alpha/node_modules/...
# ❌ 若仍是 /opt/dsh/node_modules/... → 第 1 步没生效，先回滚再查
```

```sh
# 版本确认
node -e "console.log(require('/root/dsh-alpha/node_modules/@deepseek-ai/dsh/package.json').version)"
# 期望 0.1.6-alpha.2

# 启动日志不得出现 did not activate / pending / failed to load
tail -60 /root/android/Documents/dshdata/log/dsh-$(date +%Y-%m-%d).log
```

#### 关于「alpha 比 rc.2 少 76 个包」

切换后 profile 引用的 482 个包里，**76 个在 alpha 中不存在**。**这是预期的，不是故障**：

| 缺失类别 | 原因 |
|---|---|
| `@deepseek-ai/cordis-plugin-hmr` | alpha 改名为 `dsh-hmr` |
| `dsh-code-runtime`、`dsh-code-runtime-worker-thread`、`dsh-workflow-worker-thread` | **alpha 已移除**（见 5.5） |
| `express`、`cors`、`ajv`、`body-parser`、`@hono/node-server`、`express-rate-limit` | rc.2 的 HTTP 服务栈，alpha 换了实现 |
| `react` / `react-dom` | 客户端由前端 bundle 提供，**host 侧不需要** |

这些都是 **rc.2 依赖闭包的残留**，alpha 用自己的 556 个包自洽替代。
**测试实例已验证**：profile 指向 alpha 后，插件激活、模型路由、终端全部正常。

> **心理准备**：若有**没被测过的第三方插件**依赖其中某个包，
> 它会在加载期报「找不到模块」。届时按报错名单独补装即可，不影响整体方案。

#### 回滚（两步，成本极低）

```sh
# 1) 恢复 profile 解析
rm -f /root/.dsh/profiles/node_modules
mv /root/.dsh/profiles/node_modules.opt-dsh-bak /root/.dsh/profiles/node_modules

# 2) 把 dsh-root.sh 的入口改回 /opt/dsh（第 4 步的逆操作）
```

`/opt/dsh` 本身**从未被改动**，所以回滚后即刻回到升级前状态。

### 2.3 方案 B：原地升级 `/opt/dsh`（**不推荐**）

```bash
cd /opt/dsh
npm i @deepseek-ai/dsh@0.1.6-alpha.2 --include=optional
```

**为什么强烈不推荐**：

1. **会被 rootfs 覆盖**：`/.dsh-rootfs-version` 目前是 13，一旦 APK 更新 rootfs 或版本号变化，`/opt/dsh` 被重新提取 → **升级成果全丢，且可能退回半坏状态**。
2. **无法回滚**：`/opt/dsh` 是整体覆盖，出问题只能重装 APK。
3. **`repair-profile.mjs` 的软链逻辑基于 `/opt/dsh/node_modules`**：原地换版本会让已建立的软链指向错乱。

**只有一种情况可以考虑**：确认 APK 的 rootfs 版本不会再变（不更新 APK），且你接受"APK 一更新就重做"。

### 2.4 关于 `pnpm`

日志显示 `repair-profile` 用过 **pnpm v12.5.1**，但现在 PATH 里没有 `pnpm`。
说明 pnpm 可能是**当时临时可用**（或由某次安装带入后又被清理）。

**`repair-profile.mjs` 依赖 `pnpm` 和 `git`，两者现在都不在 PATH**：

```
[repair-profile] git status=null out= err=Error: spawnSync git ENOENT
```

它内部对 pnpm 失败是**静默容错**的（`try/catch` 包着），所以不报错但不干活。
**升级时不要依赖 `repair-profile` 去装包** —— 用 `npm` 显式装。

### 2.5 `repair-profile.mjs` 的处置（**需开发者决策**）

它做三件事，升级后**每件都要重新评估**：

| 功能 | 升级后是否还需要 | 说明 |
|---|---|---|
| 一次性 pnpm store 清理 | 否 | 已执行过（`.l2s-cleanup-v1` 标记存在） |
| 按 `plugins.txt` 装插件 | 否 | 本机无此文件 |
| 软链 profile → `/opt/dsh/node_modules` | **要改** | 路径写死 `/opt/dsh`，若改用 `/root/dsh-alpha` 必须同步改 |
| **剔除解析不到的包/patch 条目** | **建议关掉** | 这是"静默删配置"的来源，升级排障时最碍事 |

**建议**：升级验证阶段**先不跑 repair-profile**，手工把 profile 配好；确认稳定后再决定是否恢复、以及如何改路径。

### 2.6 原生依赖风险（**已排查，但需实测**）

| 依赖 | alpha 版本 | linux-arm64 |
|---|---|---|
| `node-pty` | `1.2.0-beta.15` | ✅ prebuild 存在 |
| `koffi` | `^3.1.0` | ✅ `@koromix/koffi-linux-arm64` |

**注意 `node-pty` 是 beta 版本**，且比本机现有版本新。若加载失败，症状是**插件加载期抛错、DSH 起不来**。

**兜底**：若 `node-pty` 加载失败，可尝试 `npm rebuild node-pty`（需要编译工具链；本机是 Android chroot，**大概率没有**，那就只能回滚）。

---

## 3. `dsh-codearts-auth` 的适配（✅ **已实测：不需要改**）

> **✅ 结论（2026-09-21 实测）**：**本节的担心没有成立，工作量归零。**
> 插件在 `0.1.6-alpha.2` 上**原样加载成功、零错误**，账号池完整、模型路由端到端跑通。
> 证据见 **第 11 节**。
>
> **本节保留作为「万一以后又挂」的排查手册**，但现在**不需要为升级做任何改造**。
> 第 3.3、3.4 节的工具链说明（esbuild 的 noexec 问题等）在真要改插件时仍然有效。

### 3.0 实测结果回顾

| 原担心 | 实测 |
|---|---|
| peer `^0.1.2-rc.1` 与 alpha 不兼容 | ❌ 担心落空 —— **兼容** |
| slot 契约变动会打断插件 | ❌ 未影响 —— 插件在模块图中正常 |
| 需要改插件源码 | ❌ **一行都没改** |
| 账号池会挂 | ❌ 5/5 正常，凭据可用（真实返回线上余额） |

### 3.1 为什么当时担心它挂（**事后看这些担心都没成立**）

- peer 依赖 `^0.1.2-rc.1` 的 prerelease 范围，与 `0.1.6-alpha.2` 的匹配性**当时未验证** → 实测**兼容**
- alpha 的 slot 契约有变动（实测新增了 `sidebar.right.tab.guide.entry` 等）→ 实测**未影响它**
- 插件源码在 `/root/android/插件安装/deepseek-harness-codearts`

### 3.2 先做兼容性判断（**升级前就能做**）

```bash
cd /tmp
npm pack @deepseek-ai/dsh-client-ui-sidebar-right@0.1.6-alpha.2
tar xzf *.tgz
diff <(cat package/lib/types/client/tab-registry.d.ts) \
     /opt/dsh/node_modules/@deepseek-ai/dsh-client-ui-sidebar-right/lib/types/client/tab-registry.d.ts
```

同理检查插件用到的其他服务：`credentials`、`commands`、`llm`、`settings`、`connection`。
**契约没变 → 大概率只需放宽 peer 范围；变了 → 要改代码。**

### 3.3 重建插件（本机工具链约束）

`rebuild-codearts.sh` 已经处理了本机的坑（**不要绕过它**）：

- `/root/android` 是 **FUSE + noexec** 挂载 → esbuild 二进制**不能在那里执行**
  → 脚本把它 stage 到 `/home/Gold/.cache/dsh-build/esbuild`，用 `ESBUILD_BINARY_PATH` 传入
- pnpm 的链接式安装在 FUSE 上会 `ERR_PNPM_ENOSYS` → 用 `npm install --ignore-scripts --no-bin-links`（扁平、无软链）

```bash
cd /root/android/插件安装
sh rebuild-codearts.sh        # 重建 host 半 + client 半
sh install-codearts-plugin.sh # 装进 profile
```

**`install-codearts-plugin.sh` 的关键设计**（**不要"优化"掉**）：
装的是**拷贝且刻意不带插件自带的 `node_modules`** —— 这样插件的裸导入会落到
`/root/.dsh/profiles/node_modules`（安装自身的依赖闭包），**与 host 共用同一份 `@deepseek-ai/*` 模块实例**。
**带上自带 node_modules 会导致加载两份 cordis，出现双实例 bug。**

### 3.4 若插件挂了的处置顺序

1. **先看日志**：`/root/android/Documents/dshdata/log/dsh-<日期>.log`，找 `did not activate` / `pending`
2. **确认是不是 repair-profile 剔了配置**（`drop dep` / `drop bundles` / `pruned`）
3. **确认服务是否起来**：`credentials`、`commands`、`llm` 是否可用
4. 是 peer 范围问题 → 放宽 `package.json` 的 peer，重建
5. 是 API 变更 → 按 3.2 的 diff 结果改代码
6. **都不行 → 回滚**（方案 A 的回滚成本几乎为零，这正是它值得推荐的原因）

---

## 4. 回滚方案

方案 A 的回滚**只需改回启动脚本**（`/opt/dsh` 从未被改动）：

```sh
# 把 dsh-root.sh 里的 /root/dsh-alpha 改回 /opt/dsh，重启 App
```

**所以务必：**
- 改 `dsh-root.sh` **之前**先备份原文件
- **不要删 `/opt/dsh`**

方案 B（原地升级）**没有廉价回滚** —— 这是它最大的问题。

---

## 5. 其他必须注意的点

### 5.1 DNS / hosts 修复会丢

`fix-dns.sh` 修的是 `/etc/resolv.conf` 和 `/etc/hosts`，**都在 rootfs 里**。
rootfs 一提取就失效。脚本自己也写了：

> 注意：这两个文件都可能由 Android App 在启动时写入，App 重启后如失效，重新执行本脚本即可。

**升级后如果模型路由连不上，先跑 `fix-dns.sh`。**

### 5.2 端口与实例隔离

- 生产：`3080`
- 测试：`3081`（务必用不同端口 + 不同 `DSH_HOME`）
- **不要**在测试时用 3080，会和生产抢

### 5.3 `patchReload: "live"` 的边界

profile 的 `cordis.patch.yml` 是**热加载**的，但：

- **host 平面新增插件行需要重启 Host**（不是刷新页面）
- **已打开的浏览器页面要刷新** —— `window.__DSH_BOOT__` 在页面加载时注入，客户端半不会自动出现在旧页面

### 5.4 alpha 是**预发布版**

`0.1.6-alpha.2` 是 alpha 通道，**latest 仍是 0.1.5-rc.2**。含义：

- 可能有未发现的回归
- 后续 alpha.3 可能再改契约
- **不适合当"稳定基线"长期不动** —— 要有"跟着 alpha 走"或"锁死版本"的策略

### 5.5 升级顺带获得的东西（除了终端）

web-app 相对本机新增：

```
+ @deepseek-ai/dsh-api-terminal-controller          终端（host）
+ @deepseek-ai/dsh-client-ui-sidebar-terminal       终端（UI）
+ @deepseek-ai/dsh-client-ui-sidebar-browser        沙箱浏览器标签页
+ @deepseek-ai/dsh-workspace-changes
+ @deepseek-ai/dsh-client-ui-plugin-manager
+ @deepseek-ai/dsh-client-ui-settings-unarchive-sessions
+ @deepseek-ai/dsh-office-to-pdf
- @deepseek-ai/dsh-code-runtime-worker-thread        ← 被移除！
```

**注意最后一行**：`dsh-code-runtime-worker-thread` 被移除了。如果哪里依赖 `code_runtime` / PTC 模式，**要单独验证**。

#### ⚠️ `code-runtime` 的具体影响（已核实，别只当"一行备注"）

**它在 rc.2 里是默认启用的**，不是可选行 —— `dsh-web-app/cordis.patch.yml` 第 50 行：

```yaml
- id: code-runtime
  name: '@deepseek-ai/dsh-code-runtime-worker-thread'     # 无 disabled = 默认生效
```

**alpha 的 web-app patch 里这行和这个包都不存在**（已 diff 确认）→ 切换后
**`code_runtime` 服务不再注册，PTC / `run_code` 传输没了**。

**影响面（已核实）**：

| 检查项 | 结果 |
|---|---|
| 生产默认 preset | **`cordis`** |
| `cordis` preset 是否用 `run_code` | ❌ 不用（grep 计数 **0**）→ **不受影响** |
| 生产 `settings.yaml` 是否启用 ptc | ❌ 未启用 |
| 谁会受影响 | **PTC 模式**（`ptc` preset）→ alpha 用 `@deepseek-ai/dsh-workflow-ptc` 替代 |

> **结论：当前生产配置（默认 `cordis`）不受此影响。**
> 但若以后要启用 PTC 模式，需按 alpha 的新机制（`dsh-workflow-ptc`）配置，不能沿用旧文档。

**另外 3 个消失的包 —— 替代关系已用依赖清单核实**（非推测）：

`@deepseek-ai/dsh` 主包的依赖项对比，替代关系一目了然：

```
rc.2  :  cordis-plugin-hmr · dsh-tool-workflow · dsh-workflow-worker-thread
alpha :  dsh-hmr           · dsh-tool-workflow · dsh-workflow-ptc
```

| 消失的包（rc.2） | alpha 的对应 | 依据 |
|---|---|---|
| `cordis-plugin-hmr` | `dsh-hmr` | 同一依赖位；描述同为 HMR |
| `dsh-workflow-worker-thread` | `dsh-workflow-ptc` | 同一依赖位 —— 工作流引擎从 worker-thread 迁到 PTC runtime |
| `dsh-code-runtime` | PTC runtime（见 `dsh-workflow-ptc`） | alpha 该包自述：*Workflow orchestration in the shared sandboxed Node PTC runtime* |

> `dsh-tool-workflow` **两个版本都在、未变** —— 模型侧的工作流工具入口不变。

### 5.6 另外还有一个「模型侧终端工具集」

`@deepseek-ai/dsh-tool-terminal`（alpha 版）：**6 个模型侧终端工具**

```
terminal_open  terminal_send  terminal_read
terminal_signal  terminal_list  terminal_close
```

它 `inject: ["terminals"]`（走**旧** PTY 注册表），**没有自带 cordis.patch.yml** → 需要手动挂进 agent preset 才生效。

**这和 UI 终端是两回事**：

| 能力 | 谁提供 | 是否需要额外配置 |
|---|---|---|
| **人在页面上敲命令** | `sidebar-terminal` + `terminal-controller` | ❌ 默认已启用 |
| **模型用工具开终端** | `dsh-tool-terminal` | ✅ 要挂进 preset |

如果也想要模型侧工具，在 preset（如 `/root/.dsh/.agent-presets/<id>/agent.cordis.yml`）里加：

```yaml
- id: pty
  name: '@deepseek-ai/dsh-terminal'
- id: terminal-bash
  name: '@deepseek-ai/dsh-terminal-bash'
- id: tool-terminal
  name: '@deepseek-ai/dsh-tool-terminal'
```

> `terminals` 服务是 **owner 作用域**，preset 里挂要放进 `isolate: { terminals: true }` 的组，
> 或者挂到 host 平面让 UI 和模型共用（**若两边要共享会话，必须挂 host 平面**）。

---

## 6. 执行顺序（汇总）

> **✅ 标记的步骤已于 2026-09-21 在 3081 实测完成**（第 10、11 节）。
> 生产环境 `/opt/dsh` 与 3080 全程未被改动。

```
0. 备份 /root/.dsh 和 /opt/dsh
   ⚠️ 还要备份 .credentials.yaml（见 11.6，漏拷会表现为「0 个账号」）
1. ✅ 装 0.1.6-alpha.2 到 /root/dsh-alpha（不碰 /opt/dsh）
2. ✅ 实测 node-pty / koffi 能否加载          ← 加载过了；但见第 3 步
3. ⚠️ 【必须先修】补挂 devpts，否则 forkpty 失败   ← 终端的硬前提（0.5 节）
4. ✅ 用 DSH_HOME=/root/.dsh-alpha + 端口 3081 起裸实例
5. ✅ 验证终端（颜色/TUI/resize/恢复/中文/Ctrl-C/多开/入口）
      —— 部分项需人工在浏览器确认
6. ✅ 迁移本地插件（ui-responsive + codearts-auth）
7. ✅ 验证模型路由真能跑通                    ← 成败点，已通过（11.5 节）
8. ⬜ 决定两个浏览器标签怎么处理（第 12 节）
9. ⬜ 【切换生产】按 2.2.1 的五步做，**不是只改路径**：
       a. 备份 /root/.dsh
       b. profile 解析改指 alpha（`profiles/node_modules` 整体换成软链）
       c. 给 alpha 补 `@dsh-android`（alpha 里没有）
       d. 处置 repair-profile.mjs（它会把 profile 拉回 /opt/dsh）
       e. 改 dsh-root.sh：`--rbind` + 入口指 alpha + **端口仍 3080、DSH_HOME 仍 /root/.dsh**
10. ⬜ 验证解析指向 alpha（`require.resolve` 不得出现 /opt/dsh）＋ 重启 App 回归
11. ⬜ 保留 /opt/dsh 至少一周再考虑清理
```

**每一步都可独立回滚。主要风险闸门是第 3 步（终端硬前提）和第 7 步（模型路由）。**

> **第 3 步是本次实测新增的**：只升级不修 `devpts`，终端仍然用不了。
> **第 7 步已证明风险为零**：`dsh-codearts-auth` 在 alpha 上无需改一行代码。
> **第 9 步最容易漏**：只改入口路径会得到「host=alpha + profile=rc.2」的混版本，详见 2.2.1。

---

## 7. 需要开发者先回答的问题

1. **`repair-profile.mjs` 怎么处置？** 改路径继续用，还是弃用改手工配置？（建议先弃用，稳定后再议）
2. ~~**`dsh-codearts-auth` 谁来改？**~~ ✅ **已实测：不需要改。**
   peer 依赖 `^0.1.2-rc.1` 与 alpha 兼容，slot 契约变动未影响它，
   模型路由在 3081 上端到端跑通（11.5 节）。**此项工作量归零。**
3. **`dsh-root.sh` 谁来改？** ← **这才是真正的工作量**：改 APK 侧的 `/dev` 挂载
   （`bind` → `--rbind` 或补挂 devpts），需 root 且 App 更新可能覆盖（0.5.4 节）。
4. **锁定 alpha 还是跟版本？** 若锁定，要记录当前 alpha.2 的完整版本矩阵。
5. **`/opt/dsh` 保留多久？** 建议至少一周（回滚窗口）。
6. **APK 的 rootfs 版本会不会变？** 若 APK 会更新，方案 A 是唯一选择。
7. **两个浏览器标签留哪个？**（第 12 节）不影响可行性，纯 UX 决策；
   关上游那行是一行配置，关自己那个要改源码。

---

## 8. 快速自检命令

```bash
# 本机版本（应为 0.1.5-rc.2）
node -e "console.log(require('/opt/dsh/node_modules/@deepseek-ai/dsh/package.json').version)"

# 本机有没有终端 UI 包（都应「无」）
ls -d /opt/dsh/node_modules/@deepseek-ai/dsh-client-ui-sidebar-terminal \
      /opt/dsh/node_modules/@deepseek-ai/dsh-api-terminal-controller 2>&1

# 本机前端有没有 xterm（应为 0）
grep -c "xterm" /opt/dsh/node_modules/@deepseek-ai/dsh-web-frontend/dist/assets/index-BKQ_L1z6.js

# 上游 alpha 有没有终端（应为 0.1.6-alpha.2）
npm view @deepseek-ai/dsh-client-ui-sidebar-terminal@alpha version
npm view @deepseek-ai/dsh-api-terminal-controller@alpha version

# 确认 latest 拿不到终端（应为 0.1.5-rc.2）
npm view @deepseek-ai/dsh version

# /opt/dsh 是否在 rootfs 内（inode 应相同）
ls -di /opt/dsh /proc/1/root/data/user/0/ai.deepseek.dsh/files/rootfs/opt/dsh

# rootfs 版本
cat /.dsh-rootfs-version

# 启动日志（看 repair-profile 剔了什么）
tail -60 /root/android/Documents/dshdata/log/dsh-$(date +%Y-%m-%d).log
```

---

## 9. 参考路径

| 用途 | 路径 |
|---|---|
| APK 启动脚本（要改的地方） | `/data/user/0/ai.deepseek.dsh/files/dsh-root.sh` |
| chroot rootfs 根 | `/data/user/0/ai.deepseek.dsh/files/rootfs/` |
| 当前 DSH 安装 | `/opt/dsh/`（236MB，在 rootfs 内） |
| 启动前修复脚本 | `/opt/dsh/repair-profile.mjs` |
| profile 配置 | `/root/.dsh/profiles/web/cordis.patch.yml` |
| 插件安装位置 | `/root/.dsh/profiles/web/node_modules/dsh-codearts-auth/` |
| 插件源码 | `/root/android/插件安装/deepseek-harness-codearts/` |
| 插件重建脚本 | `/root/android/插件安装/rebuild-codearts.sh` |
| 插件安装脚本 | `/root/android/插件安装/install-codearts-plugin.sh` |
| DNS 修复 | `/root/android/插件安装/fix-dns.sh` |
| 运行日志 | `/root/android/Documents/dshdata/log/dsh-<日期>.log` |
| 设置（账号池/模型） | `/root/.dsh/settings.yaml` |

---

## 10. 实测记录：3081 测试实例（2026-09-21）

### 10.1 已完成

| 步骤 | 结果 |
|---|---|
| 0. 备份 `/root/.dsh` | ✅ `/root/.dsh.bak-20260921-0715`（4.6M） |
| 1. 装 0.1.6-alpha.2 到 `/root/dsh-alpha` | ✅ 556 包，含两个终端包 |
| 2. 原生依赖闸门 | ✅ `node-pty` / `koffi` 均加载成功 |
| 2b. PTY 实测 | ⚠️ 首次 `forkpty(3) failed` → **补挂 devpts 后通过**（见 0.5 节） |
| 3. 起 3081 实例 | ✅ `http://127.0.0.1:3081/` |
| 4. 终端验证 | ✅ 模块图含终端 UI + xterm；控制器 RPC 全部可用；PTY 256 色 / 中文 / tty 正常 |

### 10.2 环境隔离确认

```
3080 生产   pid 16457   /opt/dsh  0.1.5-rc.2   ← 全程未动
3081 测试   pid 17691   /root/dsh-alpha  0.1.6-alpha.2
```

`/opt/dsh` 版本仍为 `0.1.5-rc.2`，3080 正常服务（HTTP 401 = 需 token，符合预期）。

### 10.3 目录与脚本

| 用途 | 路径 |
|---|---|
| 测试实例安装 | `/root/dsh-alpha/` |
| 测试实例 HOME | `/root/.dsh-alpha/` |
| 启动脚本 | `/root/android/插件安装/start-dsh-alpha.sh` |
| 测试实例日志 | `/tmp/dsh-alpha-3081.log` |
| 备份 | `/root/.dsh.bak-20260921-0715/` |

### 10.4 回滚 / 清理

**删除测试实例**（不影响生产）：

```bash
pkill -f "port 3081"
rm -rf /root/dsh-alpha /root/.dsh-alpha /tmp/dsh-alpha-3081.log
```

**恢复备份**（仅在动过 `/root/.dsh` 时需要）：

```bash
rm -rf /root/.dsh && mv /root/.dsh.bak-20260921-0715 /root/.dsh
```

### 10.5 下一步

> 本节写于「只验证了终端」的阶段。**中间两项已在第 11 节完成**，此处保留以显示推进顺序。

- [x] ~~把 `dsh-codearts-auth` 装进 3081 验证模型路由（**成败点**）~~
      → **已完成，见第 11 节：模型路由端到端跑通，无需改造**
- [x] ~~把 `ui-responsive` 装进 3081 验证移动端适配~~
      → **已完成，见第 11.2 节：在模块图中**
- [ ] **修 `dsh-root.sh` 的 `/dev` 挂载**（0.5.4 节）—— 持久化 devpts，否则重启后终端又坏
      —— **唯一剩下的硬前提**
- [ ] 决定两个浏览器标签怎么处理（**第 12 节**）
- [ ] 验证浏览器端真实交互（需人工打开 3081 页面点「终端」标签、看颜色 / 跑 `top` / 缩放）
- [ ] 决定 `repair-profile.mjs` 的处置方式（2.5 节）

---

## 11. 🔑 决定性验证：插件与模型路由在 alpha 上跑通（2026-09-21）

> **这是决定「能不能真的升级」的关键验证，结论：全部通过。**
> 上一节（第 10 节）只验证了终端；本节验证生产环境真正的命脉 —— 账号池与模型路由。

### 11.1 验证方法

把生产的两行插件补丁照抄进 alpha 的 profile，用 3081 实例实测：

```yaml
# /root/.dsh-alpha/profiles/web/cordis.patch.yml
- insert:
    - id: ui-responsive
      name: '@dsh-android/dsh-client-ui-responsive'
- insert:
    - id: codearts-auth
      name: 'dsh-codearts-auth'
- id: open-in-app
  disabled: true
- id: ui-open-in-app
  disabled: true
```

安装方式与生产**完全一致**（`dsh-codearts-auth` 刻意**不带自带 `node_modules`**，
使裸导入落到 alpha 安装自身的依赖闭包，避免双实例）：

```
/root/.dsh-alpha/profiles/web/node_modules/
├── @dsh-android/dsh-client-ui-responsive
└── dsh-codearts-auth/          ← 只有 cordis.patch.yml + lib + package.json
```

### 11.2 结果：插件激活 ✅

**启动日志零错误**（无 `did not activate` / `pending` / `failed to load`）。

模块解析全部指向 alpha 安装自身（单一实例，无双实例问题）：

```
@deepseek-ai/cordis          -> /root/dsh-alpha/node_modules/.../cordis/lib/index.js
@deepseek-ai/dsh-credentials -> /root/dsh-alpha/node_modules/.../dsh-credentials/lib/index.js
@deepseek-ai/dsh-commands    -> /root/dsh-alpha/node_modules/.../dsh-commands/lib/index.js
@deepseek-ai/dsh-llm         -> /root/dsh-alpha/node_modules/.../dsh-llm/lib/index.js
@deepseek-ai/schemastery     -> /root/dsh-alpha/node_modules/.../schemastery/lib/index.mjs
jose                         -> /root/dsh-alpha/node_modules/jose/dist/webapi/index.js
```

浏览器模块图（58 个模块）四项齐全：

| 模块 | 状态 |
|---|---|
| `@deepseek-ai/dsh-client-ui-sidebar-terminal` | ✅ 终端 UI |
| `@deepseek-ai/dsh-api-terminal-controller` | ✅ 终端控制器 |
| `@dsh-android/dsh-client-ui-responsive` | ✅ 移动端适配 |
| `dsh-codearts-auth` | ✅ 认证插件 |
| `@deepseek-ai/dsh-client-ui-sidebar-browser` | ✅ 新增（顺带获得） |

### 11.3 结果：账号池完整加载 ✅

```
workbuddy   1 个账号 [liaoxiaoyan50@gmail.com]
qoder       1 个账号 [qoder-39314003]
trae        1 个账号 [长歌]
buddy       1 个账号 [归根]
lobsterai   1 个账号 [153****6270]
codearts    0 个账号   ← 与生产一致（生产 settings 里也没有 codearts 账号）
```

**注意 codearts 为 0 是正确的** —— 生产 `settings.yaml` 的 `jet-hub.accounts` 里
本来就只有 `buddy/workbuddy/trae/qoder/lobsterai` 五个，没有 codearts。**不是回归。**

### 11.4 结果：凭据真实可用 ✅（真实网络请求）

`credits.balances` 逐个 provider 实打实返回了**线上余额**，证明凭据解析 + 网络链路全通：

| provider | 账号 | 余额 |
|---|---|---|
| workbuddy | liaoxiaoyan50@gmail.com | 56.97 |
| qoder | qoder-39314003 | 0 |
| trae | 长歌 | 1989.0168 |
| buddy | 归根 | 3981.43 |
| lobsterai | 153****6270 | 466.49 |

### 11.5 结果：模型路由端到端跑通 ✅（最关键）

**两个不同 provider 各发一条真实 prompt，都拿到了模型回复：**

```
① workbuddy / deepseek-v4.1-flash
   受理: {"accepted":true}
   → running=false  outputTokens=8  response="ALPHA_ROUTING_OK"   ✅

② buddy / deepseek-v4-flash
   受理: accepted
   → running=false  outputTokens=5  response="BUDDY_OK"          ✅
```

**这是本次升级可行性的最终证据**：`dsh-codearts-auth` 在 `0.1.6-alpha.2` 上
**不需要改一行代码**，peer 依赖 `^0.1.2-rc.1` 与 alpha 兼容，slot 契约变动**没有影响它**。

### 11.6 一个必须注意的坑：凭据文件不在 `settings.yaml` 里

首次测试时 `account.list` 返回**空数组**，原因：

```
/root/.dsh-alpha/.credentials.yaml   161 字节   ← 只拷了 settings.yaml，凭据是空的
/root/.dsh/.credentials.yaml        8545 字节   ← 生产的真实凭据
```

**`settings.yaml` 只存账号元数据（id/nickname/credentialRef），真正的密钥在
`.credentials.yaml` 里。** 换 `DSH_HOME` 时必须两个文件都拷：

```bash
cp /root/.dsh/settings.yaml      /root/.dsh-alpha/settings.yaml
cp /root/.dsh/.credentials.yaml  /root/.dsh-alpha/.credentials.yaml   # ← 容易漏！
```

> **这条对真实迁移同样适用**：升级后如果沿用新的 `DSH_HOME`，
> 漏拷 `.credentials.yaml` 会让所有 provider 显示"0 个账号"，
> 而 `settings.yaml` 看起来完全正常 —— 是个很容易误判成"升级把插件搞坏了"的假故障。

### 11.7 遗留：`session/prompt` 的 LLM 调用时机

第一轮测试（未拷凭据时）出现过 `prompt` 被受理但 `llmMs: 0`、`response: ""` 的现象。
补上凭据后同样调用**立刻正常**。**判定：那是凭据缺失导致的，不是 alpha 的回归。**

### 11.8 结论

| 验证项 | 结果 |
|---|---|
| 插件在 alpha 激活 | ✅ 零错误 |
| 无双实例问题 | ✅ 解析全部指向 alpha |
| 账号池加载 | ✅ 5/5（codearts 本就为 0） |
| 凭据可用（真实网络） | ✅ 全部返回线上余额 |
| 模型路由端到端 | ✅ workbuddy + buddy 各拿到回复 |
| 终端 UI + 控制器 | ✅ 均在模块图 |
| ui-responsive | ✅ 在模块图 |

**→ 升级到 `0.1.6-alpha.2` 在技术上是可行的，`dsh-codearts-auth` 无需改造。**

**剩下的是三件事**：

1. **修 `dsh-root.sh` 的 `/dev` 挂载**（0.5.4 节）—— 否则重启后终端失效
   —— **必做，且必须落到 APK 侧**
2. **决定迁移方式**（方案 A：装 `/root` + 改启动脚本；见 2.2 节）
3. **决定两个浏览器标签怎么处理**（第 12 节）—— 不影响可行性，是 UX 决策；
   已实测「关上游那行」一行配置即可生效

> 前两项是硬前提，第 3 项可以升级后再定。

---

## 12. ⚠️ 升级后必然出现的现象：右侧栏有两个浏览器

> **这不是 bug，是上游新增功能与本地插件重复。升级后第一次打开就一定看得到，先知道就省一轮排查。**

### 12.1 现象

升级到 `0.1.6-alpha.2` 后，右侧栏会同时出现**两个**浏览器标签：

- 「**Browser**」
- 「**AI 浏览器**」

两者都能打开、互不干扰，**不会互相覆盖，也不会报错**。

### 12.2 原因：两个不同来源

`0.1.6-alpha.2` 的 `dsh-web-app` **默认新增了一行**（第 237 行，无 `disabled`）：

```yaml
# Sandboxed HTTP(S) Browser tabs, including loopback targets.
- id: ui-sidebar-browser
  name: '@deepseek-ai/dsh-client-ui-sidebar-browser'
```

而本地 shell 插件 `@dsh-android/dsh-client-ui-responsive` **自己也有一个浏览器标签**。

**两者的 tab `id` 与 `kind` 都不同**，所以各自注册成功、并排显示：

| | 上游新增 | 本地 shell 插件 |
|---|---|---|
| **包** | `@deepseek-ai/dsh-client-ui-sidebar-browser` | `@dsh-android/dsh-client-ui-responsive` |
| **tab id** | `@deepseek-ai/dsh-client-ui-sidebar-browser` | `android-browser` |
| **tab kind** | `address` | `android-browser` |
| **标题** | Browser | AI 浏览器 |
| **实现** | **沙箱 iframe**（17 处 `iframe`、51 处 `sandbox`） | **壳的原生第二个 WebView** |
| **依赖壳桥** | **0 处** `androidBridge` | **47 处** `androidBridge` |
| **上游定位** | Sandboxed HTTP(S) Browser tabs, **including loopback targets** | 需 APK 实现桥 |

> 补充：`sidebarRightTabs` 注册表**允许** `extension` 抢占同 `kind` 的 `builtin`；
> 但这里**两个 kind 不同**，所以既不抢占也不冲突 —— 纯粹是**重复**。

### 12.3 两种选择（**这是产品决策，不是技术问题**）

**方案 1：两个都留**（当前测试实例采用）

- 代价：UX 重复，用户要自己分辨哪个是哪个
- 好处：两种能力都可用

**方案 2：只留一个**

| 保留 | 怎么关掉另一个 | 说明 |
|---|---|---|
| 留**上游** Browser | 改 `ui-responsive` **源码**（删掉 `browserTabDefinition()` 的注册） | ⚠️ 麻烦：`ui-responsive` **没有 config schema**，其浏览器标签是**无条件注册**的，配置关不掉 |
| 留**本地** AI 浏览器 | 在 profile patch 里关上游那一行（见下） | ✅ 一行搞定 |

**关掉上游那一行**（写进 `/root/.dsh/profiles/web/cordis.patch.yml`）：

```yaml
- id: ui-sidebar-browser
  disabled: true
```

**已实测有效**：模块数 58 → 57，`sidebar-browser` 从模块图消失，
`ui-responsive` / 终端 UI / 终端控制器 / `codearts-auth` **全部不受影响**。

### 12.4 技术取舍（供决策）

**本地「AI 浏览器」（原生 WebView）**
- ✅ **能渲染拒绝 iframe 的网站**（`X-Frame-Options` / CSP `frame-ancestors`）
- ✅ 真实 cookie、真实 UA
- ❌ **依赖 APK 桥** —— 壳未实现、或在普通浏览器里打开，就是灰的/空白

**上游「Browser」（沙箱 iframe）**
- ✅ **纯 Web，零 APK 依赖**，任何环境都能用
- ✅ 官方支持 loopback 目标
- ❌ 是 iframe，碰到拒绝嵌入的站点无法显示

> 本项目为原生那个写过整套修复文档（`内置浏览器修复交接文档.md`，
> 含 `window.androidBridge` 注入问题），说明它是被依赖的能力 ——
> 若要二选一，**默认建议保留本地「AI 浏览器」**，关上游那一行。

### 12.5 一句话给决策者

> 升级后右侧栏会多出一个「Browser」，是你自己的「AI 浏览器」之外**上游新增**的。
> 功能上两者互补（一个能开反嵌站、一个不依赖壳）。
> 想只留一个的话，**关上游那行是一行配置，关自己那个要改源码**。
