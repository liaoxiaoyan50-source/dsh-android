# DSH Android 壳 — 第十四轮：移动适配切换到社区 dsh-mobile

日期：2026-11-06
起因：rootfs 升到 dsh **0.2.2-rc.1** 后，移动端侧栏排版错乱（用户截图报障）。

---

## 一、根因：旧移动适配插件与新 DOM 脱节

原先用的 `@dsh-android/dsh-client-ui-responsive`（来自 kelai141/dsh-mobile-apk v0.14.10）
**只适配到 dsh 0.2.1**；上游最后一次发版是 10-28，未跟进 0.2.2。

### 取证过程（真机，非猜测）

App 侧没有浏览器可用，于是往插件里注入只读诊断，把真实 DOM 与几何写进 App 日志：

| 采样 | 结果 |
|---|---|
| 运行环境 | `vw=360 vh=752 dpr=3`，抽屉 `sidebarCol` 宽 **280px** |
| 侧栏列表 | `nav.panelList` — `flex column`、`gap=2px`、**8 个子项**、总高 302px |
| 行结构 | `button.panelRow` — `w=264 h=36`、`flex row`、`gap=6px`、`padding 7px 9px`、`align-items=center` |
| 行内几何 | `panelGlyph` 在 **12–28px**、`panelTitle` 在 **34–83px** —— 图标紧贴文字，**完全正常** |

而截图实测（PIL 逐列扫亮度，÷3 换算 CSS px）：

| 元素 | 截图实测 | 应然值（DOM） |
|---|---|---|
| 文字 "Jet Hub" | 47.3–101.7 | 34–91 |
| 图标（固定第二列） | **143.3–155.7** | 12–28 |
| 行距 | ~56.7（≈170 device px） | 38（36+gap2） |

**结论**：DOM 与交付验收的布局对不上 —— 图标被固定摆到行中约 53% 处、行距翻倍，
说明该插件的移动样式针对旧版 DOM 写死，在 0.2.2 上失效。
（另经实测：本地上游产物与安装版仅差 20 行，且差异只涉及「浏览器卡片注册」，
不影响布局，故非本地补丁引入。）

---

## 二、替代方案选型（社区）

| 插件 | 版本 | 最后更新 | 适配 dsh 0.2.2-rc.1 |
|---|---|---|---|
| **`dsh-mobile`**（saya-ch/dsh-mobile） | **0.8.3** | **2026-11-05** | ✅ README 明写「0.8.3 适配 DSH 0.2.2-rc.1」 |
| `dsh-client-ui-mobile` | 0.1.9 | 2026-08-18 | ❌ 三个月未更新 |

选 **`dsh-mobile`**：标准 DSH bundle（`dsh.bundle.patch` + `client.inject`），
自带整套触屏布局（会话抽屉 / 工具详情 / 设置 / 提问卡片 / 输入栏，侧栏还记住滚动位置），
宿主依赖用 `*` 不卡版本，作者活跃。

其自带 patch 只新增自己的 `mobile-access` 页面（`initiallyEnabled: false`、
listen 127.0.0.1:3443、`tls.mode: disabled`），**不会自动开服务、不改宿主源码**。

> 注：它主要面向「手机连电脑」，而我们这套是 DSH 跑在手机里直接 WebView 显示，
> 所以**只取移动布局**，远程通道（Tailscale/cloudflared/FRP/配对）保持关闭。

---

## 三、线上验证（已通过）

先在实时 profile 里装 0.8.3 并把旧插件 `disabled`，用户重启后确认：
**移动端布局正常**。日志同步转干净 —— `cookie obtained`、引擎 `RUNNING`、
`native-drawer=true`、html 上出现 dsh-mobile 的 `data-dsh-mobile-form`，无插件加载失败。

---

## 四、固化进构建

### `build-rootfs.sh`

