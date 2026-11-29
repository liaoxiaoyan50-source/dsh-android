# DSH Android 壳 — 插件生态审查与修复说明

**日期**：2026-11-06
**范围**：`dsh-android`（`assets/repair-profile.mjs`、`DshService.java`、rootfs／APK）、`deepseek-harness-codearts/cordis.patch.yml`
**运行时**：dsh **0.2.2-rc.1**（npm 最新）
**`ROOTFS_VERSION`**：33 → **34**

---

## 一、结论先说

用户报的两件事都成立，且都不是「插件作者的锅」：

| 现象 | 真实根因 |
|---|---|
| 「dsh-providers-hub 版本没更新吧」 | 共享存储里的旧 pin 每次启动把版本**按回去**。11-05 21:28、11-06 12:03、11-06 16:18 三次实测：2.16/2.15/2.17 → **2.11.261031** |
| 「有些插件装上用都用不了，比如 skillhub」 | ① skillhub 调用了 DSH 0.1.7 就已移除的 `ctx.settings.register()`；② 壳的兼容门禁是「改写 peerDeps 骗过去」，新装的第三方插件会被引擎**静默跳过**；③ `repair-profile` 的 `prune()` 会删行并整文件 `yaml.dump`，注释与配置一起没 |

本轮把这三条链子都从机制上掐掉了。

另外，**装机后的端到端测试又抓到第四个问题**（见 5.6）：`repair-profile` 的 `prune()` 会把
`llm-pi-ai` 里的**模型定义**当成失效插件行删掉 —— 只要哪天有一行插件解析不到，用户的模型
列表就会被静默吃掉。这条已修，并且是「装上用不了」的另一半真相。

## 二、版本现状（实测，2026-11-06）

| 包 | 装机 | npm 最新 | 判断 |
|---|---|---|---|
| `@deepseek-ai/dsh` | 0.2.2-rc.1 | 0.2.2-rc.1 | 最新 |
| `dsh-providers-hub` | 2.17.261106 | 2.17.261106（当天 06:36 发布） | 最新 |
| `dsh-mobile` | 0.8.3 | 0.8.3 | 最新 |
| `@cocofhu/skillhub` | 0.2.16 | 0.2.16（8-24 后停更） | 最新，但有**真实 API 断点** |
| `@dsh-android/dsh-client-ui-responsive` | 0.3.3（disabled） | GitHub 10-28 | 不适配 0.2.2，仍随包打包（~4MB） |
| `@deepseek-ai/dsh-subagent-codex` | 0.2.2-rc.1 | 0.2.2-rc.1 | 已由 pin-align 对齐 |
| `dsh-codearts-auth` | 未安装 | 本地源码 | entry id 曾被 providers-hub 占用 |

## 三、根因与取证

### 3.1 「版本没更新」= plugins.txt 单向覆盖

`/storage/emulated/0/dsh-android/plugins.txt` 是手写安装请求，App 每次启动拷到 rootfs 的
`/tmp/plugins.txt`；`repair-profile.mjs` 0.6 段原先**无条件**写进 `pkg.dependencies` 再
`pnpm install`。请求文件里躺着 `dsh-providers-hub=2.11.261031`，于是界面里升好的版本
每次重启被打回。日志实证（`dsh-log.txt`）：

```
12:03  - dsh-providers-hub 2.15.261104   + dsh-providers-hub 2.11.261031
21:28  - dsh-providers-hub 2.16.261105   + dsh-providers-hub 2.11.261031
16:18  - dsh-providers-hub 2.17.261106   + dsh-providers-hub 2.11.261031
```

### 3.2 skillhub 用不了的真正原因

- 0.2.2-rc.1 的 `@deepseek-ai/dsh-settings` 只导出 `SettingsForms`（`class extends Service`），**没有 `register()`**；
- skillhub `lib/host.js:239` 裸调用 `settings.register('skillhub', Config, { base: config })`；
- 同生态的 `dsh-providers-hub`（`lib/settings-compat.js`）、`dsh-mcp-connector`、`dshmarket` **都写了守卫**，只有 skillhub 没有 —— 说明这是插件侧没跟上契约，不是壳的问题。

后果：设置页永不出现（技能搜索/安装工具本身仍可用）。

### 3.3 「装上用不了」的通用机制：静默跳过

