# repair-profile.mjs 剔除插件 — 根因与修复交接

> 交接对象：壳 APK 开发者
> 源码位置：`/root/android/xiangmu/dsh-android/`
> 报告日期：2026-09-22
> 验证方式：启动日志回溯（22 条 drop 事件）+ dsh 源码语义比对 + 修复后模拟启动实测
> 本机现状：`dsh-path.txt` = `/root/dsh-alpha`，运行 dsh **0.1.6-alpha.2**

---

## 一、一句话结论

`repair-profile.mjs` 判断「包能不能解析」用的是 `require.resolve()`，
但 **dsh 自己的加载器判断的是「目录下有没有 `package.json`」**，两者语义不同。

于是**纯配置型 bundle**（只有 `cordis.patch.yml`、没有 `main`/`exports`/`index.js`）——
`@local/dsh-tier3`、`@local/dsh-mcp-demo`——**每次启动都被判定为"解析不到"并删除**。
它们提供的能力（office 技能 / browser-use / computer-use / demo-MCP）随之**静默消失**。

**这不是升级引入的问题**，升级前就在发生；`/opt/dsh` 的 rc.2 版本同样有此缺陷。

---

## 二、为什么必须修：这不是偶发，是每次启动必删

`dsh-log.txt` 中一共 **22 条** drop 记录，时间跨度从 Sep 22 04:59 持续到 16:27：

```
05:20:31  drop bundles @local/dsh-mcp-demo,@local/dsh-tier3
05:39:35  drop bundles @local/dsh-mcp-demo,@local/dsh-tier3
05:43:37  drop bundles @local/dsh-tier3,@local/dsh-mcp-demo
05:47:26  drop bundles @local/dsh-tier3
05:57:35  drop bundles @local/dsh-tier3,@local/dsh-mcp-demo
06:09:01  drop bundles @local/dsh-tier3,@local/dsh-mcp-demo
12:03:25  drop bundles @local/dsh-tier3,@local/dsh-mcp-demo
00:27:38  drop dep @local/dsh-env-badge          ← 升级到 alpha 之后仍在删
```

规律很清楚：**只要启动，就删一次**。用户看到的现象是"插件装好了，重启就没了"，
而且**没有任何报错**——因为剔除被当作正常清理，只在 stderr 打一行日志。

> 另有一条更早的记录证明脚本缺陷的严重性：
> `04:59:55  drop bundles @deepseek-ai/dsh-base,@deepseek-ai/dsh-web-app`
> ——那一版连**核心 bundle** 都删过，正是后来加了 `isCore()` 白名单才保住。
> 这说明"剔除逻辑过于激进"是**反复出现的模式**，本次是它的第三次发作。

---

## 三、根因：两套"可解析"定义不一致

### 3.1 缺陷代码

`repair-profile.mjs` 第 148 行（原版）：

```js
function resolvable(name) {
  ...
  for (const r of reqs) { if (r) { try { r.resolve(name); return true; } catch {} } }
  if (isCore(name)) { ...; return true; }   // 只保护 @deepseek-ai/*
  return false;                              // ← @local/* 落在这里被删
}
```

`require.resolve()` 要求包**能作为模块被加载**，即必须有 `main`/`exports`/`index.js`。

### 3.2 dsh 的真实语义

`dsh-app-boot/lib/index.js` 第 899 行 `resolveBundleDir()` → 第 880 行 `packageDirFromAnchor()`：

```js
function packageDirFromAnchor(anchor, packageName, exclude = () => false) {
  for (const searchPath of createRequire(anchor).resolve.paths(packageName) ?? []) {
    const candidate = join(searchPath, packageName);
    if (existsSync(join(candidate, "package.json"))) return candidate;   // ← 只看 package.json
  }
}
```

第 892 行的注释写得非常明确：

> `Resolution does not require the package to export './package.json'.`

**dsh 只要目录里有 `package.json` 就算解析成功**，因为它只需要读 `dsh.bundle.patch` 字段。
`require.resolve()` 的判据**比它严格**，于是把合法 bundle 误判为损坏。

### 3.3 实测对照（决定性证据）

