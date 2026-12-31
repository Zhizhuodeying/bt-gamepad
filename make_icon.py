"""生成 BT Gamepad 应用图标（纯标准库，矢量 SDF 绘制，无第三方依赖）。

输出：
  android/app/src/main/res/mipmap-*/ic_launcher.png / ic_launcher_round.png
  icon-preview.png  （512px，给用户直接预览）
"""
import math
import os
import struct
import zlib

BASE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(BASE, 'android', 'app', 'src', 'main', 'res')

PINK = (255, 158, 187)
BLUE = (126, 200, 245)
WHITE = (244, 247, 255)
DEEP = (59, 69, 118)


def clamp(v, lo=0.0, hi=1.0):
    return lo if v < lo else (hi if v > hi else v)


def mix(a, b, t):
    return tuple(int(round(a[i] * (1 - t) + b[i] * t)) for i in range(3))


def blend(dst, color, alpha):
    if alpha <= 0:
        return dst
    if alpha >= 1:
        return color
    return tuple(int(round(dst[i] * (1 - alpha) + color[i] * alpha)) for i in range(3))


def stop_gradient(t):
    """深蓝紫三段对角渐变"""
    if t < 0.55:
        return mix((27, 35, 71), (43, 53, 104), t / 0.55)
    return mix((43, 53, 104), (75, 58, 107), (t - 0.55) / 0.45)


def capsule_sdf(x, y, cx, cy, hw, hh, r):
    qx = abs(x - cx) - (hw - r)
    qy = abs(y - cy) - (hh - r)
    qxm, qym = max(qx, 0.0), max(qy, 0.0)
    return math.hypot(qxm, qym) + min(max(qx, qy), 0.0) - r


def circle_sdf(x, y, cx, cy, r):
    return math.hypot(x - cx, y - cy) - r


def cross_sdf(x, y, cx, cy, arm, half):
    """十字形（两个矩形并集）的 SDF"""
    dx, dy = abs(x - cx), abs(y - cy)
    d1 = max(dx - half, dy - arm)
    d2 = max(dx - arm, dy - half)
    return min(d1, d2)


def coverage(d, edge):
    return clamp(0.5 - d / edge)


def render(size):
    """成品预览 / 各密度图标：背景层与前景层合成，与 APK 图层共用同一套绘制函数"""
    unit = 108.0 / size
    edge = unit
    rows = []
    for py in range(size):
        row = []
        for px in range(size):
            acc = [0.0, 0.0, 0.0]
            for sy in (0.25, 0.75):
                for sx in (0.25, 0.75):
                    x = (px + sx) * unit
                    y = (py + sy) * unit
                    c = background(x, y)
                    r, g, b, a = foreground_pixel(x, y, edge)
                    af = a / 255.0
                    for i, ch in enumerate((r, g, b)):
                        acc[i] += (c[i] * (1 - af) + ch * af) / 4.0
            row.append((int(acc[0]), int(acc[1]), int(acc[2]), 255))
        rows.append(row)
    return rows


def shape_alpha(px, py, size, round_icon):
    """输出像素级的圆角/圆形遮罩覆盖率（2x2 子采样）"""
    unit = 108.0 / size
    total = 0.0
    for sy in (0.25, 0.75):
        for sx in (0.25, 0.75):
            x = (px + sx) * unit
            y = (py + sy) * unit
            if round_icon:
                d = math.hypot(x - 54, y - 54) - 54
            else:
                d = capsule_sdf(x, y, 54, 54, 54, 54, 24)  # 圆角方形
            total += coverage(d, unit) / 4.0
    return clamp(total)


def write_png(path, rows, round_icon=False):
    size = len(rows)
    raw = bytearray()
    for py, row in enumerate(rows):
        raw.append(0)
        for px, (r, g, b, _) in enumerate(row):
            a = shape_alpha(px, py, size, round_icon) if round_icon else shape_alpha(px, py, size, False)
            raw += bytes((r, g, b, int(round(a * 255))))

    def chunk(tag, data):
        return (struct.pack('>I', len(data)) + tag + data +
                struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff))

    png = (b'\x89PNG\r\n\x1a\n'
           + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 6, 0, 0, 0))
           + chunk(b'IDAT', zlib.compress(bytes(raw), 9))
           + chunk(b'IEND', b''))
    with open(path, 'wb') as f:
        f.write(png)
    return len(png)


def background(x, y):
    t = clamp((x + y) / 216.0)
    c = stop_gradient(t)
    dg = math.hypot(x - 96, y - 12)
    c = blend(c, BLUE, 0.20 * clamp(1 - dg / 40))
    dg = math.hypot(x - 12, y - 96)
    c = blend(c, PINK, 0.18 * clamp(1 - dg / 40))
    return c


