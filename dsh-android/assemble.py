#!/usr/bin/env python3
"""Assemble the final APK from the aapt2 output plus dex, native libs and assets."""
import os
import sys
import zipfile

STORED = zipfile.ZIP_STORED
DEFLATED = zipfile.ZIP_DEFLATED


def main():
    base_apk, dex, libs_dir, assets_dir, out_apk = sys.argv[1:6]

    with zipfile.ZipFile(out_apk, 'w') as out:
        with zipfile.ZipFile(base_apk) as zin:
            for info in zin.infolist():
                if info.is_dir():
                    continue
                name = info.filename
                data = zin.read(name)
                if name in ('resources.arsc', 'AndroidManifest.xml'):
                    out.writestr(zipfile.ZipInfo(name), data, STORED)
                else:
                    out.writestr(zipfile.ZipInfo(name), data, DEFLATED)

        out.writestr(zipfile.ZipInfo('classes.dex'), open(dex, 'rb').read(), DEFLATED)

        for root, _dirs, files in os.walk(libs_dir):
            for f in sorted(files):
                full = os.path.join(root, f)
                arc = 'lib/' + os.path.relpath(full, libs_dir)
                out.writestr(zipfile.ZipInfo(arc), open(full, 'rb').read(), STORED)

        for root, _dirs, files in os.walk(assets_dir):
            for f in sorted(files):
                full = os.path.join(root, f)
                arc = 'assets/' + os.path.relpath(full, assets_dir)
                data = open(full, 'rb').read()
                comp = STORED if arc.endswith('.gz') else DEFLATED
                out.writestr(zipfile.ZipInfo(arc), data, comp)

    print('assembled', out_apk, os.path.getsize(out_apk), 'bytes')


if __name__ == '__main__':
    main()
