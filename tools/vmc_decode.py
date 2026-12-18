#!/usr/bin/env python3
"""Decode a /vmc snapshot of the data render (lan 5x3 or wan 4x2) into the picture the client shows.

  python3 -I tools/vmc_decode.py <snapshot-dir> [--palette vanilla_map_colors.json] [--ref ref.png]

Pure Python port of the client post effect minecraft:vmc_data(_lan), passes words -> mbstart ->
blocks -> coefs -> rows -> idct (pack/assets/minecraft/shaders/post/vmc_vlc_*.fsh), starting from
the map colour ids the server sent instead of from the camera image (the seed/fit/persp/align/
extract passes only find the wall on screen). Same maths, including the 1/16 rounding of the rows
pass and the 8-bit store of the img target, so the output is what the shader produces from a
perfectly read wall.
Writes in <snapshot-dir>: decoded.png (canvas), wall.png (the maps as a vanilla client draws them),
decode.txt (q, bits used, macroblock errors, PSNR against --ref if given).
"""
import sys, os, re, json, math, struct, zlib

# --- format (src/main/resources/natives/vmc_data.h) ---
LAYOUTS = {  # (maps_x, maps_y): wall_w, wall_h, data_x0, data_y0, dw, dh, sx, sy, canvas_w, canvas_h
    (5, 3): (640, 384, 9, 9, 622, 366, 77, 45, 1232, 720),
    (4, 2): (512, 256, 9 + 32, 9, 430, 238, 53, 29, 848, 464),
}
ALPHA, QB_BITS, ROW_BITS, LEN_BITS, Q_OFF, Q_DIV = 244, 8, 21, 11, 107, 32
ZZ_U = [0, 1, 0, 0, 1, 2, 3, 2, 1, 0, 0, 1, 2, 3, 4, 5, 4, 3, 2, 1, 0, 0, 1, 2, 3, 4, 5, 6, 7, 6, 5, 4, 3, 2, 1, 0, 1, 2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 3, 2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 5, 6, 7, 7, 6, 7]
ZZ_V = [0, 0, 1, 2, 1, 0, 0, 1, 2, 3, 4, 3, 2, 1, 0, 0, 1, 2, 3, 4, 5, 6, 5, 4, 3, 2, 1, 0, 0, 1, 2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 3, 2, 1, 2, 3, 4, 5, 6, 7, 7, 6, 5, 4, 3, 4, 5, 6, 7, 7, 6, 5, 6, 7, 7]
QY = [16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99]
QC = [17, 18, 24, 47, 99, 99, 99, 99, 18, 21, 26, 66, 99, 99, 99, 99, 24, 26, 56, 99, 99, 99, 99, 99, 47, 66] + [99] * 38

# Huffman tables read from the encoder's own header (VD_HUF_LEN / VD_HUF_CODE): the shader's
# LIM/FIRST/OFF/VALS tables are generated from the same data, so this is the reference.
HEADER = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'src', 'main', 'resources', 'natives', 'vmc_data.h')

def load_huff(path):
    txt = open(path).read()
    def arr(name):
        body = txt[txt.index(name):]; body = body[body.index('{') + 1:]
        depth, i = 1, 0
        while depth:
            depth += {'{': 1, '}': -1}.get(body[i], 0); i += 1
        return [[int(x) for x in re.findall(r'-?\d+', blk)] for blk in re.findall(r'\{([^{}]*)\}', body[:i - 1])]
    lens, codes = arr('VD_HUF_LEN[4][256]'), arr('VD_HUF_CODE[4][256]')
    tables = []
    for t in range(4):
        tables.append({(L, codes[t][sym]): sym for sym, L in enumerate(lens[t]) if L})
    return tables
HUFF = load_huff(HEADER)

def basis(n_out, half):  # DM (8 px) or DTC (16 px, x = pixel / 2 - 0.25), [u][pixel]
    out = []
    for u in range(8):
        a = math.sqrt(1 / 8) if u == 0 else math.sqrt(2 / 8)
        row = []
        for p in range(n_out):
            x = p / 2 - 0.25 if half else p
            row.append(a * math.cos((2 * x + 1) * u * math.pi / 16))
        out.append(row)
    return out
DM, DTC = basis(8, False), basis(16, True)

