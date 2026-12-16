#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""make_front_dex.py —— 生成 Janus 前置 DEX（dexlib2 官方合并路径）。

支持两套目标包，靠 --target 切换；注入锚点、钩子、关键类判据全部参数化，
两条链路共用同一份合并/校验代码 —— 不再各写一份，避免只修好一边。

  --target player  （默认）EchoService_system.apk，锚点 EchoService.onCreate
                   钩子 Lcom/r1/hub/JanusHook;->start(Context)V   stage=context
  --target device         Unisound_Pandora.apk，两枪：
                   ① ExampleApp.onCreate           → DevCfgHook.start(Context)V
                   ② ui/ExampleANTEngineInitializer.onEngineInitDone(ANTEngine)V
                                                  → DevCfgHook.onEngine0(Object)V  stage=arg0

=== 为什么用 dexlib2 而不是手写字节补丁 ===
原厂 EchoService 的 classes.dex 有 1498 个 annotations_directory，其内部
method_annotation 的字段顺序是 {annotations_off, method_idx}，
与 AOSP 规范的 {method_idx, annotations_off} 相反（原厂工具产物）。
手写补丁必须逐个重定位指针，结构判断错一处就会把字符串区/注解区写坏，
症状是 baksmali 报 "bad utf-8 byte" / "Invalid annotation visibility"，
且极难定位到底是哪个类。dexlib2 是 baksmali/smali 的官方库，所有偏移、索引、
字符串池都由它布局。

=== 校验（不通过就绝不产出可装包）===
   a. baksmali 全量反编译，错误数必须为 0
   b. 每个注入点断言：目标方法体内含对钩子的 invoke-static
   c. 自研类齐全（player: com.r1.hub 全部；devcfg: com.r1.devcfg 全部）

用法：
    python3 tools/make_front_dex.py                      # player
    python3 tools/make_front_dex.py --target device      # device
    python3 tools/make_front_dex.py --skip-disasm-check  # 只做结构校验（快，用于反复试）