| 包 | 有无 `main`/`exports` | `require.resolve()` | dsh 能否加载 |
|---|---|---|---|
| `@local/dsh-tier3` | 无 | ❌ MODULE_NOT_FOUND | ✅ 正常 |
| `@local/dsh-mcp-demo` | 无 | ❌ MODULE_NOT_FOUND | ✅ 正常 |
| `@local/dsh-env-badge` | 有 `exports` | ✅ | ✅ 正常 |

`env-badge` 之所以撑到最后一刻才被删，正是因为它**恰好有 `exports`**——
这从侧面印证了判据就是 `require.resolve()`。

### 3.4 为什么两边一起让路导致全丢

`cordis.patch.yml` 第 13-15 行注释写明：这些行由 bundle 提供，
**profile patch 刻意不重复声明同名 id**（怕冲突）：

```
#   @local/dsh-tier3    -> skill-office / browser-use / ...
# 此处【不再重复声明同样的 id】：同一 id 出现在两个 patch 层会冲突。
```

于是：**bundle 声明被删 + patch 不重复声明 = 没有任何一层提供这些行** → 能力彻底消失。

---

## 四、建议修复（已在本机实施并验证）

### 4.1 核心改动：`resolvable()` 对齐 dsh 语义

在 `resolvable()` 中，`require.resolve()` 失败后**追加**目录探测：

```js
function dirResolvable(name) {
  for (const b of bases) {
    let paths = [];
    try { paths = createRequire(b).resolve.paths(name) ?? []; } catch { continue; }
    for (const sp of paths) {
      if (existsSync(join(sp, name, 'package.json'))) return true;   // 与 dsh 一致
    }
  }
  return false;
}

function resolvable(name) {
  ...
  for (const r of reqs) { if (r) { try { r.resolve(name); return true; } catch {} } }
  if (dirResolvable(name)) return true;        // ← 新增：配置型 bundle 走这里
  if (isCore(name)) { ...; return true; }
  return false;
}
```

**注意**：是**追加**而非替换。`require.resolve()` 保留，因为它覆盖
"包存在但入口损坏"这类真问题；两者是**或**的关系。

### 4.2 配套改动

| 改动 | 目的 |
|---|---|
| **`link:` 依赖自愈** | 本地目录还在、只是 `node_modules` 缺软链时自动补上。这是剔除的**触发前提**，不补的话下次仍会被判不可解析 |
| **`@dsh-android` 来源探测化** | 原版写死 `/opt/dsh`；一旦删 rc.2，该分支静默失效 |
| **剔除写审计文件** | 落 `repair-dropped.txt`，杜绝"能力无声消失" |

### 4.3 实测验收结果

| 验收项 | 结果 |
|---|---|
| 模拟启动跑修复版脚本 | **零 drop**，`package.json` 字节级未变 ✅ |
| 过度修正检查（伪造不存在的包） | 仍被正确判为不可解析，安全网未失效 ✅ |
| 恢复后能力行 | 6 行全部 `fiberPhase=active`（总条目 171→180）✅ |
| MCP 端到端 | `mcp__demo__ping` → `pong from demo-mcp` ✅ |
| office 技能 | `office-docx`/`office-pptx`/`office-xlsx` 已注册 ✅ |

---

## 五、⚠️ 必须同步修的第二个位置：`build-rootfs.sh`

**这是本次最容易漏、且会直接导致修复失效的点。**

`build-rootfs.sh` 第 **122-489** 行用一个 heredoc **内嵌了一份 repair-profile.mjs**：

```sh
cat > rootfs/opt/dsh/repair-profile.mjs <<'REPAIR_EOF'
...（脚本体）
REPAIR_EOF
```

它是**构建期唯一真源**（第 **513** 行 `tar -C rootfs ... -czf assets/rootfs.tar.gz .`）。
如果只改运行时的两份副本而**不改这里**，那么**下一次 APK 重建就会把旧缺陷打包回去**，
用户升级后问题复现，而且极难排查（"明明修过了"）。

### 5.1 三份副本已第三次漂移，且 heredoc 缺一处关键守卫

