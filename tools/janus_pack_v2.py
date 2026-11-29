#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Janus 拼包（正确版）—— 对齐老汪 unisound_MOD_1.3.12 的实测结构。

## 为什么原来的 janus_pack.py 拼出来的包在这台机器上装不上

原来的做法只是 `dex_bytes + apk_bytes`，不做任何偏移修正。结果产物里：

    PK 起点      = dex 长度
    EOCD.cd_off  = 原厂包里残留的值（相对"原厂 APK 起点"，不是相对整个文件）
    CD 条目.LFH  = 同样残留原厂值

于是 PackageParser 去 `cd_off` 指向的位置找中央目录，找到的是垃圾 →
`PackageParser$PackageParserException: Failed to parse` →
`INSTALL_FAILED_INVALID_APK`。

## 老汪包（能装）的实测特征

    file size      = 33150171
    dex.file_size  = 33150171   ← 故意写成整个文件长度（dex 头撒谎）
    PK 起点        =  8213784   ← 真实 APK 从这里开始
    EOCD.cd_off    = 33139079   ← 等于真实 CD 位置，差值 0
    CD 条目.LFH    = 真实位置

结论：必须把 **EOCD.cd_off** 和 **每个 CD 条目里的 LFH offset**
都加上 `dex_len`（它们原本是相对原厂 APK 起点的）。

## 本工具做的事

1. 读 dex，取 header 里的 file_size 作为真实 dex 长度 N
2. 拼接 out = dex + apk
3. 在 out 里定位 EOCD（文件末尾的 PK\\x05\\x06）
4. 把 EOCD.cd_off += N
5. 从真实 CD 位置遍历每个条目，把 LFH offset += N
6. （可选 --lie-dex-size）把 dex 头 file_size 改成整个文件长度，
   完全复刻老汪的做法；默认开启，因为它对 ART 加载无害且与参考一致。

用法：
    python3 janus_pack_v2.py --dex hub.dex --apk orig.apk --out mod.apk
    python3 janus_pack_v2.py --verify mod.apk
