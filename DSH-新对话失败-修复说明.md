# DSH 新建对话失败 —— 根因与修复说明

**报告日期**：2026-09-21
**设备**：OnePlus PLR110 / Android 16 (SDK 36) / arm64-v8a
**DSH 版本**：`0.1.6-alpha.2`（installDir=`/root/dsh-alpha`）
**日志**：`/storage/emulated/0/dsh-android/dsh-log.txt`
**严重度**：🔴 **P0 —— 完全无法新建对话**

---

## 一、用户可见现象

在 Web GUI 点击新建对话，本轮直接失败并报错：

```
本轮运行失败
EACCES: permission denied, link
'/root/.dsh/sessions/--root-android-~5B89~88C5~63D2~4EF6--/session-f2aa1da3-8d9c-4161-ab8d-ad17e0577765/session.v3.jsonl.zstd.286c9c59fe50.tmp'
-> '/root/.dsh/sessions/--root-android-~5B89~88C5~63D2~4EF6--/session-f2aa1da3-8d9c-4161-ab8d-ad17e0577765/session.v3.jsonl.zstd'
```

**影响范围**：**仅新建对话失败**。已存在的历史对话读写正常（用户当前所在对话即属此类）。

---

## 二、根因（一句话）

> **App 侧 proot 启动参数移除了 `--link2symlink`，导致沙箱内 `link()` 系统调用被内核以 EACCES 拒绝；而 DSH 的会话持久化依赖 `link()` 来首次发布会话文件。**

---

## 三、证据链

### 3.1 沙箱内 `link()` 全线失败，`rename()` 正常

在同一目录、同一进程内连续实测（结论性证据）：

```
1. write        = OK
2. append       = OK
3. rename       = OK
4. link         = FAIL EACCES (errno -13)
5. copyFile     = OK
6. 目录可写     = OK
```

跨目录/跨文件系统普查：

| 路径 | 文件系统 | `link()` | `rename()` |
|---|---|---|---|
| `/root` | f2fs | ❌ EACCES | ✅ OK |
| `/root/.dsh` | f2fs | ❌ EACCES | ✅ OK |
| `/root/.dsh/sessions` | f2fs | ❌ EACCES | ✅ OK |
| `/tmp` | f2fs | ❌ EACCES | ✅ OK |
| `/run` | f2fs | ❌ EACCES | ✅ OK |
| `/var/tmp` | f2fs | ❌ EACCES | ✅ OK |
| `/root/android` | fuseblk | ❌ EACCES | ✅ OK |
| `/root/dsh-alpha` | f2fs | ❌ EACCES | ✅ OK |
| `/dev` | tmpfs | ❌ EACCES | — |

**关键**：失败与文件系统无关（f2fs / tmpfs / fuseblk 全失败），**只与 `link` 这一操作有关**。

errno 精确值：`code=EACCES, errno=-13, syscall=link`

### 3.2 proot 参数变化时间点

```
昨天(正常):  libproot.so ... -w /root --link2symlink --kill-on-exit --kernel-release=5.15.0 ...
现在(报错):  libproot.so ... -w /root              --kill-on-exit --kernel-release=5.15.0 ...
```

日志中参数切换的**确切时刻**（唯一一次变化）：

```
02:49:43   launch   link2symlink=有      ← 最后一次带该参数
03:51:16   launch   link2symlink=无      ← rootfs 升级至 version 4，参数消失
```

对应日志原文：

```
03:51:16.218  [state] EXTRACTING - 正在解压运行环境…
03:51:16.218  extracting rootfs to /data/user/0/ai.deepseek.dsh/files/rootfs (overlay; user data in /root is kept)
03:51:24.767  rootfs extracted (version 4)
03:51:24.772  cmd: .../libproot.so -r .../rootfs -0 -w /root --kill-on-exit ...
```

**`--link2symlink` 自 rootfs version 4 起被移除，时间点与故障出现完全吻合。**

### 3.3 DSH 侧依赖 `link()` 的确切代码位置

