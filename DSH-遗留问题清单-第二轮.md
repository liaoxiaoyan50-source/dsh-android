# DSH Android · 遗留问题清单（第二轮）

> 交接对象：壳 APK 开发者
> 源码位置：`/root/android/xiangmu/dsh-android/`
> 报告日期：2026-09-23
> 核实方式：新 APK 解包比对 + 设备启动日志回溯 + SELinux 上下文普查 + 提取器源码审查
> 前置文档：`repair-profile剔除插件-根因与修复交接.md`（第一轮，rc.2 剥离与 repair-profile 修复）

---

## 0. 先确认：上一轮的重构是成功的

已逐项核实，**rc.2 在构建层面确实清掉了**：

| 核实项 | 结果 |
|---|---|
| `DSH_VER` 默认值 | `0.1.6-alpha.2` ✅ |
| 缓存版本绑定（`.dsh-ver`） | 已加，版本不符自动 refetch ✅ |
| `ROOTFS_VERSION` | `15` → `16` ✅ |
| heredoc 消除 | 改为 `cp "$ROOT/assets/repair-profile.mjs"`，**单一真源** ✅ |
| `run.sh` 死代码 | 已停止生成 ✅ |
| **新 APK 内置 dsh 版本** | **`0.1.6-alpha.2`（不再是 rc.2）** ✅ |
| 新包内 `repair-profile.mjs` | 368 行，与 `assets/` 真源**逐字节一致** ✅ |
| rc.2 独有包（`cordis-plugin-hmr` 等） | 已从包内移除 ✅ |
| `uv_cwd` 兜底补丁 | 已打进新包 ✅ |
| 新包 dsh 可执行性 | `--version` = `0.1.6-alpha.2`，`node-pty`/`koffi`/`node-addon-require-builtin` 在 aarch64 上**均加载成功** ✅ |

**本清单只列目前仍然存在的问题**，共 5 项，按严重度排序。

---

## 🔴 问题 1：SELinux 上下文不一致 → 重提取静默跳过文件

**这是本轮最值得修的一个。** 设备在 23:43 用新 APK 重提取时，**1,522 个文件写入失败被跳过**，但日志照样报 `rootfs extracted (version 16)`——**看起来完全成功**。

### 现象

```
[extract] skip (cannot write) .../opt/dsh/node_modules/@swc/helpers/...: 
  open failed: EACCES (Permission denied)
...
rootfs extracted (version 16)          ← 仍然报成功
```

### 根因（已用正确方法定位）

失败文件与正常文件的 **SELinux 上下文不同**：

| 类别 | 上下文 | 提取结果 |
|---|---|---|
| 正常文件（约 20,000 个） | `u:object_r:app_data_file:s0:c171,c257,c512,c768` | 可写 ✅ |
| **异常文件（约 3,700 个）** | `u:object_r:app_data_file:s0`（**缺 categories**） | **EACCES 被跳过** ❌ |

> 精确计数会随验证操作浮动：初次测得 **3713**；为验证修复方案，我们对 `fontkit`
> 整包（131 个文件）与 `@swc/helpers` 单文件做了 `chcon -R -L`，合计修好 132 个，
> 计数降为 **3581**。这两次测量本身即证明了修复手段有效。

带 `:c…` categories 的是 App 自身沙箱域；不带的是**由 root/chroot 身份创建**的文件，App 进程**无权写入**。

**抽样验证**：从日志取 50 个被 skip 的文件，**50/50 全部落在 `s0` 集合内**，无例外。

> ⚠️ **一个统计陷阱**（我们最初也踩了）：用 `find /opt/dsh -type f` 统计只会得到「1 个 s0 文件」这个**错误结论**——因为 `/opt/dsh/node_modules` 下大量条目是**软链**，`find -type f` 不跟随。必须用 **`find -L`** 才能看到真实的 3,713 个。
> ```sh
> # 正确口径
> find -L /opt/dsh -type f -exec stat -c '%C' {} + | sort | uniq -c
> ```

### 为什么 chown 没救回来

`DshService:262 rootChown()` 执行 `chown -R <appUid>:<appUid> <rootfs>`，日志显示 **`exit=0`（成功）**。但 **`chown` 只改属主，不改 SELinux 上下文**——文件仍是 `s0`，App 依旧写不进去。

### 影响

