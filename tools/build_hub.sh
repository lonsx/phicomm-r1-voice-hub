#!/bin/bash
# 一键构建 EchoHub 并产出可装的 Janus 拼包
#
#   bash tools/build_hub.sh            # 编译 + 测试 + 合并 + 拼包
#   bash tools/build_hub.sh --no-test  # 跳过桌面协议测试
#
# 产物：
#   echohub/build/hub/classes.dex          自研 hub DEX（未合并）
#   echohub/build/hub/front.dex            Janus 前置 DEX（原厂 + hub 已合并，钩子已注入）
#   echohub/build/hub/assets/webui/        WebUI 资源（备查，实际编进 dex）
#   releases/EchoService_MOD_v<hubCode>.apk  最终可装包
#
# 关键变化（v1）：
#   不再手工打字节补丁，改用 dexlib2（baksmali 官方读写库）做合并 + 钩子注入。
#   原因见 tools/dexmerge/DexMerger.java 头部注释。

set -e
set -o pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17}"
export PATH="$JAVA_HOME/bin:$PATH"
GRADLE="${GRADLE:-gradle}"
# 原厂 EchoService（player 端）基线包。
# ★ 用 device_backup 里那份从真机 pull 下来的副本（2018-07-14，1160423 B）：
#   orig/ 下那份曾出现与真机不一致（cd_off 差 6083728），拼出来的包起不来。
#   这份 md5 = fc6cd0ff49e299e5263095fc395ecdd3，diff 与真机包为 0。
ORIG_APK="${R1_ORIG_DIR:-./orig_apks}/EchoService_system_20180714.apk"

RUN_TEST=1
for a in "$@"; do
    [ "$a" = "--no-test" ] && RUN_TEST=0
done

echo "== [1/6] WebUI ES5 门禁 =="
python3 echohub/tools/es5_check.py echohub/src/main/assets/webui

echo
echo "== [2/6] WebUI 结构断言（离线，不连设备）=="
# ★ 为什么要在构建里跑：WebUI 是编进 dex 的（见 WebAssets 注释），
#   改了 app.js 但没重生成 WebResXxx 的话，包里跑的还是旧界面 ——
#   这种「源码改了、产物没变」的漂移只有断言能挡住。
#   这个脚本用零依赖 DOM shim 把 app.js 真跑一遍，断言音源页结构、
#   扫码弹层是否真的渲染 <img>、模式切换显隐等（59 条）。
if command -v node >/dev/null 2>&1; then
    node tools/webui_assert.js || { echo "  ✗ WebUI 结构断言失败"; exit 1; }
else
    echo "  (跳过：找不到 node)"
fi

echo
echo "== [3/6] 编译 + D8 =="
# ★ 先删旧 dex：gradle 失败时必须让下面一句报错，绝不能拿上一次的
#   classes.dex 去拼包（工作区路径含中文时 gradle 会拒绝构建，
#   而管道 grep|tail 把退出码吃掉了，曾经就这样产出过"源码与包不一致"的包）。
DEX="echohub/build/hub/classes.dex"
rm -f "$DEX"
if [ "$RUN_TEST" -eq 1 ]; then
    "$GRADLE" :echohub:protoTest :echohub:buildHubDex --offline 2>&1 | tail -25
else
    "$GRADLE" :echohub:buildHubDex --offline 2>&1 | tail -15
fi
if [ ! -f "$DEX" ]; then
    echo "  ✗ gradle 没有产出 $DEX（构建失败，见上面的输出）"
    exit 1
fi
echo "  hub dex = $(stat -c%s "$DEX") B  ($(date -r "$DEX" '+%H:%M:%S'))"

echo
echo "== [4/6] 检查原厂包 =="
if [ ! -f "$ORIG_APK" ]; then
    echo "  ✗ 找不到原厂包：$ORIG_APK"
    echo "    请确认原厂基线包存在：$ORIG_APK"
    exit 1
fi
echo "  原厂包 = $ORIG_APK ($(stat -c%s "$ORIG_APK") B)"

echo
echo "== [5/6] dexlib2 合并 + 钩子注入 → front.dex =="
python3 tools/make_front_dex.py

FRONT="echohub/build/hub/front.dex"
[ -f "$FRONT" ] || { echo "✗ 没有产出 $FRONT"; exit 1; }

echo
echo "== [6/6] Janus 拼包 =="
mkdir -p dist/hub
# ★ 必须用 janus_pack_v2：旧版 janus_pack.py 不修正 EOCD.cd_off 与
#   CD 条目的 LFH offset，产物装不上（INSTALL_FAILED_INVALID_APK）。
#   v2 会把这两处都加上 dex 长度，并把 dex 头 file_size 改写成整个文件长度，
#   与老汪 unisound_MOD_1.3.12 的实测结构一致。
# ★ --require-class：断言前置 dex 里确实有这些类（理由同 build_devcfg.sh）。
#   EchoService 钩子类缺失 = 装上去 Hub 不会起；ops 类缺失 = 前端点按 404。
HUB_CODE="$(grep -E '^hubCode=' version.properties | cut -d= -f2 | tr -d '[:space:]')"
OUT_APK="releases/EchoService_MOD_v${HUB_CODE:-55}.apk"
mkdir -p releases
python3 tools/janus_pack_v2.py --dex "$FRONT" --apk "$ORIG_APK" \
    --require-class com.r1.hub.JanusHook \
    --require-class com.r1.hub.ops.AuthAgent \
    --require-class com.r1.hub.ops.DevProxy \
    --require-class com.r1.hub.ops.DirectMusicProxy \
    --require-class com.r1.hub.auth.QrGen \
    --out "$OUT_APK"

# 默认只保留最新版 APK，清理历史版本
for old in releases/EchoService_MOD_v*.apk; do
    [ -e "$old" ] || continue
    [ "$old" = "$OUT_APK" ] || rm -f "$old"
done

echo
echo "== 完成 =="
echo "  产物: $OUT_APK"
echo "  状态: 钩子已注入 EchoService.onCreate —— 装到音箱后 Hub 会自动在 8080 监听。"
echo "  回滚: 卸载本包、装回原厂包即可（原厂包从未被修改）。"
