# DSH 全新安装引擎起不来（90 秒无启动地址）— 根因与修复交接

日期：2026-11-26
触发场景：**rootfs v44 全新安装**（非覆盖升级）。

## 一、症状

三次启动（00:15 / 03:30 / 03:41）全部同样失败：

```
[repair-profile] plugin health: pass=2 skip=0 disabled=1 missing=0     ← 正常应约 21
dsh: warning: 1 entry did not activate
mobile-access (dsh-mobile): pending (waiting for services: webServer, commands, connection)
[warn] 90s 内未收到 dsh 的 URL 输出（engine.log 尾部未出现 token 行）
[state] ERROR - 引擎 90 秒内没有输出启动地址
```

engine.log 只有 666 字节，停在 `mobile-access pending` 后再无输出——
`webServer/commands/connection` 三个服务永远等不到，整个 profile 加载失败。

## 二、根因（真机取证，非猜测）

profile 的 `package.json`（`/root/.dsh/profiles/web/package.json`）是 pnpm 在**空目录**
凭空生成的 npm 模板（name:"web"、license:ISC，304 字节，无任何 dsh 配置）——
不是它维护出来的增量内容。链条：

1. 全新安装 → rootfs 解压 → `/root/.dsh/profiles/web` 目录不存在
2. repair-profile 第 0 段 l2s 清理跑 `pnpm install` → pnpm 在空目录生成模板 package.json
3. 第 1a-2 段发现 `dsh.profile.bundles` 不是数组 → **初始化为 `[]`** → 只 push 了 `dsh-mobile`
4. 提供 webServer/commands/connection 的 `@deepseek-ai/dsh-base` / `@deepseek-ai/dsh-web-app`
   从未被登记 → 引擎整个 profile 起不来
5. 第 0.6 段虽有兜底默认值 `['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app']`，
   但它被「plugins.txt 存在 && readPkg() 非 null」挡住，全新安装走不到

为什么以前没炸：老安装的 profile 从更早版本一路增量维护过来，bundles 一直完整
（历史上 21 个条目），这个「从零建 profile」路径从未被端到端测过。

设备证据：
- `plugin-health.txt`：pass=2（只有 dsh-mobile + ui-responsive disabled）
- `pnpm-lock.yaml`：importers 空、`.modules.yaml` 无任何包
- `/opt/dsh/node_modules/@deepseek-ai/{dsh-base,dsh-web-app}` 完好在位（0.2.2-rc.5）
- `repair-dropped.txt`：只有 patch-seed 记录，无任何 drop —— 纯初始化缺陷，非剔除

## 三、现场修复（已验证 ✅）

1. 把补齐 bundles 的 package.json 落位（原文件备份为 `package.json.bak-empty-bundle`）：
   ```json
   "dsh": { "profile": { "bundles": [
     "@deepseek-ai/dsh-base", "@deepseek-ai/dsh-web-app", "dsh-mobile" ] } }
   ```
2. 重启 App，06:00:38 一轮冷启动全绿：
   ```
   WARN core package unresolved, keep entry: @deepseek-ai/dsh-base    ← isCore 兜底生效
   plugin health: pass=4 skip=0 disabled=1 missing=0
   [runtime-cache] 两个路由已注册
   dsh web: http://127.0.0.1:3080/?token=wPEqx…                      ← 8.6s 出 URL
   [state] RUNNING - 运行中
   [auth] cookie obtained / SELFTEST OK
   [inject] injected 15301 bytes / native-drawer=true                 ← 移动布局生效
   ```

## 四、源级修复（已写入仓库）

`assets/repair-profile.mjs` 1a-2 段——初始化基线带上核心 bundles：

```js
if (!Array.isArray(p.dsh.profile.bundles)) {
  p.dsh.profile.bundles = ['@deepseek-ai/dsh-base', '@deepseek-ai/dsh-web-app'];
}
```

设备上的 `/opt/dsh/repair-profile.mjs` 已同步为同版（diff 校验 SYNCED）。

## 五、遗留事项

1. **必须重跑构建**：按 AGENTS.md 约定，改 repair-profile.mjs 要重跑 `build-rootfs.sh`
   并 bump `DshService.java` 的 `ROOTFS_VERSION`（44→45），否则重装/换机时 APK 里还是坏的。
2. `WARN core package unresolved, keep entry` 说明 resolvable() 对这两个核心包判负
   （profile node_modules 无软链），靠 isCore 兜底保留。1b 段软链农场只从
   profile node_modules 单向链出到 /opt/dsh，反向不存在——bundle 由引擎按
   dsh-app-boot 的安装目录解析，真机 8.6s 全绿证明此路径可用，告警属噪声级。
3. 共享存储留有 `profile-package-fixed.json`（本次现场修复用源文件，可删）。

