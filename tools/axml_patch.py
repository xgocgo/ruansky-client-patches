#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""最小 AXML（二进制 AndroidManifest.xml）属性修补器。

只做一件事：按属性名定位 android:xxx 的 typedValue.data 并改写，
不改变任何块长度，因此原文件布局保持有效。
"""
import struct
import sys

RES_STRING_POOL = 0x0001
RES_XML_START_ELEMENT = 0x0102


def parse_string_pool(data, off):
    typ, hsz, size = struct.unpack_from("<HHI", data, off)
    if typ != RES_STRING_POOL:
        raise ValueError("not a string pool at %d" % off)
    count, style_count, flags, strings_start, styles_start = struct.unpack_from(
        "<IIIII", data, off + 8)
    utf8 = (flags & 0x100) != 0
    offsets = list(struct.unpack_from("<%dI" % count, data, off + hsz))
    base = off + strings_start
    out = []
    for o in offsets:
        p = base + o
        if utf8:
            n = data[p]
            p += 1
            if n & 0x80:
                p += 1
            n2 = data[p]
            p += 1
            if n2 & 0x80:
                n2 = ((n2 & 0x7F) << 8) | data[p]
                p += 1
            out.append(data[p:p + n2].decode("utf-8", "replace"))
        else:
            n = struct.unpack_from("<H", data, p)[0]
            p += 2
            if n & 0x8000:
                n2 = struct.unpack_from("<H", data, p)[0]
                p += 2
                n = ((n & 0x7FFF) << 16) | n2
            out.append(data[p:p + n * 2].decode("utf-16-le", "replace"))
    return out, size


def patch(data, overrides):
    """overrides: {属性名: (dataType, dataInt)} -> (newBytes, found:dict)"""
    buf = bytearray(data)
    strings, _ = parse_string_pool(buf, 8)
    found = {}
    off = 8
    total = len(buf)
    while off + 8 <= total:
        typ, hsz, size = struct.unpack_from("<HHI", buf, off)
        if size <= 0:
            break
        if typ == RES_XML_START_ELEMENT:
            # 元素头: chunk(8) + lineNumber(4) + comment(4) = 16
            body = off + 16
            ns, name, attr_start, attr_size, attr_count = struct.unpack_from(
                "<IIHHH", buf, body)
            aoff = body + attr_start
            for i in range(attr_count):
                p = aoff + i * attr_size
                a_ns, a_name, a_raw = struct.unpack_from("<III", buf, p)
                v_size, v_res0, v_type, v_data = struct.unpack_from("<HBBI", buf, p + 12)
                label = strings[a_name] if a_name < len(strings) else None
                if label in overrides:
                    ntype, ndata = overrides[label]
                    struct.pack_into("<HBBI", buf, p + 12, v_size, v_res0, ntype, ndata)
                    found[label] = (v_type, v_data, ntype, ndata)
        off += size
    return bytes(buf), found


if __name__ == "__main__":
    src = sys.argv[1]
    dst = sys.argv[2]
    data = open(src, "rb").read()
    # allowBackup=false, versionCode=2（INT_BOOLEAN=0x12, INT_DEC=0x10）
    vc = int(sys.argv[3]) if len(sys.argv) > 3 else 2
    new, hit = patch(data, {
        "allowBackup": (0x12, 0),
        "versionCode": (0x10, vc),
    })
    open(dst, "wb").write(new)
    for k, v in hit.items():
        print("patched %s: type 0x%02x data 0x%08x -> type 0x%02x data 0x%08x" % (k, v[0], v[1], v[2], v[3]))
