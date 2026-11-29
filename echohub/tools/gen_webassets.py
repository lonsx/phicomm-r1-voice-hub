#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 assets/webui 下的 4 个文件转成 Java 字符串常量类。

为什么必须这么做：
    Janus 只保证 **dex 部分**绕过 v1 签名校验，assets 部分仍受签名保护。
    直接修改 APK 里的 assets 会导致签名不符（安装失败或运行时校验不过）。

所以 WebUI 必须编进 dex —— 4 个文本文件 ≈ 42KB，只增加常量池，不影响方法数。

用法：
    python3 gen_webassets.py            # 生成到 src/main/java/com/r1/hub/ui/WebAssets.java
"""
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROJ_ROOT = os.path.dirname(ROOT)
VER_FILE = os.path.join(PROJ_ROOT, 'version.properties')
WEB = os.path.join(ROOT, 'src', 'main', 'assets', 'webui')
OUT = os.path.join(ROOT, 'src', 'main', 'java', 'com', 'r1', 'hub', 'ui', 'WebAssets.java')


def load_version():
    ver = '1.3.32'
    code = 32
    if os.path.exists(VER_FILE):
        with open(VER_FILE, encoding='utf-8') as f:
            for line in f:
                s = line.strip()
                if not s or s.startswith('#') or '=' not in s:
                    continue
                k, v = s.split('=', 1)
                k, v = k.strip(), v.strip()
                if k == 'hubVersion' and v:
                    ver = v
                elif k == 'hubCode' and v.isdigit():
                    code = int(v)
    return ver, code

# 只处理这 4 个文件，避免把临时文件也编进去
FILES = [
    ('INDEX', 'index.html', 'text/html; charset=utf-8'),
    ('JS', 'app.js', 'application/javascript; charset=utf-8'),
    ('CSS', 'app.css', 'text/css; charset=utf-8'),
    ('UI_JSON', 'ui.json', 'application/json; charset=utf-8'),
]


def java_escape(text):
    """把文本转成 Java 字符串字面量的内容（不含两侧引号）。

    用 \\uXXXX 转义所有非 ASCII 字符 —— 这样生成的文件纯 ASCII，
    编译时不会因 javac 的 -encoding 设置不同而乱码。

    ★ 必须额外处理 `*/`：JavaScript 里的块注释结尾 `*/` 如果原样出现在
      Java 字符串里，会**提前终止**包裹这段常量的 `/** 第 N 段 */` 文档注释，
      后面的引号就被当成了注释内容 → javac 报「未结束的字符串字面量」，
      而且报错位置指向别的行，极难排查（实测在 JS_9 开头，
      内容恰好是 `/* 局域网发现…*/`）。
      转义成 \\u002a/ 即可，Java 编译后回到同一个字符，内容不变。
    """
    out = []
    n = len(text)
    for i, ch in enumerate(text):
        o = ord(ch)
        if ch == '"':
            out.append('\\"')
        elif ch == '\\':
            out.append('\\\\')
        elif ch == '\n':
            out.append('\\n')
        elif ch == '\r':
            out.append('\\r')
        elif ch == '\t':
            out.append('\\t')
        elif ch == '*' and i + 1 < n and text[i + 1] == '/':
            # 见上：防止提前闭合 javac 的块注释
            out.append('\\u002a')
        elif 0x20 <= o < 0x7F:
            out.append(ch)
        elif o > 0xFFFF:
            # 补充平面字符（emoji 等）必须拆成 UTF-16 代理对，
            # 写成单个 \\uXXXX 会被 Java 当成非法转义（踩过：🔊 变成 \u1f50a）
            o -= 0x10000
            out.append('\\u%04x' % (0xD800 + (o >> 10)))
            out.append('\\u%04x' % (0xDC00 + (o & 0x3FF)))
        else:
            out.append('\\u%04x' % o)
    return ''.join(out)


def build_concat_tree_simple(lines, prefix, count):
    """N 个分片两两归并成一条表达式，中间层落成常量，避免 <clinit> 超 64KB。"""
    if count <= 1:
        return '%s0' % prefix
    level = ['%s%d' % (prefix, i) for i in range(count)]
    gen = 0
    while len(level) > 1:
        nxt = []
        for i in range(0, len(level), 2):
            if i + 1 >= len(level):
                nxt.append(level[i])
                continue
            expr = '%s + %s' % (level[i], level[i + 1])
            if len(level) > 2:
                name = 'C%d_%d' % (gen, i // 2)
                lines.append('    private static final String %s = %s;' % (name, expr))
                nxt.append(name)
            else:
                nxt.append(expr)
        level = nxt
        gen += 1
    return level[0]


def build_concat_tree(lines, const, count):
    """把 N 个分片两两归并成一条表达式，并输出中间 static final 常量。

    为什么不直接 S0+S1+...+SN：
      单个方法的字节码上限是 64KB。10 个 ~10KB 的 String 常量一次相加，
      生成的 <clinit> 会超限，javac 报错位置还指向中间某个 `JS_8 +`，
      极难看出真正原因是"拼接方式"，而不是某一段内容有问题（踩过）。

    归并成树后，每层只做两个操作数相加，<clinit> 保持很小。
    """
    if count <= 1:
        return '%s_0' % const
    level = ['%s_%d' % (const, i) for i in range(count)]
    gen = 0
    while len(level) > 1:
        nxt = []
        for i in range(0, len(level), 2):
            if i + 1 >= len(level):
                nxt.append(level[i])
                continue
            expr = '%s + %s' % (level[i], level[i + 1])
            if len(level) > 2:
                # 中间层落成常量，别把整棵树都摊进 <clinit>
                name = '%s_C%d_%d' % (const, gen, i // 2)
                lines.append('    private static final String %s = %s;' % (name, expr))
                nxt.append(name)
            else:
                nxt.append(expr)
        level = nxt
        gen += 1
    return level[0]


def split_chunks(s, size):
    """把文本切成若干段，每段各自转义成一个 Java 字符串常量。

    ★ 两个硬约束，都必须按**字节**算，不能按字符数：

      ① 单个 Java 字符串字面量在 class 文件的常量池里上限 65535 **字节**
         （CONSTANT_Utf8 的 length 是 u2）。中文转义成 \\uXXXX 后一个字符
         变 6 字节，所以字符数上限只有 ~10900。之前按 20000 字符切，
         转义后 12 万字节，javac 直接把字面量截断 → 报
         「未结束的字符串字面量」（在 `JS_2 +` 那一行，非常误导）。
      ② 必须**按行切**。原来 `s[i:i+20000]` 硬切会让切点落在语句中间，
         生成半个字面量。按行切之后每段都是完整若干行，拼回来逐字节一致。

    每段控制在 10000 字节以内，留足余量。
    """
    limit = 10000          # 转义后字节上限（≪ 65535）
    lines = s.splitlines(True)   # 保留行尾，拼回去才不丢换行
    chunks = []
    cur = []
    cur_len = 0
    for ln in lines:
        e = java_escape(ln)
        e_len = len(e.encode('utf-8'))
        if cur_len + e_len > limit and cur:
            chunks.append(''.join(cur))
            cur = []
            cur_len = 0
        if e_len > limit:
            # 单行本身就超限（压缩过的 js 常见），按字符硬切但避开 \uXXXX 中间
            if cur:
                chunks.append(''.join(cur))
                cur = []
                cur_len = 0
            step = 1500          # 1500 字符 × 6 字节 = 9000 字节，安全
            for k in range(0, len(ln), step):
                chunks.append(ln[k:k + step])
            continue
        cur.append(ln)
        cur_len += e_len
    if cur:
        chunks.append(''.join(cur))
    return chunks or ['']


def gen():
    """每个资源文件生成**一个独立的顶层类**（WebRes$JS / WebRes$CSS …）。

    ★ 为什么必须拆类，而不是全塞进 WebAssets 一个类：
      Java 的**常量池总大小**也有上限（class 文件结构限制）。
      app.js 转义成 \\uXXXX 后约 40 万字节，单独一个类根本装不下，
      javac 会在「拼接那一行」报「未结束的字符串字面量」——
      这个报错完全误导人，实测排查了很久（分段单独编译都 OK，
      合在一起就挂，说明是总量问题）。
      拆成每文件一个类后，每个类的常量池只装自己的内容，互不影响。
    """
    if not os.path.isdir(WEB):
        print('找不到目录: %s' % WEB)
        return 1

    out_dir = os.path.dirname(OUT)
    os.makedirs(out_dir, exist_ok=True)

    hub_ver, hub_code = load_version()
    bv_path = os.path.join(out_dir, 'BuildVersion.java')
    with open(bv_path, 'w', encoding='ascii') as f:
        f.write(
            'package com.r1.hub.ui;\n\n'
            '/** Single-source build version generated from version.properties. */\n'
            'public final class BuildVersion {\n'
            '    public static final String VERSION = "%s";\n'
            '    public static final int CODE = %d;\n'
            '    private BuildVersion() { }\n'
            '}\n' % (java_escape(hub_ver), hub_code)
        )

    manifests = []
    written = [bv_path]

    for const, fname, ctype in FILES:
        path = os.path.join(WEB, fname)
        if not os.path.exists(path):
            print('缺少文件: %s' % path)
            return 1
        with open(path, encoding='utf-8') as f:
            text = f.read()
        if fname == 'ui.json':
            try:
                uj = json.loads(text)
                uj['ver'] = hub_ver
                text = json.dumps(uj, ensure_ascii=False, indent=2) + '\n'
            except Exception:
                pass

        base_cls = 'WebRes' + const[0] + const[1:].lower().replace('_', '')
        chunks = split_chunks(text, 20000)

        # ★ 单类常量池也有限：实测 97KB 的源码就装不下 67K 字的 app.js，
        #   javac 报「未结束的字符串字面量」且指向汇总那一行，极具误导性。
        #   所以再按「每类最多 MAX_PARTS 段」拆成 WebResJs0/1/2…，
        #   每个子类只扛约 2 万字符，最后用 base_cls 汇总。
        MAX_PARTS = 2
        groups = [chunks[i:i + MAX_PARTS] for i in range(0, len(chunks), MAX_PARTS)]
        sub_classes = []
        for gi, grp in enumerate(groups):
            sub = (base_cls + str(gi)) if len(groups) > 1 else base_cls
            sub_classes.append(sub)
            sl = []
            sl.append('package com.r1.hub.ui;')
            sl.append('')
            sl.append('/**')
            sl.append(' * %s 片段 %d/%d（自动生成，勿手改）。' % (fname, gi + 1, len(groups)))
            sl.append(' */')
            sl.append('public final class %s {' % sub)
            sl.append('')
            for idx, ch in enumerate(grp):
                sl.append('    /** 段 %d（%d 字符） */' % (gi * MAX_PARTS + idx + 1, len(ch)))
                sl.append('    private static final String P%d = "%s";'
                          % (idx, java_escape(ch)))
            sl.append('')
            tree = build_concat_tree_simple(sl, 'P', len(grp))
            sl.append('    public static final String TEXT = %s;' % tree)
            sl.append('')
            sl.append('    private %s() { }' % sub)
            sl.append('}')
            sl.append('')
            body = '\n'.join(sl) + '\n'
            body = ''.join(c if ord(c) < 128 else '\\u%04x' % ord(c) for c in body)
            fp = os.path.join(out_dir, sub + '.java')
            with open(fp, 'w', encoding='ascii') as f:
                f.write(body)
            written.append(fp)

        # 多子类时，再补一个汇总类 base_cls，提供 text() 把子类拼起来。
        # 只做 concat 不持有字面量，常量池很小。
        if len(sub_classes) > 1:
            al = []
            al.append('package com.r1.hub.ui;')
            al.append('')
            al.append('/**')
            al.append(' * %s 汇总（自动生成，勿手改）。' % fname)
            al.append(' */')
            al.append('public final class %s {' % base_cls)
            al.append('')
            al.append('    private %s() { }' % base_cls)
            al.append('')
            al.append('    /** 完整内容 */')
            al.append('    public static String text() {')
            # 用 StringBuilder 逐段 append，避免长串 + 链吃掉常量池与字节码
            al.append('        StringBuilder sb = new StringBuilder(%d);' % (len(text) + 64))
            for sub in sub_classes:
                al.append('        sb.append(%s.TEXT);' % sub)
            al.append('        return sb.toString();')
            al.append('    }')
            al.append('}')
            al.append('')
            body = '\n'.join(al) + '\n'
            body = ''.join(c if ord(c) < 128 else '\\u%04x' % ord(c) for c in body)
            fp = os.path.join(out_dir, base_cls + '.java')
            with open(fp, 'w', encoding='ascii') as f:
                f.write(body)
            written.append(fp)

        manifests.append((base_cls, sub_classes, fname, ctype))
        print('  %-12s %-12s %7d 字符  %2d 段  → %d 个子类'
              % (const, fname, len(text), len(chunks), len(sub_classes)))
        continue

        lines = []
        lines.append('package com.r1.hub.ui;')
        lines.append('')
        lines.append('/**')
        lines.append(' * %s 内容（自动生成，勿手改）。' % fname)
        lines.append(' *')
        lines.append(' * <p>生成器：echohub/tools/gen_webassets.py')
        lines.append(' * <p>一个资源一个类，避免单个类常量池超限。')
        lines.append(' */')
        lines.append('public final class %s {' % cls)
        lines.append('')
        for idx, ch in enumerate(chunks):
            lines.append('    /** %s 第 %d/%d 段（%d 字符） */'
                         % (fname, idx + 1, len(chunks), len(ch)))
            lines.append('    private static final String P%d = "%s";'
                         % (idx, java_escape(ch)))
        lines.append('')
        # 分片不多（每段 <=10000 字节，总 <40 万 => <=40 段），
        # 用树形拼接保证 <clinit> 不超 64KB 字节码
        tree = build_concat_tree_simple(lines, 'P', len(chunks))
        lines.append('    /** 完整内容 */')
        lines.append('    public static final String TEXT = %s;' % tree)
        lines.append('')
        lines.append('    private %s() { }' % cls)
        lines.append('}')
        lines.append('')

        body = '\n'.join(lines) + '\n'
        body = ''.join(c if ord(c) < 128 else '\\u%04x' % ord(c) for c in body)
        fpath = os.path.join(out_dir, cls + '.java')
        with open(fpath, 'w', encoding='ascii') as f:
            f.write(body)
        written.append(fpath)
        manifests.append((cls, fname, ctype))
        print('  %-12s %-12s %7d 字符  %2d 段  → %s.java'
              % (const, fname, len(text), len(chunks), cls))

    # ---- 汇总类：只做 path → 内容 / MIME 的映射 ----
    lines = []
    lines.append('package com.r1.hub.ui;')
    lines.append('')
    lines.append('import java.util.HashMap;')
    lines.append('import java.util.Map;')
    lines.append('')
    lines.append('/**')
    lines.append(' * WebUI 静态资源入口（自动生成，勿手改）。')
    lines.append(' *')
    lines.append(' * <p>生成器：echohub/tools/gen_webassets.py')
    lines.append(' * <p>源目录：echohub/src/main/assets/webui/')
    lines.append(' *')
    lines.append(' * <p>为什么不放 APK 的 assets：Janus 只让 dex 绕过 v1 签名校验，')
    lines.append(' * assets 仍受保护，改动会导致签名不符。编进 dex 是唯一稳妥做法。')
    lines.append(' *')
    lines.append(' * <p>为什么内容分散在 WebResXxx 里：单个类的常量池装不下整份 app.js。')
    lines.append(' */')
    lines.append('public final class WebAssets {')
    lines.append('')
    lines.append('    private WebAssets() { }')
    lines.append('')
    lines.append('    private static final Map<String, String> MIME = new HashMap<String, String>();')
    lines.append('')
    lines.append('    static {')
    for base, subs, fname, ctype in manifests:
        lines.append('        MIME.put("/%s", "%s");' % (fname, ctype))
    lines.append('    }')
    lines.append('')
    lines.append('    /** path -> content; null if absent */')
    lines.append('    public static String content(String path) {')
    lines.append('        if (path == null) return null;')
    lines.append('        if (!path.startsWith("/")) path = "/" + path;')
    for base, subs, fname, ctype in manifests:
        if len(subs) == 1:
            lines.append('        if ("/%s".equals(path)) return %s.TEXT;' % (fname, subs[0]))
        else:
            lines.append('        if ("/%s".equals(path)) return %s.text();' % (fname, base))
    lines.append('        return null;')
    lines.append('    }')
    lines.append('')
    lines.append('    /** path -> MIME (with charset) */')
    lines.append('    public static String mime(String path) {')
    lines.append('        if (path == null) return "application/octet-stream";')
    lines.append('        if (!path.startsWith("/")) path = "/" + path;')
    lines.append('        String m = MIME.get(path);')
    lines.append('        return m == null ? "application/octet-stream" : m;')
    lines.append('    }')
    lines.append('')
    lines.append('    /** all paths, for StaticUi registration */')
    lines.append('    public static String[] paths() {')
    paths = ', '.join('"/%s"' % m[2] for m in manifests)
    lines.append('        return new String[] { %s };' % paths)
    lines.append('    }')
    lines.append('}')

    body = '\n'.join(lines) + '\n'
    body = ''.join(c if ord(c) < 128 else '\\u%04x' % ord(c) for c in body)
    with open(OUT, 'w', encoding='ascii') as f:
        f.write(body)

    total = sum(os.path.getsize(p2) for p2 in written) + os.path.getsize(OUT)
    print('\n已生成 %d 个类，合计 %d B（纯 ASCII，无编码风险）' % (len(written) + 1, total))
    return 0


if __name__ == '__main__':
    sys.exit(gen())
