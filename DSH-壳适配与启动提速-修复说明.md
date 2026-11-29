# DSH 壳适配与启动提速 · 修复说明

**日期**：2026-11-06
**范围**：`dsh-android`（APK 壳）＋ `assets/inject.js` ＋ `assets/repair-profile.mjs`
**引擎**：0.2.1-rc.5 → **0.2.2-rc.1**（`ROOTFS_VERSION` 30 → 31）

---

## 1. 现象

用户真机反馈两件事：

1. **壳适配在新版上出问题**：插件市场一行两个图标、顶栏两个开合按钮，侧边栏抽屉和设置页也不对。
2. **启动引擎偏慢**：从点开 App 到能对话要等十几秒。

上一轮的处置是「回滚到 0.2.1-rc.5」，并删掉了为 rc.1 临时加的布局补丁。本次改为正面修：**用结构无关的判据做适配**，同时把启动链路上几处白等的开销去掉。

---

## 2. 根因（实测，不是推测）

### 2.1 新版把抽屉做进了上游

对比两份 `dsh-client-ui-layout/lib/client.js`：

| 版本 | `data-sidebar-drawer` 出现次数 |
|---|---|
| 0.2.1-rc.5（`assets/rootfs.tar.gz` 内） | **0** |
| 0.2.2-rc.1（`/opt/dsh` 内） | **19** |

rc.1 的 `[data-sidebar-drawer]` 自带：`position:absolute` 的侧栏、`z-index:70` 的遮罩 `drawerMask`、以及抽屉内/顶栏两套开合按钮。

而壳侧适配插件 `@dsh-android/dsh-client-ui-responsive@0.3.3` 仍在自绘抽屉：往 `conversation.header.leading` 注入 `[data-dsh-sidebar-toggle]`，并自绘 `[data-dsh-mobile-mask]`。两套并存的结果，在真机 412×960 视口下逐条量到：

```
收起态：上游 [Open sidebar] @x=12  +  插件 [Open navigation] @x=20   → 并排两个汉堡
展开态：上游 [Open sidebar] @x=12  +  插件 [Close navigation] @x=20
        + 抽屉内 [Open sidebar] @x=244                              → 三个开合入口
遮罩：  上游 drawerMask z=70 rgba(0,0,0,.24)
        + 插件 mask      z=25 rgba(0,0,0,.45)                        → 双层压暗
```

### 2.2 插件市场双图标

rc.1 把侧栏行的 DOM 改深（`button > span.panelGlyph > div > svg`）。dshmarket 写的是

```css
[data-dsh-market-nav-icon] > svg { display:none }
```

直接子选择器在新结构下匹配不到 → 上游图标没被藏住，再叠加 dshmarket 自己的 `::before`，一行两个图标。

### 2.3 设置页

适配插件里有一条

```css
html[data-dsh-settings-open] [data-dsh-frame] > [class*='sidebarCol'] { transform: none }
```

它本意是「设置面板渲染在抽屉子树里，别把祖先位移走」——那是 0.2.1 的布局。rc.1 的抽屉由上游按 `data-sidebar-collapsed` 控制，收起时还叠了 `visibility:hidden`；这条规则会把已收起的抽屉强行拉回屏幕，压在设置面板上。

### 2.4 启动耗时分布

真机日志 `21:30:01.785 launch` → `21:30:14.973 dsh web:`，共 **13.2 s**：

| 阶段 | 耗时 | 说明 |
|---|---|---|
| 复用探测（失败快退） | 0.1 s | 端口拒绝，正常 |
| su + mount + **固定 `sleep 1`** | 1.5 s | 冷启动时 `pkill` 通常一个都没杀到，这 1 秒纯属白等 |
| repair-profile | 0.3 s | pnpm 28ms + 解析；其中 `cordis.patch.yml` 每次都报 YAML 错 |
| **node 加载引擎 + 插件** | **6.9 s** | 13.2s 里的大头 |
| 插件初始化 → 监听 3080 | 3.9 s | 含 magicrew / cline 拉模型目录失败回退 |

另有一个每轮启动都出现的缺陷：`cordis.patch.yml parse failed: unknown tag !<tag:yaml.org,2002:js>`。js-yaml 默认 schema 不认 `!!js`，整份解析直接抛；后果不只是刷日志——repair-profile 的「补齐内置插件条目」那一步也整段跳过。

---

## 3. 改动

### 3.1 `assets/inject.js`（壳注入层，不改上游包、不改插件包）

新增两段：