class Bits:
    def __init__(self, words):
        self.total = 31 * len(words)
        big = 0
        for w in words:
            big = (big << 31) | (w & 0x7FFFFFFF)
        self.buf = big.to_bytes((self.total + 7) // 8 + 8, 'big')   # bits left-aligned after a shift
        self.pad = len(self.buf) * 8 - self.total                     # leading zero bits
    def get(self, n, k):
        n += self.pad
        b0, b1 = n >> 3, (n + k + 7) >> 3
        v = int.from_bytes(self.buf[b0:b1], 'big')
        return (v >> ((b1 << 3) - n - k)) & ((1 << k) - 1)

def huff(bits, t, n):
    for L in range(1, 17):
        s = HUFF[t].get((L, bits.get(n, L)))
        if s is not None:
            return s, n + L
    return -1, n + 16

def amp(bits, n, s):
    if s <= 0: return 0, n
    v = bits.get(n, s)
    return (v - (1 << s) + 1 if v < (1 << (s - 1)) else v), n + s

def decode(wall, cols, rows, prev=None):
    # prev = image deja affichee (meme taille) : un macrobloc de longueur 0 (mcmm --skip) la garde
    W, H, X0, Y0, DW, DH, SX, SY, CW, CH = LAYOUTS[(cols, rows)]
    nwords = DW * DH // 4
    sym = lambda c: max(0, min(ALPHA - 1, wall[(Y0 + c // DW) * W + X0 + c % DW] - 4))
    words = []
    for w in range(nwords):
        v = 0
        for i in range(3, -1, -1):
            v = v * ALPHA + sym(4 * w + i)
        words.append(v)
    bits = Bits(words)
    q = bits.get(0, QB_BITS); s = 2.0 ** ((q - Q_OFF) / Q_DIV)
    p0 = QB_BITS + SY * ROW_BITS; data0 = p0 + SX * SY * LEN_BITS
    img = bytearray(CW * CH * 3); errors = 0; end_bit = 0
    for my in range(SY):
        n_row = data0 + bits.get(QB_BITS + my * ROW_BITS, ROW_BITS)
        n = n_row
        for mx in range(SX):
            ln = bits.get(p0 + (my * SX + mx) * LEN_BITS, LEN_BITS)
            if ln == 0:                      # macrobloc saute : rien dans le flux
                if prev is not None:
                    for ly in range(16):
                        o = ((my * 16 + ly) * CW + mx * 16) * 3
                        img[o:o + 48] = prev[o:o + 48]
                continue
            start = n
            blocks = []; dcy = 0
            for j in range(6):
                cat, n = huff(bits, 0 if j < 4 else 1, n)
                v, n = amp(bits, n, cat)
                if j < 4:
                    dcy = v if j == 0 else dcy + v; dc = dcy
                else:
                    dc = v
                c = {0: dc} if dc else {}
                i = 1; t = 2 if j < 4 else 3
                for _ in range(80):
                    if i >= 64: break
                    sy_, n = huff(bits, t, n)
                    if sy_ <= 0: break
                    if sy_ == 0xF0: i += 16; continue
                    i += sy_ >> 4
                    val, n = amp(bits, n, sy_ & 15)
                    if i < 64 and val: c[i] = val
                    i += 1
                blocks.append(c)
            if n - start != ln: errors += 1
            n = start + ln; end_bit = max(end_bit, n)
            put_mb(img, CW, mx, my, blocks, s)
    return img, CW, CH, q, end_bit, bits.total, errors

def put_mb(img, CW, mx, my, blocks, s):
    # rows pass: t[v][x] rounded to 1/16 (16-bit), then idct pass, YCbCr full range -> RGB, 8-bit store
    def rows_pass(c, luma):
        B = DM if luma else DTC; npx = 8 if luma else 16; Q = QY if luma else QC
        t = [[0.0] * npx for _ in range(8)]
        for z, val in c.items():
            u, v = ZZ_U[z], ZZ_V[z]; k = val * Q[v * 8 + u] * s; Bu = B[u]; tv = t[v]
            for x in range(npx): tv[x] += k * Bu[x]
        return [[max(-32768, min(32767, math.floor(x * 16 + 0.5))) / 16 for x in r] for r in t]
    ty = [rows_pass(blocks[b], True) for b in range(4)]
    tc = [rows_pass(blocks[4 + k], False) for k in range(2)]
    for ly in range(16):
        for lx in range(16):
            b = (ly // 8) * 2 + lx // 8; x, y_ = lx % 8, ly % 8
            Y = 128.0 + sum(DM[v][y_] * ty[b][v][x] for v in range(8))
            cb = sum(DTC[v][ly] * tc[0][v][lx] for v in range(8))
            cr = sum(DTC[v][ly] * tc[1][v][lx] for v in range(8))
            rgb = (Y + 1.402 * cr, Y - 0.344136 * cb - 0.714136 * cr, Y + 1.772 * cb)
            o = ((my * 16 + ly) * CW + mx * 16 + lx) * 3
            for k in range(3):
                img[o + k] = int(round(min(255.0, max(0.0, rgb[k]))))

def png(path, w, h, rgb):
    raw = b''.join(b'\x00' + bytes(rgb[y * w * 3:(y + 1) * w * 3]) for y in range(h))
    chunk = lambda t, d: struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d) & 0xffffffff)
    open(path, 'wb').write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0))
                           + chunk(b'IDAT', zlib.compress(raw, 6)) + chunk(b'IEND', b''))

def read_png_rgb(path):
    data = open(path, 'rb').read(); pos = 8; idat = b''; w = h = 0
    while pos < len(data):
        ln, t = struct.unpack('>I4s', data[pos:pos + 8]); body = data[pos + 8:pos + 8 + ln]; pos += 12 + ln
        if t == b'IHDR': w, h, bd, ct = struct.unpack('>IIBB', body[:10]); assert bd == 8 and ct in (2, 6)
        elif t == b'IDAT': idat += body
    bpp = 3 if ct == 2 else 4; raw = zlib.decompress(idat); stride = w * bpp; out = bytearray(); prev = bytearray(stride)
    for y in range(h):
        f = raw[y * (stride + 1)]; line = bytearray(raw[y * (stride + 1) + 1:(y + 1) * (stride + 1)])
        for i in range(stride):
            a = line[i - bpp] if i >= bpp else 0; b = prev[i]; c = prev[i - bpp] if i >= bpp else 0
            if f == 1: line[i] = (line[i] + a) & 255
            elif f == 2: line[i] = (line[i] + b) & 255
            elif f == 3: line[i] = (line[i] + (a + b) // 2) & 255
            elif f == 4:
                p = a + b - c; pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[i] = (line[i] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        prev = line
        for x in range(w): out += line[x * bpp:x * bpp + 3]
    return w, h, out

def wall_png(path, wall, W, H, palette):
    cols = json.load(open(palette))['colorList']; shade = (180, 220, 255, 135); lut = [(0, 0, 0)] * 256
    for k, hexv in cols.items():
        base = int(k); r, g, b = int(hexv[1:3], 16), int(hexv[3:5], 16), int(hexv[5:7], 16)
        for sh in range(4):
            if base * 4 + sh < 256: lut[base * 4 + sh] = (r * shade[sh] // 255, g * shade[sh] // 255, b * shade[sh] // 255)
    rgb = bytearray()
    for v in wall: rgb += bytes(lut[v])
    png(path, W, H, rgb)

def main():
    d = sys.argv[1]; args = sys.argv[2:]
    meta = dict(l.split('=', 1) for l in open(os.path.join(d, 'meta.txt')).read().split('\n') if '=' in l)
    cols, rows = int(meta['cols']), int(meta['rows']); wall = open(os.path.join(d, 'wall_ids.bin'), 'rb').read()
    W, H = LAYOUTS[(cols, rows)][:2]
    if '--palette' in args: wall_png(os.path.join(d, 'wall.png'), wall, W, H, args[args.index('--palette') + 1])
    img, CW, CH, q, end_bit, total, errors = decode(wall, cols, rows)
    png(os.path.join(d, 'decoded.png'), CW, CH, img)
    rep = [f'q={q}', f'bits_used={end_bit}', f'capacity_bits={total}', f'fill={100 * end_bit / total:.1f}%',
           f'macroblock_length_mismatches={errors}']
    if '--ref' in args:
        rw, rh, ref = read_png_rgb(args[args.index('--ref') + 1])
        assert (rw, rh) == (CW, CH), f'ref is {rw}x{rh}, decoded is {CW}x{CH}'
        mse = sum((a - b) ** 2 for a, b in zip(img, ref)) / len(img)
        rep.append(f'psnr_db={10 * math.log10(255 ** 2 / mse):.2f}' if mse else 'psnr_db=inf')
    open(os.path.join(d, 'decode.txt'), 'w').write('\n'.join(rep) + '\n'); print(' '.join(rep))

if __name__ == '__main__':
    main()