> ⚠️ **本节写于 2026-09-22 17:50 UTC，动手前请重新 diff 一次**——启动期的
> `repair-fix`（`upgrade.mjs`）会自动给两份 `.mjs` 打补丁，副本会反复漂移。

| 副本 | 行数 | md5(前12) |
|---|---|---|
| `/root/dsh-alpha/repair-profile.mjs` | 363 | `0c03b3cfa8f2` |
| `/opt/dsh/repair-profile.mjs` | 363 | `0c03b3cfa8f2` |
| `build-rootfs.sh` heredoc body | 366 | `e2a6aa87c7ee` |

两份运行时副本一致，但与 heredoc **不一致**。差异中有一处是**功能性的**：

```js
// heredoc（缺 isLink 分支）
if (existsSync(DSH_NM) && !farmPointsTo(pnm)) { ... }

// 运行时（完整）
if (isLink || !farmPointsTo(pnm)) { ... }
```

`farmPointsTo()` 内部用 `readdirSync`，**会穿透目录软链**。所以当
`profiles/node_modules` 恰好是「内容看似正确的目录软链」时，heredoc 版判定为健康、
**不重置**——正是它自己注释里警告的"目录软链穿透后看见真实目录会直接抛错退出
（2026-09-22 启动故障的根因）"那个场景。

**含义：现在重建 APK，装进去的这份在该场景仍会翻车。**
（`dirResolvable` 等三项修复两份都有，缺的只是这处 `isLink ||` 守卫。）

> **建议**：不要再维护三份副本。把 `repair-profile.mjs` 抽成**独立文件**，
> 构建时 `cp` 进 rootfs，运行时由 APK 从同一处读取——这样漂移问题从结构上消失。
> 若暂时保持现状，至少把 heredoc 补成与运行时副本逐字节一致。

---

## 六、如何安全删掉 `/opt/dsh` 里的 rc.2

本机 `/opt/dsh` 仍装着 **0.1.5-rc.2** 整棵树（236M，23,200 个文件）。
它同时是 `DshService.resolveDshDir()` 的**最终回落路径**（`DshService.java:301`
`return "/opt/dsh"`），所以**不能直接 `rm -rf`**——`dsh-path.txt` 一旦失效就会回落到
一个不存在的目录，启动直接失败。

### 6.1 先说结论：用「替换」而不是「删除」

`/opt/dsh` 只是**一个路径名**。把它的内容从 rc.2 换成 alpha，rc.2 就没了，
而回落路径依然有效（而且回落到的还是能用的版本）。**Java 一行都不用改。**

这是风险最低的方案，推荐采用。

### 6.2 具体改三处

| # | 文件 | 位置 | 改动 |
|---|---|---|---|
| 1 | `build-rootfs.sh` | 第 **9** 行 | `DSH_VER="${DSH_VER:-0.1.5-rc.2}"` → `0.1.6-alpha.2` |
| 2 | `build-rootfs.sh` | 第 **36-42** 行 | **删掉 `dsh-node_modules` 缓存目录**（见下方陷阱） |
| 3 | `DshService.java` | 第 **32** 行 | `ROOTFS_VERSION = "15"` → `"16"` |

改完重建 APK 即可。第 3 项是**触发存量设备重新解压**的开关：不 bump 版本号，
已装好的设备不会重新解压，`/opt/dsh` 里的 rc.2 会一直留着。

### 6.3 ⚠️ 陷阱：缓存目录会让 `DSH_VER` 改动失效

`build-rootfs.sh:36-42` 是这样写的：

```sh
if [ ! -d dsh-node_modules ]; then        # ← 缓存存在就整段跳过
  mkdir -p dsh-install && cd dsh-install
  npm init -y >/dev/null
  npm i "@deepseek-ai/dsh@${DSH_VER}" --no-audit --no-fund
  cd "$WORK"
  mv dsh-install/node_modules dsh-node_modules
fi
```

**改了第 9 行的 `DSH_VER` 但没删缓存 → 仍然打出 rc.2 的包，而且毫无报错。**
这是本方案唯一容易翻车的地方。改版本号时务必一并：

