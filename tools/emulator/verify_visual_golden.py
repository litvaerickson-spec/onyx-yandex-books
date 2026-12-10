#!/usr/bin/env python3
"""
Visual Golden Screenshot Regression & E-Ink Sanity Verifier (Pure Python 3).
Validates PNG screenshots produced by the Docker Android KVM emulators:
  1. Verifies expected E-Ink dimensions (758x1024 or 1072x1448 portrait/landscape)
  2. Rejects blank/glitched frames (luminance std-dev < 3.0)
  3. Computes grayscale SSIM against golden baselines in tools/emulator/golden/ (threshold >= 0.995)
"""

import argparse
import math
import os
import shutil
import struct
import sys
import zlib


EXPECTED_PROFILES = {
    "onyx_darwin5_api19": {(758, 1024), (1024, 758)},
    "onyx_darwin6_api19": {(1072, 1448), (1448, 1072)},
    "onyx_darwin5_api23": {(758, 1024), (1024, 758)},
    "onyx_darwin7_api28": {(1072, 1448), (1448, 1072)},
}


def decode_png_luma(path):
    data = open(path, "rb").read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError(f"Not a valid PNG: {path}")
    pos = 8
    w = h = bit_depth = color_type = 0
    idat_chunks = []
    while pos < len(data):
        length = struct.unpack(">I", data[pos:pos + 4])[0]
        ctype = data[pos + 4:pos + 8]
        cdata = data[pos + 8:pos + 8 + length]
        pos += 12 + length
        if ctype == b"IHDR":
            w, h, bit_depth, color_type, _, _, _ = struct.unpack(">IIBBBBB", cdata)
        elif ctype == b"IDAT":
            idat_chunks.append(cdata)
        elif ctype == b"IEND":
            break

    if bit_depth != 8:
        raise ValueError(f"Unsupported PNG bit depth {bit_depth} in {path}")
    bpp = {0: 1, 2: 3, 6: 4}.get(color_type)
    if bpp is None:
        raise ValueError(f"Unsupported PNG color type {color_type} in {path}")

    raw = zlib.decompress(b"".join(idat_chunks))
    stride = w * bpp
    recon = bytearray(h * stride)
    idx = 0
    for y in range(h):
        ftype = raw[idx]
        idx += 1
        row_start = y * stride
        for x in range(stride):
            v = raw[idx]
            idx += 1
            a = recon[row_start + x - bpp] if x >= bpp else 0
            b = recon[row_start - stride + x] if y > 0 else 0
            c = recon[row_start - stride + x - bpp] if (y > 0 and x >= bpp) else 0
            if ftype == 0:
                recon[row_start + x] = v
            elif ftype == 1:
                recon[row_start + x] = (v + a) & 0xFF
            elif ftype == 2:
                recon[row_start + x] = (v + b) & 0xFF
            elif ftype == 3:
                recon[row_start + x] = (v + ((a + b) >> 1)) & 0xFF
            elif ftype == 4:
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pr = a if (pa <= pb and pa <= pc) else (b if pb <= pc else c)
                recon[row_start + x] = (v + pr) & 0xFF
            else:
                raise ValueError(f"Unsupported PNG filter {ftype} in {path}")

    # Downsample 2x2 for fast, robust E-Ink structural luminance inspection
    sw, sh = w // 2, h // 2
    luma = [0.0] * (sw * sh)
    for y in range(sh):
        ry = y * 2
        row_off = ry * stride
        out_off = y * sw
        for x in range(sw):
            rx = (x * 2) * bpp
            if bpp == 1:
                luma[out_off + x] = float(recon[row_off + rx])
            else:
                r = recon[row_off + rx]
                g = recon[row_off + rx + 1]
                bl = recon[row_off + rx + 2]
                luma[out_off + x] = 0.299 * r + 0.587 * g + 0.114 * bl
    return w, h, sw, sh, luma


def luma_stddev(luma):
    n = len(luma)
    if n == 0:
        return 0.0
    mean = sum(luma) / n
    var = sum((v - mean) ** 2 for v in luma) / n
    return math.sqrt(var)


