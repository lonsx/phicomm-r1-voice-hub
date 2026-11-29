#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""gen_app_classes.py —— 从原厂 device 包扫出 DeviceCfg 需要的类名映射。

为什么要有这一步
----------------
DeviceCfg 靠反射摸原厂内部（PhicommSettingHandler / CustomApiManager / sp），
这些名字在 OTA 后可能变。把名字硬编在 Java 里，一旦变了就要改代码、重打包、
重新走整条拼包链路；抽成 JSON 常量后，只要重跑本脚本 + 重建 dex 即可。

硬编码的「保底值」仍在 Java 里（见 AppClasses 的 DEFAULT_*），
JSON 里查不到才回落。所以本脚本失败不会让构建挂掉，只是少一层保险。

扫描方式
--------
不反编译，直接读 classes.dex 的字符串池 + 类型表：
  - 类型描述符（Lcom/phicomm/...）→ 类是否存在
  - 字符串常量里以 ACT_PHICOMM_ 开头的 → 指令全集
  - 字符串常量里像 sp 文件名（纯小写+下划线）且被 getSharedPreferences 附近引用的
    → 这里不做数据流分析，改成「白名单过滤」：只保留已知的几个候选名再验证存在性

用法：
    python3 tools/gen_app_classes.py                # 默认读 orig/Unisound_Pandora.apk
    python3 tools/gen_app_classes.py --apk X.apk --out src/main/assets/app_classes.json
"""
import argparse
import json
import os
import re
import struct
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
MODULE = os.path.dirname(HERE)

DEFAULT_APK = os.path.join(os.environ.get('R1_ORIG_DIR', os.path.join(os.path.dirname(MODULE), 'orig_apks')), 'Unisound_Pandora.apk')
# ★ 唯一产物是 Java 常量类。
#   为什么不靠 json/resources：D8 只吃 .class，assets 或 build/resources 里的
#   json 都不会被编进 dex（踩过：dex 里搜不到 ACT_PHICOMM_*）。Java 字符串常量
#   零 IO、零 AssetManager，桌面测试也能直接读到。
DEFAULT_JAVA = os.path.join(MODULE, 'src/main/java/com/r1/devcfg/AppClassesData.java')

# 我们关心的原厂类（DeviceCfg 会反射到它们）
# ★ 2026-11-21 用字符串池核对过真实包路径：
#   ExampleANTEngineInitializer 在 ui 包下（不是 custom），
#   DefaultSettingHandler 属于 unisound sdk（com.unisound.vui.handler.session.setting）。
WANT_CLASSES = [
    'com.phicomm.speaker.device.ExampleApp',
    'com.phicomm.speaker.device.custom.setting.PhicommSettingHandler',
    'com.phicomm.speaker.device.custom.api.CustomApiManager',
    'com.phicomm.speaker.device.ui.ExampleANTEngineInitializer',
    'com.phicomm.speaker.device.ui.service.WindowsService',
    'com.unisound.vui.handler.session.setting.DefaultSettingHandler',
    'com.unisound.vui.handler.session.setting.SettingHandler',
    'com.unisound.vui.engine.ANTEngine',
    'com.unisound.vui.engine.ANTPipeline',
    'com.unisound.vui.engine.ANTEngineInitializer',
]

# 已知/候选 sp 文件名（逆向实测 + 推测，脚本只做「存在性」确认）
# unicar_user_settings 是原厂用户设置总入口：发音人 ttsModelType、
# 设备名 nickName、唤醒词 main_wakeup_word / effectiveWakeupword 都在里面。
# 之前漏了它 → 所有"读实际生效值"的接口都拿不到数据。
SP_CANDIDATES = [
    'wakeupkeys', 'onlinewakeup', 'music_schedule', 'memo_ringtone_type',
    'failed_msg', 'systemResponese', 'processStatus', 'unicar_user_settings',
]


def read_dex_strings(apk_path):
    """从 APK 的 classes.dex 里取字符串池 + 类型表（不依赖任何外部工具）。"""
    with zipfile.ZipFile(apk_path) as z:
        dex = z.read('classes.dex')

    if dex[:4] != b'dex\n':
        raise SystemExit('classes.dex 魔数不对: %r' % dex[:8])

    string_ids_size, string_ids_off = struct.unpack_from('<II', dex, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from('<II', dex, 0x40)

    def uleb(off):
        """返回 (值, 新偏移)"""
        result = 0
        shift = 0
        while True:
            b = dex[off]
            off += 1
            result |= (b & 0x7F) << shift
            if not (b & 0x80):
                return result, off
            shift += 7

    strings = []
    for i in range(string_ids_size):
        off = struct.unpack_from('<I', dex, string_ids_off + i * 4)[0]
        _, p = uleb(off)          # 跳过 utf16 长度
        end = dex.index(b'\x00', p)
        strings.append(dex[p:end].decode('utf-8', 'replace'))

    types = set()
    for i in range(type_ids_size):
        idx = struct.unpack_from('<I', dex, type_ids_off + i * 4)[0]
        types.add(strings[idx])

    return strings, types


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--apk', default=DEFAULT_APK)
    ap.add_argument('--java', default=DEFAULT_JAVA)
    a = ap.parse_args()

    if not os.path.exists(a.apk):
        raise SystemExit('找不到原厂包：%s' % a.apk)

    print('扫描 %s' % os.path.basename(a.apk))
    strings, types = read_dex_strings(a.apk)
    sset = set(strings)
    print('  字符串 %d 条，类型 %d 个' % (len(strings), len(types)))

    classes = {}
    for cn in WANT_CLASSES:
        desc = 'L' + cn.replace('.', '/') + ';'
        classes[cn] = desc in types

    orders = sorted(s for s in sset if s.startswith('ACT_PHICOMM_'))
    orders_param = []   # 带参版本（handleOrder(String,Object) 支持的那 8 个）
    orders_plain = []   # 无参版本
    # 无法从字符串池区分两者，统一给 /caps 用；具体分发由原厂决定
    print('  指令常量 %d 个' % len(orders))

    sps = [s for s in SP_CANDIDATES if s in sset]

    data = {
        '_comment': '由 devcfg/tools/gen_app_classes.py 从原厂 APK 生成，勿手改',
        '_source': os.path.basename(a.apk),
        'classes': classes,
        'orders': orders,
        'sp': sps,
    }
    os.makedirs(os.path.dirname(a.java), exist_ok=True)

    # 生成 Java 常量类（""" 里嵌 JSON，转义反斜杠与引号即可）
    js = json.dumps(data, ensure_ascii=False, indent=2)
    js = js.replace('\\', '\\\\').replace('"', '\\"').replace('\n', '\\n')
    java = '''package com.r1.devcfg;

/**
 * 自动生成的常量，勿手改。
 * 由 devcfg/tools/gen_app_classes.py 从原厂 APK 生成（%s）。
 * 重新生成：python3 devcfg/tools/gen_app_classes.py
 */
final class AppClassesData {

    private AppClassesData() { }

    static final String JSON =
        "%s";
}
''' % (os.path.basename(a.apk), js)
    with open(a.java, 'w', encoding='utf-8') as f:
        f.write(java)

    miss = [k for k, v in classes.items() if not v]
    print('  在位的类 %d/%d' % (len(classes) - len(miss), len(classes)))
    for m in miss:
        print('    ! 缺失: %s' % m)
    print('  sp 命中 %d/%d：%s' % (len(sps), len(SP_CANDIDATES), ', '.join(sps)))
    print('  → %s' % a.java)
    return 0


if __name__ == '__main__':
    sys.exit(main())
