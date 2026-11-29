#!/usr/bin/env python3
"""给 @cocofhu/skillhub 的 settings 调用加契约守卫（幂等 + 原子写入）。

## 为什么需要这个补丁

DSH 0.1.7 起把 `ctx.settings` 从 SettingsProvider 换成 `SettingsForms`：
老契约的 `register(ns, schema, opts)` 被整个移除，新契约只有
`describe` / `configure` / `prepareDocument` 等方法。

skillhub 0.2.16（npm 最新版，无更新可用）仍裸调用老方法，于是每次启动刷两条

    [skillhub] TypeError: settings.register is not a function

并且 SkillHub 设置页永远不出现（API 地址 / 安装目录 / 结果上限改不了）。
技能搜索、安装等工具本身不受影响。

同类插件的既有做法：
  · dsh-mcp-connector/lib/settings.js
        if (typeof settingsCtx?.settings?.register !== 'function') return;
  · dshmarket/lib/settings.js                canRegister(...) 守卫
  · dsh-providers-hub/lib/settings-compat.js hasLegacyNamespaceRegistration(settings)

本补丁照同一范式：只加守卫、不改语义，新契约下跳过注册。

## 注意：这不是"设置页修好了"

守卫只是止血。新契约只投影 profile 条目 Config 中带 `.volatile()` 的字段，
设置页仍不会出现。要真正恢复，需把 skillhub 配置迁到 profile 条目
（`- id: skillhub` + `config:`）并改插件读取方式——另一轮的工作量。

## 实现要点（曾踩坑，勿改回去）

1. **原子写入**：先写同目录临时文件再 `os.replace`。
   早期版本直接 `open(path, 'w')`——'w' 一进去就把原文件截断，
   若随后构造替换串时抛异常，源文件就被清成 0 字节（实测弄坏过一次）。
2. **不用 str.format**：目标代码含 `{ base: config }` 花括号，
   `.format()` 会把它当占位符 → KeyError。这里用占位符 replace。
3. 打补丁前自动备份原文件到 `<file>.bak-<时间戳>`。

## 用法

    python3 patch-skillhub.py <skillhub 包目录>

幂等：检测到 MARKER 直接返回 0。
"""

import os
import sys
import time

MARKER = 'dsh-android patch: settings-register-guard'

TARGET = "        settings.register('skillhub', Config, { base: config });"

_BODY = '''        /* @@MARKER@@
         * DSH 0.1.7+ 的 ctx.settings 是 SettingsForms，没有 register()。
         * 裸调用会抛 TypeError（每次启动刷两条日志），并让设置页永远不出现。
         * 新契约下直接跳过；技能搜索/安装功能不受影响。
         * 恢复设置页需把配置迁到 profile 条目 config（本轮不做）。
         */
        if (typeof settings?.register !== 'function') return;
''' + TARGET


def _atomic_write(path: str, text: str) -> None:
    tmp = path + '.tmp-%d' % os.getpid()
    with open(tmp, 'w', encoding='utf-8') as fh:
        fh.write(text)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def main() -> int:
    if len(sys.argv) != 2:
        sys.stderr.write('usage: patch-skillhub.py <package-dir>\n')
        return 2

    host = os.path.join(sys.argv[1], 'lib', 'host.js')
    if not os.path.isfile(host):
        sys.stderr.write('patch-skillhub: 找不到 %s\n' % host)
        return 1

    with open(host, 'r', encoding='utf-8') as fh:
        src = fh.read()

    if MARKER in src:
        print('patch-skillhub: 已打过补丁，跳过 %s' % host)
        return 0

    hits = src.count(TARGET)
    if hits != 1:
        sys.stderr.write(
            'patch-skillhub: 目标行出现 %d 次（期望 1），插件版本可能变了 -> %s\n'
            % (hits, host))
        return 1

    replacement = _BODY.replace('@@MARKER@@', MARKER)
    patched = src.replace(TARGET, replacement)

    # 自证：补丁后仍能通过大小与关键符号的粗检，再落盘
    if len(patched) <= len(src) or MARKER not in patched:
        sys.stderr.write('patch-skillhub: 自检失败，未写入 -> %s\n' % host)
        return 1

    backup = '%s.bak-%s' % (host, time.strftime('%Y%m%d-%H%M%S'))
    with open(backup, 'w', encoding='utf-8') as fh:
        fh.write(src)

    _atomic_write(host, patched)
    print('patch-skillhub: 已加 settings 契约守卫 -> %s（备份 %s）'
          % (host, os.path.basename(backup)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