1. **原生抽屉探测**
   - `syncNativeDrawer()`：`document.querySelector('[data-sidebar-drawer]')` 存在与否 → 在 `<html>` 上打 `data-dsh-native-drawer`。
   - MutationObserver 监听 `data-sidebar-drawer` / `data-sidebar-collapsed`，frame 是后挂的也能跟上。
   - 命中时三条 CSS：
     - `[data-dsh-sidebar-toggle]{display:none}` —— 上游自带开/合两套入口，壳侧按钮整只让位；
     - `[data-dsh-mobile-mask]{display:none}` —— 去掉重复遮罩；
     - `[data-dsh-settings-dialog]{z-index:95}` —— 设置弹窗压在上游抽屉(71)/遮罩(70)之上；
     - 再加一条「设置打开 + 抽屉收起」时把抽屉压回 `translateX(-100%)`，抵掉插件那条强行 `transform:none`。
   - **rc.5 及更早不会命中任何一条**（属性不存在），行为与改动前完全一致。

2. **插件市场图标去重**
   - 不猜 DOM 深度：遍历 `[data-dsh-market-nav-icon]`，用 `getComputedStyle(el,'::before').content` 判断该容器是否已有 `::before` 图标；有才把里面的 `svg` 隐藏。
   - 观察 + 1.5s/4s 两次延迟重试（插件样式表晚到时也能生效），命中过的节点打 `data-dsh-icon-fixed` 跳过。

### 3.2 `java/ai/deepseek/dsh/DshService.java`

- 引擎环境加 `NODE_COMPILE_CACHE=<dshDir>/.node-compile-cache`：node 22.8+ 的 V8 编译缓存，二次启动直接复用字节码，针对的就是 6.9s 那段。
- `dsh-root.sh` 的 `pkill …; sleep 1` 改成 `if pkill …; then sleep 1; fi`：只有真杀掉上一任引擎才等端口，冷启动省 1 秒。模式同时改成 `dsh/lib/bin[.]js`，避免 `pkill -f` 匹配到自己。

### 3.3 `assets/repair-profile.mjs`

- 注册 `tag:yaml.org,2002:js` 自定义标量类型，统一走 `loadYaml()`：`!!js` 能正常解析（只读结构，不求执行），「补齐内置插件条目」恢复工作。
- （`pnpm install` 保持原条件调用：实测命中时只要 28ms，不值得再加锁文件哈希。）

### 3.4 引擎升级

- `build-rootfs.sh`：`DSH_VER` 0.2.1-rc.5 → **0.2.2-rc.1**
- `DshService.java`：`ROOTFS_VERSION` **30 → 31**
- `assets/rootfs.tar.gz`：`/opt/dsh` 换成 0.2.2-rc.1 的 node_modules，保留 `@dsh-android/dsh-runtime-cache-route` 与 `dsh-client-ui-responsive`，重新打 `patch-ui-responsive` / `patch-plugin-peerdeps` / `dsh-app-boot cwd 兜底` 三个构建期补丁。

---

## 4. 验证

### 4.1 浏览器实测（真实 0.2.2-rc.1 + 真实插件，412×960）

用升级后的 rootfs 起了一个独立实例（`DSH_HOME=/tmp/testhome/.dsh`，端口 3097），把 `assets/inject.js` 注入页面后量：

| 项 | 注入前 | 注入后 |
|---|---|---|
| `data-sidebar-drawer` | 1 | 1 |
| 壳侧 `[data-dsh-sidebar-toggle]` 可见 | ✅ 可见（x=20，与上游 x=12 并排） | ❌ `display:none` |
| 插件遮罩 `[data-dsh-mobile-mask]` | ✅ 可见（z=25） | ❌ `display:none` |
| 收起态 / 展开态 | 2 个 / 3 个开合入口 | 1 个 / 1 个（上游） |

截图：`/tmp/rc1-after.png`（只剩上游那一个汉堡）。

### 4.2 rc.5 无回归

同一份脚本注入到 0.2.1-rc.5 页面：

- `data-dsh-native-drawer` 未设置（判据为假）
- 壳侧按钮 `flex`、遮罩 `block`，与改动前一致
- 无 JS 异常，`dsh-noscale` / `dsh-hide-upstream-export` 等原有样式照常注入

### 4.3 引擎冒烟

- 新 rootfs 内 `node bin.js --version` → `0.2.2-rc.1`
- 用打包 profile 起 `dsh web` → 正常监听，日志无 `disabling profile plugin … incompatible`

### 4.4 启动耗时

**已确定**：`dsh-root.sh` 里无条件的 `sleep 1` 被去掉，冷启动少 1.0 s（真机日志实测该项占 1.0 s）。

**编译缓存的实测情况（如实记录）**：在构建容器（proot，I/O 受限）里用最终 rootfs 起引擎计时：

| 配置 | 到 `dsh web:` 的耗时 |
|---|---|
| 无 `NODE_COMPILE_CACHE` | 23.5 s / 20.8 s |
| 首次（生成缓存） | 21.7 s |
| 缓存已热 | 23.1 s / 20.5 s |
| 空 profile（只剩引擎核心） | 20.6 s / 20.5 s |