## 六、v45 构建与全新安装端到端验证（2026-11-26 收尾）

构建：重跑 `build-rootfs.sh`（tar 内校验修复代码已打入）+ `setup-toolchain.sh` + `build.sh`，
产出 `out/dsh.apk`（271,984,153 字节）。`ROOTFS_VERSION` 44→45。

**最终验证：全新安装一次启动成功 ✅**（用户彻底重装、数据清空后的首轮，12:38:23）：

```
12:38:39  rootfs extracted (version 45)
12:38:40  pnpm err: ERR_PNPM_NO_PKG_MANIFEST — No package.json found in /root/.dsh/profiles/web
          ← 真·全新安装证据：profile 为空，pnpm install 失败(status=1)、未生成模板
12:38:46  [runtime-cache] 两个路由已注册      ← dsh-base/dsh-web-app 起来了，不再 pending
12:38:47  dsh web: http://127.0.0.1:3080/?token=NEEW1c…   ← 启动约 6 秒出 URL
          RUNNING / cookie obtained / SELFTEST OK / inject 15301 bytes / native-drawer=true
```
随后正常使用（导入备份 json、登录授权跳转），故障未复发。

### ⚠️ 诚实标注：这次成功走的是另一条路，修复目标路径未被端到端验证

- v44 故障链第 2 环是「pnpm install 在空目录**成功生成模板 package.json**」；
  而 v45 这轮 pnpm install **失败**（NO_PKG_MANIFEST），模板根本没生成 → 引擎走默认
  profile（自带核心 bundles）→ 起来。即：本次成功更像「没踩进模板陷阱」，而非「踩进陷阱
  被修复捞回」。
- 源码层面：`1a-2` 段被 `if (p)`（readPkg 非 null）包裹。若 profile package.json 不存在，
  本段修复不执行——该情形现由引擎默认 profile 兜底（已验证可启动）。
- **仍待办**：模板 package.json 已生成、bundles 非数组的那条路径，修复逻辑（初始化为核心
  两包）虽已打入 v45 rootfs 并经 tar 内校验，但真机端到端未复现验证。建议后续用「手工放空
  模板 package.json 到全新 profile 再启动」的方式补一次针对性回归。
- 现场待核：rootfs 内 `/opt/dsh/repair-profile.mjs` 与 profile 实际 package.json 的 bundles
  终态（终端会话卡死未取到，命令见下，回收后补跑）：
  ```
  su -c 'nsenter -t 1 -m -- grep -n "bundles = \[" /data/user/0/ai.deepseek.dsh/files/rootfs/opt/dsh/repair-profile.mjs'
  su -c 'nsenter -t 1 -m -- cat /data/user/0/ai.deepseek.dsh/files/rootfs/root/.dsh/profiles/web/package.json'
  ```

## 七、本次新踩的坑（经验教训）

1. **`pm uninstall -k` 不是彻底卸载**：`-k` 保留数据的同时，包记录（含老签名）仍留在系统
   底层（`packages.xml` 里带 `kept` 标记）——这正是 `-k」"同签名重装可恢复数据"的意义。
   之后换签名安装（无论 `pm install -r` 还是用户手动装）都会报
   `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，即使应用列表里已看不到它。
   **教训**：换签名重装前，先 `pm uninstall`（不带 -k）彻底清掉包记录，或
   `pm uninstall -k` 之后再补一次不带 -k 的卸载。本次靠用户彻底重装解决。
2. **`pm install` 不能直装 fuse 共享存储里的 APK**：system_server 无 SELinux 权限读
   `u:object_r:fuse:s0` 上下文的文件，报
   `System server has no access to read file context`。
   **对策**：先 `cp` 到 `/data/local/tmp/`（system_server 可读）再 `pm install`。
3. **终端会话两次被拖死**：`dumpsys` 大输出是元凶；本次一条含 ps/tail 的组合命令也卡死
   （会话层排队，连 get_screen 都无响应）。**教训**：真机取证命令保持最小输出
   （`tail -n`、单行确认），长命令超时后只 `package_wait` 不重跑；会话卡死等闲置 10 分钟
   自动回收，不密集重试。

## 八、收尾待补（终端会话卡死，回收后补跑）

1. 现场核验（命令见第六节末尾）：rootfs 内 repair-profile.mjs 是否含修复、
   profile package.json 的 bundles 终态。
2. 清理 `/data/local/tmp/dsh.apk`（271MB 安装中转文件，安装失败时残留）：
   `su -c 'rm -f /data/local/tmp/dsh.apk'`（已随核验命令下发，未确认执行成功）。
3. 删除共享存储的 `profile-package-fixed.json`（现场修复源文件，v45 已内置修复，无保留价值）。
4. 未 git commit（遵守项目规矩）。