"""
import argparse
import hashlib
import os
import struct
import sys
import zlib
import zipfile

EOCD_SIG = b'PK\x05\x06'
CD_SIG = b'PK\x01\x02'
LFH_SIG = b'PK\x03\x04'


def dex_real_length(data):
    if data[:4] != b'dex\n':
        raise ValueError('前置内容不是 dex：%r' % data[:8])
    file_size = struct.unpack_from('<I', data, 0x20)[0]
    header_size = struct.unpack_from('<I', data, 0x24)[0]
    if header_size != 0x70:
        raise ValueError('dex header_size 异常: 0x%x' % header_size)
    if file_size > len(data):
        raise ValueError('dex 声明长度 %d > 实际 %d' % (file_size, len(data)))
    return file_size


def add_extra_entries(apk_path, extra):
    """往原厂 APK 里追加**资源文件**（不是 class），返回新的 apk 字节。

    ── 为什么需要这一步 ────────────────────────────────────
    paho MQTT 的 `LoggerFactory.getLogger()` 调的是
    `ResourceBundle.getBundle(单参)`，即按 `Locale.getDefault()` 找
    `org/eclipse/paho/client/mqttv3/internal/nls/logcat_<lang>_<country>.properties`。
    这台音箱 `ro.product.locale` = `en` + `CN` → locale `en_CN`，
    而包里的 `logcat.properties` **没有任何语言变体** → 找不到就不回退
    （单参重载的行为）→ `MissingResourceException` → 类 `<clinit>` 炸。

    实测后果：进程崩一次被拉起，devcfg 钩子照常执行、6/6 handler 正常，
    所以它**不阻塞**任何功能，只是日志里一直有一条红字。
    补一份 `logcat_en_CN.properties`（内容同 logcat.properties）即可彻底消掉。

    ── 为什么在拼包阶段加，而不是编 dex ──────────────────────
    properties 是**资源**，D8 不处理；只能往 zip 里塞。
    塞完必须重建 CD/EOCD 并重算所有偏移 —— 下面的 write_zip_entries 负责这件事。

    @param extra  [(name, bytes), ...]
    @return (新 apk 字节, 实际新增的条目名列表)
    """
    src = open(apk_path, 'rb').read()
    infos = []
    import zipfile as _zf
    z = _zf.ZipFile(apk_path)
    names = set(z.namelist())
    for info in z.infolist():
        infos.append((info.filename, z.read(info.filename), info.compress_type))
    z.close()

    added = []
    for name, data in extra:
        if name in names:
            continue
        # properties 是文本，用 DEFLATE（与 paho 原文件一致，省空间）
        infos.append((name, data, _zf.ZIP_DEFLATED))
        added.append(name)

    if not added:
        return src, []

    out = bytearray()
    central = bytearray()
    for name, data, ctype in infos:
        name_b = name.encode('utf-8')
        offset = len(out)
        crc = zlib.crc32(data) & 0xFFFFFFFF
        if ctype == _zf.ZIP_DEFLATED:
            co = zlib.compressobj(9, zlib.DEFLATED, -15)
            comp = co.compress(data) + co.flush()
        else:
            comp = data
        # ---- LFH ----
        out += LFH_SIG
        out += struct.pack('<HHHHHIIIHH', 20, 0, ctype, 0, 0x21, crc,
                           len(comp), len(data), len(name_b), 0)
        out += name_b
        out += comp
        # ---- CD ----
        central += CD_SIG
        central += struct.pack('<HHHHHHIIIHHHHHII', 20, 20, 0, ctype, 0, 0x21,
                               crc, len(comp), len(data), len(name_b), 0, 0,
                               0, 0, 0, offset)
        central += name_b

    cd_off = len(out)
    out += central
    # ---- EOCD ----
    out += EOCD_SIG
    out += struct.pack('<HHHHIIH', 0, 0, len(infos), len(infos),
                       len(central), cd_off, 0)
    return bytes(out), added


def pack(dex_path, apk_path, out_path, lie_dex_size=True, extra_entries=None):
    dex = bytearray(open(dex_path, 'rb').read())
    n = dex_real_length(dex)
    if n != len(dex):
        print('  dex 尾部有 %d 字节冗余，按 header 截断' % (len(dex) - n))
        dex = dex[:n]

    if extra_entries:
        apk, added = add_extra_entries(apk_path, extra_entries)
        if added:
            print('  ＋ 追加资源条目 %d 个：%s' % (len(added), ', '.join(added)))
        else:
            print('  （资源条目已存在，跳过追加）')
    else:
        apk = open(apk_path, 'rb').read()

    if apk[:4] != LFH_SIG:
        raise ValueError('输入的 apk 不是以 PK\\x03\\x04 开头：%r' % apk[:8])

    out = bytearray(dex) + bytearray(apk)
    total = len(out)

    # ---- 定位 EOCD ----
    eocd = out.rfind(EOCD_SIG)
    if eocd < 0:
        raise ValueError('找不到 EOCD')
    total_entries = struct.unpack_from('<H', out, eocd + 10)[0]
    cd_size = struct.unpack_from('<I', out, eocd + 12)[0]
    cd_off = struct.unpack_from('<I', out, eocd + 16)[0]

    # 真实 CD 位置 = EOCD 位置 - CD 大小（与 cd_off 记录无关）
    real_cd = eocd - cd_size
    print('  EOCD @ %d, entries=%d, cd_size=%d' % (eocd, total_entries, cd_size))
    print('  记录 cd_off = %d（原厂残留）' % cd_off)
    print('  真实 CD 位置 = %d' % real_cd)
    print('  dex 长度 N  = %d' % n)

    # 原厂里 cd_off 是相对"原厂 APK 起点"的，所以相对的期望值 = real_cd - n
    expect_rel = real_cd - n
    if cd_off == expect_rel:
        print('  校验：cd_off 确为相对 APK 起点的值 ✓')
    elif cd_off == real_cd:
        print('  ⚠ cd_off 已经是绝对位置，本次不再加 N（避免重复修正）')
        n_shift = 0
    else:
        print('  ⚠ cd_off=%d 既不是相对值(%d)也不是绝对值(%d)，按相对值处理'
              % (cd_off, expect_rel, real_cd))

    shift = n
    if cd_off == real_cd:
        shift = 0

    # ---- 1) 修 EOCD 的 cd_off ----
    new_cd_off = cd_off + shift
    struct.pack_into('<I', out, eocd + 16, new_cd_off)
    print('  ① EOCD.cd_off: %d -> %d' % (cd_off, new_cd_off))

    # ---- 2) 遍历 CD，修每个条目的 LFH offset ----
    pos = real_cd
    fixed = 0
    bad = 0
    for i in range(total_entries):
        if out[pos:pos + 4] != CD_SIG:
            raise ValueError('第 %d 个 CD 条目签名不对 @ %d: %r'
                             % (i, pos, bytes(out[pos:pos + 4])))
        nlen = struct.unpack_from('<H', out, pos + 28)[0]
        elen = struct.unpack_from('<H', out, pos + 30)[0]
        clen = struct.unpack_from('<H', out, pos + 32)[0]
        lfh = struct.unpack_from('<I', out, pos + 42)[0]
        new_lfh = lfh + shift
        name = bytes(out[pos + 46:pos + 46 + nlen]).decode('utf-8', 'replace')
        if out[new_lfh:new_lfh + 4] != LFH_SIG:
            print('     [warn] %s: 新 LFH 偏移 %d 处不是 PK\\x03\\x04' % (name, new_lfh))
            bad += 1
        struct.pack_into('<I', out, pos + 42, new_lfh)
        fixed += 1
        pos += 46 + nlen + elen + clen
    print('  ② CD 条目 LFH 偏移已修 %d 个（异常 %d 个）' % (fixed, bad))

    if pos != eocd:
        print('  ⚠ CD 遍历结束位置 %d != EOCD %d，差 %d' % (pos, eocd, eocd - pos))

    # ---- 3) （默认）把 dex 头 file_size 改成整个文件长度，复刻老汪 ----
    if lie_dex_size:
        old_fs = struct.unpack_from('<I', out, 0x20)[0]
        struct.pack_into('<I', out, 0x20, total)
        print('  ③ dex.file_size: %d -> %d（= 整个文件长度，复刻老汪做法）'
              % (old_fs, total))

    # ---- 4) ★ 重算 dex 头的 signature 与 checksum ----
    # 改了 file_size 之后这两个字段就失效了。若不重算，ART 加载时会直接
    #     Failure to verify dex file '...': Bad checksum (xxx, expected yyy)
    # 然后 ClassNotFoundException —— 表现为「装得上、一跑就崩、Application 都实例化不了」。
    # 老汪的包之所以能跑，是因为它的 dex 是 smali 重新汇编的，头部本来就自洽。
    #
    # dex 头布局：
    #   0x08..0x0B  checksum  = adler32(整段数据[0x0C:])
    #   0x0C..0x1F  signature = SHA-1(整段数据[0x20:])
    fix_dex_header(out, verbose=True)

    if os.environ.get('JANUS_KEEP_DEX_SIZE') == '1':
        # 调试：恢复真实 dex 长度（此时 zip 部分不再被当成 dex 内容）
        struct.pack_into('<I', out, 0x20, n)
        fix_dex_header(out, verbose=False)
        print('  （已按 JANUS_KEEP_DEX_SIZE=1 恢复真实 dex 长度 n=%d）' % n)

    with open(out_path, 'wb') as f:
        f.write(out)
    print('  写出: %s (%d B / %.2f MB)' % (out_path, total, total / 1048576.0))
    print('  md5 : %s' % hashlib.md5(out).hexdigest())
    return out_path


def fix_dex_header(buf, verbose=False):
    """重算 dex 头的 signature(SHA-1) 与 checksum(adler32)。

    dex 头固定 0x70 字节：
        0x00..0x07  magic "dex\\n035\\0" + 保留
        0x08..0x0B  checksum  = adler32(buf[0x0C:])
        0x0C..0x1F  signature = SHA-1(buf[0x20:])
        0x20..0x23  file_size
    两者都是「覆盖其后全部字节」的校验，所以只要动了 file_size（甚至只要
    在 dex 后面接了 APK），就必须重算 —— 否则 ART 报 Bad checksum。
    """
    import hashlib
    import zlib

    sig = hashlib.sha1(bytes(buf[0x20:])).digest()
    buf[0x0C:0x20] = sig
    ck = zlib.adler32(bytes(buf[0x0C:])) & 0xFFFFFFFF
    struct.pack_into('<I', buf, 0x08, ck)
    if verbose:
        print('  ④ signature/checksum 已重算（sha1=%s… adler32=0x%08x）'
              % (sig.hex()[:16], ck))
    return ck, sig


def dex_header_ok(path):
    """检查 dex 头的 signature 与 checksum 是否自洽"""
    import hashlib
    import zlib

    d = open(path, 'rb').read()
    if d[:4] != b'dex\n':
        return None
    stored_ck = struct.unpack_from('<I', d, 0x08)[0]
    stored_sig = d[0x0C:0x20]
    calc_sig = hashlib.sha1(d[0x20:]).digest()
    calc_ck = zlib.adler32(d[0x0C:]) & 0xFFFFFFFF
    return {
        'sig_ok': stored_sig == calc_sig,
        'ck_ok': stored_ck == calc_ck,
        'stored_ck': stored_ck,
        'calc_ck': calc_ck,
    }


def verify(path):
    d = open(path, 'rb').read()
    print('文件: %s' % path)
    print('  总大小: %d B (%.2f MB)' % (len(d), len(d) / 1048576.0))
    print('  头 8 字节: %r' % d[:8])

    if d[:4] != b'dex\n':
        print('  ✗ 不是 Janus 包（没有前置 DEX）')
        return False
    fs = struct.unpack_from('<I', d, 0x20)[0]
    print('  dex.file_size = %d %s' % (
        fs, '(= 整个文件长度，老汪式)' if fs == len(d) else '(= 真实 dex 长度)'))

    pk = d.find(LFH_SIG)
    eocd = d.rfind(EOCD_SIG)
    cd_size = struct.unpack_from('<I', d, eocd + 12)[0]
    cd_off = struct.unpack_from('<I', d, eocd + 16)[0]
    real_cd = eocd - cd_size
    print('  PK 起点 = %d' % pk)
    print('  EOCD @ %d, cd_off = %d, real CD = %d, 差值 = %d'
          % (eocd, cd_off, real_cd, cd_off - real_cd))

    ok = True
    if cd_off != real_cd:
        print('  ✗ cd_off 与真实 CD 位置不符 → 这个包装不上（会 Failed to parse）')
        ok = False
    else:
        print('  ✓ cd_off 正确')

    # dex 头校验（最容易被忽略、后果最严重的一项）
    h = dex_header_ok(path)
    if h is not None:
        if h['sig_ok'] and h['ck_ok']:
            print('  ✓ dex 头 signature/checksum 自洽')
        else:
            print('  ✗ dex 头校验失败：sig_ok=%s ck_ok=%s (stored=0x%08x calc=0x%08x)'
                  % (h['sig_ok'], h['ck_ok'], h['stored_ck'], h['calc_ck']))
            print('    → 装得上但一跑就 ClassNotFoundException / Bad checksum')
            ok = False

    # 逐条校验 LFH
    total = struct.unpack_from('<H', d, eocd + 10)[0]
    pos = real_cd
    badnames = []
    for i in range(total):
        nlen = struct.unpack_from('<H', d, pos + 28)[0]
        elen = struct.unpack_from('<H', d, pos + 30)[0]
        clen = struct.unpack_from('<H', d, pos + 32)[0]
        lfh = struct.unpack_from('<I', d, pos + 42)[0]
        if d[lfh:lfh + 4] != LFH_SIG:
            badnames.append(bytes(d[pos + 46:pos + 46 + nlen]).decode('utf-8', 'replace'))
        pos += 46 + nlen + elen + clen
    if badnames:
        print('  ✗ %d 个条目的 LFH 偏移错误，例如: %s' % (len(badnames), badnames[:3]))
        ok = False
    else:
        print('  ✓ 全部 %d 个条目 LFH 偏移正确' % total)

    try:
        z = zipfile.ZipFile(path)
        bad = z.testzip()
        print('  ZIP CRC: %s' % ('通过' if bad is None else '失败于 ' + str(bad)))
        if bad is not None:
            ok = False
        print('  条目数 = %d，含 classes.dex = %s'
              % (len(z.namelist()), 'classes.dex' in z.namelist()))
    except Exception as e:
        print('  ✗ ZIP 解析失败: %s' % e)
        ok = False
    return ok


def dex_classes_of_front(front_dex_path):
    """列出前置 dex 里定义的类描述符（Lcom/xxx/Yyy;）。

    ★ 为什么不直接用 Dex 解析器：Janus 包里的前置 dex 头部 file_size
      被故意改成了整个文件长度（见 pack 的 lie_dex_size），
      所以不能拿"整个文件"当 dex 解析 —— 要按 header 里的真实长度
      在【拼包之前】单独读 front.dex。
      这也是本函数只接受 front.dex、不接受 apk 的原因。
    """
    d = open(front_dex_path, 'rb').read()
    if d[:4] != b'dex\n':
        raise ValueError('不是 dex: %r' % d[:8])
    import struct

    def u4(o):
        return struct.unpack_from('<I', d, o)[0]

    n_str, o_str = u4(0x38), u4(0x3C)
    o_type = u4(0x44)
    n_type = u4(0x40)
    n_cd, o_cd = u4(0x60), u4(0x64)

    def uleb(p):
        r = 0
        sh = 0
        while True:
            b = d[p]
            p += 1
            r |= (b & 0x7F) << sh
            if not (b & 0x80):
                return r, p
            sh += 7

    def str_at(i):
        # ★ string_id_item 存的是 **相对文件起点** 的数据偏移，
        #   不是相对 string_ids 区。踩过：写成 o_str + 偏移，
        #   所有类名都指向垃圾区，断言恒报"类缺失"。
        p = struct.unpack_from('<I', d, o_str + i * 4)[0]
        _, q = uleb(p)
        e = d.index(b'\x00', q)
        return d[q:e].decode('utf-8', 'replace')

    def type_at(i):
        return str_at(struct.unpack_from('<I', d, o_type + i * 4)[0])

    out = []
    for k in range(n_cd):
        out.append(type_at(struct.unpack_from('<I', d, o_cd + k * 32)[0]))
    return out


def check_front_has(front_dex_path, required):
    """断言前置 dex 里确实有这些类。

    存在意义：改完 Java、忘了重新编译、或 gradle 静默没产出新 dex 时，
    拼出来的包装得上但行为是旧的 —— 这种漂移只靠"构建成功"发现不了。
    这里把它变成硬失败。
    """
    have = set(dex_classes_of_front(front_dex_path))
    missing = [c for c in required if c not in have]
    if missing:
        print('  ✗ 前置 dex 缺少关键类（源码与产物不一致？）')
        for c in missing:
            print('      %s' % c)
        return False
    print('  ✓ 前置 dex 关键类齐全（%d 个中的 %d 个已核）'
          % (len(have), len(required)))
    return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--dex')
    ap.add_argument('--apk')
    ap.add_argument('--out')
    ap.add_argument('--verify')
    ap.add_argument('--no-lie-dex-size', action='store_true',
                    help='不修改 dex 的 file_size 字段')
    ap.add_argument('--add-resource', action='append', default=[],
                    help='追加资源条目：<原名>=<新名>，内容取自原 APK 里的原名。'
                         '可多次。用于修 paho 的 locale 变体缺失')
    ap.add_argument('--require-class', action='append', default=[],
                    help='打包前断言前置 dex 含该类（可多次）。'
                         '传 Java 名或描述符都行，如 com.r1.devcfg.VoiceBridge')
    a = ap.parse_args()

    if a.verify:
        return 0 if verify(a.verify) else 1
    if not (a.dex and a.apk and a.out):
        ap.error('需要 --dex / --apk / --out')
    for p in (a.dex, a.apk):
        if not os.path.exists(p):
            print('不存在: %s' % p)
            return 1
    os.makedirs(os.path.dirname(os.path.abspath(a.out)) or '.', exist_ok=True)
    if a.require_class:
        want = []
        for c in a.require_class:
            if c.startswith('L') and c.endswith(';'):
                want.append(c)
            else:
                want.append('L' + c.replace('.', '/') + ';')
        print('--- 前置 dex 内容断言 ---')
        if not check_front_has(a.dex, want):
            return 1
    extra = []
    if a.add_resource:
        import zipfile as _zf
        z = _zf.ZipFile(a.apk)
        for spec in a.add_resource:
            if '=' not in spec:
                print('  ✗ --add-resource 需要 <原名>=<新名> 形式：%s' % spec)
                return 1
            src_name, dst_name = spec.split('=', 1)
            if src_name not in z.namelist():
                print('  ✗ 原 APK 里没有 %s' % src_name)
                z.close()
                return 1
            data = z.read(src_name)
            extra.append((dst_name, data))
            print('  资源复制计划：%s → %s (%d B)' % (src_name, dst_name, len(data)))
        z.close()
    pack(a.dex, a.apk, a.out, lie_dex_size=not a.no_lie_dex_size,
         extra_entries=extra)
    print('\n--- 自检 ---')
    return 0 if verify(a.out) else 1


if __name__ == '__main__':
    sys.exit(main())