- 本次恰好这些文件**内容相同**（已 md5 抽样比对：`@swc/helpers`、`execa`、`dsh-client-ui-primitives` 的 `package.json` 与 tarball 一致），所以**没有实际故障**。
- **但这是运气**：一旦新包真的需要更新这些路径下的文件，会**静默保留旧版本**，而提取照样报成功。这与第一轮警告的「缓存静默打旧包」是同一类陷阱——**失败被伪装成成功**。
- 受影响面：`@swc/helpers`(438)、`zod`(840)、`execa`(145)、`fontkit`(131)、`dsh-tier3`(1,648)、`dsh-client-ui-primitives`(95)、`dsh-api-terminal-controller`(35) 等。

### 建议修复

按优先级三选一（**建议 1+3 组合**）：

1. **提取前用 root 递归重置 SELinux 上下文**（治本，**已在本机实测可行**）

   ⚠️ **本机没有 `restorecon`，只有 `/usr/bin/chcon`**（已核实），所以必须用 `chcon`。

   ⚠️ **必须加 `-L`（或 `--dereference`）**：`/opt/dsh/node_modules` 下大量条目是软链，
   `chcon -R` **默认不跟随**，只会改到软链自身、漏掉真实目标（我们实测踩过这个坑：
   改完软链上下文变了、目标文件却仍是 `s0`）。

   ```sh
   # 在 rootChown() 之后追加（categories 必须取自 App 自身，不能写死）
   chcon -R -L "u:object_r:app_data_file:s0:$APP_CATEGORIES" /data/user/0/<pkg>/files/rootfs
   ```

   **实测验证**（本机跑过）：
   ```sh
   chcon -R -L u:object_r:app_data_file:s0:c171,c257,c512,c768 /root/.dsh/profiles/node_modules/fontkit
   find -L .../fontkit -type f -exec stat -c '%C' {} +
   # 修复前：u:object_r:app_data_file:s0
   # 修复后：u:object_r:app_data_file:s0:c171,c257,c512,c768  ✅
   ```
   全树 `s0` 计数实测从 **3713 → 3581**（修好 `fontkit` 整包 131 个文件 + `@swc/helpers` 1 个）。

   > **categories 怎么取**：它是**每个 App 安装实例独有的**（本机为 `c171,c257,c512,c768`），
   > **不能写死**。建议启动时读取 App 自身某个文件的上下文并解析出 categories，
   > 再套用到 rootfs。参考口令：`stat -c '%C' <app自身文件>`。

2. **改用 `Os.chown` + `Os.setxattr`**（不依赖外部命令，但需自行拼接 categories）

3. **把 skip 从 info 升级为告警**（治标，但**必须做**，成本最低）
   `TarGzExtractor` 目前对每个失败文件打一行 `DshLog.line`，淹没在 20,000 行日志里。应改为**计数并在结束时汇总**：
   ```
   [extract] WARN: 1522 files skipped (EACCES) — 这些文件保留旧版本
   ```
   否则「提取成功但内容没更新」永远没人会发现。

---

## 🔴 问题 2：设备运行的安装位缺 `uv_cwd` 兜底补丁

### 现象

`build-rootfs.sh` 只给 **`rootfs/opt/dsh`** 打 `loadLayeredEnv` 的 `process.cwd()` 兜底补丁（防 `uv_cwd` ENOSYS 崩溃）：

```sh
APPBOOT="rootfs/opt/dsh/node_modules/@deepseek-ai/dsh-app-boot/lib/index.js"   # 只这一处
```

但 **`dsh-path.txt` 指向 `/root/dsh-alpha`**，设备实际从那里启动：

```
[dsh] install dir = /root/dsh-alpha (from dsh-path.txt)
```

实测两者补丁状态：

| 安装位 | `if (cwd === void 0)` 补丁 |
|---|---|
| `/opt/dsh` | **1（已打）** ✅ |
| `/root/dsh-alpha` | **0（未打）** ❌ ← 设备实际使用 |

### 影响

第一轮文档记录的「缺陷 1：`uv_cwd` ENOSYS 导致启动崩溃循环（21 连崩）」就是靠这个补丁规避的。**当前活跃安装位没有它 = 该崩溃随时可能复发。**

> 本轮尚未复现（23 日日志中 `uv_cwd|ENOSYS` 计数为 0），因为崩溃触发依赖具体 cwd 状态。**属未爆的雷，不是已排除的问题。**

### 根因