引擎用 `semver.satisfies(runtimeVersion, range, { includePrerelease: true })` 校验
`engines.dsh` / `peerDependencies`，不满足就**整包跳过**，只留一行
`dsh: skipping profile bundle "…": incompatible`。壳过去的对策是
`tools/patch-plugin-peerdeps.py` 把 peer 改写成范围、`pin-align` 只覆盖 3 个官方包
—— 只有「已知的」插件被救回来，用户新装的第三方插件照样静默消失。

### 3.4 `prune()` 会连注释一起抹掉

`repair-profile` 在 2.5 之前跑 `prune()`：任何 `name` 解析不到的行被删，然后
`yaml.dump` **整个文件**回写 —— 与 2.5「绝不整文件覆盖、用户内容一字不改」自相矛盾。
`cordis.patch.yml` 是**用户数据**（插件管理器把每个插件配置都追加在里面）。

### 3.5 entry id 冲突：`codearts-auth`

`dsh-providers-hub` 的 `cordis.patch.yml` 把 `- id: codearts-auth` 当稳定锚点（它是从
codearts 插件分叉出去的，包内注释有说明）。工作区的 `dsh-codearts-auth` 用的也是这个 id
→ 后合成的那层赢，另一个等于没装，且**引擎不报错**。历史上 codearts 还因为等
`credentials` 服务把整棵树拖成 `startup failed`（10:20 那次）。

## 四、改动清单

| 文件 | 改动 |
|---|---|
| `assets/repair-profile.mjs` | ① **0.6 段重写**：请求只进不退（`planInstall()`：已装==请求/满足范围 → 不动；已装>请求 → `skip-downgrade` 并留审计；未装或可升级才写 + `pnpm install`）；无变更时**不跑** pnpm install；<br>② **新增 2.8 插件体检**：直接 `import` `@deepseek-ai/dsh-app-boot` 的 `evaluatePluginCompatibility()`（与引擎同一份判据），遍历 bundles / deps / patch 行，输出 `plugin-health.txt` + 一行摘要；<br>③ **`prune()` 重写**（真机端到端测试现场抓到两个真 bug，见 5.6）：<br>　· 先 `structuredClone` 再剪，修掉「原地改写导致变更判定失真」；<br>　· 只在**不在 `config` 子树**的对象上把 `name` 当包名，避免把 `llm-pi-ai` 的模型定义当插件行删掉；<br>　· 删改走**文本级删行**（只摘失效行 + 空掉的 `- insert:`），保留注释/`!!js` 排版，动手前留 `.bak-prune-<ts>`，写前自证可解析且 id 集合正确 |
| `java/.../DshService.java` | `ROOTFS_VERSION` 33 → 34 → **35**（34 是首版，端到端测出 prune 缺陷后重修并升 35） |
| `deepseek-harness-codearts/cordis.patch.yml` | entry id `codearts-auth` → **`dsh-codearts-auth`**（避开 providers-hub 的锚点） |
| `install-codearts-plugin.sh` | 校验提示同步改为新 id |
| `assets/rootfs.tar.gz` | 重新生成（272 MB） |
| `out/dsh.apk` / `dsh-android/dsh.apk` | 重新构建并发布 |
| `/storage/emulated/0/dsh-android/upgrade.mjs` | 一次性钩子：给 skillhub `host.js` 打契约守卫（已执行，重启生效） |

## 五、验证

### 5.1 逻辑单测（`planInstall`）

```
2.11.261031 vs 已装 2.17.261106 -> downgrade（拒绝）
2.17.261106 vs 已装 2.17.261106 -> satisfied
2.18.0      vs 已装 2.17.261106 -> install（升级）
^0.2.16     vs 已装 0.2.16      -> satisfied
^0.2.17     vs 已装 0.2.16      -> install
0.2.1-rc.5  vs 已装 0.2.2-rc.1  -> downgrade（拒绝）
9/9 通过
```

### 5.2 prune（文本级 + 只认插件行）

样例含头部注释、`!!js` 标签、嵌套 `insert`：只删失效行，注释与排版原样保留；
`insert` 子项被清空时整块摘掉；输出可被 `loadYaml` 解析且被删 id 不再出现。
真机复测见 5.6（这条是在真机上才发现原实现会误删模型定义的）。

