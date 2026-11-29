# DSH Android 环境与缺陷报告

> ## ⚠️ 本报告缺陷 3 与缺陷 7 的结论已被后续实测推翻
>
> **请以《DSH-新对话失败-修复说明.md》为准。** 更正摘要：
>
> | 缺陷 | 原结论 | **更正后** |
> |---|---|---|
> | 3 | `.l2s.*` 是异常产物，建议移除/降级 `--link2symlink` | ❌ **错误**。`.l2s.*` 正是 `--link2symlink` 的**正常工作形态**。该参数在此沙箱中**承重**，移除后 `link()` 被内核以 EACCES 拒绝，**导致新建对话完全不可用** |
> | 7 | 会话文件"重复存储" | ❌ **非缺陷**。同一机制的正常表现，**请勿清理** |
>
> **新增 P0 故障**：App 于 rootfs v4 移除了 `--link2symlink`，造成新建对话 100% 失败
> （`EACCES ... link session.v3.jsonl.zstd.*.tmp -> session.v3.jsonl.zstd`）。
> 若该移除系依据本报告缺陷 3 的建议所作决策，**请予回滚**。
>
> 以下原文保留以便追溯，但缺陷 3、7 的结论**不再有效**。

**报告日期**：2026-09-21
**设备**：OnePlus PLR110 / Android 16 (SDK 36) / arm64-v8a
**DSH 版本**：`0.1.5-rc.2`（⚠️ 现已升级至 `0.1.6-alpha.2`）
**日志来源**：`/storage/emulated/0/dsh-android/dsh-log.txt`
**日志跨度**：17:54:55 → 02:49:58（约 9 小时，1508 行）
**分析环境**：proot 沙箱内 `/root/android/安装插件`

---

## 摘要

日志覆盖 **42 次启动**，其中 **21 次失败**（连续崩溃循环），22 次成功进入 RUNNING。

| # | 缺陷 | 归属 | 严重度 | 状态 |
|---|---|---|---|---|
| 1 | `uv_cwd` ENOSYS 导致启动崩溃循环（21 连崩） | DSH + App | 🔴 严重 | 已自愈，根因未除 |
| 2 | `openPathChooser` SecurityException | App | 🔴 严重 | 未修复，可复现 |
| 3 | ~~`link()` 失败且吞掉源文件~~ | ~~proot/App~~ | ~~🔴~~ | ⚠️ **结论已推翻，见顶部更正** |
| 4 | `su` 探测低效 + 诊断误导 | App | 🟡 中等 | ✅ 已修复（rootfs v4 后改为单次判断） |
| 5 | 共享存储目录列表陈旧（FUSE 缓存） | 环境 | 🟡 中等 | 观测到 1 次 |
| 6 | 安装 ID 高频变化（9 小时 18 次） | App | 🟡 中等 | 疑与缺陷 2 强相关 |
| 7 | ~~会话文件重复存储~~ | ~~DSH~~ | ~~🟢~~ | ⚠️ **非缺陷，见顶部更正** |

---

## 🔴 缺陷 1：`uv_cwd` ENOSYS 启动崩溃循环

### 现象

17:54:59 → 18:16:43 期间，**连续 21 次启动全部崩溃**，每次不到 1 秒即退出（code 1）。`[state] STARTING` → `[state] ERROR` 反复循环。

### 关键证据

崩溃堆栈 21 次逐字相同：

```
Error: ENOSYS: function not implemented, uv_cwd
    at process.wrappedCwd [as cwd] (node:internal/bootstrap/switches/does_own_process_state:142:28)
    at loadLayeredEnv (file:///opt/dsh/node_modules/@deepseek-ai/dsh-app-boot/lib/index.js:1074:48)
    at runCli (file:///opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js:147:18)
    at async file:///opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js:168:23 {
  errno: -38, code: 'ENOSYS', syscall: 'uv_cwd'
}
Node.js v24.9.0
dsh exited with code 1 (stopping=false)
```

### 根因分析

崩溃点 `dsh-app-boot/lib/index.js:1074`：

```js
function loadLayeredEnv(binName, cwd = process.cwd(), warn = (line) => void process.stderr.write(line)) {
    const home = resolveDshHome();
    // ...
}
```

`bin.js:147` 以**单参数**调用：

```js
environment: loadLayeredEnv("dsh"),
```

`cwd` 使用**默认参数**，而 JS 默认参数在调用时**立即求值**，因此 `process.cwd()` 被执行。proot（`-w /root`）下 `getcwd()` 返回 `ENOSYS`，Node 24 在 bootstrap 阶段抛出未捕获异常，进程终止。