```sh
rm -rf dsh-node_modules        # 强制按新 DSH_VER 重新拉取
```

### 6.4 存量设备上会残留的东西

解压是**覆盖式**的（`TarGzExtractor` 只覆盖同名文件，**从不删除** tarball 里没有的文件，
已核实无任何清空逻辑）。所以新 APK 推下去之后，老设备上的 `/opt/dsh` 是
「新文件覆盖 + 旧孤儿残留」的混合状态：

| 残留 | 影响 | 处理 |
|---|---|---|
| 新版没有、rc.2 有的包（如 `cordis-plugin-hmr`、`dsh-code-runtime` 等约 4 个） | 无害（无任何行引用它们） | 可忽略 |
| `/opt/dsh/repair-profile.mjs` | 会被新 tarball 覆盖为新版 | 无需处理 |
| `/opt/dsh/node_modules` 里被裁剪的 `.map`/`.md` | 无害 | 可忽略 |

> 若想彻底干净，可在 `DshService` 检测到 `marker < ROOTFS_VERSION` 时，先
> `rm -rf /opt/dsh` 再解压（一次性的迁移步骤）。**非必需**，因为残留不影响功能。

### 6.5 如果坚持要彻底移除 `/opt/dsh` 这个路径

那 Java 必须同步改，且**必须先改 Java、后删目录**，否则中间态会起不来：

```java
// DshService.java:301 —— 最终回落，改成新安装位置
-        return "/opt/dsh";
+        return "/root/dsh-alpha";
```

```java
// DshService.java:307 与 :773 —— repair 脚本回落（两处相同）
-                : "/opt/dsh/repair-profile.mjs";
+                : dshDir + "/repair-profile.mjs";
```

同时 `build-rootfs.sh` 里这些写死 `/opt/dsh` 的地方都要跟着改：
第 **34/35/43/44** 行（安装目标）、第 **69-88** 行（`run.sh` 与 `/usr/local/bin/dsh`）、
第 **119-121** 行（ui-responsive 拷贝）、第 **492** 行（`APPBOOT` 补丁目标）。

> **但这条路不推荐**：改动面大、要同时改 Java 与构建脚本、且中间态无法启动；
> 而 6.2 的替换法能达到同样效果（rc.2 消失）且不碰 Java。

### 6.6 顺带修掉的两个死引用

排查中发现两处引用已失效或写死，建议一并处理：

1. **`rootfs/opt/dsh/run.sh` 已是死代码** —— `build-rootfs.sh:69-85` 仍在生成它，
   但 `DshService` 的 chroot 与 proot 两条分支**都不再引用**它（已全仓 grep 确认）。
   留着会让人误以为它是启动入口。（紧接的第 86-90 行还生成 `/usr/local/bin/dsh`，
   那个是**活引用**，本机已改指 `/root/dsh-alpha`，见文末附录第 2 条。）
2. **`build-rootfs.sh:492` 的 `APPBOOT` 补丁**（`loadLayeredEnv` 的 `process.cwd()`
   兜底，防 `uv_cwd` ENOSYS 崩溃）目前**只打在 `/opt/dsh` 那一份上**，
   `/root/dsh-alpha` 那份**没打**（已核实：opt=1、alpha=0）。
   alpha 版锚点仍然匹配，所以走 6.2 替换法后该补丁会随新包自动生效；
   但若你改用 6.5 迁移方案，**必须补上这个补丁**，否则会重现 `uv_cwd` 崩溃。

---

## 七、请你（开发者）做的事

按优先级：