`/root/dsh-alpha` **不在 APK 打包范围内**（`rootfs.tar.gz` 不含 `./root/dsh-alpha`），且 `build-rootfs.sh` 全文 0 次提及它。它是早期 `upgrade.mjs` 手工创建的产物，**永远不会被新包更新**。

### 建议修复

**推荐：取消双安装位，统一回 `/opt/dsh`。**

`/opt/dsh` 现在**已经是 `0.1.6-alpha.2`**，且能被 APK 正常维护。做法：

```sh
# 共享存储里的指针改回 /opt/dsh（设备侧一行）
echo /opt/dsh > /root/android/dsh-android/dsh-path.txt
```

这样：
- 补丁、`repair-profile.mjs`、包内容全部随 APK 更新 ✅
- 回落路径与运行路径**合一**，不再有两份不同步 ✅
- `/root/dsh-alpha` 可保留作应急副本，或后续清理

> 若坚持保留双安装位，则 `build-rootfs.sh` **必须同时写 `/root/dsh-alpha`**，并同样打补丁——否则问题会持续复发。

---

## 🟡 问题 3：活跃安装位的 `repair-profile.mjs` 落后于真源

| 副本 | 行数 | md5(前12) |
|---|---|---|
| `assets/repair-profile.mjs`（真源） | 368 | `17d54181bbdf` |
| `/opt/dsh/repair-profile.mjs` | 368 | `17d54181bbdf` ✅ |
| **`/root/dsh-alpha/repair-profile.mjs`** | **363** | **`0c03b3cfa8f2`** ❌ |

差异是缺失一处前置守卫：

```js
// 真源（更稳健）
if (existsSync(DSH_NM) && (isLink || !farmPointsTo(pnm))) { ... }

// alpha 落后版（缺 existsSync 前置）
if (isLink || !farmPointsTo(pnm)) { ... }
```

### 影响

当前 `DSH_NM`（`/root/dsh-alpha/node_modules`）存在，**两版行为完全相同，无实际故障**。
但 `DSH_NM` 一旦缺失（安装损坏/迁移中），落后版会**误重置 `profiles/node_modules` 农场**——正是它自己注释里警告的场景。

### 根因

同问题 2：`/root/dsh-alpha` 不受 APK 维护。**修掉问题 2 即可一并消除本项。**

---

## 🟡 问题 4：孤儿残留 2,177 项（含 rc.2 包），且每次升级都会累积

### 现象

`/opt/dsh` 里存在**新包已不再提供**的残留。我们最初只发现 4 个 rc.2 包，
做全量比对后实际规模大得多：

```sh
# 全量比对：实际文件 vs tarball 条目
tar tzf assets/rootfs.tar.gz | grep '^\./opt/dsh/' | sed 's|^\./||' | sort > /tmp/tar.txt
find /opt/dsh \( -type f -o -type l \) | sed 's|^/||' | sort > /tmp/live.txt
comm -23 /tmp/live.txt /tmp/tar.txt | wc -l
# → 2177
```

**本机实测结果：**

| 类别 | 数量 | 说明 |
|---|---|---|
| tarball 条目 | 22,543 | 新包应提供的 |
| `/opt/dsh` 实际 | 20,114 | 设备上的 |
| **孤儿合计** | **2,177** | 新包不含、设备却有 |
| ├ 实体文件（真残留） | **2,109** | rc.2 时代的包 |
| ├ 软链 | 68 | 用户插件链（预期，tarball 本就不含） |
| └ 非 node_modules | 3 | `run.sh`、`repair-profile.mjs.rc2-orig`、`.prefix` |

**残留最多的包**（均已确认 `alpha` 新装中没有）：

| 包 | 孤儿文件数 | 在新装中 |
|---|---|---|
| `hono` | 567 | 无 |
| `ajv` | 359 | 无 |
| `@modelcontextprotocol/sdk` | 350 | 无（本机 1.30.0） |
| `zod-to-json-schema` | 127 | 无 |
| `iconv-lite`、`express`、`fast-uri` 等 | 其余 | 无 |

> ⚠️ 其中 `cordis-plugin-hmr` / `dsh-code-runtime` 的 `package.json` 里
> **版本号仍写着 `0.1.5-rc.2`**。这正是「rc.2 到底清干净没有」反复被误判的原因——
> 一 grep 就命中，但其实是死文件。

### 影响

**当前无功能影响**（已核实）：

