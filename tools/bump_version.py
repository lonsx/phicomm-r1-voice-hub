#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Bump versions in version.properties so releases never stall on v1.0.0.

Usage:
    python tools/bump_version.py --hub
    python tools/bump_version.py --app
    python tools/bump_version.py --hub --app --minor
"""
import argparse
import os
import re

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROPS = os.path.join(ROOT, 'version.properties')


def read_props():
    data = {}
    if os.path.exists(PROPS):
        with open(PROPS, encoding='utf-8') as f:
            for line in f:
                s = line.strip()
                if not s or s.startswith('#') or '=' not in s:
                    continue
                k, v = s.split('=', 1)
                data[k.strip()] = v.strip()
    return data


def bump_semver(ver, code, minor=False):
    m = re.match(r'^(\d+)\.(\d+)\.(\d+)$', ver or '1.0.0')
    if not m:
        return '1.0.%d' % code
    maj, mino, _ = int(m.group(1)), int(m.group(2)), int(m.group(3))
    if minor:
        mino += 1
    return '%d.%d.%d' % (maj, mino, code)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--hub', action='store_true')
    ap.add_argument('--app', action='store_true')
    ap.add_argument('--minor', action='store_true')
    args = ap.parse_args()
    if not args.hub and not args.app:
        args.hub = True

    d = read_props()
    hub_code = int(d.get('hubCode', '32'))
    hub_ver = d.get('hubVersion', '1.3.32')
    app_code = int(d.get('appCode', '7'))
    app_ver = d.get('appVersion', '1.5.0')

    if args.hub:
        hub_code += 1
        hub_ver = bump_semver(hub_ver, hub_code, minor=args.minor)
    if args.app:
        app_code += 1
        app_ver = bump_semver(app_ver, app_code, minor=args.minor)

    lines = [
        '# Unified version control for EchoHub (R1 speaker mod) & Mobile Control App',
        '# Use `python tools/bump_version.py --hub` or `--app` before releasing.',
        'hubVersion=%s' % hub_ver,
        'hubCode=%d' % hub_code,
        'appVersion=%s' % app_ver,
        'appCode=%d' % app_code,
        '',
    ]
    with open(PROPS, 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines))
    print('Updated version.properties: hub=%s (%d), app=%s (%d)'
          % (hub_ver, hub_code, app_ver, app_code))


if __name__ == '__main__':
    main()
