#!/bin/sh
# Rebuild dsh-codearts-auth (host half + client half + assets).
#
# Why not `pnpm build:all` (the command the project's README documents):
#   * /storage/emulated/0 is a symlink-less FUSE mount, so pnpm's linking install
#     fails with ERR_PNPM_ENOSYS; dependencies here were installed with
#     `npm install --ignore-scripts --no-bin-links` (flat, no symlinks, no .bin).
#   * the same mount is mounted noexec, so esbuild's own binary cannot be executed
#     from node_modules; it is staged on the ext4 side and passed via
#     ESBUILD_BINARY_PATH.
#   * the repo's pnpm-workspace.yaml has no `packages:` field, so pnpm refuses to
#     treat it as a standalone project.
#
# After running this, restart the DSH host: the host loads the plugin's JavaScript
# at startup, so a rebuilt lib/ is not picked up live.
set -e

REPO="$(cd "$(dirname "$0")/deepseek-harness-codearts" && pwd)"
NODE_BIN=/home/Gold/.local/node/bin
ESB_STAGE=/home/Gold/.cache/dsh-build
ESB="$ESB_STAGE/esbuild"

export PATH="$NODE_BIN:$PATH"
cd "$REPO"

if [ ! -d node_modules ]; then
  echo "==> dependencies missing; installing with npm (flat, no symlinks)"
  npm install --ignore-scripts --no-bin-links --no-audit --no-fund \
    --registry=https://registry.npmmirror.com
fi

# Stage the esbuild binary off the noexec mount.
if [ ! -x "$ESB" ]; then
  echo "==> staging esbuild binary at $ESB"
  mkdir -p "$ESB_STAGE"
  cp node_modules/@esbuild/linux-arm64/bin/esbuild "$ESB"
  chmod 755 "$ESB"
fi

echo "==> host half (tsc -> lib/)"
node node_modules/typescript/bin/tsc -p tsconfig.json

echo "==> client half (esbuild -> lib/client/jet-hub.js)"
ESBUILD_BINARY_PATH="$ESB" node plugin-src/client/build.mjs

echo "==> assets (wasm -> lib/)"
node scripts/copy-assets.mjs

ls -l lib/index.js lib/client/jet-hub.js lib/qoder-auth-wasm.wasm
echo "==> rebuilt $REPO/lib - restart the DSH host to load it"