| # | 事项 | 位置 |
|---|---|---|
| 1 | **删掉 rc.2**（见第六节：改 `DSH_VER` + 删缓存 + bump `ROOTFS_VERSION`） | `build-rootfs.sh:9,36-42`、`DshService.java:32` |
| 2 | **同步修复版到 heredoc** —— 否则 APK 重建后缺陷回归 | `build-rootfs.sh:122-489` |
| 3 | **补 heredoc 里缺的 `isLink \|\|` 守卫**（见 6.6 与附注） | `build-rootfs.sh` heredoc 内 |
| 4 | **消除三副本** —— 抽成独立文件，构建期 `cp`，避免再次漂移 | `build-rootfs.sh` + APK 打包 |
| 5 | **把 `repair-profile.mjs` 纳入 APK 资产** —— 保证回落路径也受控 | `assets/` |
| 6 | 评估 `resolvable()` 是否还需保护其它本地包前缀（当前仅 `@deepseek-ai/*`） | `repair-profile.mjs` |
| 7 | （可选）剔除行为改为**显式告警**而非静默日志 | 同上 |

> **第 1 项与第 2/3 项要一起做**：`build-rootfs.sh:9` 目前默认 `0.1.5-rc.2`，
> 只要重建 APK 就会把 rc.2 装回 `/opt/dsh`——**先删后重建等于白删**。
> 另外注意修复版可能被启动期的 `repair-fix`（`upgrade.mjs`）自动打补丁，
> 所以 heredoc 与运行时副本**会反复漂移**；每次动手前先 diff 一次当前三份副本。

---

## 八、复现与验证方法

> ⚠️ **不要在真实 profile 上跑缺陷版做复现**——它会**真的删掉**你的 bundle 声明。
> 下面用隔离 `DSH_HOME` 做 A/B 对照，全程不碰 `/root/.dsh`。

```sh
# ── 建两个隔离沙箱（只是 profile 的副本，不碰真实环境）──
for n in a b; do
  rm -rf /tmp/sbx-$n; mkdir -p /tmp/sbx-$n/profiles/web
  cp /root/.dsh/profiles/web/package.json          /tmp/sbx-$n/profiles/web/
  cp /root/.dsh/profiles/web/cordis.patch.yml      /tmp/sbx-$n/profiles/web/
  cp /root/.dsh/profiles/web/pnpm-workspace.yaml   /tmp/sbx-$n/profiles/web/ 2>/dev/null
  ln -sfn /root/.dsh/profiles/web/node_modules     /tmp/sbx-$n/profiles/web/node_modules
done

# 脚本必须放在能解析到 js-yaml 的目录（/tmp 下会 ERR_MODULE_NOT_FOUND）
cp /opt/dsh/repair-profile.mjs.rc2-orig /root/dsh-alpha/_chk-bad.mjs
cp /root/dsh-alpha/repair-profile.mjs   /root/dsh-alpha/_chk-good.mjs

# ── A: 缺陷版 → 复现剔除 ──
DSH_HOME=/tmp/sbx-a DSH_INSTALL_DIR=/root/dsh-alpha \
  node /root/dsh-alpha/_chk-bad.mjs 2>&1 | grep -E 'drop|pruned'
# 实测输出（已验证）：
#   [repair-profile] drop dep @local/dsh-mcp-demo
#   [repair-profile] drop dep @local/dsh-tier3
#   [repair-profile] drop bundles @local/dsh-tier3,@local/dsh-mcp-demo

# ── B: 修复版 → 不剔除 ──
DSH_HOME=/tmp/sbx-b DSH_INSTALL_DIR=/root/dsh-alpha \
  node /root/dsh-alpha/_chk-good.mjs 2>&1 | grep -E 'drop|pruned'
# 实测输出（已验证）：无输出

# ── 清理 ──
rm -rf /tmp/sbx-a /tmp/sbx-b /root/dsh-alpha/_chk-bad.mjs /root/dsh-alpha/_chk-good.mjs
```

**A/B 对照已实测确认**：同一沙箱、同一输入，缺陷版删 3 条、修复版删 0 条。
这正是判断修复是否生效的最直接方法。

> **另一个坑**：`node xxx.mjs.rc2-orig` 会报 `ERR_UNKNOWN_FILE_EXTENSION`——
> Node 按扩展名判定 ESM，非 `.mjs` 后缀不加载。复现前必须先 `cp` 成 `.mjs`。
> （初次尝试时我在此处踩空，得到一个"看起来没复现"的假结论。）

