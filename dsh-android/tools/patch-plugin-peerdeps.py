#!/usr/bin/env python3
"""把 @dsh-android/dsh-client-ui-responsive 的 peerDependencies 精确版本放宽成范围（幂等）。

## 为什么需要这个补丁

2026-10-30 引擎从 0.2.1-rc.2 升到 0.2.1-rc.5 后，设备日志出现：

    dsh: disabling profile plugin row "ui-responsive":
    Plugin @dsh-android/dsh-client-ui-responsive@0.3.3 is incompatible with dsh 0.2.1-rc.5:
    requirements {"@deepseek-ai/dsh-client-ui-settings":"0.2.1-rc.2", ...}
    Exact-version exemption: not active.

即安卓适配插件被引擎**主动禁用**（不是文件丢失）——插件的 peerDependencies
把 5 个 @deepseek-ai 包钉死在精确版本 `0.2.1-rc.2`，引擎用
`semver.satisfies(runtimeVersion, range, {includePrerelease:true})` 判定，
rc.5 不满足无前缀的 `0.2.1-rc.2`，于是按数据保护策略拒绝加载。

## 为什么不能只换插件

官方最新插件（release v0.14.10，同为 0.3.3）把 peerDeps 跟到了 `0.2.1-rc.3`，
而它配套的引擎也是 rc.3。**上游尚未发布适配 rc.5 的插件版本**，所以只换插件
仍会被判不兼容（rc.5 同样不满足 rc.3 的精确匹配）。

## 实测依据

用引擎自带的 semver 验证：

    0.2.1-rc.5 satisfies "0.2.1-rc.2"          -> false
    0.2.1-rc.5 satisfies "0.2.1-rc.3"          -> false
    0.2.1-rc.5 satisfies ">=0.2.1-rc.2 <0.3.0" -> true

并且：插件真实依赖的 5 个包在 rc.5 中全部存在（均为 0.2.1-rc.5）；
这 5 个包在 rc.2→rc.5 之间**无实质代码变更**，仅版本号递进（全量扫描结论）。
其中 `dsh-client-ui-slots` 在 rc.2 与 rc.5 里都不存在，且插件源码对其
引用次数为 0 —— 属可选 peer，不是加载阻断项。

## 改写策略

只改「值恰好是 0.2.1-rc.N 形式精确版本」的条目，统一放宽为

    >=0.2.1-rc.2 <0.3.0

`@deepseek-ai/cordis`（^4.0.4）与 `react`（^18.2.0）本就是范围，**原样保留**。

## 用法

    python3 patch-plugin-peerdeps.py <ui-responsive 包目录>

幂等：检测到已是目标范围则直接返回 0。
"""

import json
import os
import re
import sys

TARGET_RANGE = '>=0.2.1-rc.2 <0.3.0'
PINNED_RE = re.compile(r'^0\.2\.1-rc\.\d+$')


def main() -> int:
    if len(sys.argv) != 2:
        sys.stderr.write('usage: patch-plugin-peerdeps.py <package-dir>\n')
        return 2

    pkg_json = os.path.join(sys.argv[1], 'package.json')
    if not os.path.isfile(pkg_json):
        sys.stderr.write('patch-plugin-peerdeps: 找不到 %s\n' % pkg_json)
        return 1

    with open(pkg_json, 'r', encoding='utf-8') as fh:
        doc = json.load(fh)

    peers = doc.get('peerDependencies')
    if not isinstance(peers, dict):
        sys.stderr.write('patch-plugin-peerdeps: %s 无 peerDependencies，跳过\n' % pkg_json)
        return 0

    changed = []
    for name in list(peers.keys()):
        value = peers[name]
        if isinstance(value, str) and PINNED_RE.match(value.strip()):
            peers[name] = TARGET_RANGE
            changed.append(name)

    if not changed:
        print('patch-plugin-peerdeps: peerDeps 已是范围或无需改写，跳过 %s' % pkg_json)
        return 0

    with open(pkg_json, 'w', encoding='utf-8') as fh:
        json.dump(doc, fh, ensure_ascii=False, indent=2)
        fh.write('\n')

    print('patch-plugin-peerdeps: 放宽 %d 项 peerDeps -> %s  (%s)'
          % (len(changed), TARGET_RANGE, pkg_json))
    for name in changed:
        print('    %s' % name)
    return 0


if __name__ == '__main__':
    sys.exit(main())
