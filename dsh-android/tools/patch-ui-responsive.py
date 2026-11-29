#!/usr/bin/env python3
"""停用 @dsh-android/dsh-client-ui-responsive 的「AI 浏览器」页签（幂等）。

## 为什么需要这个补丁

该插件用 `priority: "extension"` 注册 kind `"browser"`，而官方
`@deepseek-ai/dsh-client-ui-sidebar-browser` 用 `priority: "builtin"` 注册同一个
kind。上游注册表的 `RANKS = { extension: 3, builtin: 2, fallback: 1 }`，且
`dsh-client-ui-sidebar-right` 的注释明确写着：

    An `extension` may register a kind a `builtin` already holds and takes it
    over until it unregisters.

即：第三方插件把官方浏览器页签顶掉了。两侧 zh 文案又完全一样
（type.label/guide.title = "浏览器"、guide.description = "浏览网页"、
guide.commandId = "browser.new"），所以侧栏只出现一张卡片，点开走的却是
壳的原生第二 WebView —— 表现就是「跟原来那个一样」「关不掉」。

用户决定「用官方」，故移除该插件对 kind browser 的两个注册，让官方 builtin
重新取得该 kind。移除后原生浏览器页签不再出现，壳侧第二 WebView 也不会再被
创建（没有 UI 页签就没人调 browserHostShow）。

## 影响面

只删两处 sidebarRightTabs.register(...)。同块内 registerCloseHandler、
pane-tab 渲染器注册等都是定义，未被调用即无副作用；NativeBrowserPlacement
在没有原生页签时是空转。

## 用法

    python3 patch-ui-responsive.py <ui-responsive 包目录>

幂等：已打过（检测到 MARKER）直接返回 0。
"""

import sys
import os

TARGETS = (
    'sidebarRightTabs.register(browserTabDefinition(t))',
    'sidebarRightTabs.register(legacyBrowserTabDefinition(t))',
)

MARKER = 'dsh-android patch: official-browser-wins'

REPLACEMENT_TEMPLATE = (
    '\t\t\t\t/* {marker}\n'
    '\t\t\t\t * 2026-10-23：本插件原先以 priority:"extension" 抢占官方 builtin 的\n'
    '\t\t\t\t * kind "browser"（上游 RANKS: extension=3 > builtin=2，extension 会\n'
    '\t\t\t\t * takes it over），使侧栏「浏览器」卡片打开的始终是壳的原生第二\n'
    '\t\t\t\t * WebView，官方 @deepseek-ai/dsh-client-ui-sidebar-browser 被遮住。\n'
    '\t\t\t\t * 用户选择「用官方」，故移除该注册，让官方 builtin 重新取得此 kind。\n'
    '\t\t\t\t * 原始行：{original}\n'
    '\t\t\t\t */'
)


def main() -> int:
    if len(sys.argv) != 2:
        sys.stderr.write('usage: patch-ui-responsive.py <package-dir>\n')
        return 2

    pkg = sys.argv[1]
    client = os.path.join(pkg, 'lib', 'client.js')
    if not os.path.isfile(client):
        sys.stderr.write('patch-ui-responsive: 找不到 %s\n' % client)
        return 1

    with open(client, 'r', encoding='utf-8') as fh:
        src = fh.read()

    if MARKER in src:
        print('patch-ui-responsive: 已打过补丁，跳过 %s' % client)
        return 0

    out_lines = []
    removed = 0
    for line in src.split('\n'):
        if any(t in line for t in TARGETS):
            out_lines.append(REPLACEMENT_TEMPLATE.format(
                marker=MARKER, original=line.strip()))
            removed += 1
        else:
            out_lines.append(line)

    if removed == 0:
        sys.stderr.write(
            'patch-ui-responsive: 未匹配到注册行（插件版本变了？）%s\n' % client)
        return 1

    with open(client, 'w', encoding='utf-8') as fh:
        fh.write('\n'.join(out_lines))

    print('patch-ui-responsive: 移除 %d 处 browser kind 注册 -> %s' % (removed, client))
    return 0


if __name__ == '__main__':
    sys.exit(main())
