#!/usr/bin/env python3
"""
Generate crisp, clean-room PNG assets for the RideBand Xiaomi Band 11 QuickApp
using only Python standard library (`math`, `struct`, `zlib`).
"""

import math
import os
import struct
import zlib

COMMON_DIR = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "src", "common")
)


def write_png_rgba(path, width, height, pixels):
    """Write an RGBA PNG from a flat list/bytearray of length width*height*4."""
    def chunk(tag, data):
        crc = zlib.crc32(tag + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)

    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)  # filter type 0 (None)
        start = y * stride
        raw.extend(pixels[start : start + stride])

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    compressed = zlib.compress(bytes(raw), level=9)

    png = (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", compressed)
        + chunk(b"IEND", b"")
    )
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)


def clamp(v, lo=0.0, hi=1.0):
    return lo if v < lo else (hi if v > hi else v)


def blend_over(dst, src):
    """Alpha-composite src (r,g,b,a in 0..1) over dst (r,g,b,a in 0..1)."""
    sr, sg, sb, sa = src
    dr, dg, db, da = dst
    out_a = sa + da * (1.0 - sa)
    if out_a <= 1e-6:
        return (0.0, 0.0, 0.0, 0.0)
    out_r = (sr * sa + dr * da * (1.0 - sa)) / out_a
    out_g = (sg * sa + dg * da * (1.0 - sa)) / out_a
    out_b = (sb * sa + db * da * (1.0 - sa)) / out_a
    return (out_r, out_g, out_b, out_a)


def point_in_poly(x, y, poly):
    inside = False
    n = len(poly)
    j = n - 1
    for i in range(n):
        xi, yi = poly[i]
        xj, yj = poly[j]
        if ((yi > y) != (yj > y)) and (
            x < (xj - xi) * (y - yi) / (yj - yi + 1e-12) + xi
        ):
            inside = not inside
        j = i
    return inside


def dist_point_to_segment(px, py, ax, ay, bx, by):
    vx, vy = bx - ax, by - ay
    wx, wy = px - ax, py - ay
    c1 = vx * wx + vy * wy
    if c1 <= 0.0:
        return math.hypot(px - ax, py - ay)
    c2 = vx * vx + vy * vy
    if c2 <= c1:
        return math.hypot(px - bx, py - by)
    t = c1 / c2
    return math.hypot(px - (ax + t * vx), py - (ay + t * vy))


def signed_dist_poly(x, y, poly):
    min_d = 1e9
    n = len(poly)
    for i in range(n):
        ax, ay = poly[i]
        bx, by = poly[(i + 1) % n]
        d = dist_point_to_segment(x, y, ax, ay, bx, by)
        if d < min_d:
            min_d = d
    return -min_d if point_in_poly(x, y, poly) else min_d


def rounded_rect_sdf(x, y, cx, cy, half_w, half_h, radius):
    dx = abs(x - cx) - (half_w - radius)
    dy = abs(y - cy) - (half_h - radius)
    outside = math.hypot(max(dx, 0.0), max(dy, 0.0))
    inside = min(max(dx, dy), 0.0)
    return outside + inside - radius


def generate_icon(path):
    """96x96 dark pill AMOLED icon with electric cyan navigation chevron."""
    w, h = 96, 96
    pixels = bytearray(w * h * 4)

    # Chevron polygon centered in 96x96
    chevron = [
        (48.0, 17.0),
        (74.0, 74.0),
        (48.0, 59.0),
        (22.0, 74.0),
    ]

    for y in range(h):
        for x in range(w):
            # 2x2 supersampling for crisp edges
            acc = [0.0, 0.0, 0.0, 0.0]
            for sy in (0.25, 0.75):
                for sx in (0.25, 0.75):
                    px = x + sx
                    py = y + sy

                    # Rounded squircle/pill badge
                    d_bg = rounded_rect_sdf(px, py, 48.0, 48.0, 44.0, 44.0, 26.0)
                    bg_alpha = clamp(0.5 - d_bg)
                    if bg_alpha <= 0.0:
                        continue

                    # Subtle cyan radial glow inside dark obsidian badge
                    dist_center = math.hypot(px - 48.0, py - 46.0) / 48.0
                    glow = clamp(1.0 - dist_center) ** 2
                    col = (
                        0.03 + 0.02 * glow,
                        0.05 + 0.14 * glow,
                        0.09 + 0.20 * glow,
                        bg_alpha,
                    )

                    # Subtle cyan outer rim
                    rim = clamp(1.0 - abs(d_bg + 2.0) / 1.8)
                    if rim > 0.0:
                        col = blend_over(col, (0.0, 0.90, 1.0, rim * 0.75 * bg_alpha))

                    # Chevron shadow
                    d_sh = signed_dist_poly(px, py - 3.0, chevron)
                    sh_a = clamp(1.0 - (d_sh + 1.0) / 5.0) * 0.45
                    if sh_a > 0.0:
                        col = blend_over(col, (0.0, 0.0, 0.0, sh_a))

                    # Chevron body (electric cyan gradient + right-wing shade)
                    d_ch = signed_dist_poly(px, py, chevron)
                    ch_a = clamp(0.5 - d_ch)
                    if ch_a > 0.0:
                        t = clamp((py - 17.0) / 57.0)
                        if px >= 48.0:
                            # Crisp lighter cyan highlight on right facet
                            cr, cg, cb = 0.28 * (1.0 - t) + 0.0 * t, 0.98, 1.0
                        else:
                            # Rich electric cyan on left facet
                            cr, cg, cb = 0.0, 0.84 - 0.10 * t, 0.98
                        col = blend_over(col, (cr, cg, cb, ch_a))

                    for k in range(4):
                        acc[k] += col[k] * 0.25

            idx = (y * w + x) * 4
            pixels[idx] = int(clamp(acc[0]) * 255 + 0.5)
            pixels[idx + 1] = int(clamp(acc[1]) * 255 + 0.5)
            pixels[idx + 2] = int(clamp(acc[2]) * 255 + 0.5)
            pixels[idx + 3] = int(clamp(acc[3]) * 255 + 0.5)

    write_png_rgba(path, w, h, pixels)