- 4 个 rc.2 包：**0 处引用**（全量 grep profile/bundle 配置）
- 农场与 profile **没有任何软链指进 `/opt/dsh`**（已扫描，0 条）
- 用户插件（`dsh-tier3` 等）确实是软链，但**目标在 `/opt/dsh` 之外**
  （`/root/tier3-bundle` 等），`rm -rf` **不跟随软链**（已沙箱实测），故删除安全

**但危害是持续性的**：每次大版本升级都会再累积一批，且伴随问题 1 的
EACCES 静默跳过，**包树会越来越远离 APK 声明的状态**，最终无法判断
「设备上到底跑的是哪一版」。

### 根因

`TarGzExtractor` 是**纯覆盖式**：只覆盖同名文件，**从不删除 tarball 中不存在的路径**
（已核实源码无任何清空/同步逻辑）。这是提取器的合理设计（避免误删用户数据），
但代价是**安装目录永远只增不减**。

### 建议修复

**方案 A（推荐）：版本升级时整体重建 `/opt/dsh`**

在 `DshService` 里，当 `marker != ROOTFS_VERSION` 且**即将解压**时，先删掉待重建的
安装目录再解压。`/opt/dsh` 完全由 tarball 提供（22,543 条），删后可完整重建。

```java
// DshService.java —— 在 rootChown() 之后、TarGzExtractor.extract() 之前插入
if (root && rootfs.exists()) {
    rootChown(rootfs);
    // 新增：大版本升级时清掉旧安装树，避免孤儿累积（问题 4）
    // ⚠️ 只清 opt/dsh：tarball 只提供它；/root 是用户数据，绝不能动
    File stale = new File(rootfs, "opt/dsh");
    if (stale.isDirectory()) {
        // 类里已有 deleteRecursive()（第 862 行，已正确处理软链不跟随），
        // 可直接复用；删除【不受】问题 1 的 s0 上下文影响
        // （unlink 只要求父目录可写，已实测 s0 文件以 App 身份可删）。
        // 走 root 只是更稳（父目录本身可能被 root 拥有），二选一即可。
        deleteRecursive(stale);                 // 或 runAsRootRm(...)，见下
        rt.appendLog("purged stale " + stale + " before re-extract");
    }
}
```

`runAsRootRm` 可直接照抄现成的 `rootChown()`（第 262 行）结构：

```java
private void runAsRootRm(String path) throws Exception {
    String cmd = "rm -rf '" + path + "'";
    Process p = new ProcessBuilder(findSu(), "-c", cmd).redirectErrorStream(true).start();
    BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
    String l; while ((l = r.readLine()) != null) DshLog.line("[root] rm " + l);
    p.waitFor();
    DshLog.line("[root] rm -rf exit=" + p.exitValue() + " " + path);
}
```

**⚠️ 三个必须注意的点：**

1. **删除本身不受问题 1 影响**（已实测澄清）。
   `s0` 上下文只阻止**写入**，不阻止**删除**——`unlink` 只要求**父目录**可写。
   实测：以 App uid 删除 `s0` 与带 categories 的文件**均成功**；
   日志也佐证（`cannot delete` 出现 0 次，`skip` 1,522 次）。
   因此现成的 `deleteRecursive()`（第 862 行）**可直接用**——
   已核实 `/opt/dsh` 与 `/opt/dsh/node_modules` 均为 `uid=10427 mode=777`，
   App 有写权限。走 root 只是额外保险，二选一即可。
2. **不要删 `/root`**。用户数据（`/root/.dsh` 的 profile、会话、凭据）与
   `/root/tier3-bundle` 等插件都在那儿，且 tarball 只含极少数 `/root` 条目。
   **只清 `opt/dsh` 这一个子树。**
3. **必须先确保问题 2 已修**。若 `dsh-path.txt` 仍指向 `/root/dsh-alpha`，
   删 `/opt/dsh` 不会影响启动（好），但 `/usr/local/bin/dsh` 与
   `DshService:301` 的回落会指向空目录（坏）。**推荐与问题 2 一起做**：
   把 `dsh-path.txt` 改回 `/opt/dsh`，则「运行路径 = 重建目标」，最干净。

**方案 B（保守）：只清已知孤儿**

不动整体流程，仅删已确认无引用的项（本机约 387 KB / 38 文件）：