文件：`/root/dsh-alpha/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/index.js`

**调用点 1 —— 新建会话时发布日志文件（本次故障点）**

```js
// 行 2971-2978
const tmp = await this.writeSyncedTempFile(finalPath, content);
let linked = false;
try {
    await link(tmp, finalPath);        // ← 失败于此（行 2974）
    linked = true;
} finally {
    if (!linked) await rm(tmp, { force: true });   // ← 临时文件被清理
}
```

**调用点 2 —— 发布当前代（current generation）**

```js
// 行 2022-2042  publishCurrentExclusive()
try {
    await internals.fs.link(staged, currentPath);   // ← 行 2033
} catch (error) {
    if (isEEXIST(error)) return false;
    throw error;                                     // EACCES 非 EEXIST → 直接抛出
}
```

**临时文件命名规则**（与报错信息完全对上）：

```js
// 行 3005-3006
async writeSyncedTempFile(finalPath, content) {
    const tmp = `${finalPath}.${randomBytes(6).toString("hex")}.tmp`;
```

`randomBytes(6).toString("hex")` = 12 位十六进制 → 报错中的 `286c9c59fe50` ✅ 完全吻合。

**注意 `catch` 只处理 `EEXIST`**，`EACCES` 直接向上抛出 —— 这是失败未被容忍的直接原因。

### 3.4 为什么"老对话能用、新对话不能"

| | 老会话（9/20 创建） | 新会话（9/21 创建） |
|---|---|---|
| 文件是否已存在 | ✅ 已存在 | ❌ 不存在 |
| 写入方式 | `append`（无需 `link`） | 需 `link` 首次发布 |
| 结果 | ✅ 正常 | ❌ EACCES |

老会话在 `--link2symlink` 生效期间创建，当时已由 proot 模拟完成文件发布，故后续追加不受影响。

### 3.5 失败会话的直接物证

今日新建的 **6 个会话全部只剩一个空 `session.lock`**（临时文件被 `finally` 清理）：

```
session-1b6b33fa-16d0-48ed-95e4-0b53b4a4b8fe   2026-09-21 18:59:11   仅 session.lock
session-3cb1e38b-183e-44b1-8b97-c12842027700   2026-09-21 18:56:46   仅 session.lock
session-4b0644f2-a1b2-4baa-928b-6589689a3742   2026-09-21 18:59:59   仅 session.lock
session-5b3d514a-e9b8-4345-9be2-1b1b9a5420b5   2026-09-21 18:57:09   仅 session.lock
session-e88d960b-b2c4-46ea-8213-fcb9c0834a36   2026-09-21 18:59:41   仅 session.lock
session-f2aa1da3-8d9c-4161-ab8d-ad17e0577765   2026-09-21 19:04:54   仅 session.lock   ← 用户报错的这个
```

（时间为 UTC，设备本地时间 +8h）

---

## 四、修复方案

### 方案 A（推荐，最直接）：恢复 `--link2symlink` 参数

**位置**：App 侧（Java）构造 proot 命令行处

**改动**：在 `-w /root` 之后加回 `--link2symlink`

```diff
- -r <rootfs> -0 -w /root              --kill-on-exit --kernel-release=5.15.0 ...
+ -r <rootfs> -0 -w /root --link2symlink --kill-on-exit --kernel-release=5.15.0 ...
```

**原理**：`--link2symlink` 让 proot 拦截 `link()` 并模拟实现（真实文件存为 `.l2s.<原名>NNNN.NNNN`，原名做成指向它的符号链接），从而绕开内核对 `link()` 的拒绝。

**验证**：恢复后新建对话应立即成功；新会话目录应出现
`.l2s.session.v3.jsonl.zstd.<hash>.tmp0001.0001`（真实文件）+ `session.v3.jsonl.zstd`（符号链接）。

**注意**：此方案恢复后，老会话现有的 `.l2s.*` 结构即为**正常形态**，不是重复存储，请勿清理。

