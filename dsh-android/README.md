# DeepSeek Harness for Android

把 [DeepSeek Harness (`dsh`)](https://github.com/deepseek-ai/deepseek-harness) 打包成的安卓 App。
安装后点开即用：App 在本地拉起 `dsh web`，并用内置 WebView 显示它的 Web UI。

- 产物：`dsh.apk`（约 110 MB，arm64-v8a）
- 适用：Android 7.0+（minSdk 24）；**root 设备走 chroot（推荐），无 root 设备回退 proot**
- 包名：`ai.deepseek.dsh`

## 运行模式

启动时 App 会按顺序选择：

1. **root + chroot（推荐）**：检测到 `su` 并能拿到 `uid=0` 时，用 root 挂载
   `/proc /sys /dev` 后 `chroot` 进 rootfs 直接运行 node。原生速度、无 ptrace 开销。
   首次启动会弹 su/Magisk/KernelSU 授权框，选「允许」。
2. **proot（无 root 回退）**：没有 root 时，用内置的 proot 进入 rootfs。

> ℹ️ proot 回退模式的兼容性依内核而异（已实测）：
> - **Android 16（OnePlus PLR110，无 root）**：正常，约 13 秒进入 Web UI。
> - **部分 Android 15 内核（OnePlus PJE110）**：proot 对 node 的多线程存在
>   ptrace 死锁，会卡在启动、无输出。这类设备请 root 后用上面的 chroot 模式。
>
> 注：也曾尝试自编译静态 musl proot，但它在 Android 16 上 `getcwd` 翻译失败
> （`uv_cwd: ENOSYS`），故最终回退模式采用 Termux 官方 proot（bionic）。

## 原理

`dsh` 是 Node.js 项目，要求 Node `^22.19 || >=24`，并且带 `linux-arm64-glibc` 的原生
扩展（`node-pty`、`koffi`、`sharp`）。安卓自带的 bionic libc 跑不了这些预编译产物，
所以 App 里内置了一整套 Linux 用户态：

```
APK
├── lib/arm64-v8a/libproot.so          # Termux 官方 proot（bionic），无 root 回退用
├── lib/arm64-v8a/libtalloc.so         # proot 依赖（已改 RUNPATH=$ORIGIN）
├── lib/arm64-v8a/libandroid-shmem.so  # proot 依赖
├── lib/arm64-v8a/libproot_loader.so   # proot 的 guest loader
├── assets/rootfs.tar.gz               # Ubuntu 24.04 arm64 + Node 24 + dsh
└── classes.dex                        # 启动器 / 解压器 / 前台服务 / WebView
```

首次启动时把 `rootfs.tar.gz` 解压到 App 私有目录，然后进入这个 Ubuntu 环境运行
`dsh web`，再把 `http://127.0.0.1:3080/?token=...` 加载到 WebView。


## 安装

1. 把 `dsh.apk` 拷到手机，用文件管理器点击安装（需允许「安装未知来源应用」）。
2. 或电脑上 `adb install dsh.apk`。

## 首次启动

- 首次启动会解压运行环境：**约需 1 GB 可用空间**，耗时一般 10–60 秒（视机型而定），
  界面会显示进度。
- 解压完成后会自动启动 `dsh web` 并进入 Web UI。
- 建议保持 App 在后台（已用前台服务保活）。状态页有「重新启动」和「在浏览器中打开」。

## 使用

- 在 Web UI 里配置你的模型 / API Key（例如 DeepSeek API Key）后即可开始对话。
- 文件工作区默认在 rootfs 内的 `/root`。
- 手机的共享存储会挂载到 rootfs 的 **`/root/android`**（首次启动时按提示授予存储权限）。

## 目录结构

```
dsh-android/
├── dsh.apk                 # 成品（可直接安装）
├── AndroidManifest.xml
├── java/ai/deepseek/dsh/   # MainActivity / DshService / DshRuntime / TarGzExtractor
├── res/                    # 图标与字符串
├── libs/arm64-v8a/         # 已处理好的 proot 及依赖
├── assets/rootfs.tar.gz    # 内置 Linux 运行环境
├── build.sh                # 构建 APK
├── build-rootfs.sh         # 重新生成 assets/rootfs.tar.gz
├── setup-toolchain.sh      # 下载构建工具链（JDK / aapt2 / d8 / apksigner / android.jar）
├── make-icon.py            # 生成图标（纯 Python，无第三方库）
├── assemble.py             # 组装 APK
├── patch-proot.py          # 处理 proot 的 RUNPATH 与依赖名
└── dsh.keystore            # 自签名密钥（口令 dshdsh，保留它才能覆盖升级）
```

## 重新构建

需要一台 **arm64 Linux**（无需 root），已装 `python3`、`curl`、`unzip`、`tar`、`node`/`npm`。

```sh
# 1) 一次性：下载工具链到 /tmp/opencode/sdk
bash setup-toolchain.sh

# 2) 生成 rootfs（会联网，体积约 110 MB）
bash build-rootfs.sh

# 3) 构建 APK -> out/dsh.apk
bash build.sh
```

工具链路径可用 `DSH_SDK=/your/path bash build.sh` 覆盖。

## 已知限制 / 注意

- 只支持 **arm64** 设备（32 位机型不支持）。
- 这是**自签名** APK，不是应用商店包；升级时需用同一个 `dsh.keystore`。
- `targetSdk` 设为 28：这是为了绕开 Android 10+ 对「在应用私有目录执行二进制」的限制，
  从而让 rootfs 里的 Linux 程序能正常 exec。
- root/chroot 模式需授予 su 权限；退出 App 后 rootfs 内的挂载点可能残留，
  重新打开会再次 bind（幂等），也可手动 `umount`。
- proot 回退模式在部分 Android 15 内核上有线程死锁（见「运行模式」）。
- 服务监听 `127.0.0.1:3080`，并带有 `token` 鉴权；仅本机可访问。
- 内置的是 Ubuntu 基础系统，rootfs 内可用 `apt` 自行安装工具。
- 已在 OnePlus PJE110 / Android 15 / KernelSU 上实测通过（chroot 模式）。
