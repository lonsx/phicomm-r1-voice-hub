#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""ES5 合规检查：目标设备是 Android 5.1 的内置 Chromium。

命中下面任一语法就失败 —— 等到真机才发现就晚了。
先剥离注释与字符串字面量，避免正常文案被误判。
"""
import os
import re
import sys

# (正则, 说明)  —— 均按"剥离注释与字符串后"的代码体匹配
RULES = [
    (r'(?<![\w$.])let\s+[A-Za-z_$]', 'let 声明'),
    (r'(?<![\w$.])const\s+[A-Za-z_$]', 'const 声明'),
    (r'=>', '箭头函数'),
    (r'`', '模板字符串'),
    (r'(?<![\w$.])async\s', 'async'),
    (r'(?<![\w$.])await\s', 'await'),
    (r'Object\.assign', 'Object.assign'),
    (r'\.includes\(', 'String/Array.includes'),
    (r'\.padStart\(|\.padEnd\(', 'padStart/padEnd'),
    (r'\.startsWith\(|\.endsWith\(', 'startsWith/endsWith'),
    (r'new\s+(?:Map|Set|WeakMap|WeakSet)\s*\(', 'Map/Set/WeakMap'),
    (r'\.\.\.', '展开运算符'),
    (r'(?<![\w$.])class\s+[A-Za-z_$]', 'class 声明'),
    (r'(?<![\w$.])function\s*\*', 'generator'),
    (r'\bSymbol\s*\(', 'Symbol'),
    (r'\bPromise\b', 'Promise'),
]


def strip_comments_and_strings(src):
    """把注释和字符串内容替换成等长空白，保留位置与换行"""
    out = []
    i, n = 0, len(src)
    state = None  # None / 'line' / 'block' / 'sq' / 'dq'
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ''
        if state is None:
            if c == '/' and nxt == '/':
                state = 'line'
                out.append('  ')
                i += 2
                continue
            if c == '/' and nxt == '*':
                state = 'block'
                out.append('  ')
                i += 2
                continue
            if c == "'":
                state = 'sq'
                out.append(' ')
                i += 1
                continue
            if c == '"':
                state = 'dq'
                out.append(' ')
                i += 1
                continue
            out.append(c)
            i += 1
            continue
        # 在注释/字符串内部
        if state == 'line':
            if c == '\n':
                state = None
                out.append('\n')
            else:
                out.append(' ')
            i += 1
            continue
        if state == 'block':
            if c == '*' and nxt == '/':
                state = None
                out.append('  ')
                i += 2
                continue
            out.append('\n' if c == '\n' else ' ')
            i += 1
            continue
        # 字符串内：处理转义
        if c == '\\' and i + 1 < n:
            out.append('  ')
            i += 2
            continue
        if (state == 'sq' and c == "'") or (state == 'dq' and c == '"'):
            state = None
            out.append(' ')
            i += 1
            continue
        out.append('\n' if c == '\n' else ' ')
        i += 1
    return ''.join(out)


def line_of(text, pos):
    return text.count('\n', 0, pos) + 1


def check_file(path):
    src = open(path, encoding='utf-8', errors='replace').read()
    body = strip_comments_and_strings(src)
    problems = []
    for pat, desc in RULES:
        for m in re.finditer(pat, body):
            problems.append((line_of(body, m.start()), desc, m.group(0).strip()))
    return problems


def main():
    target = sys.argv[1] if len(sys.argv) > 1 else '.'
    fail = 0
    print('== ES5 检查：%s ==' % target)
    files = []
    if os.path.isdir(target):
        files = [os.path.join(target, f) for f in sorted(os.listdir(target))
                 if f.endswith('.js')]
    else:
        files = [target]

    for f in files:
        probs = check_file(f)
        name = os.path.basename(f)
        if not probs:
            print('  ✓ %s' % name)
            continue
        fail = 1
        print('  ✗ %s  (%d 处)' % (name, len(probs)))
        for ln, desc, frag in probs[:20]:
            print('      第 %d 行  %s  →  %s' % (ln, desc, frag[:40]))
    if fail:
        print('  ✗ 存在 ES5 不兼容语法')
    else:
        print('  ✓ 全部通过')
    return fail


if __name__ == '__main__':
    sys.exit(main())