**结论**：一行默认参数即打死整个 CLI，且无任何兜底。

### 触发条件（时间线强相关）

```
17:54:58.742  rootfs extracted          ← 首次解压
17:54:59.239  dsh exited with code 1    ← 立即开始崩溃
   ...（21 次崩溃，跨 22 分钟）...
18:17:25.406  extracting rootfs to ...  ← 重新解压
18:17:29.760  rootfs extracted
18:17:42.817  [state] RUNNING           ← 立即恢复，此后近 2 小时 0 复现
```

日志后续出现 `rootfs extracted (version 3)`，说明修复来自 rootfs 版本更新。

> ⚠️ **待确认**：上述"首次解压不完整"为基于时间线的推断，建议核对解压逻辑是否存在竞态或校验缺失。

### 建议修复

**A. DSH 侧（根本修复，`dsh-app-boot/lib/index.js:1074`）**

```js
function loadLayeredEnv(binName, cwd, warn = (line) => void process.stderr.write(line)) {
    if (cwd === undefined) {
        try {
            cwd = process.cwd();
        } catch {
            // getcwd 不可用（proot 等受限环境）时回退到 Harness home
            cwd = resolveDshHome();
        }
    }
    const home = resolveDshHome();
    // ...
}
```

**B. App 侧（防御性）**：崩溃循环需熔断而非无限重试
- 检测"启动后 1 秒内以 code 1 退出"，连续 3 次即**自动重新解压 rootfs**
- 加入指数退避，并向上层暴露明确错误状态

---

## 🔴 缺陷 2：`openPathChooser` SecurityException

### 现象

01:29:17 与 01:29:25 **连续触发两次**，间隔 8 秒（疑似用户重试）。

### 关键证据

```
[bridge] openPathChooser: java.lang.SecurityException: UID 10436 does not have permission
to content://com.android.externalstorage.documents/tree/primary%3A安装插件 [user 0];
you could obtain access using ACTION_OPEN_DOCUMENT or related APIs
    at android.app.IActivityTaskManager$Stub$Proxy.startActivity(IActivityTaskManager.java:2178)
    at ai.deepseek.dsh.MainActivity.openPathChooser(MainActivity.java:581)
    at ai.deepseek.dsh.DshBridge.openPathChooser(DshBridge.java:115)

Caused by: android.os.RemoteException: Remote stack trace:
    at com.android.server.uri.UriGrantsManagerService.checkGrantUriPermissionUnlocked(UriGrantsManagerService.java:1498)
    at com.android.server.uri.UriGrantsManagerService.checkGrantUriPermissionFromIntentUnlocked(UriGrantsManagerService.java:732)
```

异常中的 `%3A安装插件` 即用户当前工作目录 `/storage/emulated/0/安装插件`。

### 根因分析

应用将 SAF tree URI 直接交给 `startActivity`，但该 UID **已不持有授权**，系统在 `UriGrantsManagerService` 层拒绝，异常从 `MainActivity.java:581` 裸抛。

**授权为何失效**：日志中 `nativeLibraryDir` 出现 **18 个不同安装路径哈希**，即 9 小时内重装 18 次。SAF persistable URI 授权**不跨重装保留**（卸载即清除）。

### 建议修复

- `try/catch` 包裹 `startActivity`，捕获 `SecurityException`
- 捕获后回退 `ACTION_OPEN_DOCUMENT_TREE` 重新申请，携带
  `FLAG_GRANT_READ_URI_PERMISSION | FLAG_GRANT_WRITE_URI_PERMISSION | FLAG_GRANT_PERSISTABLE_URI_PERMISSION`
- 成功后调用 `takePersistableUriPermission` 持久化
- **启动时校验已存 URI 授权有效性**（`checkUriPermission`），失效则静默清理并提示重选，避免用户在操作时才撞上崩溃
- 一并排查"18 次重装"是否为更新流程缺陷

---

## 🔴 缺陷 3：`link()` 失败并吞掉源文件（新发现，数据丢失风险）

> 本缺陷在撰写本报告时**实测复现**：报告首次写入失败即由此引起。

### 现象

> ⚠️ **本节结论已推翻，保留仅供追溯。** 正确解释见《DSH-新对话失败-修复说明.md》。
> `.l2s.*` 并非异常产物，而是 `--link2symlink` 的正常工作形态；此处的"源文件消失"
> 实为该参数在 proot 层的改名+建链过程，**数据并未丢失**。