**最终判据**：浏览器打开 3080 → 设置 → 插件，确认
`skill-office` / `browser-use` / `playwright-browser` / `computer-use` / `demo-mcp` / `env-badge`
六行均为启用且已激活；**重启 App 后仍然如此**（这是修复是否真正生效的关键——缺陷的特征就是重启即丢）。

---

## 九、附件与备份

| 文件 | 说明 |
|---|---|
| `/root/dsh-alpha/repair-profile.mjs` | 修复版（363 行，md5 `0c03b3cfa8f2`；注：已被启动期 `repair-fix` 叠过一层农场守卫） |
| `/opt/dsh/repair-profile.mjs.rc2-orig` | **缺陷版原件**（234 行，md5 `6392b2bef9e0`，供 A/B 复现对照） |
| `/root/dsh-alpha/node_modules/@deepseek-ai/dsh-app-boot/lib/index.js` | 对照用：alpha 版 `loadLayeredEnv` **未打** `uv_cwd` 兜底补丁 |
| `/root/android/xiangmu/dsh-android/build-rootfs.sh.bak-20260922-165632` | 改动前备份 |
| `/root/dsh-cleanup-20260922-164449/` | 变更前 profile 状态快照 |

---

## 附：本次一并修复的相关项

排查中发现另外两处与"升级后回落"相关的状态不同步，已一并处理：

1. **`profile/node_modules/@dsh-android/dsh-client-ui-responsive` 软链**
   仍指向 `/opt/dsh`（rc.2 安装）。已改指 `/root/dsh-alpha`——
   两份内容 `diff -rq` 完全一致（均 `0.3.3`），故为等价替换。
   这是 rc.2 在运行时**最后一个活引用**：不换向就删不掉 `/opt/dsh`。

2. **`/usr/local/bin/dsh` 包装脚本**
   仍 `exec /opt/dsh/.../bin.js`，导致 `dsh --version` 报 `0.1.5-rc.2`（与实际运行的
   `0.1.6-alpha.2` 不符，会误导排查）。已改指 `/root/dsh-alpha`，
   现输出 `0.1.6-alpha.2`。

> ⚠️ **两处更正**（排查中我先判断错、后核实修正，一并记录以免误导）：
>
> **更正一**：我曾判断"rootfs 重提取会覆盖 `/root/dsh-alpha`"，**该结论有误**。
> 复核 `TarGzExtractor` + tarball 清单后确认：它是**覆盖式解压**（不解压前清空 rootfs），
> 且 `rootfs.tar.gz` **不含** `./root/dsh-alpha`（0 条目），故重提取**不会**影响它。
> 真正会被重提取覆盖的是 `./opt/dsh/*` 与
> `./root/.dsh/profiles/web/node_modules/@dsh-android/`（实体目录，会替换掉软链）。
> **但要注意**：全新安装（而非重提取）时 `/root/dsh-alpha` 并不存在，
> 若此时 `/opt/dsh` 已被移除且 `dsh-path.txt` 残留指向它，**启动会失败**——
> 这正是第六节推荐「替换」而非「删除」的原因。
>
> **更正二**：我曾写"三份副本已同步为 md5 `61faf816…`"，**该结论已过期**。
> 启动期的 `repair-fix`（`upgrade.mjs`）随后又给两份 `.mjs` 打了农场守卫补丁，
> 现在三份**再次漂移**（详情见 5.1）。这类断言请不要依赖，**每次动手前重新 diff**。

---

## 附二：本次写作遇到的一个环境问题（供参考）

给本文档落盘时，`/root/android/xiangmu/` 下的写入**首次失败**：

```
ENOSYS: function not implemented, link '.../xxx.md.tmp' -> '.../xxx.md'
```

原因：`/root/android` 是 `/storage/emulated/0` 的绑定挂载（FUSE/sdcardfs），
**不支持 `link()`**，而 agent 的文件写入走的是"临时文件 + 原子 link"策略。

这与既有报告中的 **缺陷 3（`link()` 失败并吞掉源文件）** 是同一类环境限制。
本次通过"先写 `/root` 再 `cp`"绕过，**未造成数据丢失**；
但若壳内有任何依赖原子 rename 的写入路径，需注意该挂载点不支持。