def generate_rider_arrow(path):
    """28x28 high-contrast cyan/white directional arrow pointing UP with dark outline."""
    w, h = 28, 28
    pixels = bytearray(w * h * 4)

    arrow = [
        (14.0, 3.0),
        (24.0, 23.0),
        (14.0, 18.2),
        (4.0, 23.0),
    ]
    inner_core = [
        (14.0, 6.2),
        (19.6, 19.4),
        (14.0, 16.4),
        (8.4, 19.4),
    ]

    for y in range(h):
        for x in range(w):
            acc = [0.0, 0.0, 0.0, 0.0]
            # 4x4 supersampling for razor-sharp small icon
            for sy in (0.125, 0.375, 0.625, 0.875):
                for sx in (0.125, 0.375, 0.625, 0.875):
                    px = x + sx
                    py = y + sy

                    d = signed_dist_poly(px, py, arrow)
                    col = (0.0, 0.0, 0.0, 0.0)

                    # Dark outline (2.1px outside polygon)
                    outline_a = clamp(0.5 - (d - 2.1))
                    if outline_a > 0.0:
                        col = blend_over(col, (0.02, 0.04, 0.08, outline_a * 0.96))

                    # Vibrant electric cyan body
                    body_a = clamp(0.5 - d)
                    if body_a > 0.0:
                        col = blend_over(col, (0.0, 0.90, 1.0, body_a))

                    # Bright white high-contrast inner core
                    d_in = signed_dist_poly(px, py, inner_core)
                    core_a = clamp(0.5 - d_in)
                    if core_a > 0.0:
                        if px >= 14.0:
                            col = blend_over(col, (1.0, 1.0, 1.0, core_a * 0.95))
                        else:
                            col = blend_over(col, (0.78, 0.97, 1.0, core_a * 0.88))

                    for k in range(4):
                        acc[k] += col[k] * (1.0 / 16.0)

            idx = (y * w + x) * 4
            pixels[idx] = int(clamp(acc[0]) * 255 + 0.5)
            pixels[idx + 1] = int(clamp(acc[1]) * 255 + 0.5)
            pixels[idx + 2] = int(clamp(acc[2]) * 255 + 0.5)
            pixels[idx + 3] = int(clamp(acc[3]) * 255 + 0.5)

    write_png_rgba(path, w, h, pixels)


def generate_placeholder_map(path):
    """212x520 dark minimal tactical grid backdrop shown before first live map frame."""
    w, h = 212, 520
    pixels = bytearray(w * h * 4)

    cx, cy = 106.0, 340.0  # Heading-Up default rider anchor

    for y in range(h):
        for x in range(w):
            # Deep AMOLED slate-black base with subtle radial depth around rider anchor
            dist = math.hypot(x - cx, y - cy)
            radial = clamp(1.0 - dist / 260.0)
            r = 6.0 + 5.0 * radial
            g = 10.0 + 9.0 * radial
            b = 17.0 + 14.0 * radial

            # Minor grid every 24px, aligned to center x=106, y=340
            dx = abs((x - 106) % 24)
            dy = abs((y - 340) % 24)
            is_minor = (dx == 0) or (dy == 0)

            dx_maj = abs((x - 106) % 96)
            dy_maj = abs((y - 340) % 96)
            is_major = (dx_maj == 0) or (dy_maj == 0)

            if is_minor:
                r, g, b = r + 7.0, g + 14.0, b + 20.0
            if is_major:
                r, g, b = r + 10.0, g + 22.0, b + 32.0

            # Faint concentric radar rings around (106, 340)
            for rad in (64.0, 128.0, 192.0):
                ring_d = abs(dist - rad)
                if ring_d < 1.1:
                    k = (1.1 - ring_d) * 0.45
                    r = r * (1.0 - k) + 0.0 * k
                    g = g * (1.0 - k) + 195.0 * k
                    b = b * (1.0 - k) + 230.0 * k

            # Subtle forward heading guideline straight ahead from rider anchor
            if abs(x - 106) == 0 and y < 340 and y > 130 and ((y // 6) % 2 == 0):
                r, g, b = 12.0, 96.0, 118.0

            idx = (y * w + x) * 4
            pixels[idx] = int(clamp(r / 255.0) * 255)
            pixels[idx + 1] = int(clamp(g / 255.0) * 255)
            pixels[idx + 2] = int(clamp(b / 255.0) * 255)
            pixels[idx + 3] = 255

    write_png_rgba(path, w, h, pixels)


def main():
    icon_path = os.path.join(COMMON_DIR, "icon.png")
    arrow_path = os.path.join(COMMON_DIR, "rider_arrow.png")
    placeholder_path = os.path.join(COMMON_DIR, "placeholder_map.png")

    generate_icon(icon_path)
    generate_rider_arrow(arrow_path)
    generate_placeholder_map(placeholder_path)

    for p in (icon_path, arrow_path, placeholder_path):
        size = os.path.getsize(p)
        print(f"Generated {os.path.basename(p)}: {size} bytes")


if __name__ == "__main__":
    main()