在 `/root/android/安装插件`（对应设备 `/storage/emulated/0/安装插件`）上，`link()` 调用**必然失败**，且失败后**源文件从原路径消失**。

### 关键证据

```
$ printf 'UNIQUEDATA123\n' > .verify_me
-rw-rw----. 1 10304 1023 14 Sep 20 19:17 .verify_me     ← 创建成功

$ ln .verify_me .verify_link
ln: failed to access '.verify_me': No such file or directory   ← link 失败

$ ls -la .verify_me
ls: cannot access '.verify_me': No such file or directory      ← 源文件"消失"

$ ls -la | grep verify
-rw-rw----. 2 10304 1023 14 ... .l2s..verify_me0001.0002      ← 数据在此，已被改名
```

独立进程复核（排除缓存假象）：

```
进程A: link: EPERM
进程B: .v1 exists= false    .v2 exists= false
目录真实内容: .l2s..v10001.0002  (内容 DATA，完好)
```

### 根因分析

> ⚠️ **以下分析已被推翻。** 正确结论：`.l2s.*` 是 `--link2symlink` 的**预期行为**，
> 该参数不应被移除；移除它才是导致新建对话失败的根因。详见《DSH-新对话失败-修复说明.md》。

App 启动 proot 时带有 **`--link2symlink`** 参数（见日志 `cmd:` 行）。该选项让 proot 把 `link()` 请求重定向为一个 `.l2s.<name>NNNN.NNNN` 形式的**新文件**。

问题在于：
- 底层 `/storage/emulated/0` 是 **fuseblk** 文件系统，**不支持硬链接**（对照测试：`/root` 为 f2fs，`link()` 正常成功）
- proot 已先完成"改名/复制"这一步，随后链接步骤以 `EPERM` 失败
- **失败路径没有回滚**，导致源文件名不再存在，只有 `.l2s.*` 文件保留数据

**直接后果**：任何依赖硬链接的写入模式（典型如"写临时文件 + `link()` 原子落盘"）在该目录下会**静默丢文件名**。DSH 自身的 `write` 工具正是这种模式，因此**当前无法向该目录写入文件**。

`symlink()` 同样不可用（`EACCES`），而 `/root`（f2fs）上正常。

### 影响范围

- 工作目录位于共享存储（`/root/android/*` → `/storage/emulated/0/*`）时，**所有**基于 hardlink 的原子写入均失败
- 普通 `open/write`、`rename()` 正常（已实测），故影响限于 link 类操作
- 用户感知为"文件保存莫名其妙失败"

### 建议修复

> ❌ **以下第 1 条建议已撤回** —— 移除/降级 `--link2symlink` 会造成 P0 故障（新建对话不可用），
> 该参数在此沙箱中是**承重**的。请改为恢复该参数。

- **App/proot 侧**：~~`--link2symlink` 在底层不支持硬链接的文件系统上应降级为复制语义并回滚，或在启动时探测能力后决定是否启用该选项~~ → **撤回。应保持 `--link2symlink` 启用。**
- **DSH 侧**：`write` 工具的落盘策略应在 `link()` 失败时回退为 `rename()`（本机 `rename()` 实测正常）—— 此条**仍然有效**
- 临时规避：将工作目录置于 `/root`（f2fs）下

---

## 🟡 缺陷 4：`su` 探测低效且诊断误导

### 现象

日志中 `su probe failed` 共 **32 次**，其中 **12 次**走完整 3 次重试。

### 关键证据

单次探测精确耗时 **~6.0 秒**，且必然失败：

```
01:44:11.165  [root] attempt 0 failed: java.io.IOException: Cannot run program "su": error=2, No such file or directory
01:44:13.170  [root] attempt 1 failed: ...                      ← +2.005s
01:44:15.173  [root] attempt 2 failed: ...                      ← +2.003s
01:44:17.174  [root] 未拿到 root（KernelSU/Magisk 可能需要在重装后重新授权）
01:44:17.175  [state] STARTING - 正在启动 DeepSeek Harness…
```

12 次 × 6.0s ≈ **72 秒纯浪费**，且无论重试几次最终都回退 proot。

代码位置：`DshService.java:218`（`rootAvailable`），由 `DshService.java:157`（`bootstrap`）调用。

### 三个问题

1. **`error=2 / ENOENT` 是确定性结果**（二进制不存在），**不是**权限拒绝，重试无意义
2. **只探测 `PATH` 中的 `su`**。本次实测以下路径**全部不存在**：

   ```
   /system/bin/su        /system/xbin/su       /sbin/su
   /data/adb/ksu/bin/su  /data/adb/magisk/su   /debug_ramdisk/su
   /data/adb             /sbin/.magisk         /system/bin/magisk
   ```

   → 本机确未 root，回退 proot 的判断**正确**，但探测手段脆弱