### 5.3 repair-profile 沙箱整体冒烟（`DSH_HOME=/tmp/fakehome`）

```
exit=0
[repair-profile] plugins.txt plan: dsh-providers-hub: satisfied (same-version)
[repair-profile] plugins.txt: nothing to install (no downgrade applied)
[repair-profile] patch-seed cordis.patch.yml
[repair-profile] plugin health: pass=2 skip=0 disabled=1 missing=0 -> …/plugin-health.txt
```

### 5.4 真实 profile 的体检结果（当前设备状态）

```
# 运行时 dsh 0.2.2-rc.1   通过 21 / 会被跳过 0 / 已禁用 1 / 未安装 0
[DISABLED] @dsh-android/dsh-client-ui-responsive@0.3.3
```

`会被跳过 0` 说明 pin-align 已生效（此前 codex / claude-code 每轮被跳过 14 次）。

### 5.5 真机端到端（2026-11-06 17:25，用户已装 34 版后实测）

启动链路（App 日志）：

```
17:25:23.231  ========== launch Fri Nov 06 17:25:23 ==========
17:25:24.492  [root] killPersistedEngine pid=28137 -> killed-28137
17:25:24.492  EXTRACTING - 正在解压运行环境…
17:25:49.642  rootfs extracted (version 34)      ← 新版 rootfs 生效
17:25:50.163  [upgrade] running /tmp/upgrade.mjs
17:25:50.324  [skillhub-guard] already patched: …/skillhub/lib/host.js
17:25:51.967  [repair-profile] plugins.txt plan: dsh-providers-hub: satisfied (same-version)
17:25:51.967  [repair-profile] plugins.txt: nothing to install (no downgrade applied)
17:25:51.968  [repair-profile] plugin health: pass=21 skip=0 disabled=1 missing=0
17:25:58.875  dsh web: http://127.0.0.1:3080/?token=…
```

| 检查项 | 结果 |
|---|---|
| 本次启动的 `skipping profile bundle` / `did not activate` / `TypeError` | **0 条**（整段 74 行日志） |
| `plugin-health.txt` | 通过 21 / 会被跳过 0 / 已禁用 1 / 未安装 0，来自本次启动 09:25:51 |
| `dsh-providers-hub` 版本 | `package.json` 与已装包**都是 2.17.261106** |
| skillhub 守卫在 pnpm install 之后是否还在 | 在（`settings-register-guard` 计数 1） |
| skillhub 真实功能 | `skillhub_search` 返回卡片；`GET /skillhub?q=pdf` → `200 {"ok":true,…"items":[…]}` |
| providers-hub 真实功能 | `refresh-journal.jsonl` 每 ~20 分钟一条（09:25 仍在跑）；`auto-checkin.json` 09:30 有本轮结果 |
| dsh-mobile | 本次启动 `logging initialized`，任务事件正常；WebView 侧 `inject 14124 bytes`、`native-drawer=true` |
| runtime-cache 路由 | `GET /api/android/runtime-cache/scan` → `200 {"ok":true,…}` |
| 只读文件 API | `GET /api/file?path=/opt/dsh/package.json` → 200 |
| 会话 RPC | `session/list` → `{"ok":true,"value":{"items":[…]}}`（本对话即其中 running 的那条） |
| 引擎侧启动耗时 | 16:18 **11.8s** → 16:21 **10.5s** → 17:25 **8.4s**（少一次冗余 pnpm install + 编译缓存热） |

降级防护（把旧 pin 写回 `plugins.txt` 后用**设备上的真脚本**跑）：

```
[repair-profile] plugins.txt plan: dsh-providers-hub: downgrade (installed 2.17.261106 > request 2.11.261031)
[repair-profile] skip-downgrade dsh-providers-hub (installed 2.17.261106 > request 2.11.261031)
[repair-profile] plugins.txt: nothing to install (no downgrade applied)
结果：package.json 2.17.261106 / installed 2.17.261106（未被降级）   ← 测试后已还原 plugins.txt
```

skillhub 守卫自愈（先把 `host.js` 还原成未打补丁的版本，再跑真脚本）：

```
还原后 guard 计数: 0
[repair-profile] patch skillhub settings-register-guard
重跑后 guard 计数: 1   /   node --check 语法 OK
```

