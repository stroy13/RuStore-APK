#!/usr/bin/env python3
"""Иконка приложения:
1. Берёт готовый мастер-файл icon-master.png и кладёт его в res/mipmap/ic_launcher.png.
2. Генерирует монохромный силуэт логотипа ic_stat_notify.png для шторки и статус-бара
   на основе альфа-канала ic_launcher_foreground.png без внешних зависимостей.
"""
import shutil
import os
import zlib
import struct

HERE = os.path.dirname(__file__)

# 1. Лаунчер-иконка
SRC = os.path.join(HERE, "icon-master.png")
DST = os.path.join(HERE, "res", "mipmap", "ic_launcher.png")
os.makedirs(os.path.dirname(DST), exist_ok=True)
shutil.copyfile(SRC, DST)
print("иконка: res/mipmap/ic_launcher.png (из icon-master.png)")

# 2. Монохромная иконка уведомлений (ic_stat_notify)
FG_PATH = os.path.join(HERE, "res", "mipmap", "ic_launcher_foreground.png")
if os.path.exists(FG_PATH):
    with open(FG_PATH, "rb") as f:
        data = f.read()

    pos = 8
    idat = b""
    while pos < len(data):
        length = int.from_bytes(data[pos : pos + 4], "big")
        ctype = data[pos + 4 : pos + 8].decode("ascii")
        if ctype == "IDAT":
            idat += data[pos + 8 : pos + 8 + length]
        pos += 12 + length

    raw = bytearray(zlib.decompress(idat))
    w, h = 432, 432
    bpp = 4
    stride = 1 + w * bpp
    src_img = bytearray(w * h * bpp)

    def paeth(a, b, c):
        p = a + b - c
        pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
        return a if pa <= pb and pa <= pc else (b if pb <= pc else c)

    for y in range(h):
        flt = raw[y * stride]
        for x in range(w * bpp):
            val = raw[y * stride + 1 + x]
            left = src_img[y * w * bpp + x - bpp] if x >= bpp else 0
            up = src_img[(y - 1) * w * bpp + x] if y > 0 else 0
            upleft = src_img[(y - 1) * w * bpp + x - bpp] if (y > 0 and x >= bpp) else 0
            if flt == 0:
                res = val
            elif flt == 1:
                res = (val + left) & 0xFF
            elif flt == 2:
                res = (val + up) & 0xFF
            elif flt == 3:
                res = (val + ((left + up) >> 1)) & 0xFF
            elif flt == 4:
                res = (val + paeth(left, up, upleft)) & 0xFF
            else:
                res = val
            src_img[y * w * bpp + x] = res

    # Границы видимого логотипа
    min_x, max_x, min_y, max_y = w, 0, h, 0
    for y in range(h):
        for x in range(w):
            a = src_img[(y * w + x) * 4 + 3]
            if a > 0:
                if x < min_x:
                    min_x = x
                if x > max_x:
                    max_x = x
                if y < min_y:
                    min_y = y
                if y > max_y:
                    max_y = y

    bw = max_x - min_x + 1
    bh = max_y - min_y + 1

    def make_png(pixels, width, height):
        raw_lines = bytearray()
        for y in range(height):
            raw_lines.append(0)
            raw_lines.extend(pixels[y * width * 4 : (y + 1) * width * 4])
        compressed = zlib.compress(raw_lines, 9)

        png = bytearray(b"\x89PNG\r\n\x1a\n")
        ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
        png.extend(len(ihdr).to_bytes(4, "big"))
        png.extend(b"IHDR")
        png.extend(ihdr)
        png.extend(zlib.crc32(b"IHDR" + ihdr).to_bytes(4, "big"))
        png.extend(len(compressed).to_bytes(4, "big"))
        png.extend(b"IDAT")
        png.extend(compressed)
        png.extend(zlib.crc32(b"IDAT" + compressed).to_bytes(4, "big"))
        png.extend((0).to_bytes(4, "big"))
        png.extend(b"IEND")
        png.extend(zlib.crc32(b"IEND").to_bytes(4, "big"))
        return bytes(png)

    def sample_src(sx, sy):
        if sx < 0 or sx >= w or sy < 0 or sy >= h:
            return 0
        x0 = int(sx)
        x1 = min(x0 + 1, w - 1)
        y0 = int(sy)
        y1 = min(y0 + 1, h - 1)
        fx = sx - x0
        fy = sy - y0
        a00 = src_img[(y0 * w + x0) * 4 + 3]
        a10 = src_img[(y0 * w + x1) * 4 + 3]
        a01 = src_img[(y1 * w + x0) * 4 + 3]
        a11 = src_img[(y1 * w + x1) * 4 + 3]
        return (
            a00 * (1 - fx) * (1 - fy)
            + a10 * fx * (1 - fy)
            + a01 * (1 - fx) * fy
            + a11 * fx * fy
        )

    densities = {
        "drawable-mdpi": 24,
        "drawable-hdpi": 36,
        "drawable-xhdpi": 48,
        "drawable-xxhdpi": 72,
        "drawable-xxxhdpi": 96,
        "drawable": 72,
    }

    for folder, size in densities.items():
        pad = max(1, round(size * 2.0 / 24.0))
        target_h = size - pad * 2
        target_w = int(bw * target_h / bh)
        if target_w > size - pad * 2:
            target_w = size - pad * 2
            target_h = int(bh * target_w / bw)

        off_x = (size - target_w) / 2.0
        off_y = (size - target_h) / 2.0

        out_pixels = bytearray(size * size * 4)
        for y in range(size):
            for x in range(size):
                if off_x <= x < off_x + target_w and off_y <= y < off_y + target_h:
                    sx = min_x + (x - off_x + 0.5) * bw / target_w - 0.5
                    sy = min_y + (y - off_y + 0.5) * bh / target_h - 0.5
                    alpha = int(round(sample_src(sx, sy)))
                    if alpha > 0:
                        idx = (y * size + x) * 4
                        out_pixels[idx] = 255
                        out_pixels[idx + 1] = 255
                        out_pixels[idx + 2] = 255
                        out_pixels[idx + 3] = min(255, alpha)

        dir_path = os.path.join(HERE, "res", folder)
        os.makedirs(dir_path, exist_ok=True)
        out_path = os.path.join(dir_path, "ic_stat_notify.png")
        png_data = make_png(out_pixels, size, size)
        with open(out_path, "wb") as f:
            f.write(png_data)

    print("иконка уведомлений: res/drawable*/ic_stat_notify.png сгенерирована")