3. **提示误导**：引导用户在 KernelSU/Magisk 授权，但设备上这些框架**根本不存在**，用户按提示无法解决

### 建议修复

- `ENOENT` 直接判定"无 root"，**不重试**；仅对超时/权限拒绝重试
- 探测前枚举候选路径（含 `/data/adb/ksu/bin/su` 等），而非只依赖 `PATH`
- **缓存探测结果**，避免每次启动重复 6 秒
- 区分文案：未安装 root 框架 vs 已安装但未授权

---

## 🟡 缺陷 5：共享存储目录列表陈旧（FUSE 缓存）

### 现象

同一目录同一会话两次读取结果**不一致**：

| 次序 | 时间 | 结果 |
|---|---|---|
| 首次 | 19:0x | `total 0`（**空目录**） |
| 复查 | 19:07 | `pelican-bicycle.html`，23604 字节，**mtime 11:35** |

文件比首次读取早了 **7.5 小时**却"突然出现"，属 `readdir` 返回陈旧快照。写入测试正常。

### 环境背景

- proot 挂载：`-b /storage/emulated/0:/root/android`
- 该路径经 Android FUSE / sdcardfs 层，proot 下存在缓存不一致的已知问题
- 同类受限现象：`/proc/net/tcp` 报 `EACCES`、`ps` 报 `Unable to get system boot time`

### 建议

属**环境层限制**，但会影响依赖目录遍历的功能（文件列表、工作区扫描）。建议文档化该限制，避免误判为业务 bug；必要时对列表结果做二次校验。

---

## 🟡 缺陷 6：安装 ID 高频变化

9 小时内 `nativeLibraryDir` 出现 **18 个不同安装哈希**：

```
subNCoGjJLgaUfN_ID3tug==  ×12     K2-AGz0XVzcSg540bdPK8A==  ×4
dY2uFx7aMmhK_VnFqaUgRA==  ×6      KyQTA33B9ODkzVNVHgC8hQ==  ×2
j-RosiJ1a_9FVkedj9AraA==  ×3      YC3RtWYUAE_9l6xwOu5iPA==  ×2
```

**影响**：与缺陷 2 强相关 —— 每次重装清除 SAF persistable URI 授权，正是"授权凭空失效"的直接来源。

**建议**：核查更新流程为何如此频繁重装（增量更新未生效？），若为产品缺陷则优先修复，可一并消除缺陷 2 的诱因。

---

## 🟢 缺陷 7：会话文件重复存储 —— ❌ **撤回，非缺陷**

> **更正**：本节原结论错误。所谓"两个相同大小的大文件"实为 `--link2symlink` 机制的
> **正常形态**，是**符号链接链**，并非重复存储。实测结构如下：
>
> ```
> session.v3.jsonl.zstd                        → 符号链接（size=191, blocks=0）
>   └─ .l2s.session.v3.jsonl.zstd.<hash>.tmp0001 → 符号链接（指向下一层）
>        └─ .l2s.session.v3.jsonl.zstd.<hash>.tmp0001.0001  ← 唯一真实数据文件
> ```
>
> 目录实测占用 `du -sh` = **1000K**，真实文件 = 1019787 字节，即**约 1 倍**，
> **不存在 2 倍占用**。`ls -la` 中 `l` 开头即可识别符号链接。
>
> **请勿清理 `.l2s.*` 文件** —— 它们是真实数据的载体，删除会破坏会话。

会话目录实测数据（`ls -la` 显示 `lrwxrwxrwx` 者为符号链接）：

| 会话 | `session.v3.jsonl.zstd` | 真实数据文件 | 说明 |
|---|---|---|---|
| session-6ca77118 | 符号链接 | 1019787 字节 | 唯一数据文件，持续增长 |

**验证命令**：

```sh
ls -la <会话目录>              # 'l' 开头 = 符号链接
stat -c '%i %s %b %n' <目录>/* # blocks=0 者为纯符号链接
du -sh <会话目录>              # 实际占用 ≈ 真实文件大小
```

`session-aa09b6c1`（424 字节）疑为中断的空会话，与本节无关。

---

## 环境实测参数