### 5.6 端到端测试现场发现的**新缺陷**（已修，这是本轮最重要的收获）

给 `cordis.patch.yml` 塞一行不存在的插件做「剔除」测试时，`prune()` 把
`llm-pi-ai.config.providers.code.models[]` 里的 **5 个模型定义一起删了**
（`cn:kimi-k3.1-pro` / `cn:deepseek-v4.1-flash` / `cn:glm-5.3` / `cn:glm-5.3-flash` /
`global:deepseek-v4.1-flash`）。两个独立原因：

1. **原地改写使变更判定失真**：`prune()` 直接改传入对象，`orig` 与 `pruned` 是同一份数据
   → `JSON.stringify` 对比恒等 → 平时静默；但一旦**顶层行**少了，判定又突然为真，把这次
   累积的所有「不可解析 name」一起删掉。（`gone` 里一直有那 5 个模型 id，只是没触发动作。）
2. **递归进 `config` 找 `name`**：模型条目同样有 `id` + `name`（`name: Kimi-K3.1-Pro`），
   按「包名解析不到」被判失效行。

危害等级：**用户配置被吃**（模型列表消失，日志只有一行 `drop row-in`）。已修：

- `prune(structuredClone(orig), gone)` —— 判定只看真实差异；
- 新增 `inConfig` 标记，**`config` 子树里的 `name` 一律不当包名**；
- 修后在真机复测：只删测试行，5 个模型定义与 14 行注释全部保留，`.bak-prune-*` 备份正常，
  幂等复跑零改动；随后已把文件还原到测试前状态（与 09:23 备份逐字节一致）。

> 这条也解释了「插件装上用不了」的另一半：只要哪天有一行插件解析不到，
> 旧的 `prune()` 就会顺手把模型/配置删掉，而用户完全看不出发生了什么。

## 六、交付

| 项 | 值 |
|---|---|
| `ROOTFS_VERSION` | **35**（34 为端到端测试前版本，见 5.7） |
| `assets/rootfs.tar.gz` | 285,459,676 B / `5572de45…325ce`，条目 58,624，tar stderr 0 |
| `assets/repair-profile.mjs` | 50,534 B / `5fdf6b8f…27b79`（rootfs 内与工作区逐字节一致） |
| `out/dsh.apk` = `dsh-android/dsh.apk` | 286,049,817 B / `4c6d4af4…17a33`，逐字节一致 |
| 签名 | `8d2ccc39…c4fa`（同一张，可覆盖安装） |
| 已在你手机上生效的部分 | `/opt/dsh/repair-profile.mjs` 已换成修复版（本轮无需重装即可生效） |

## 七、仍在 / 待你决定

1. **skillhub 设置页只是止血**：守卫让 TypeError 归零，但设置页仍然不出现。要真正恢复，得把它
   的配置迁到 profile 条目 `config:`（`- id: skillhub` + `config:`）并改插件读取方式 —— 另一轮工作量。
2. **35 版 APK 要不要再装一次**：当前手机上的 34 + 已替换的 `/opt/dsh/repair-profile.mjs` 行为
   已经等于 35；35 的 APK 是为了让**产物本身**正确（重装/换机时不会再带上误删模型的 `prune`）。
3. **`ui-responsive` 仍随 rootfs 打包**（disabled，~4MB）。确认长期不用后可整段移除：
   `build-rootfs.sh` 的 `UI_URL` 下载段、两条 `@dsh-android` 拷贝、`inject.js` 里针对它的
   `[data-dsh-sidebar-toggle]` / `[data-dsh-mobile-mask]` 隐藏规则。
4. **兼容门禁的替代方案**：本轮没动 `patch-plugin-peerdeps.py`。更可审计的做法是用官方
   `dsh plugin allow-version` 精确豁免（可撤销、有记录），建议下一轮评估。
5. **`codearts-auth` 改名**：若某台设备已装 codearts 插件并引用旧 id，需把 `cordis.patch.yml`
   里那行改成 `dsh-codearts-auth`（当前设备未安装，无影响）。
6. **minimax 账号凭据失效**（`refresh_token 已失效，请重新登录`，每 20 分钟一条）—— 属账号问题，
   不是插件缺陷，需要你在 Jet Hub 里重新登录一次。
7. 未做 git commit（遵守 AGENTS.md，需你明确要求）。