### 方案 B（更根本）：DSH 侧为 `link()` 增加降级路径

`rename()` 与 `copyFile()` 实测均可用，且 `rename()` 本身即原子操作。

> **实现前必读（已核实，勿跳过）**：该模块当前**并未导入 `rename`**，`internals.fs` 也**未暴露 `rename`**。
> 现有导入（`lib/index.js` 行 4）：
> ```js
> import { link, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rm, stat, truncate } from "node:fs/promises";
> ```
> `defaultFileSystem`（行 1603-1611）暴露：`open / readFile / readdir / stat / lstat / link / rm`。
> 因此下述补丁**必须连带补充 import**，否则会以 `ReferenceError` 失败。

**B-0：先补充 import 与集中判定集合**

```diff
- import { link, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rm, stat, truncate } from "node:fs/promises";
+ import { link, lstat, mkdir, mkdtemp, open, readFile, readdir, realpath, rename, rm, stat, truncate } from "node:fs/promises";
```

```js
// 建议置于文件顶部，供两处调用点复用
const UNSUPPORTED_LINK_CODES = new Set([
    "EACCES", "EPERM", "ENOSYS", "EOPNOTSUPP", "ENOTSUP", "EXDEV"
]);
```

**B-1：调用点 1 —— `materializePosix()`（行 2954-2984，本次故障点）**

```js
const tmp = await this.writeSyncedTempFile(finalPath, content);
let linked = false;
try {
    await link(tmp, finalPath);
    linked = true;
} catch (error) {
    // 受限沙箱（如 Android proot）不支持硬链接时降级为 rename —— 同为原子发布
    if (UNSUPPORTED_LINK_CODES.has(error?.code)) {
        await rename(tmp, finalPath);   // rename 后 tmp 已不存在
        linked = true;                  // 置位以避免 finally 误删
    } else {
        throw error;
    }
} finally {
    if (!linked) await rm(tmp, { force: true });
}
await this.syncDirPosix(dir);
try {
    await rm(tmp, { force: true });     // rename 路径下为 no-op（force 已容错）
} catch {}
```

**B-2：调用点 2 —— `publishCurrentExclusive()`（行 2022-2042）**

此处经注入的 `defaultFileSystem` 调用，需**同时**把 `rename` 加入该对象：

```diff
 const defaultFileSystem = {
     open: (path, flags, mode) => open(path, flags, mode),
     readFile: (path, signal) => readFile(path, signal === void 0 ? void 0 : { signal }),
     readdir: (path) => readdir(path),
     stat: (path) => stat(path, { bigint: true }),
     lstat: (path) => lstat(path),
     link,
+    rename,
     rm: (path) => rm(path, { force: true })
 };
```

```js
try {
    await internals.fs.link(staged, currentPath);
} catch (error) {
    if (isEEXIST(error)) return false;
    if (UNSUPPORTED_LINK_CODES.has(error?.code)) {
        await internals.fs.rename(staged, currentPath);
        await syncDirectory(dirname(currentPath), internals);
        return true;
    }
    throw error;
}
await syncDirectory(dirname(currentPath), internals);
return true;
```

**B 的重要注意点（语义差异，务必评估）**：`link()` 天然具备"目标已存在则失败（`EEXIST`）"的**排他发布语义**，而 `rename()` **会静默覆盖已存在的目标**。B-2 中该排他性用于检测并发生成冲突，直接换成 `rename()` 会丢失这层保护，存在 TOCTOU 窗口。

若该排他性对会话格式至关重要，建议改用显式排他发布而非 `rename()`：

```js
// 目标存在则抛 EEXIST，可精确保留排他语义
await copyFile(staged, currentPath, constants.COPYFILE_EXCL);
await rm(staged, { force: true });
```

（需从 `node:fs/promises` 导入 `copyFile`，从 `node:fs` 导入 `constants`。`copyFile` 已实测可用。）

**B-1 补丁逻辑已实测验证**（在真实会话目录中以等价逻辑跑通）：

