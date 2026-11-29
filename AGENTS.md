# AGENTS.md — dsh-android 项目手册（写给 AI agent）

## 1. 工作区布局
- `dsh-android/` — APK 壳工程：
  - `java/` — Android 源码；`DshService.java` 含 `ROOTFS_VERSION` 常量
  - `assets/` — `rootfs.tar.gz`（chroot rootfs）、`repair-profile.mjs`（启动修复脚本）、`cordis.patch.yml`
  - `build-rootfs.sh` — 生成 rootfs.tar.gz（heredoc 内写入必须的配置开关）
  - `build.sh` — 打 APK，产出 `out/dsh.apk`
  - `setup-toolchain.sh` — 装 Android SDK/构建工具链
- `deepseek-harness-codearts/` — DSH 插件源码
- 根目录 `*.md` — 历次交接文档。最重要的 5 个：
  - `DSH-遗留问题清单-第二轮.md`
  - `browser-use会话冲突-修复说明.md`
  - `DSH-交付清单.md`
  - `DSH-移动端适配-修复说明.md`
  - `DSH-遗留问题清单-第一轮.md`

## 2. 构建与安装
```bash
bash setup-toolchain.sh   # 工具链装在 /tmp/opencode/sdk，容器重启会丢，重建即可
bash build.sh             # 产出 out/dsh.apk
```
- 安装：把 `out/dsh.apk` 复制为 `dsh-android/dsh.apk`，供设备端覆盖安装。
- 改了 `assets/repair-profile.mjs` 或 `cordis.patch.yml` 后，必须重新生成
  `assets/rootfs.tar.gz`（跑 `build-rootfs.sh`），并 bump `DshService.java` 的
  `ROOTFS_VERSION`，设备才会重新提取 rootfs，否则改动不生效。

## 3. 设备与环境
- 本容器跑在有 root 的手机（PJE110，chroot 模式）上。
- 2026-11-29 起本容器是**全新重建的 chroot**：容器内没有 `/storage` 挂载、没有旧 SDK
  （`/tmp/opencode/sdk` 已丢，重打包前先跑 `setup-toolchain.sh`）。触达手机一律走
  `timeout 15 su -c 'nsenter -t 1 -m -- <命令>'`（容器与手机共享 PID 命名空间，已验证）。
  monkey 经此链路**静默失效**（app_process64 exit 0、报错无处可写），拉起 App 用
  `cmd activity start` 或手动点图标。
- `/storage/emulated/0`（手机侧）即该手机的共享存储，须经理由 nsenter 访问。
- phone-termux MCP 工具连的是**另一台**手机（PLR110，无 root）。别用错。

## 4. 诊断通道
- App 日志：`/storage/emulated/0/dsh-android/dsh-log.txt`（共享存储，nsenter 可读）。
- 引擎日志：`/data/user/0/ai.deepseek.dsh/files/engine.log`（滚动为 engine.log.1）。
  （2026-11-29 实测更正：旧文档写的 `/storage/emulated/0/Documents/dshdata/log/` 不存在。）
- DSH web：`http://127.0.0.1:3080`。token 取 dsh-log.txt 中最新一行 `token=`。
- 只读文件 API：`/api/file?path=`，可读 rootfs 内任意文件。
- 一次性脚本钩子：把 node 脚本放到 `/storage/emulated/0/dsh-android/upgrade.mjs`，
  App 下次启动会以 root 在 chroot 内执行并改名 `.done`。
  报告惯例：写回同目录 `*-report.txt`。

## 5. 已知坑
- profile patch 是“层”：运行时改动会被重提取冲掉；必须的开关要写进
  `build-rootfs.sh` 的 heredoc。
- toybox `chcon` 无 `-L` 选项；SELinux relabel 靠 purge 兜底。
- `pnpm install` 每次启动可能还原 node_modules 补丁；
  `repair-profile.mjs`（版本 2.6）负责重打。
- 上游 browser-use 的 MCP 工具注册有全局作用域缺陷；
  `playwright-browser` 行必须保持 disabled。

## 6. 规矩
- 未经用户明确要求，不 git commit。
- 改代码后跑 `build.sh` 验证。
- 写文档沿用根目录 `*修复说明.md` / `*交接.md` 风格。
