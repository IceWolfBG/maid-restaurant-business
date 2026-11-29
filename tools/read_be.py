import sys, zlib, gzip, io, json, os

class R:
    def __init__(self, b):
        self.b = b; self.i = 0
    def u1(self):
        v = self.b[self.i]; self.i += 1; return v
    def i1(self):
        v = self.b[self.i]; self.i += 1
        return v - 256 if v > 127 else v
    def u2(self):
        v = int.from_bytes(self.b[self.i:self.i+2], 'big'); self.i += 2; return v
    def i2(self):
        return self.u2() - 65536 if self.u2_hint() else 0
    def u2_hint(self):
        return False
    def i4(self):
        v = int.from_bytes(self.b[self.i:self.i+4], 'big', signed=True); self.i += 4; return v
    def i8(self):
        v = int.from_bytes(self.b[self.i:self.i+8], 'big', signed=True); self.i += 8; return v
    def f4(self):
        import struct
        v = struct.unpack('>f', self.b[self.i:self.i+4])[0]; self.i += 4; return v
    def f8(self):
        import struct
        v = struct.unpack('>d', self.b[self.i:self.i+8])[0]; self.i += 8; return v
    def s(self):
        n = self.u2(); v = self.b[self.i:self.i+n].decode('utf-8', 'replace'); self.i += n; return v
    def arr(self, n):
        v = self.b[self.i:self.i+n]; self.i += n; return v

def payload(r, t):
    if t == 0: return None
    if t == 1: return r.i1()
    if t == 2: return int.from_bytes(r.arr(2), 'big', signed=True)
    if t == 3: return r.i4()
    if t == 4: return r.i8()
    if t == 5: return r.f4()
    if t == 6: return r.f8()
    if t == 7:
        n = r.i4(); return list(r.arr(n))
    if t == 8:
        n = r.u2(); return r.arr(n).decode('utf-8', 'replace')
    if t == 9:
        et = r.u1(); n = r.i4()
        return [payload(r, et) for _ in range(n)]
    if t == 10:
        d = {}
        while True:
            tt = r.u1()
            if tt == 0: return d
            name = r.s()
            d[name] = payload(r, tt)
    if t == 11:
        n = r.i4(); return [r.i4() for _ in range(n)]
    if t == 12:
        n = r.i4(); return [r.i8() for _ in range(n)]
    raise ValueError('type %d' % t)

def read_chunk(path, cx, cz):
    with open(path, 'rb') as f:
        data = f.read()
    idx = (cx & 31) + (cz & 31) * 32
    off = int.from_bytes(data[idx*4:idx*4+3], 'big') * 4096
    if off == 0: return None
    ln = int.from_bytes(data[off:off+4], 'big', signed=True)
    ctype = data[off+4]
    raw = data[off+5:off+4+ln]
    if ctype == 2: raw = zlib.decompress(raw)
    elif ctype == 1: raw = gzip.decompress(raw)
    elif ctype != 3: raise ValueError('ctype %d' % ctype)
    r = R(raw)
    t = r.u1()
    name = r.s()
    return payload(r, t)

if __name__ == '__main__':
    path = sys.argv[1]
    cx = int(sys.argv[2]); cz = int(sys.argv[3])
    ch = read_chunk(path, cx, cz)
    out = []
    for be in ch.get('block_entities', []):
        x, y, z = be.get('x'), be.get('y'), be.get('z')
        if (x, y, z) != (int(sys.argv[4]), int(sys.argv[5]), int(sys.argv[6])): continue
        out.append(be)
    print(json.dumps(out, ensure_ascii=False, default=str, indent=1)[:6000])
