# DSH「新建对话没反应 / 历史对话打不开」——根因与修复

> 设备：OnePlus PJE110 / Android 15 / KernelSU root（chroot 模式）
> 工程：`dsh-android`（工作区 `/storage/emulated/0/xiangmu/dsh-android`）
> 日期：2026-09-24
> 结论：**上游 `dsh-experimental-browser-use-runtime` 的作用域缺陷 + `failOnStartupError: true`
> 把注册失败升级成整个会话创建失败**。壳侧已加幂等补丁（repair-profile 2.6 步）。

---

## 一、用户可见现象

- 新建对话：**点了没反应**（界面无任何报错）。
- 打开历史对话：**部分打不开**——典型是「引擎重启后第一个会话能用，之后的不行」，
  也就是「有些旧会话能、最近（刚点）的不能」。

两者是同一个根因：**`session/create` 失败**。

---

## 二、根因

`@deepseek-ai/dsh-experimental-browser-use-runtime` 的 `mountSessionMcp`
给**每个会话**挂 Playwright MCP 时，把 24 个 `mcp__playwright-mcp__*` 工具注册进了
**全局**作用域；第一个会话注册后不释放，第二个会话起就撞名：

```
tool "mcp__playwright-mcp__browser_close" is already registered
(for a per-agent variant, register through that agent's `agent.ctx` instead)
```

而该 runtime 里写死 `failOnStartupError: true`（`lib/types/mcp.js:102`），
把这次「工具注册失败」**升级为整个会话创建失败**：

```
session/create → {"ok":false,"error":{"code":"gateway/internal",
  "message":"failed to create session: Error: mcp-client(playwright-mcp):
  initial connection or tool synchronization failed"}}
```

前端拿到 `ok:false` 后**界面毫无提示**（只 console.warn），所以表现为「点了没反应」。

### 为什么是「第一个能、后面不能」

`SessionResources.available()`（runtime `lib/index.js:49`）：

```js
return ... && (this.entries.has(agent) || !this.options.exclusive || this.entries.size === 0);
```

provider 传的是 `exclusive: config.mode === "attach"`（launch 模式 → `false`），
于是 `!exclusive` 恒为真 → **每个会话都去挂 MCP** → 必然撞名。
第 1 个会话先注册成功（也顺手把名字占住）；第 2 个起全部失败。

> 不是本机包装脚本（`--disable-gpu-sandbox --single-process`）的问题：
> MCP 侧 6 种环境复刻全部成功（24 工具、`browser_navigate` 可用）；
> 失败点在 Host 内部的工具注册阶段。

---

## 三、修复（壳侧，两层）

上游修好之前（正确做法：用 `agent.ctx` 注册或 launch 模式也 exclusive），
壳侧用**幂等二进制补丁**兜住：

| # | 文件 | 原 | 补丁后 | 作用 |
|---|---|---|---|---|
| a | `…/dsh-experimental-browser-use-playwright-mcp/lib/index.js` | `exclusive: config.mode === "attach"` | `exclusive: true` | 一次只让一个会话持有浏览器；其余会话走 blocked 分支（无浏览器工具，但**会话创建不再失败**） |
| b | `…/dsh-experimental-browser-use-runtime/lib/types/mcp.js` | `failOnStartupError: true` | `failOnStartupError: false` | MCP 启动/注册再失败也只降级为「无浏览器工具」，**不拖垮会话** |

### 落地位置

1. **工程内（根治，随 APK 分发）**：`assets/repair-profile.mjs` 新增 **2.6 步**，
   每次启动在 `pnpm install` 之后幂等补一次（pnpm 若还原了文件，下次启动再补）。
   - `ROOTFS_VERSION`: `19 → 20`（`DshService.java:32`），存量设备重提取后生效。
   - `assets/rootfs.tar.gz` 已就地更新（仅替换其中 `./opt/dsh/repair-profile.mjs`，
     条目数 29332 不变），`dsh.apk` 已重建（签名与旧包同一证书，可覆盖安装）。
2. **本机（立即生效，不装新包也行）**：`/storage/emulated/0/dsh-android/upgrade.mjs`
   已放好——壳会在下次启动时以 root 在 chroot 内执行并改名为 `.done`，
   执行记录写入 `/storage/emulated/0/dsh-android/browser-fix-report.txt`。

### 生效方式（二选一）

- **装新 APK**：`dsh-android/dsh.apk`（会触发 v20 重提取 → 新 repair-profile 生效）；
- **不装包**：把 App 从最近任务里划掉（或强制停止）再打开，
  或开发者选项里点一次「重启」——都会触发一次 bootstrap，从而跑 `upgrade.mjs`。
  引擎启动在补丁**之后**，所以重启完即可用。

> 补丁后浏览器能力仍在：**同一时刻只有第一个会话能用**浏览器工具；
> 其余会话只是没有浏览器工具，会话本身完全正常。上游修复后可删除本补丁。

---

## 四、验证

1. 重启 App 后，`/storage/emulated/0/dsh-android/browser-fix-report.txt` 应为：
   ```
   [browser-fix] applied playwright-mcp exclusive -> exclusive: true  [...]
   [browser-fix] applied browser-use-runtime failOnStartupError -> failOnStartupError: false  [...]
   [browser-fix] done applied=2
   ```
   再次启动应显示 `already ok`（幂等）。
2. 连续新建 3 个对话、并在侧栏来回打开历史对话，均应正常（不依赖浏览器行是否启用）。
3. App 日志应出现 `[repair-profile] browser-fix ok (already) …`。

## 五、遗留（不属于本次修复）

- `playwright-browser` 行是否保持启用由 profile patch 决定；本补丁与是否启用无关。
- 上游 `browser-use-runtime` 修好后（per-agent 注册），2.6 步可删。