1. 新增 dsh-mobile 打包段：
   - `npm install dsh-mobile@0.8.3 --omit=dev` 到 `$WORK/dsh-mobile-stage`（跨构建缓存）
   - 拷到 `rootfs/opt/dsh/node_modules/dsh-mobile`
   - **依赖树内嵌到包内** `dsh-mobile/node_modules`（68 个包）——
     避免把 50+ 个包平铺进 `/opt/dsh/node_modules` 与 dsh 自身依赖混在一起产生版本覆盖
   - **删掉 `bin/`**：那是 Tailscale Funnel 的三平台隧道二进制（win32-x64/linux-x64/
     linux-arm64，共 **64MB**），本壳不用远程通道
2. seed patch 里 `ui-responsive` 加 `disabled: true`（保留包便于回退对比，两套移动布局不并存）

### `assets/repair-profile.mjs`

新增 1a-2 段：把 `/opt/dsh/node_modules/dsh-mobile` 软链进 profile，
并把 `dsh-mobile` 登记进 `dsh.profile.bundles`。
**不跑 pnpm install** —— 依赖已内嵌，装它反而会把 50+ 包平铺进 profile。

### 体积影响

| | 之前 | 之后 |
|---|---|---|
| rootfs.tar.gz | 262.7 MB | **267.9 MB**（+5.2MB） |
| APK | 263.2 MB | **268.4 MB**（+5.2MB） |

原始体积 31MB → 压缩后仅 +5.2MB（bin/ 已裁掉 64MB）。

---

## 五、本轮同时修掉的缺陷（承接上一轮）

| 缺陷 | 状态 |
|---|---|
| `!!js` YAML 标签导致 `repair-profile` 解析失败 | 源码已有 `JS_TAG_SCHEMA`，用真实 `cordis.patch.yml` 实测解析成功（21 条目）。设备那 9 次报错来自 rootfs v30 |
| 插件钉版 `0.2.1-rc.5` 与运行时 `0.2.2-rc.1` 错配（2 个 subagent 插件被静默跳过） | 新增 pin-align 段，按运行时版本自动对齐 |
| 旧移动适配排版错乱 | 本轮切换 dsh-mobile |

三类历史错误在最近一次启动后均为 **0 次**：

```
skipping profile bundle   最后 10:34（之后 0）
cordis.patch.yml err      最后 11:19（之后 0）
cookie not obtained       最后 12:41（之后 0）
```

---

## 六、交付

| 项 | 值 |
|---|---|
| `ROOTFS_VERSION` | **33** |
| `assets/rootfs.tar.gz` | 280,884,157 B / `6d9e5d40…` |
| `out/dsh.apk` = `dsh-android/dsh.apk` | 281,470,489 B / `904e9af6…`，逐字节一致 |
| 签名证书 | `8d2ccc39…c4fa`（同一张，可覆盖安装） |
| 回滚点 | `/tmp/rb-guard/`（v31 rootfs、旧 profile package.json / cordis.patch.yml、旧插件备份） |

---

## 七、仍未解决 / 待观察

1. **启动竞态**：引擎冷启动慢时壳侧自检会先失败（`cookie not obtained`），随后自愈。
   上一次之前累计 26 次，12:41 之后未再出现，属噪声级，未修。
2. **`AGENTS.md` 仍指向 3 个不存在的文档**（`DSH-交付清单.md`、`DSH-移动端适配-修复说明.md`、
   `DSH-遗留问题清单-第一轮.md`），从未进过 git 索引，需要你决定补回还是改索引。
3. **仓库仍无任何 commit**，全部文件靠暂存区维持（索引 tree 锚点 `652894c4…7006`）。
4. **ui-responsive 仍随 rootfs 打包但已 disabled**（约 4MB）。确认长期不用后可整段移除：
   `build-rootfs.sh` 的 UI_URL 下载段、@dsh-android 两条拷贝、以及 `inject.js` 里
   针对它的 `[data-dsh-sidebar-toggle]` / `[data-dsh-mobile-mask]` 隐藏规则。
5. **dsh-mobile 的远程通道未做任何验证**（本地用不到）；若以后要用配对/HTTPS/隧道，
   需要恢复 `bin/`（build 脚本里去掉那行 `rm -rf "$DMM_DST/bin"`）。