| 项 | 值 |
|---|---|
| 沙箱 | proot `libproot.so -r .../rootfs -0 -w /root --link2symlink`（⚠️ 本报告撰写时；**rootfs v4 后该参数已被移除，导致新建对话失败**） |
| 真实内核 UID | **10436**（`id` 显示 `uid=0`，为 proot `-0` 伪装） |
| 用户空间 | Ubuntu 24.04.3 LTS，内核 5.15.0 |
| DSH | `0.1.5-rc.2`（⚠️ 现已升级至 `0.1.6-alpha.2`，installDir=`/root/dsh-alpha`），GUI `http://127.0.0.1:3080` 在线 |
| 模型路由 | `codebudd/global:deepseek-v4.1-flash`，代理 `127.0.0.1:7863` 在线 |
| 工作目录文件系统 | `/storage/emulated/0` → **fuseblk** |
| 根文件系统 | `/root` → **f2fs** |
| `link()` 实测 | ❌ 全线 EACCES（f2fs / tmpfs / fuseblk 均失败，与文件系统无关） |
| `rename()` / `copyFile()` 实测 | ✅ 正常 |
| 已装工具 | node v24.9.0 / npm 11.6.0 / pnpm 10.34.5 / git 2.43.0 |
| 缺失工具 | python3、rg、curl、unzip |

**资源压力**

- 磁盘：`/` 218G 已用 **89%**，剩 25G
- 内存：11.4G 可用仅 **2.4G**；swap 9.5G 已用 **7.7G**（换页严重）
- 唯一 node 进程 RSS 312MB

---

## 修复优先级

> ⚠️ **本表已按后续实测更正**。新增 P0 故障（新建对话失败）详见《DSH-新对话失败-修复说明.md》。

| 优先级 | 缺陷 | 理由 |
|---|---|---|
| **P0** | 🆕 **新建对话 100% 失败**（`link()` EACCES） | **完全无法新建对话**；需恢复 `--link2symlink` |
| **P0** | 缺陷 1A（DSH 兜底） | 改动小收益大；仅靠 rootfs 更新掩盖，条件变化即重演 21 连崩 |
| **P0** | 缺陷 1B（App 熔断） | 崩溃循环应自愈而非重试 21 次 |
| **P1** | 缺陷 2（`openPathChooser`） | 用户可见崩溃，重装即复现，影响核心功能 |
| **P1** | 缺陷 6（安装 ID 高频变化） | 缺陷 2 的诱因，18 次重装本身异常 |
| **P2** | 缺陷 5（FUSE 目录列表陈旧） | 环境限制 |
| ~~—~~ | ~~缺陷 3（link 吞文件）~~ | ❌ **已撤回**：`.l2s.*` 为正常形态，非数据丢失 |
| ~~—~~ | ~~缺陷 4（su 探测）~~ | ✅ **已修复**：rootfs v4 后改为单次判断 |
| ~~—~~ | ~~缺陷 7（重复存储）~~ | ❌ **已撤回**：符号链接链，无重复占用 |

---

## 复现步骤

**缺陷 1**
1. 设备安装 App，使 `/root` 处于首次解压后的异常 rootfs 状态
2. 启动 App
3. 日志出现 `Error: ENOSYS ... uv_cwd` 后立即 `dsh exited with code 1`
4. 重新解压 rootfs 后启动，恢复正常

**缺陷 2**
1. 首次使用经 SAF 授权访问 `/storage/emulated/0/安装插件`
2. 重装 App（授权不跨重装保留）
3. 触发路径选择 → `SecurityException`

**缺陷 3** —— ⚠️ **本节复现步骤已失效**（原结论被推翻）。正确的复现与诊断见《DSH-新对话失败-修复说明.md》第五节。

```sh
# 当前沙箱内 link() 恒定失败的最小复现（与文件系统无关）：
node -e 'const fs=require("fs");
fs.writeFileSync("/root/.a","x");
try{ fs.linkSync("/root/.a","/root/.b"); console.log("link OK"); }
catch(e){ console.log("link FAIL", e.code, e.errno); }
try{ fs.renameSync("/root/.a","/root/.b"); console.log("rename OK"); }
catch(e){ console.log("rename FAIL", e.code); }'
# 预期：link FAIL EACCES -13 / rename OK
```

**缺陷 4**
1. 在未 root 设备启动 App
2. 日志：3 次 `attempt N failed` 耗时 6.0 秒，最终仍回退 proot
   （⚠️ **已修复**：rootfs v4 后改为 `[root] su 不存在（…），直接回退 proot`，单次判断不再重试）

---

*本报告数据均来自对 `dsh-log.txt`（1508 行）与运行环境的直接实测；标注"待确认"处为需进一步核验的推断。*