```
link 失败(EACCES) → rename 降级成功
最终文件 size=14 内容="HEADER\nEVENT1\n"
临时文件残留=0
```

### 方案对比

| | 方案 A | 方案 B |
|---|---|---|
| 改动位置 | App（Java） | DSH（JS） |
| 改动量 | 1 个参数 | 1 处 import + 2 处 try/catch + 1 处 `defaultFileSystem` |
| 恢复速度 | 立即 | 立即 |
| 健壮性 | 依赖 proot 行为 | 不依赖任何 proot 参数 ✅ |
| 风险 | 低（回到已验证可用状态） | 需注意 B-2 的排他性语义 |

> 建议 **A 先止血、B 再做长期修复**。两者不冲突，可同时实施。

---

## 五、复现步骤（开发者验证用）

1. 设备安装当前版本 App，确保 proot 启动命令**不含** `--link2symlink`
2. 打开 Web GUI，点击**新建对话**
3. 本轮立即失败，日志出现 `EACCES: permission denied, link ... session.v3.jsonl.zstd.<hash>.tmp -> ...session.v3.jsonl.zstd`
4. 检查 `/root/.dsh/sessions/<escaped-cwd>/session-<新id>/`，只有一个空 `session.lock`

**沙箱内最小复现**（无需 DSH）：

```sh
node -e 'const fs=require("fs");
fs.writeFileSync("/root/.a","x");
try{ fs.linkSync("/root/.a","/root/.b"); console.log("link OK"); }
catch(e){ console.log("link FAIL", e.code, e.errno); }
try{ fs.renameSync("/root/.a","/root/.b"); console.log("rename OK"); }
catch(e){ console.log("rename FAIL", e.code); }'
```

预期输出：`link FAIL EACCES -13` / `rename OK`

---

## 六、附录：内核层原因说明（诚实标注）

**已证实**：`link()` 在本沙箱中恒定返回 `EACCES`（errno -13），与文件系统、目录、文件属主均无关；`write`/`append`/`rename`/`copyFile` 全部正常。

**未能证实**：具体是哪一项内核对 `link` 的限制。以下两项均因权限不足无法读取（沙箱内 proot 的伪 root 不授予真实访问）：

```
/proc/sys/fs/protected_hardlinks   → EACCES
/sys/fs/selinux/enforce            → EACCES
```

因此**无法断言**是 Android SELinux 策略拒绝，还是 `protected_hardlinks` 所致。但这不影响修复——无论哪一项，方案 A 与 B 均有效。

**另一个观察**：该进程真实内核 UID 为 **10436**（App UID），`id` 显示的 `uid=0` 是 proot `-0` 的伪装。属主检查在此环境下行为不可靠，也是 `link` 被拒的可能来源之一。

---

## 七、⚠️ 对前期报告的更正

**本报告更正此前《DSH-环境与缺陷报告》中"缺陷 3"的结论。**

此前报告观察到"`link()` 失败后源文件消失、只剩 `.l2s.*` 文件"，并据此**建议在底层不支持硬链接时降级或移除 `--link2symlink`**。

**该建议方向错误，现予撤回。** 说明如下：

| 此前判断 | 实际情况 |
|---|---|
| `.l2s.*` 文件是异常产物/疑似数据丢失 | `.l2s.*` **正是 `--link2symlink` 的正常工作形态**（真实文件 + 符号链接） |
| 建议移除/降级 `--link2symlink` | 该参数在此沙箱中**承重**，移除后 `link()` 被内核拒绝，**新建会话彻底不可用** |
| 会话目录"重复存储" | 同一机制的正常表现，**非缺陷，请勿清理** |

`--link2symlink` 移除（rootfs v4）与本故障高度相关，若该移除系依据此前报告所作决策，**请予回滚**。

---

*本报告所有数据均为在设备沙箱内直接实测所得。第 6 节已明确标注未能证实项，请勿将其作为已确证结论使用。*