def compute_ssim(w, h, lum1, lum2):
    c1 = (0.01 * 255.0) ** 2
    c2 = (0.03 * 255.0) ** 2
    block = 8
    total = 0.0
    count = 0
    # Skip top 16 downsampled rows (top 32px Android status bar clock/battery jitter)
    start_y = 16 if h > 40 else 0
    for by in range(start_y, h - block + 1, block):
        for bx in range(0, w - block + 1, block):
            n = block * block
            s1 = s2 = 0.0
            for dy in range(block):
                off = (by + dy) * w + bx
                for dx in range(block):
                    s1 += lum1[off + dx]
                    s2 += lum2[off + dx]
            mu1 = s1 / n
            mu2 = s2 / n
            v1 = v2 = cov = 0.0
            for dy in range(block):
                off = (by + dy) * w + bx
                for dx in range(block):
                    d1 = lum1[off + dx] - mu1
                    d2 = lum2[off + dx] - mu2
                    v1 += d1 * d1
                    v2 += d2 * d2
                    cov += d1 * d2
            v1 /= n
            v2 /= n
            cov /= n
            num = (2.0 * mu1 * mu2 + c1) * (2.0 * cov + c2)
            den = (mu1 * mu1 + mu2 * mu2 + c1) * (v1 + v2 + c2)
            total += num / den if den > 0 else 1.0
            count += 1
    return total / max(1, count)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--artifacts-dir", required=True)
    ap.add_argument("--golden-dir", required=True)
    ap.add_argument("--min-ssim", type=float, default=0.995)
    ap.add_argument("--init-missing", action="store_true")
    args = ap.parse_args()

    os.makedirs(args.golden_dir, exist_ok=True)
    if not os.path.isdir(args.artifacts_dir):
        print(f"[VISUAL] Artifacts dir missing: {args.artifacts_dir}", file=sys.stderr)
        sys.exit(1)

    pngs = []
    for root, _, files in os.walk(args.artifacts_dir):
        for fn in files:
            if fn.endswith(".png"):
                pngs.append(os.path.join(root, fn))
    pngs.sort()
    checked = 0
    failed = 0

    for cur_path in pngs:
        fn = os.path.basename(cur_path)
        profile = None
        for prof in EXPECTED_PROFILES:
            if fn.startswith(prof + "_"):
                profile = prof
                break
        if profile is None:
            continue
        if not any(tag in fn for tag in ("_02_main_shelf", "_02b_reader_initial", "_02c_reader_format_tab", "_02d_reader_after_resize")):
            continue

        w, h, sw, sh, luma = decode_png_luma(cur_path)
        if (w, h) not in EXPECTED_PROFILES[profile]:
            print(f"[VISUAL FAIL] {fn}: bad dimensions {w}x{h} for {profile}", file=sys.stderr)
            failed += 1
            continue
        std = luma_stddev(luma)
        if std < 3.0:
            print(f"[VISUAL FAIL] {fn}: blank/flat screen detected (stddev={std:.2f})", file=sys.stderr)
            failed += 1
            continue

        golden_path = os.path.join(args.golden_dir, fn)
        if not os.path.exists(golden_path):
            if args.init_missing:
                shutil.copy2(cur_path, golden_path)
                print(f"[VISUAL INIT] Saved golden baseline {fn} ({w}x{h}, std={std:.1f})")
                checked += 1
            else:
                print(f"[VISUAL FAIL] Missing golden baseline {golden_path}", file=sys.stderr)
                failed += 1
            continue

        gw, gh, gsw, gsh, gluma = decode_png_luma(golden_path)
        if (gw, gh) != (w, h):
            print(f"[VISUAL FAIL] {fn}: dimension mismatch vs golden ({w}x{h} != {gw}x{gh})", file=sys.stderr)
            failed += 1
            continue

        ssim = compute_ssim(sw, sh, luma, gluma)
        checked += 1
        if ssim < args.min_ssim:
            print(f"[VISUAL FAIL] {fn}: SSIM={ssim:.5f} < {args.min_ssim}", file=sys.stderr)
            failed += 1
        else:
            print(f"[VISUAL PASS] {fn}: {w}x{h} std={std:.1f} SSIM={ssim:.5f}")

    if checked == 0:
        print("[VISUAL FAIL] No matching E-Ink golden screenshots were verified!", file=sys.stderr)
        sys.exit(1)
    if failed > 0:
        sys.exit(1)
    print(f"[VISUAL GATE PASSED] Verified {checked} golden E-Ink screenshots (min SSIM >= {args.min_ssim})")


if __name__ == "__main__":
    main()