```sh
rm -rf /opt/dsh/node_modules/@deepseek-ai/{cordis-plugin-hmr,dsh-code-runtime,dsh-code-runtime-worker-thread,dsh-workflow-worker-thread}
rm -f  /opt/dsh/run.sh /opt/dsh/repair-profile.mjs.rc2-orig /opt/dsh/repair-profile.mjs.prefix
```

> 缺点：**治标不治本**，下次升级照样累积 2,000+ 项。仅适合「只想让
> grep `0.1.5-rc.2` 不再命中」的场景。

**方案 C（配合）：把孤儿纳入告警**

在提取结束时统计「磁盘有、tarball 无」的路径数并汇总输出，让累积可见：

```
[extract] WARN: 2177 orphan paths under /opt/dsh (not in this rootfs)
```

与问题 1 的第 3 项合并实现即可，成本极低。

### 验收方法

```sh
# 修复前（应显示残留）
grep -rl '0\.1\.5-rc\.2' /opt/dsh/node_modules/*/package.json /opt/dsh/node_modules/@*/*/package.json 2>/dev/null | head

# 全量孤儿比对（每轮升级后跑一次）
cd /root/android/xiangmu/dsh-android
tar tzf assets/rootfs.tar.gz | grep '^\./opt/dsh/' | sed 's|^\./||' | sort > /tmp/tar.txt
find /opt/dsh \( -type f -o -type l \) | sed 's|^/||' | sort > /tmp/live.txt
comm -23 /tmp/live.txt /tmp/tar.txt | wc -l     # 修复后期望 ≈ 68（仅用户插件软链）
```

---

## 🟢 问题 5：`/opt/dsh` 内 79 条跨安装软链（设计脆弱点）

`/opt/dsh/node_modules` 下有 79 条顶层软链**指向 profile 或另一个安装位**：

| 指向 | 条数 |
|---|---|
| `/root/.dsh/profiles/node_modules` | 30 |
| `/root/.dsh/profiles/node_modules/@deepseek-ai` | 24 |
| `/root/.dsh/profiles/web/node_modules/...` | 10 |
| 其它 | 15 |

### 影响

- **提取会穿透软链写入真实目标**——这也是问题 1 中大量 EACCES 的直接放大器（写 `/opt/dsh/...` 实际落到 `/root/dsh-alpha/...` 或 `/root/.dsh/profiles/...`）。
- 这些软链由 `repair-profile.mjs` 的「1b) profile 包软链到 dsh 安装目录」逻辑建立，**方向是反的**（把 profile 的包链进安装目录）。这会让「安装目录」不再是自包含的，破坏 APK 的确定性。

### 建议

问题 2 修掉（统一回 `/opt/dsh`）后，重新评估这段软链逻辑是否还需要。若 `/opt/dsh` 已由 APK 完整提供所有包，则 1b) 应可简化为**只在缺失时补链**，而不是无差别互链。

---

## 附：本轮新增的核实方法（供后续复用）

```sh
# ── 1) 新 APK 内置版本（最直接的验收）──
unzip -p dsh.apk assets/rootfs.tar.gz > /tmp/rf.tar.gz
tar xzOf /tmp/rf.tar.gz ./opt/dsh/node_modules/@deepseek-ai/dsh/package.json \
  | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>console.log(JSON.parse(s).version))"

# ── 2) 新包 dsh 是否真的能跑（原生依赖在 aarch64 上）──
mkdir -p /tmp/t && tar xzf /tmp/rf.tar.gz -C /tmp/t ./opt/dsh
node /tmp/t/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js --version
node -e "for(const m of ['node-pty','koffi','node-addon-require-builtin'])
  {try{require('/tmp/t/opt/dsh/node_modules/'+m);console.log(m,'OK')}catch(e){console.log(m,'FAIL')}}"

# ── 3) SELinux 上下文普查（⚠️ 必须 -L，否则漏掉软链目标）──
find -L /opt/dsh -type f -exec stat -c '%C' {} + | sort | uniq -c
# 正常应为单一行 app_data_file:s0:c…；出现裸 s0 即为问题 1 的受害文件
# 本机实测：带 categories ≈20045 个 / 裸 s0 ≈3713 个

# ── 3b) 修复受害文件（实测可用；本机无 restorecon，只有 chcon）──
#      ⚠️ 必须 -L，否则 chcon -R 只改软链自身、漏掉真实目标
chcon -R -L u:object_r:app_data_file:s0:c171,c257,c512,c768 <rootfs>
# 验证
find -L <rootfs> -type f -exec stat -c '%C' {} + | sort | uniq -c

# ── 4) 重提取是否有静默跳过 ──
grep -c 'skip (cannot write)' /root/android/Documents/dshdata/log/dsh-*.log

# ── 5) 活跃安装位是否缺 uv_cwd 补丁（0 = 缺，需修）──
grep -c 'if (cwd === void 0) {' \
  "$(cat /root/android/dsh-android/dsh-path.txt)/node_modules/@deepseek-ai/dsh-app-boot/lib/index.js"
```