"""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)

# 原厂包基线目录。
# ★ player 端（EchoService）从 orig/ 搬到了 device_backup/：orig/ 里那份
#   与真机不一致（cd_off 差 6083728），拼出来的包装不上/起不来。
#   device_backup/EchoService_system_20180714.apk 是当年从真机 pull 的副本，
#   md5 = fc6cd0ff49e299e5263095fc395ecdd3，与设备现存包 diff 为 0。
ORIG_DIR = os.environ.get('R1_ORIG_DIR', os.path.join(ROOT, 'orig_apks'))
ORIG_BAK_DIR = os.environ.get('R1_ORIG_BAK_DIR', ORIG_DIR)

_SMALI_DIR = os.environ.get('SMALI_DIR', os.path.expanduser('~/tools/smali310'))
BAKSMALI_JAR = os.path.join(_SMALI_DIR, 'baksmali-3.0.10-fat.jar')
SMALI_JAR = os.path.join(_SMALI_DIR, 'smali-3.0.10-fat.jar')
JAVA_HOME = os.environ.get('JAVA_HOME', os.path.expanduser('~/tools/jdk17'))

# 原厂类补丁源（smali 源码，仓库内可审可 diff）
PATCH_SRC_DIR = os.path.join(HERE, 'patch')

# ----------------------------------------------------------------------------
# 目标包配置
# ----------------------------------------------------------------------------
TARGETS = {
    'player': {
        'apk': os.path.join(ORIG_BAK_DIR, 'EchoService_system_20180714.apk'),
        'dex': os.path.join(ROOT, 'echohub/build/hub/classes.dex'),
        'out': os.path.join(ROOT, 'echohub/build/hub/front.dex'),
        'pkg_dir': 'com/r1/hub',
        'min_classes': 90,
        # ★ 从外部 dex 整包搬进来的第三方模块。
        #   com.xiaofei.miplay 是小飞自己写的 MiPlay 妙播全套实现
        #   （232 个类 / 1800 方法：服务开关、声道、同步补偿、组队、
        #    局域网发现、Lyra 控制协议、AAC 播放…），
        #   本机底包只有空的 mMiPlayPlayer 字段，没有实现，必须搬。
        #   源 = 小飞 EchoService_1.8.87.apk 的 Janus 前置 dex（6083728 B）。
        #
        #   搬迁清单放在 tools/vendor/xiaofei_merge.txt（@ 前缀表示读文件）。
        #   ★ 必须走文件、不能内联在命令行：清单里有 R8 混淆出的类名带
        #     阿拉伯文私有区字符，经 Windows 命令行传参会按 ACP 编码变成问号，
        #     匹配静默失败（搬迁类数量不变、不报错，极难发现）。
        'merge_from': [
            (os.path.join(ROOT, 'tools', 'vendor', 'xiaofei_front.dex'),
             '@' + os.path.join(ROOT, 'tools', 'vendor', 'xiaofei_merge.txt')),
        ],
        # ★ 原厂类补丁：tools/patch/*.smali 汇编成 patch.dex 后，
        #   按类名整体替换原厂同名类（PATCHES 列表见下方常量）。
        #   顺序要求：必须在 merge_from 之后（补丁引用的 MiPlayRuntime
        #   得先在 dex 里），且在 hooks 注入之前（注入的是别的类，无冲突）。
        'patch_types': [
            'Lcom/phicomm/speaker/player/NetPlayerService;',
            'Lcom/phicomm/speaker/player/model/NetPlayer4;',
            'Lcom/phicomm/speaker/player/model/NetPlayer4$16;',
            'Lcom/phicomm/speaker/player/model/EasyPlayer;',
        ],
        # (锚点类描述符, 方法名, 方法描述符, 钩子类, 钩子方法, 钩子描述符, stage)
        'hooks': [
            ('Lcom/phicomm/speaker/player/EchoService;', 'onCreate', '()V',
             'Lcom/r1/hub/JanusHook;', 'start', '(Landroid/content/Context;)V', 'context'),
        ],
    },
    'device': {
        'apk': os.path.join(ORIG_DIR, 'Unisound_Pandora.apk'),
        'dex': os.path.join(ROOT, 'devcfg/build/devcfg/classes.dex'),
        'out': os.path.join(ROOT, 'devcfg/build/devcfg/front.dex'),
        'pkg_dir': 'com/r1/devcfg',
        'min_classes': 12,
        # ★ 从 xiaofei/Unisound_1.8.56.apk 的 Janus 前置 dex 搬入扫码能力。
        #
        # 背景：原厂 Unisound 没有二维码登录通道（auth.qrcode.get 恒回
        # E_NO_QR_CHANNEL）。小飞把整套扫码实现在自家 Unisound 前置 dex 里，
        # 入口是 xiaofei_Handler$Receiver（implements
        # MessageDispatchManager$MessageReceiver）→ notifyMsg → get_qrcode。
        #
        # 清单由 tools/gen_unisound_merge.py 生成：从 Receiver 出发 BFS，
        # 只收「前置 dex 有、原厂 classes.dex 没有」的类，共 361 个。
        # ★ 已知风险：其中 162 个引用了「小飞改过、本方案不搬」的同名类
        #   （JsonTool / PhicommPlayer / ANTPlayController / nluparser/scheme/* …）。
        #   两包同名类达 4948 个，说明小飞重写了整个语音栈；
        #   只搬 361 个可能出现运行期版本错配。构建校验会照实报告，
        #   真机若崩溃则改走「以小飞包为基底叠加 devcfg」的方案。
        'merge_from': [
            # ★ 老汪的配置与业务消费层（46 类，零冲突直接运行于原厂 Unisound_Pandora.apk）。
            #   注：2026-11-26 架构重构后，路径 A 扫码与音乐直连适配已迁至 EchoHub（8080 进程）
            #   的 DirectAuth / DirectMusicProxy（pure Java + weapi + ptlogin2），不再搬入
            #   xiaofei_unisound.dex 及其 361 个残缺耦合类，也不再依赖小飞服务端授权。
            (os.path.join(ROOT, 'tools', 'vendor', 'laowang_cfg.dex'),
             '@' + os.path.join(ROOT, 'tools', 'vendor', 'laowang_cfg_merge.txt')),
        ],
        # 替换 PhicommInitializeHandler（屏蔽开机音效）与 PhicommKeyEventController（顶部按键单双击增强）
        'patch_types': [
            'Lcom/phicomm/speaker/device/custom/handler/PhicommInitializeHandler;',
            'Lcom/phicomm/speaker/device/custom/keyevent/PhicommKeyEventController;',
        ],
        'verify_types': [
            # 配置消费端：少了这些，UI 上的 AI/天气/HA/音乐源配置就不会生效
            'Lcom/phicomm/speaker/device/custom/config/WebConfig;',
            'Lcom/phicomm/speaker/device/custom/config/AIConfig;',
            'Lcom/phicomm/speaker/device/custom/handler/PhicommChatHandler;',
            'Lcom/phicomm/speaker/device/custom/handler/PhicommWeatherHandler;',
            'Lcom/phicomm/speaker/device/custom/handler/PhicommHomeAssistantHandler;',
            'Lcom/phicomm/speaker/device/custom/handler/PhicommMusicSearchHandler;',
        ],
        'hooks': [
            # ★★ 必须用 context@head（插到方法最开头），不能用默认的尾部插入。
            #
            # 血泪教训（实测代码级证据）：
            # 默认插在「最后一条 return-void 之前」时，钩子落在了
            #     if (!"com.phicomm.speaker.device".equals(processName)) {
            #         DevCfgHook.start(ctx);   ← 我们被插进这个分支里
            #         return;
            #     }
            #     init(); startWindowsService();   ← 主进程走这里，完全跳过钩子
            # 也就是说 **只有 :remote 子进程** 会启动 devcfg，
            # 而语音引擎（onEngineInitDone）跑在**主进程**。
            # 两个进程静态变量不共享 → bridge 永远是 null → engine 永远拿不到
            # → handler 一个都注册不上 → 配置改了音箱行为不变，且毫无报错。
            # 表现为 logcat 里：start 在 pid A、onEngine0 在 pid B，两者互不可见。
            #
            # 插到开头后，主进程与 :remote 都会执行（幂等：started 标志保护），
            # 主进程那份才能拿到 engine 并把 handler 挂进语音链路。
            ('Lcom/phicomm/speaker/device/ExampleApp;', 'onCreate', '()V',
             'Lcom/r1/devcfg/DevCfgHook;', 'start', '(Landroid/content/Context;)V', 'context@head'),
            # onEngineInitDone 同理用 head：该方法有 30 多个 handler 注册，
            # 任何一步抛异常都会被框架吞掉（logcat 无痕），尾部钩子就执行不到。
            ('Lcom/phicomm/speaker/device/ui/ExampleANTEngineInitializer;',
             'onEngineInitDone', '(Lcom/unisound/vui/engine/ANTEngine;)V',
             'Lcom/r1/devcfg/DevCfgHook;', 'onEngine0', '(Ljava/lang/Object;)V', 'arg0@head'),
        ],
    },

    # ========================================================================
    # device-xiaofei —— 以小飞 Unisound 1.8.56 为基底（2026-11-25 新增）
    #
    # ★ 为什么换基底（真机实测得出，不是偏好）：
    #   原方案是「原厂包 + 搬入小飞的 362 个扫码类」。实测 init 能成功
    #   （通过逐个补 get_ver / set_xiaofei_Handler / LocationInfo），
    #   但 get_qrcode 内部走进了 Thread.sleep(0xFFFFFFEB) ≈ 24.8 天的分支。
    #
    #   量化根因：
    #     · 小飞前置 dex 里「原厂也有」的类 = 4768 个（= 小飞改写过）
    #     · 我们只搬了 362 个，**4406 个用的还是原厂版**
    #     · get_qrcode 直接调 77 个方法，53 个落在未搬的改写类上
    #       （PhicommStatusHandler / PhicommKeyEventController /
    #         SceneStateMachine / StateMachine …）
    #   即：不是缺几个方法，是缺整个改写栈。逐个补 = 重新实现半个语音栈。
    #
    #   小飞的 Unisound_1.8.56.apk 本身就是完整可装的 Janus 包（33.3MB，
    #   前置 dex 8.37MB），它自己的扫码链路是通的。所以改为：
    #     **以小飞 dex 为基底，只叠加我们的 devcfg（18080 + /voice + handler）**
    #   这样 4406 个改写类天然一致，不需要任何原厂类补丁。
    #
    # ★ patch_types 刻意留空：小飞 dex 已经是完整实现，
    #   再套 ExampleApp / PhicommPlayer 补丁反而会退化成原厂语义。
    # ========================================================================
    'device-xiaofei': {
        # ★ 2026-11-26 更正：这里原先指向 build/xf/xiaofei_base.apk，
        #   那是个**坏文件**（EOCD cd_off=33,297,059 指向文件外，
        #   而文件只有 24,936,387 字节），拿它当 --apk 拼包必然
        #   「cd_off 与真实 CD 位置不符」。该文件已删除。
        #   由于本目标用 base_dex 整份替换 classes.dex，cfg['apk'] 只用于
        #   存在性检查与日志打印，所以直接指原厂包是正确且安全的。
        'apk': os.path.join(ORIG_DIR, 'Unisound_Pandora.apk'),
        'dex': os.path.join(ROOT, 'devcfg/build/devcfg/classes.dex'),
        'out': os.path.join(ROOT, 'devcfg/build/devcfg/front_xi.xdex'),
        'pkg_dir': 'com/r1/devcfg',
        'min_classes': 12,
        # ★ 基底不是「从某个 dex 里挑类合并」，而是**整份替换**：
        #   把小飞的前置 dex 当原厂 classes.dex 用（base_dex 指向它）。
        'base_dex': os.path.join(HERE, '..', 'build', 'xf', 'front_fixed.dex'),
        # ★ 老汪的配置消费端必须叠上来：小飞 dex 里没有 Phicomm*Handler
        #   （AI 对话 / 天气 / HA / 音乐搜索），那批只在 laowang_cfg.dex 里。
        #   已核：这 46 个类与小飞的 6601 个类**零冲突**（老汪是从原厂现存的
        #   类里挑出来重写的，小飞没动过这些类）。
        #   ★ 不加这一批，用户在 UI 改的 AI/天气/HA 配置在 device 侧没人读，
        #     表现为"配置保存成功但音箱行为不变"。
        'merge_from': [
            (os.path.join(ROOT, 'tools', 'vendor', 'laowang_cfg.dex'),
             '@' + os.path.join(ROOT, 'tools', 'vendor', 'laowang_cfg_merge.txt')),
        ],
        'patch_types': [],
        # ★ 授权校验摘除（2026-11-25 用户决策：smali 补丁改 verify 恒真）
        #   ---------- 为什么打、打在哪 ----------
        #   小飞 Unisound 1.8.56 对 com/xiaofei/* 做了控制流平坦化
        #   （549 个方法里 423 个带 sparse-switch 派发），业务字符串也全部
        #   加密成 short[] + 解密函数。静态读不出授权逻辑，但调用关系可精确统计：
        #
        #     RSAUtils.verify([B,String,String)Z  ← 全包唯一被调用的 RSA 方法
        #     调用点：xiaofei_Handler->message_handler 内 15 处
        #     其余 14 个 RSA 方法（sign/encrypt/decrypt/genKeyPair）调用点为 0
        #
        #   在这 15 处，verify 的返回值紧接着被 if-eqz 判断，决定进入
        #   哪一个状态分支。因此把 verify 固定成 true，等于让所有分支
        #   都走「验签通过」路径。
        #
        #   ★ 只改这一个方法体（regs 9→4，135 条指令→2 条），
        #     其余 6600 个类、56638 个方法一个字节不动，
        #     用 tools/dexdiff.py 可复核「结构差异恰好 1 处」。
        #
        #   ★ 为什么不用 ClassReplacer 整类替换：RSAUtils 有 15 个方法、
        #     5000 多行混淆 smali，整类重写等于手抄混淆器产物，抄错就起不来。
        'method_patches': [
            ('Lcom/xiaofei/RSAUtils;', 'verify', '--bool-true'),
        ],
        # ★ 描述符必须以 ';' 结尾：校验代码用 t[1:-1] 取类名，
        #   少个分号会把最后一个字母也切掉（踩过：DevCfg 变 DevCf）。
        'verify_types': [
            'Lcom/r1/devcfg/DevCfg;',
            'Lcom/r1/devcfg/DevCfgServer;',
            'Lcom/r1/devcfg/VoiceBridge;',
            'Lcom/r1/devcfg/HandlerRegistrar;',
            'Lcom/r1/devcfg/DevCfgHook;',
            'Lcom/xiaofei/xiaofei_Handler;',
            'Lcom/phicomm/speaker/device/custom/handler/PhicommChatHandler;',
            'Lcom/phicomm/speaker/device/custom/handler/PhicommMusicSearchHandler;',
        ],
        'hooks': [
            ('Lcom/phicomm/speaker/device/ExampleApp;', 'onCreate', '()V',
             'Lcom/r1/devcfg/DevCfgHook;', 'start', '(Landroid/content/Context;)V', 'context@head'),
            ('Lcom/phicomm/speaker/device/ui/ExampleANTEngineInitializer;',
             'onEngineInitDone', '(Lcom/unisound/vui/engine/ANTEngine;)V',
             'Lcom/r1/devcfg/DevCfgHook;', 'onEngine0', '(Ljava/lang/Object;)V', 'arg0@head'),
        ],
    },
}


def java_bin(name):
    for cand in (os.path.join(JAVA_HOME, 'bin', name + '.exe'),
                 os.path.join(JAVA_HOME, 'bin', name)):
        if os.path.exists(cand):
            return cand
    return name


def extract_orig_dex(apk_path):
    with open(apk_path, 'rb') as f:
        head = f.read(4)
    if head != b'PK\x03\x04':
        raise SystemExit('原厂包不是 PK 开头（%r），需先拆 Janus 前缀' % head)
    with zipfile.ZipFile(apk_path) as z:
        if 'classes.dex' not in z.namelist():
            raise SystemExit('原厂包里没有 classes.dex')
        return z.read('classes.dex')


def build_merger(workdir):
    """编译 DexMerger.java → workdir/classes"""
    src = os.path.join(HERE, 'dexmerge', 'DexMerger.java')
    out = os.path.join(workdir, 'classes')
    os.makedirs(out, exist_ok=True)
    # 四个工具一起编：DexMerger（注钩子）+ PackageMerger（搬外部模块）
    #                 + ClassReplacer（替换原厂类）+ MethodPatcher（改单个方法体）
    srcs = [src,
            os.path.join(HERE, 'dexmerge', 'PackageMerger.java'),
            os.path.join(HERE, 'dexmerge', 'ClassReplacer.java'),
            os.path.join(HERE, 'dexmerge', 'MethodPatcher.java')]
    cmd = [java_bin('javac'), '-nowarn', '-encoding', 'UTF-8',
           '-cp', BAKSMALI_JAR, '-d', out] + srcs
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    if r.returncode != 0:
        print(r.stdout + r.stderr)
        raise SystemExit('DexMerger 编译失败')
    return out


def run_method_patcher(classes_dir, in_dex, out_dex, ptype, mname, mode):
    """把 in_dex 里 ptype->mname 的实现换成固定返回值 → out_dex"""
    cmd = [java_bin('java'), '-Dfile.encoding=UTF-8',
           '-cp', BAKSMALI_JAR + os.pathsep + classes_dir,
           'r1tools.MethodPatcher', in_dex, out_dex, ptype, mname, mode]
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    print((r.stdout + r.stderr).rstrip())
    if r.returncode != 0 or not os.path.exists(out_dex):
        raise SystemExit('MethodPatcher 运行失败（%s->%s）' % (ptype, mname))


def assemble_patches(workdir, types):
    """把 tools/patch/*.smali 汇编成 patch.dex，并校验每个补丁类都进去了。

    smali 汇编器要求目录结构匹配包名，而 tools/patch/ 下是平铺的 .smali，
    所以先按 .class 行算出包路径，复制进临时目录再汇编。
    """
    if not os.path.isdir(PATCH_SRC_DIR):
        raise SystemExit('补丁目录不存在：%s' % PATCH_SRC_DIR)

    stage = os.path.join(workdir, 'patchsrc')
    got = {}
    for fn in sorted(os.listdir(PATCH_SRC_DIR)):
        if not fn.endswith('.smali'):
            continue
        p = os.path.join(PATCH_SRC_DIR, fn)
        desc = None
        with open(p, encoding='utf-8') as f:
            for ln in f:
                if ln.startswith('.class'):
                    desc = ln.split()[-1]
                    break
        if not desc:
            raise SystemExit('补丁文件缺少 .class 行：%s' % fn)
        rel = desc[1:-1].replace('/', os.sep) + '.smali'
        dst = os.path.join(stage, rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copyfile(p, dst)
        got[desc] = rel

    for t in types:
        if t not in got:
            raise SystemExit('patch_types 里的 %s 在 tools/patch/ 下没有对应 smali' % t)

    out_dex = os.path.join(workdir, 'patch.dex')
    cmd = [java_bin('java'), '-jar', SMALI_JAR, 'a', stage, '-o', out_dex]
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    if r.returncode != 0 or not os.path.exists(out_dex):
        print((r.stdout + r.stderr).rstrip())
        raise SystemExit('补丁 smali 汇编失败')
    print('补丁 dex = %d 字节（%d 个类）' % (os.path.getsize(out_dex), len(got)))
    return out_dex


def run_class_replacer(classes_dir, patch_dex, dst_dex, out_dex, types):
    cmd = [java_bin('java'), '-Dfile.encoding=UTF-8',
           '-cp', BAKSMALI_JAR + os.pathsep + classes_dir,
           'r1tools.ClassReplacer', patch_dex, dst_dex, out_dex, ','.join(types)]
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    print((r.stdout + r.stderr).rstrip())
    if r.returncode != 0 or not os.path.exists(out_dex):
        raise SystemExit('ClassReplacer 运行失败（替换原厂类）')


def build_pkg_merger(workdir):
    """编译 PackageMerger.java → workdir/classes（与 DexMerger 同一个类目录）"""
    src = os.path.join(HERE, 'dexmerge', 'PackageMerger.java')
    out = os.path.join(workdir, 'classes')
    os.makedirs(out, exist_ok=True)
    cmd = [java_bin('javac'), '-nowarn', '-encoding', 'UTF-8',
           '-cp', BAKSMALI_JAR, '-d', out, src]
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    if r.returncode != 0:
        print(r.stdout + r.stderr)
        raise SystemExit('PackageMerger 编译失败')
    return out


def run_pkg_merger(classes_dir, src_dex, dst_dex, out_dex, pkg):
    """从 src_dex 抽 pkg 下的类并入 dst_dex → out_dex"""
    cmd = [java_bin('java'), '-Dfile.encoding=UTF-8',
           '-cp', BAKSMALI_JAR + os.pathsep + classes_dir,
           'r1tools.PackageMerger', src_dex, dst_dex, out_dex, pkg]
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    print((r.stdout + r.stderr).rstrip())
    if r.returncode != 0 or not os.path.exists(out_dex):
        raise SystemExit('PackageMerger 运行失败（pkg=%s）' % pkg)


def merge_one(classes_dir, in_dex, hub_dex, out_dex, hook):
    """对单个锚点跑一次 DexMerger：in_dex + hub 全部类 → out_dex（含注入）"""
    anchor_cls, anchor_m, anchor_d, hook_cls, hook_m, hook_d, stage = hook
    cmd = [java_bin('java'), '-Dfile.encoding=UTF-8',
           '-cp', BAKSMALI_JAR + os.pathsep + classes_dir,
           'r1tools.DexMerger', in_dex, hub_dex, out_dex,
           anchor_cls, anchor_m, anchor_d, hook_cls, hook_m, hook_d, stage]
    r = subprocess.run(cmd, capture_output=True, text=True,
                       encoding='utf-8', errors='replace')
    print((r.stdout + r.stderr).rstrip())
    if r.returncode != 0 or not os.path.exists(out_dex):
        raise SystemExit('DexMerger 运行失败（锚点 %s->%s）' % (anchor_cls, anchor_m))


def disasm_check(dex_path):
    tmp = tempfile.mkdtemp(prefix='r1dis_')
    try:
        r = subprocess.run(
            [java_bin('java'), '-jar', BAKSMALI_JAR, 'd', dex_path, '-o', tmp],
            capture_output=True, text=True, encoding='utf-8', errors='replace')
        out = r.stdout + r.stderr
        errs = [ln for ln in out.splitlines()
                if 'Error occurred while disassembling class' in ln]
        names = [ln.split('class ')[-1].split(' ')[0] for ln in errs]
        n_files = sum(1 for _, _, fs in os.walk(tmp) for f in fs if f.endswith('.smali'))
        return len(errs), n_files, names
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def smali_of(tmp, desc):
    """Lcom/a/B; → tmp/com/a/B.smali"""
    return os.path.join(tmp, desc[1:-1].replace('/', os.sep) + '.smali')


def method_seg(txt, name, desc):
    """取出某个方法的 smali 段（.method ... .end method）"""
    i = txt.find('.method')
    while i >= 0:
        j = txt.find('.end method', i)
        seg = txt[i:j]
        first = seg.splitlines()[0].replace(' ', '') if seg else ''
        if (name + desc) in first:
            return seg
        i = txt.find('.method', j)
    return ''


def content_check(dex_path, cfg):
    tmp = tempfile.mkdtemp(prefix='r1chk_')
    try:
        subprocess.run([java_bin('java'), '-jar', BAKSMALI_JAR, 'd', dex_path, '-o', tmp],
                       capture_output=True)
        lines = []
        ok = True

        for hook in cfg['hooks']:
            anchor_cls, anchor_m, anchor_d, hook_cls, hook_m, hook_d, _ = hook
            f = smali_of(tmp, anchor_cls)
            if not os.path.exists(f):
                lines.append('X  缺锚点类 %s' % anchor_cls)
                ok = False
                continue
            txt = open(f, encoding='utf-8').read()
            seg = method_seg(txt, anchor_m, anchor_d)
            want = ('%s->%s%s' % (hook_cls, hook_m, hook_d)).replace(' ', '')
            if want in seg.replace(' ', ''):
                lines.append('OK %s->%s 内含 %s' % (anchor_cls[1:-1].split('/')[-1],
                                                    anchor_m, hook_m))
            else:
                lines.append('X  %s->%s 里没有钩子 %s' % (anchor_cls, anchor_m, want))
                ok = False

        pkg = os.path.join(tmp, cfg['pkg_dir'].replace('/', os.sep))
        n = sum(1 for _, _, fs in os.walk(pkg) for f in fs if f.endswith('.smali'))
        mark = 'OK' if n >= cfg['min_classes'] else 'X '
        lines.append('%s 自研类 %d 个（要求 >= %d）' % (mark, n, cfg['min_classes']))
        if n < cfg['min_classes']:
            ok = False

        # ★ 方法级补丁必须真的落地。
        #   起因：MethodPatcher 是「改了才报错」的设计，一旦上游 dex 换了版本、
        #   方法签名对不上，它会直接退出并被 make_front_dex 捕获——这条兜底是
        #   防止以后有人把它改成「找不到就跳过」，导致包能装但授权还拦着。
        #   判据：该方法体只剩 const/4 + return 两条指令。
        for ptype, mname, mode in (cfg.get('method_patches') or []):
            f = smali_of(tmp, ptype)
            short = '%s->%s' % (ptype[1:-1].split('/')[-1], mname)
            if not os.path.exists(f):
                lines.append('X  方法补丁目标类不存在 %s' % ptype)
                ok = False
                continue
            txt = open(f, encoding='utf-8').read()
            # 找出该名字的方法段（不依赖精确描述符，重载已被 MethodPatcher 拒绝）
            segs = []
            i = txt.find('.method')
            while i >= 0:
                j = txt.find('.end method', i)
                if j < 0:
                    break
                seg = txt[i:j]
                first = seg.splitlines()[0]
                if (' %s(' % mname) in first.replace('\t', ' '):
                    segs.append(seg)
                i = txt.find('.method', j)
            if len(segs) != 1:
                lines.append('X  %s 命中 %d 个方法段（应为 1）' % (short, len(segs)))
                ok = False
                continue
            # ★ 只统计真正的指令行：先去注解块，再只留看起来像助记符的行。
            #   踩过：早期按「去掉 .method/.registers」过滤，结果 .annotation 块里
            #   的 value = { 、类型名、"}" 全被当成指令，数出 7 条，误报补丁没生效。
            seg_lines = segs[0].splitlines()
            clean = []
            in_anno = False
            for ln in seg_lines:
                s = ln.strip()
                if s.startswith('.annotation'):
                    in_anno = True
                    continue
                if s.startswith('.end annotation'):
                    in_anno = False
                    continue
                if in_anno or not s:
                    continue
                if s.startswith(('.method', '.registers', '.locals', '.end method',
                                 '.param', '.prologue', '.line', ':')):
                    continue
                clean.append(s)
            body = clean
            is_const = body and body[0].startswith('const/4')
            is_ret = body and body[-1].startswith('return')
            want_val = '0x1' if mode == '--bool-true' else '0x0'
            if len(body) == 2 and is_const and is_ret and want_val in body[0]:
                lines.append('OK %s 已固定为 %s（方法体 %d 条指令）'
                             % (short, 'true' if mode == '--bool-true' else 'false', len(body)))
            else:
                lines.append('X  %s 未被固定，当前方法体 %d 条指令：%s'
                             % (short, len(body), body[:3]))
                ok = False

        # ★ 原厂类补丁校验：产物里必须真的带上补丁指令
        for t in (cfg.get('patched') or []):
            f = smali_of(tmp, t)
            short = t[1:-1].split('/')[-1]
            if not os.path.exists(f):
                lines.append('X  补丁类缺失 %s' % t)
                ok = False
                continue
            txt = open(f, encoding='utf-8').read()
            miss = []

            # 每个补丁类的校验内容不同，按类名分派。
            # ★ 之前这里把 NetPlayerService 的三条断言无条件套给所有补丁，
            #   加 ExampleApp 补丁后必然误报"缺 mMiPlayRuntime"
            #   （那是播放器进程的字段，跟 device 侧毫无关系）。

            # ---- NetPlayerService：MiPlay 妙播服务端接入 ----
            if t.endswith('/player/NetPlayerService;'):
                if 'mMiPlayRuntime' not in txt:
                    miss.append('字段 mMiPlayRuntime')
                seg = method_seg(txt, 'onBind',
                                 '(Landroid/content/Intent;)Landroid/os/IBinder;')
                if 'MiPlay.BIND' not in seg.replace(' ', ''):
                    miss.append('onBind 的 MiPlay.BIND 分支')
                seg2 = method_seg(txt, 'onCreate', '()V')
                if 'MiPlayRuntime' not in seg2.replace(' ', ''):
                    miss.append('onCreate 的 runtime 启动')

            # ---- PhicommPlayer：补 set_xiaofei_Handler 等（扫码双向绑定）----
            elif t.endswith('/music/PhicommPlayer;'):
                for need in ('set_xiaofei_Handler', 'get_xiaofei_Handler',
                             'set_playState', 'mxiaofei_Handler'):
                    if need not in txt:
                        miss.append('新增成员 ' + need)
                # 播放核心的原方法不能丢
                for need in ('play(', 'stop(', 'pause(', 'resume(',
                             'playNext(', 'playPrev('):
                    if need not in txt:
                        miss.append('原方法 ' + need)

            # ---- DeviceCenterHandler：补 public LocationInfo 字段 ----
            elif t.endswith('/device/DeviceCenterHandler;'):
                if 'LocationInfo' not in txt:
                    miss.append('新增字段 LocationInfo')
                for need in ('onLocationSuccess', 'onLocationFail',
                             'updateLocation', 'getDeviceCenterMgr'):
                    if need not in txt:
                        miss.append('原方法 ' + need)

            # ---- ExampleApp：补 get_ver() 供小飞侧 AESUtils 调用 ----
            elif t.endswith('/device/ExampleApp;'):
                if 'get_ver' not in txt:
                    miss.append('方法 get_ver()')
                if ';->ver:I' not in txt.replace(' ', '') and \
                        'ver:I' not in txt:
                    miss.append('字段 ver:I')
                # 原有方法必须还在（证明是"加"而不是"整类替换丢了东西"）
                for need in ('onCreate', 'getMyProcessName',
                             'startWindowsService', 'initCustomDevicesIdProcess'):
                    if need not in txt:
                        miss.append('原方法 ' + need)

            # ---- PhicommInitializeHandler：屏蔽开机音效判断 ----
            elif t.endswith('/handler/PhicommInitializeHandler;'):
                if 'isBootSoundMuted' not in txt:
                    miss.append('Hook isBootSoundMuted')
                for need in ('playInitDoneTips', 'initPhicommBusiness',
                             'onASREventEngineInitDone'):
                    if need not in txt:
                        miss.append('原方法 ' + need)

            if miss:
                lines.append('X  %s 补丁不完整，缺：%s' % (short, '、'.join(miss)))
                ok = False
            else:
                if t.endswith('/player/NetPlayerService;'):
                    lines.append('OK %s 补丁完整（字段 + onBind 分支 + onCreate 启动）' % short)
                else:
                    lines.append('OK %s 补丁完整（新增成员齐全，原方法未丢）' % short)

        # ★ MiPlay 校验只对 player 端有意义。
        #   之前用 `if cfg.get('patch_types')` 当判据，device 端一旦也加补丁
        #   （2026-11-25 加 ExampleApp 补丁）就会误判 → 构建永远 FAILED。
        #   改用 pkg_dir 判（player 的 pkg_dir 是 com/r1/hub，device 是 com/r1/devcfg）。
        #   MiPlay 是 player 的模块，Unisound 里当然没有。
        if cfg.get('pkg_dir') == 'com/r1/hub':
            mr = smali_of(tmp, 'Lcom/xiaofei/miplay/bootstrap/MiPlayRuntime;')
            lines.append('%s MiPlayRuntime 已并入' % ('OK' if os.path.exists(mr) else 'X '))
            if not os.path.exists(mr):
                ok = False

        # device 端：扫码能力是否真的进包了（对应 auth.qrcode.get 的通道）
        for t in (cfg.get('verify_types') or []):
            f = smali_of(tmp, t)
            short = t[1:-1].split('/')[-1]
            lines.append('%s %s 已并入' % ('OK' if os.path.exists(f) else 'X ', short))
            if not os.path.exists(f):
                ok = False

        return ok, lines
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--target', choices=sorted(TARGETS.keys()), default='player')
    ap.add_argument('--apk', default=None)
    ap.add_argument('--hub', default=None)
    ap.add_argument('--out', default=None)
    ap.add_argument('--skip-disasm-check', action='store_true')
    a = ap.parse_args()

    cfg = dict(TARGETS[a.target])
    if a.apk:
        cfg['apk'] = a.apk
    if a.hub:
        cfg['dex'] = a.hub
    if a.out:
        cfg['out'] = a.out

    for path, what in ((cfg['apk'], '原厂 APK'), (cfg['dex'], '自研 dex'),
                       (BAKSMALI_JAR, 'baksmali jar')):
        if not os.path.exists(path):
            raise SystemExit('找不到%s：%s' % (what, path))
    if cfg.get('base_dex') and not os.path.exists(cfg['base_dex']):
        raise SystemExit('找不到 base_dex：%s' % cfg['base_dex'])

    print('目标 = %s' % a.target)
    print('原厂 = %s (%d B)' % (os.path.basename(cfg['apk']), os.path.getsize(cfg['apk'])))
    print('自研 = %s (%d B)' % (cfg['dex'], os.path.getsize(cfg['dex'])))

    workdir = tempfile.mkdtemp(prefix='r1merge_')
    try:
        orig_dex = os.path.join(workdir, 'orig.dex')
        base = cfg.get('base_dex')
        if base:
            if not os.path.exists(base):
                raise SystemExit('找不到 base_dex：%s' % base)
            raw = open(base, 'rb').read()
            print('基底 dex（base_dex）= %s, %d 字节' % (os.path.basename(base), len(raw)))
        else:
            raw = extract_orig_dex(cfg['apk'])
            print('原厂 classes.dex = %d 字节' % len(raw))
        open(orig_dex, 'wb').write(raw)

        classes = build_merger(workdir)
        os.makedirs(os.path.dirname(cfg['out']) or '.', exist_ok=True)

        # ★ 多枪时链式合并：hub dex 只在第一枪并入，后续枪只做注入。
        #   DexMerger 遇到已存在的同名类会跳过并打印提示，所以重复传 hub dex 也安全，
        #   但显式链式更省时间、日志也更清楚。
        # ★ 先把外部模块并进 hub dex，再走原厂合并 + 注钩子。
        hub_dex = cfg['dex']
        mf = cfg.get('merge_from') or []
        if mf:
            print('--- 并入外部模块 ---')
            cur_hub = hub_dex
            for mi, (src_dex, pkg) in enumerate(mf):
                if not os.path.exists(src_dex):
                    raise SystemExit('找不到外部模块 dex：%s' % src_dex)
                step = os.path.join(workdir, 'hub_merge%d.dex' % (mi + 1))
                run_pkg_merger(classes, src_dex, cur_hub, step, pkg)
                cur_hub = step
            hub_dex = cur_hub
            cfg = dict(cfg, dex=hub_dex)

        cur_in = orig_dex

        # ★ 方法级补丁（改单个方法体，不动整类）。
        #   放在 merge_from 之后、patch_types 之前：
        #   目标是基底 dex 里已有的方法（如小飞 RSAUtils.verify），
        #   不需要等外部模块搬完，但必须早于注钩子，避免钩子插桩时
        #   把方法体拼接到已被替换的版本上。
        mps = cfg.get('method_patches') or []
        if mps:
            print('--- 方法级补丁（固定返回值）---')
            for i, (ptype, mname, mode) in enumerate(mps):
                step = os.path.join(workdir, 'step_meth%d.dex' % (i + 1))
                run_method_patcher(classes, cur_in, step, ptype, mname, mode)
                cur_in = step
                print('  %s->%s => %s' % (ptype, mname,
                                          'true' if mode == '--bool-true' else 'false'))
            cfg = dict(cfg, method_patched=list(mps))

        # ★ 替换原厂类（补丁）。必须在 merge_from 之后 ——
        #   补丁里的 NetPlayerService 要 new MiPlayRuntime，
        #   而 MiPlayRuntime 是 merge_from 刚搬进来的。
        ptypes = cfg.get('patch_types') or []
        if ptypes:
            print('--- 替换原厂类（tools/patch）---')
            pd = assemble_patches(workdir, ptypes)
            step = os.path.join(workdir, 'step_patched.dex')
            run_class_replacer(classes, pd, cur_in, step, ptypes)
            cur_in = step
            cfg = dict(cfg, patched=list(ptypes))

        for i, hook in enumerate(cfg['hooks']):
            step_out = os.path.join(workdir, 'step%d.dex' % (i + 1))
            print('--- 注入点 %d/%d ---' % (i + 1, len(cfg['hooks'])))
            merge_one(classes, cur_in, cfg['dex'], step_out, hook)
            cur_in = step_out
        shutil.copyfile(cur_in, cfg['out'])
    finally:
        shutil.rmtree(workdir, ignore_errors=True)

    ok = True
    if not a.skip_disasm_check:
        n_err, n_files, names = disasm_check(cfg['out'])
        print('\n--- 反编译校验 ---')
        print('  %d 个 smali，%d 条错误' % (n_files, n_err))
        for nm in names[:5]:
            print('    ! ' + nm)
        if n_err:
            ok = False

    cok, lines = content_check(cfg['out'], cfg)
    print('--- 内容校验 ---')
    for ln in lines:
        print('  ' + ln)
    ok = ok and cok

    if ok:
        print('\nOK front.dex 就绪：%s (%d 字节)'
              % (cfg['out'], os.path.getsize(cfg['out'])))
        return 0
    print('\nFAILED 校验未通过')
    return 1


if __name__ == '__main__':
    sys.exit(main())