结论：**这个环境里测不出编译缓存的收益**，因为 20 s 里绝大部分是 proot 的文件系统拦截开销，不是 V8 编译；空 profile 与带插件几乎一样快（20.5 vs 21.8 s），也印证了这点。缓存确实生效（生成了 4,939 个文件 / 30 MB），在 chroot 真机上应有收益，但**具体数值必须装到设备上量**。

真机验收方法：

```bash
# 冷启动三次，取 launch → dsh web: 的时间差
grep -E "========== launch|dsh web: http" /sdcard/dsh-android/dsh-log.txt | tail -8
```

目标：13.2 s → **10 s 以内**。若编译缓存无收益，下一步的候选是给 magicrew / cline 的模型目录请求加超时（真机日志里这两步占约 2 s）。

---

### 4.5 产物

| 文件 | 大小 | sha256 |
|---|---|---|
| `assets/rootfs.tar.gz` | 429,925,383 B | `027a5e56ce1c761c8e7f6201dc82cd4a3a763e8a269293e0eeb4993509a23d23` |
| `out/dsh.apk` = `/sdcard/dsh-android/dsh.apk` | 430,511,641 B | `c9fbd79b72c74793048731b7bed898bcd686d227a24c66a0ff176fcfa9740b94` |

> 体积从 338 MB 涨到 431 MB（+27%）：0.2.2-rc.1 的依赖比 rc.5 多（node_modules 831 MB / 81,081 条目，rc.5 是 74,037 条目）。

## 5. 回退

- 壳层适配是纯注入层：`inject.js` 里删掉 `data-dsh-native-drawer` 那一段即回到原行为，不涉及上游包。
- 引擎回退：`DSH_VER` 改回 `0.2.1-rc.5`、`ROOTFS_VERSION` 改回 `30`，重新 `build-rootfs.sh` + `build.sh`。

## 6. 已知未覆盖

- magicrew / cline 启动时拉模型目录失败会多耗约 2 s（第三方插件行为，本轮未动；如需再压，可在插件侧加超时与结果缓存）。
- dshmarket 的双图标只在装了这个插件时出现，本轮用「有 `::before` 才藏 svg」兜底；若它的 DOM 再变，判据仍然成立。

---

## 7. 装机后崩溃：凭据文件权限（2026-11-06 10:20 真机）

### 现象

装上第一版后引擎起不来，日志：

```
dsh: startup failed: 1 required plugin did not activate
Failed plugins (1):
  credentials
    Package: @deepseek-ai/dsh-credentials-local
    Error: credentials-local: /root/.dsh/.credentials.yaml is readable beyond its owner (mode 666);
           run "chmod 600 /root/.dsh/.credentials.yaml" before starting again
```

### 根因

0.2.2-rc.1 的 `credentials-local` 新增了 `assertOwnerOnly()`：凭据文件的 group/other 位只要非 0 就拒绝启动。

而壳的 `TarGzExtractor.applyMode()` 是这么写的：

```java
f.setReadable(readable, false);   // 第二个参数是 ownerOnly
f.setWritable(writable, false);
```

`ownerOnly=false` 的意思是「不止属主」——于是 tar 里明明是 `-rw-------` 的 `.credentials.yaml`，解到设备上变成 `-rw-rw-rw-`（666）。rc.5 没有这个校验，所以这个问题一直潜伏着，升到 rc.1 才爆。

复现与验证（构建容器内，用同一份 rootfs 与 profile）：

| 文件权限 | 结果 |
|---|---|
| 666 | `startup failed: … mode 666`（与真机一致） |
| 600 | `dsh web: http://127.0.0.1:…` 正常监听 |

### 修法

1. `dsh-engine.sh` 开头加 `umask 077`：引擎自己新建的敏感文件一律 600。
2. `dsh-root.sh` / `dsh-proot.sh` 在拉起引擎前：
   ```sh
   chmod 600 "$ROOTFS/root/.dsh/.credentials.yaml"
   chmod 700 "$ROOTFS/root/.dsh"
   ```
   解包器写成 666 的那个文件，启动前收紧。
3. 只改了 Java 侧，`rootfs` 与 `ROOTFS_VERSION` 不变（仍是 31），**这次覆盖安装不会重新解压 1.5GB**。

### 另一处（非致命）

```
dsh: skipping profile bundle "@deepseek-ai/dsh-subagent-codex@0.2.1-rc.5": incompatible with dsh 0.2.2-rc.1
dsh: skipping profile bundle "@deepseek-ai/dsh-subagent-claude-code@0.2.1-rc.5": incompatible
```

这两个是用户自己装的 profile 插件，peerDeps 把 dsh 钉在 0.2.1-rc.5，被引擎跳过（只告警，不阻断启动）。要恢复得给它们放宽 peerDeps 或重装适配 rc.1 的版本——本轮未动。