---

## 附二：优先级建议

| 优先级 | 问题 | 工作量 | 风险 |
|---|---|---|---|
| **P0** | 问题 2：活跃安装位缺 `uv_cwd` 补丁 | 小（改 `dsh-path.txt` 一行 / 或构建双写） | **启动崩溃循环可能复发** |
| **P0** | 问题 1 的第 3 项 + 问题 4 的方案 C：skip/孤儿升级为告警 | 很小（几行，可合并） | 让后续所有静默失败与累积可见 |
| **P1** | 问题 1 的第 1 项：`chcon -R -L` 重置上下文 | 中 | 治本，消除静默跳过 |
| **P1** | 问题 4 方案 A：升级时重建 `/opt/dsh` | 中 | 治本，阻止孤儿持续累积（已累积 2,177 项） |
| **P2** | 问题 3：随问题 2 自动消除 | — | — |
| **P3** | 问题 5：跨安装软链整理 | 中 | 无功能影响，可择机 |

> **问题 2 是唯一「当前就带着风险运行」的项**，建议优先处理。
>
> **问题 4 单独看无功能影响，但它与问题 1 是同一个病根的两面**：
> 提取器「只增不减 + 写不进去就跳过」，两者叠加会让设备上的包树
> 持续偏离 APK 声明的状态。**方案 C 的告警应尽早加**——它成本最低，
> 且是发现问题 1、4 继续恶化的唯一手段。

---

## 🔴 问题 6（2026-09-24 新增，已修复）：browser-use 会话 MCP 冲突 → 新建/打开对话失败

**现象**：新建对话点了没反应；历史对话部分打不开（引擎重启后第 1 个能、之后不能）。

**根因**：上游 `dsh-experimental-browser-use-runtime` 的 `mountSessionMcp`
把每会话的 24 个 `mcp__playwright-mcp__*` 工具注册进全局作用域 → 第 2 个会话起
`tool ... is already registered`；而 runtime 写死 `failOnStartupError: true`
把注册失败升级成**整个 `session/create` 失败**（前端只 console.warn，界面无提示）。

**修复**（壳侧幂等补丁，详见 `browser-use会话冲突-修复说明.md`）：
- `assets/repair-profile.mjs` 新增 **2.6 步**：`exclusive: true` +
  `failOnStartupError: false`，每次启动在 pnpm 之后补一次；
- `ROOTFS_VERSION` 19 → 20；`assets/rootfs.tar.gz`（仅替换 repair-profile）
  与 `dsh.apk` 已重建（同证书，可覆盖安装）；
- 存量设备：`/storage/emulated/0/dsh-android/upgrade.mjs` 已放好，
  下次启动自动打补丁（记录见 `browser-fix-report.txt`）。

### 第二轮各问题现状（2026-09-24 晚核实）

| 问题 | 状态 | 证据 |
|---|---|---|
| 1 SELinux 静默跳过 | ✅ 已消除 | v19 重提取 **0 个 skip**；skip 汇总告警已实现。⚠️ toybox `chcon` 无 `-L`，relabel 退化依赖 purge（已够用） |
| 2 活跃安装位缺 `uv_cwd` 补丁 | ✅ 已修复 | `dsh-path.txt` = `/opt/dsh`，补丁随包分发 |
| 3 repair-profile 副本漂移 | ✅ 已消除 | 单一真源 `assets/repair-profile.mjs`，构建期 `cp` |
| 4 孤儿累积 | ✅ 已修复 | 升级时 purge `/opt/dsh` + profile `@dsh-android` |
| 5 跨安装软链 | ✅ 已收敛 | profile `@dsh-android` 提取前 purge，重建为实体目录 |
| 6 browser-use 会话冲突 | ✅ 本次修复 | 见上 |
