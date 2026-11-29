#!/usr/bin/env python3
"""Generate Android launcher icons from the official DeepSeek Harness icon.

Pure standard library: decodes the source PNG (RGBA), box-downscales it and
re-encodes PNGs at every mipmap density.  No PIL / ImageMagick required.

Source: icon-source.png (official apps/desktop/resources/icon.png, 1104x1104).
"""
import os
import struct
import sys
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCE = os.path.join(HERE, 'icon-source.png')
OUT = os.path.join(HERE, 'res')

DENSITIES = {
    'mipmap-mdpi': 48,
    'mipmap-hdpi': 72,
    'mipmap-xhdpi': 96,
    'mipmap-xxhdpi': 144,
    'mipmap-xxxhdpi': 192,
}


def read_png(path):
    data = open(path, 'rb').read()
    assert data[:8] == b'\x89PNG\r\n\x1a\n', 'not a PNG'
    pos = 8
    width = height = bitdepth = colortype = None
    idat = bytearray()
    while pos < len(data):
        length = struct.unpack('>I', data[pos:pos + 4])[0]
        ctype = data[pos + 4:pos + 8]
        chunk = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if ctype == b'IHDR':
            width, height, bitdepth, colortype = struct.unpack('>IIBB', chunk[:10])
        elif ctype == b'IDAT':
            idat += chunk
        elif ctype == b'IEND':
            break
    assert bitdepth == 8, 'only 8-bit PNG supported'
    channels = {0: 1, 2: 3, 4: 2, 6: 4}[colortype]
    raw = zlib.decompress(bytes(idat))
    pixels = unfilter(raw, width, height, channels)
    if channels == 4:
        rgba = pixels
    else:
        rgba = bytearray(width * height * 4)
        for i in range(width * height):
            if channels == 3:
                rgba[i * 4:i * 4 + 3] = pixels[i * 3:i * 3 + 3]
                rgba[i * 4 + 3] = 255
            elif channels == 1:
                v = pixels[i]
                rgba[i * 4:i * 4 + 4] = bytes((v, v, v, 255))
            elif channels == 2:
                v = pixels[i * 2]
                rgba[i * 4:i * 4 + 4] = bytes((v, v, v, pixels[i * 2 + 1]))
    return width, height, rgba


def unfilter(raw, width, height, channels):
    stride = width * channels
    out = bytearray(height * stride)
    pos = 0
    prev = bytearray(stride)
    for y in range(height):
        ftype = raw[pos]
        pos += 1
        line = bytearray(raw[pos:pos + stride])
        pos += stride
        if ftype == 1:
            for i in range(channels, stride):
                line[i] = (line[i] + line[i - channels]) & 0xFF
        elif ftype == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif ftype == 3:
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 0xFF
        elif ftype == 4:
            for i in range(stride):
                a = line[i - channels] if i >= channels else 0
                b = prev[i]
                c = prev[i - channels] if i >= channels else 0
                p = a + b - c
                pa = abs(p - a)
                pb = abs(p - b)
                pc = abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 0xFF
        out[y * stride:(y + 1) * stride] = line
        prev = line
    return out


def resize(src, sw, sh, dw, dh):
    dst = bytearray(dw * dh * 4)
    for dy in range(dh):
        y0 = dy * sh // dh
        y1 = max(y0 + 1, (dy + 1) * sh // dh)
        for dx in range(dw):
            x0 = dx * sw // dw
            x1 = max(x0 + 1, (dx + 1) * sw // dw)
            r = g = b = a = n = 0
            for y in range(y0, y1):
                base = (y * sw) * 4
                for x in range(x0, x1):
                    i = base + x * 4
                    al = src[i + 3]
                    r += src[i] * al
                    g += src[i + 1] * al
                    b += src[i + 2] * al
                    a += al
                    n += 1
            j = (dy * dw + dx) * 4
            if a > 0:
                dst[j] = r // a
                dst[j + 1] = g // a
                dst[j + 2] = b // a
            dst[j + 3] = a // n
    return dst


def write_png(path, width, height, rgba):
    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)
        raw += rgba[y * stride:(y + 1) * stride]

    def chunk(typ, data):
        return (struct.pack('>I', len(data)) + typ + data
                + struct.pack('>I', zlib.crc32(typ + data) & 0xFFFFFFFF))

    png = (b'\x89PNG\r\n\x1a\n'
           + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 6, 0, 0, 0))
           + chunk(b'IDAT', zlib.compress(bytes(raw), 9))
           + chunk(b'IEND', b''))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    open(path, 'wb').write(png)


def main():
    if not os.path.exists(SOURCE):
        print('missing', SOURCE)
        return 1
    sw, sh, src = read_png(SOURCE)
    corner = src[3]
    center = src[((sh // 2) * sw + sw // 2) * 4 + 3]
    print(f'source {sw}x{sh}  corner_alpha={corner}  center_alpha={center}')

    for folder, size in DENSITIES.items():
        dst = resize(src, sw, sh, size, size)
        write_png(os.path.join(OUT, folder, 'ic_launcher.png'), size, size, dst)
        print('wrote', folder, size)

    # Adaptive icon: background colour sampled from the source, official art as
    # the foreground (scaled to the 66% safe zone).
    fg_size = 432
    pad = (fg_size - int(fg_size * 0.66)) // 2
    fg = resize(src, sw, sh, fg_size - 2 * pad, fg_size - 2 * pad)
    canvas = bytearray(fg_size * fg_size * 4)
    for y in range(fg_size - 2 * pad):
        row = (y + pad) * fg_size * 4 + pad * 4
        canvas[row:row + (fg_size - 2 * pad) * 4] = fg[y * (fg_size - 2 * pad) * 4:(y + 1) * (fg_size - 2 * pad) * 4]
    write_png(os.path.join(OUT, 'mipmap-xxxhdpi', 'ic_launcher_foreground.png'), fg_size, fg_size, canvas)

    # Background colour: sample the icon's own backdrop just inside its edges
    # (the art itself is the opaque centre), so the adaptive background blends
    # with the icon's rounded-square plate.
    def px(x, y):
        i = (y * sw + x) * 4
        return src[i], src[i + 1], src[i + 2], src[i + 3]

    r = g = b = n = 0
    for (rr, gg, bb, aa) in (px(sw // 2, int(sh * 0.05)),
                             px(int(sw * 0.05), sh // 2),
                             px(sw // 2, int(sh * 0.95)),
                             px(int(sw * 0.95), sh // 2)):
        if aa > 200:
            r += rr; g += gg; b += bb; n += 1
    if n:
        r //= n; g //= n; b //= n
    print('background colour: #%02X%02X%02X' % (r, g, b))
    with open(os.path.join(OUT, 'values', 'ic_launcher_background.xml'), 'w') as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
                '    <color name="ic_launcher_background">#%02X%02X%02X</color>\n'
                '</resources>\n' % (r, g, b))

    # Adaptive icon descriptor (API 26+).
    anydpi = os.path.join(OUT, 'mipmap-anydpi-v26')
    os.makedirs(anydpi, exist_ok=True)
    with open(os.path.join(anydpi, 'ic_launcher.xml'), 'w') as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@color/ic_launcher_background" />\n'
                '    <foreground android:drawable="@mipmap/ic_launcher_foreground" />\n'
                '</adaptive-icon>\n')
    print('wrote adaptive icon')
    return 0


if __name__ == '__main__':
    sys.exit(main())