def foreground_pixel(x, y, edge):
    """前景层：透明底上依次叠加手柄/十字键/ABXY/HOME，返回 (r,g,b,a)"""
    a = 0.0
    col = [0.0, 0.0, 0.0]

    def over(color, cov):
        nonlocal a, col
        if cov <= 0:
            return
        na = cov + a * (1 - cov)
        if na <= 0:
            return
        for i in range(3):
            col[i] = (color[i] * cov + col[i] * a * (1 - cov)) / na
        a = na

    d = min(
        capsule_sdf(x, y, 54, 52, 24, 12, 12),
        circle_sdf(x, y, 34, 58, 14),
        circle_sdf(x, y, 74, 58, 14),
    )
    shade = 0.97 + 0.03 * (1 - clamp((y - 40) / 32))
    over(tuple(int(v * shade) for v in WHITE), coverage(d, edge))
    over(BLUE, coverage(cross_sdf(x, y, 34, 58, 2.5, 7.5), edge))
    for bx, by, c in ((74, 51, PINK), (74, 65, PINK), (81, 58, BLUE), (67, 58, BLUE)):
        over(c, coverage(circle_sdf(x, y, bx, by, 3.3), edge))
    over(DEEP, coverage(circle_sdf(x, y, 54, 52, 2.4), edge))
    return int(col[0]), int(col[1]), int(col[2]), int(round(a * 255))


def write_png_raw(path, rows):
    """写入已经算好 RGBA 的像素，不做任何额外遮罩"""
    size = len(rows)
    raw = bytearray()
    for row in rows:
        raw.append(0)
        for r, g, b, a in row:
            raw += bytes((r, g, b, a))

    def chunk(tag, data):
        return (struct.pack('>I', len(data)) + tag + data +
                struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff))

    png = (b'\x89PNG\r\n\x1a\n'
           + chunk(b'IHDR', struct.pack('>IIBBBBB', size, size, 8, 6, 0, 0, 0))
           + chunk(b'IDAT', zlib.compress(bytes(raw), 9))
           + chunk(b'IEND', b''))
    with open(path, 'wb') as f:
        f.write(png)
    return len(png)


def render_layers(size, outdir):
    """给自适应图标用的背景层 / 前景层 PNG —— 与预览图共用同一套绘制函数"""
    os.makedirs(outdir, exist_ok=True)
    unit = 108.0 / size
    edge = unit
    bg_rows, fg_rows = [], []
    for py in range(size):
        br, fr = [], []
        for px in range(size):
            ba = [0.0, 0.0, 0.0]
            fa = [0.0, 0.0, 0.0]
            aa = 0.0
            for sy in (0.25, 0.75):
                for sx in (0.25, 0.75):
                    x = (px + sx) * unit
                    y = (py + sy) * unit
                    c = background(x, y)
                    for i in range(3):
                        ba[i] += c[i] / 4.0
                    r, g, b, a = foreground_pixel(x, y, edge)
                    fa[0] += r / 4.0
                    fa[1] += g / 4.0
                    fa[2] += b / 4.0
                    aa += a / 4.0
            br.append((int(ba[0]), int(ba[1]), int(ba[2]), 255))
            fr.append((int(fa[0]), int(fa[1]), int(fa[2]), int(round(aa))))
        bg_rows.append(br)
        fg_rows.append(fr)
    p1 = os.path.join(outdir, 'ic_launcher_bg.png')
    p2 = os.path.join(outdir, 'ic_launcher_fg.png')
    n1 = write_png_raw(p1, bg_rows)
    n2 = write_png_raw(p2, fg_rows)
    print('layers    %3dpx  bg %6dB  fg %6dB  -> %s' % (size, n1, n2, outdir))
    return p1, p2


def main():
    sizes = [('mdpi', 48), ('hdpi', 72), ('xhdpi', 96),
             ('xxhdpi', 144), ('xxxhdpi', 192)]
    for name, size in sizes:
        d = os.path.join(RES, 'mipmap-' + name)
        os.makedirs(d, exist_ok=True)
        rows = render(size)
        a = write_png(os.path.join(d, 'ic_launcher.png'), rows, False)
        b = write_png(os.path.join(d, 'ic_launcher_round.png'), rows, True)
        print('%-9s %3dpx  ic_launcher.png %6dB  round %6dB' % (name, size, a, b))
    rows = render(512)
    n = write_png(os.path.join(BASE, 'icon-preview.png'), rows, False)
    print('preview   512px  icon-preview.png %dB' % n)
    # 自适应图标的两个图层也用同一套函数生成，保证 APK 图标 == 预览图
    render_layers(432, os.path.join(RES, 'mipmap-nodpi'))


if __name__ == '__main__':
    main()
