# dsh-android 完整源码包

## 包内容

```
dsh-android-src/
├── dsh-android/              APK 壳工程（Java + 资源 + 构建脚本）
│   ├── java/                 Java 源码（17 个类，约 1.9 万行）
│   ├── assets/inject.js      注入 WebView 的移动端适配脚本
│   ├── assets/repair-profile.mjs  启动前 profile 修复脚本（约 1200 行）
│   ├── build-rootfs.sh       生成 rootfs.tar.gz
│   ├── build.sh              打 APK
│   ├── setup-toolchain.sh    装 Android SDK
│   └── tools/                辅助补丁脚本
├── deepseek-harness-codearts/  DSH 插件源码（独立仓库，含 44 个 TS 文件）
├── *.md                      历次交接与修复说明文档
└── memory/ ft3/              辅助内容
```

## 重要：本包不含以下大体积产物（可在本地重新生成）

| 缺失项 | 大小 | 如何重新生成 |
|---|---|---|
| `dsh-android/assets/rootfs.tar.gz` | 257 MB | `cd dsh-android && bash build-rootfs.sh` |
| `dsh-android/out/dsh.apk` | 258 MB | `cd dsh-android && bash build.sh` |
| `dsh-android/bin/` | 167 MB | build.sh 自动重建 |
| `codearts/node_modules/` | 68 MB | `cd deepseek-harness-codearts && npm install` |
| `*.apk.v42` 等备份 | 各约 274 MB | 无需（历史备份） |

这些产物合计约 1 GB，全部是构建输出，不入源码包。

## 构建步骤

```bash
# 1) 装工具链（首次，装在 /tmp/opencode/sdk，容器重启会丢）
bash dsh-android/setup-toolchain.sh

# 2) 生成 rootfs（需联网下载 dsh + dsh-mobile，约 8-10 分钟）
cd dsh-android && bash build-rootfs.sh

# 3) 打 APK
bash build.sh          # 产出 out/dsh.apk
```

## 当前版本基线

- 官方 dsh：`0.2.2-rc.5`
- dsh-mobile：`0.8.13`
- `ROOTFS_VERSION`：`44`
- Node.js：`24.9.0`
- pnpm：`12.18.0`

## 关键约定（详见 AGENTS.md）

- 改了 `assets/repair-profile.mjs` 或 `cordis.patch.yml`，**必须**重跑
  `build-rootfs.sh` 并 bump `DshService.java` 的 `ROOTFS_VERSION`，否则设备不会重解压。
- 构建期的必要配置要写进 `build-rootfs.sh` 的 heredoc，因为 profile patch 是"层"，
  运行时改动会被重提取冲掉。
- 未获明确要求不要 git commit。

## 源码来源说明

- 主仓库：`git archive HEAD` 导出（96 个文件）+ 6 个未跟踪的源码/文档
- `deepseek-harness-codearts/`：从它自己的 git HEAD 导出（153 个文件）。
  **注意**：它的工作区当时缺 121 个文件（含 `src/` 下大部分 TS 文件），
  所以从 HEAD 导出才完整。
