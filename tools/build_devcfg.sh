#!/bin/bash
# 一键构建 DeviceCfg（device 侧 18080）并产出可装的 Janus 拼包
#
#   bash tools/build_devcfg.sh            # 编译 + 测试 + 合并 + 拼包
#   bash tools/build_devcfg.sh --no-test  # 跳过桌面协议测试
#
# 产物：
#   devcfg/build/devcfg/classes.dex        自研 devcfg DEX（未合并）
#   devcfg/build/devcfg/front.dex          Janus 前置 DEX（原厂 + devcfg，两枪已注入）
#   releases/Unisound_MOD_v21.apk        最终可装包（device 进程）
#
# 与 build_hub.sh 的分工：
#   build_hub.sh      → player 进程，8080，WebUI 与播放控制
#   build_devcfg.sh   → device 进程，18080，配置类能力（只绑 127.0.0.1）

set -e
set -o pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17}"
export PATH="$JAVA_HOME/bin:$PATH"
GRADLE="${GRADLE:-gradle}"
ORIG_APK="${R1_ORIG_DIR:-./orig_apks}/Unisound_Pandora.apk"

RUN_TEST=1
for a in "$@"; do
    [ "$a" = "--no-test" ] && RUN_TEST=0
done

echo "== [1/5] 生成类名映射（扫原厂字符串池）=="
python3 devcfg/tools/gen_app_classes.py

echo
echo "== [2/5] 编译 + D8 =="
DEX="devcfg/build/devcfg/classes.dex"
rm -f "$DEX"
if [ "$RUN_TEST" -eq 1 ]; then
    "$GRADLE" :devcfg:testDevCfg :devcfg:buildDevCfgDex --offline -q 2>&1 \
        | grep -vE '^\s*$' | tail -8
else
    "$GRADLE" :devcfg:buildDevCfgDex --offline -q 2>&1 | grep -vE '^\s*$' | tail -6
fi
[ -f "$DEX" ] || { echo "X 没有产出 $DEX"; exit 1; }
echo "  devcfg dex = $(stat -c%s "$DEX") B"

echo
echo "== [3/5] 检查原厂包 =="
if [ ! -f "$ORIG_APK" ]; then
    echo "  X 找不到原厂包：$ORIG_APK"
    exit 1
fi
echo "  原厂包 = $ORIG_APK ($(stat -c%s "$ORIG_APK") B)"

echo
echo "== [4/5] dexlib2 合并 + 两枪注入 → front.dex =="
python3 tools/make_front_dex.py --target device

FRONT="devcfg/build/devcfg/front.dex"
[ -f "$FRONT" ] || { echo "X 没有产出 $FRONT"; exit 1; }

echo
echo "== [5/5] Janus 拼包 =="
mkdir -p dist/devcfg
# ⚠️ 不要在这里加 --add-resource 来修 paho 的 logcat_en_CN！
#   实测（2026-11-25 真机）：
#     ① 原包是 v1(JAR) 签名，MANIFEST.MF 收录了除自身外的**全部**条目；
#        新增文件 → v1 校验失败 → INSTALL_PARSE_FAILED_NO_CERTIFICATES。
#     ② "塞进去再 apksigner 重签" 也不成立：apksigner 重写整个 zip，
#        把 Janus 的 dex 前缀结构（file_size=整个文件、cd_off 修正）全毁掉；
#        实测重签后 dex 头 sig/checksum 立即不自洽（PK 起点也变了）。
#   结论：paho 那条崩溃**在拼包层无解**。可选路径只剩
#     (a) 改设备 locale（ro.product.locale，需要 root/改 build.prop）
#     (b) 在自研 dex 里提前触发 paho 的 LoggerFactory 初始化并吞异常
#   而实测它**不阻塞任何功能**（崩溃后主进程被拉起、devcfg 钩子照常执行），
#   所以暂不处理，避免为了消一条红字冒装不上的风险。
#
# ★ --require-class：断言前置 dex 里确实有这些类。
#   起因：改了 DevCfgServer / 新增 VoiceBridge 后，构建"成功"但包里
#   还是旧的 dex（gradle 静默没重编），装到机器上表现为路由 404。
#   把这件事变成硬失败，别让它再靠肉眼发现。
DEVCFG_VER="$(grep -E '^devcfgVersion=' version.properties 2>/dev/null | cut -d= -f2 || true)"
if [ -z "$DEVCFG_VER" ]; then
    OUT_APK="$(ls -1 releases/Unisound_MOD_v*.apk 2>/dev/null | sort -V | tail -n 1 || true)"
    [ -z "$OUT_APK" ] && OUT_APK="releases/Unisound_MOD_v32.apk"
else
    OUT_APK="releases/Unisound_MOD_v${DEVCFG_VER}.apk"
fi
mkdir -p releases
python3 tools/janus_pack_v2.py --dex "$FRONT" --apk "$ORIG_APK" \
    --require-class com.r1.devcfg.DevCfgServer \
    --require-class com.r1.devcfg.TopKeyController \
    --require-class com.r1.devcfg.WebConfigBridge \
    --require-class com.r1.devcfg.PrefsBridge \
    --require-class com.r1.devcfg.DevCfgHook \
    --require-class com.phicomm.speaker.device.custom.config.WebConfig \
    --require-class com.phicomm.speaker.device.custom.handler.PhicommChatHandler \
    --require-class com.phicomm.speaker.device.custom.handler.PhicommAlarmHandler \
    --require-class com.phicomm.speaker.device.custom.handler.PhicommReminderHandler \
    --require-class com.phicomm.speaker.device.custom.handler.PhicommMusicScheduleHandler \
    --require-class com.phicomm.speaker.device.custom.handler.PhicommExternalMusicHandler \
    --out "$OUT_APK"

# 默认只保留最新版 APK，清理历史版本
for old in releases/Unisound_MOD_v*.apk; do
    [ -e "$old" ] || continue
    [ "$old" = "$OUT_APK" ] || rm -f "$old"
done

echo
echo "== 完成 =="
echo "  产物: $OUT_APK"
echo "  说明: 装到音箱后 device 进程会在 127.0.0.1:18080 提供配置 API。"
echo "  注意: 18080 只绑回环，外部访问必须经 player 的 8080 转发。"
echo "  回滚: 卸载本包、装回原厂包即可（原厂包从未被修改）。"
