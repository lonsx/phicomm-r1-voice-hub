# 发布产物说明（Releases）

本目录汇总当前经过验证的最新可安装 APK 产物清单。  
由于 `Unisound_MOD` 体积约 30 MB 且包含与系统语音框架合并后的 DEX，为保持 Git 源码仓库轻量，`.apk` 二进制文件通过 GitHub Releases 页面发布，源码包则保留完整的构造脚本（见 [04 - 二次开发与构建指南](../docs/04-二次开发与构建指南.md)）。

## 当前版本清单

| 文件名 | 目标设备/进程 | 版本 | 大小 | MD5 |
| :--- | :--- | :--- | :--- | :--- |
| `EchoService_MOD_v85.apk` | 斐讯 R1（`com.phicomm.speaker.player`） | `v1.3.85`（`hubCode=85`） | `7,429,175 B` | `65e6092c245bcddf5b54bdd95dc67333` |
| `Unisound_MOD_v48.apk` | 斐讯 R1（`com.phicomm.speaker.device`） | `v48` | `31,569,711 B` | `4a1c4696bb3e2f711d18c7f2d36bb62a` |
| `R1Console_1.5.12.apk` | Android 手机 / WSA（`com.r1.app`） | `v1.5.12`（`appCode=12`） | `642,838 B` | `ef91cd5ca51c2ac124a7926373131ba5` |

## 更新内容摘要（截至 `v1.3.85` / `v48` / `v1.5.12`）

- **故事/评书/相声有声书 NLU 规则、流式 `[CMD:...]` 泄漏修复与「更多功能」菜单可靠性优化（`v1.3.85` / `v48`）**：
  - **故事/评书/相声默认走喜马拉雅有声书**：[nlu_engine.py](../docker/r1-gateway/gateway/nlu_engine.py) 与 [IntentRouter.java](../devcfg/src/main/java/com/r1/devcfg/IntentRouter.java) 双端 1:1 扩充 `P_BOOK_CMD` 覆盖 `故事 / 评书 / 相声` 播放意图，并排除 `讲个故事 / 编个故事` 等创作类及疑问句；[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 的 `tryPlayOnlineBook()` 同步清理前导动词与句末标点。
  - **修复网关流式 `[CMD:...]` 逗号截断泄漏**：[app.py](../docker/r1-gateway/gateway/app.py) 在断句前完整解析并剥离前导 `[CMD:...]` 标签，防止标签内逗号导致半截标签读给 TTS，并将有效指令通过 `result` 事件回流执行；[test_nlu.py](../docker/r1-gateway/gateway/test_nlu.py) 与 [test_gateway.py](../docker/r1-gateway/gateway/test_gateway.py) 补充回归用例（23/23 通过）。
  - **音乐「更多功能」菜单防无响应修复**：[index.html](../echohub/src/main/assets/webui/index.html)、[app.css](../echohub/src/main/assets/webui/app.css)、[app.js](../echohub/src/main/assets/webui/app.js) 独立 `.dlgMask` 与 `.sheetMask.open` 类并互斥关闭、补齐异常捕获及加载态，`ws.send` 失败立即触发重连与 `pending` 清理。
  - **Hub RPC 并发扩容与网易云直搜兜底**：[HubServer.java](../echohub/src/main/java/com/r1/hub/http/HubServer.java) `rpcPool` 改为 6 线程 + `allowCoreThreadTimeOut(true)`（空闲 45s 回收），防止慢搜索阻塞菜单/灯效请求；[MusicAgent.java](../echohub/src/main/java/com/r1/hub/ops/MusicAgent.java) 在聚合模式下网易云单源空结果时自动回退直连 `searchNetease()`。

- **对话记录持久化、豆包原生扫码登录与三段真实延迟拆分（`v1.3.84` / `v47`）**：
  - **三段真实延迟拆分（修复 `ttsMs` 虚高为整段播报时长）**：[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 为 `playStreamUrl()`、`playMp3Bytes()`、`tryPlayViaGatewayStream()` 增加 `onStart` 回调，改为在 `MediaPlayer.start()` 起播瞬间记录首声延迟，不再等待整段语音播完；同时拆分为 **ASR（拾音结束 → 识别出文字）**、**NLU/LLM（文本发出 → 决策/首句返回）**、**TTS 首声（首句文本发出 → 开始吐声）** 三段，WebUI [app.js](../echohub/src/main/assets/webui/app.js) 顶栏与徽标同步更新为 `首声总`、`NLU`/`LLM`、`首声` 及悬停说明。
  - **对话记录持久化保存**：[DialogLog.java](../devcfg/src/main/java/com/r1/devcfg/DialogLog.java) 新增本地原子持久化（`dialog_history.json.tmp` → `rename`，`1.5s` 防抖异步写入），设定三重上限（最近 `100` 轮、`14` 天、`256 KB`），[DevCfgBootstrap.java](../devcfg/src/main/java/com/r1/devcfg/DevCfgBootstrap.java) 启动加载，[DevCfgServer.java](../devcfg/src/main/java/com/r1/devcfg/DevCfgServer.java) 默认返回 `50` 条，WebUI 请求 `100` 条。
  - **豆包网页版原生 Passport 扫码登录**：[doubao_free.py](../docker/r1-gateway/gateway/doubao_free.py)、[app.py](../docker/r1-gateway/gateway/app.py)、[webui_html.py](../docker/r1-gateway/gateway/webui_html.py) 新增扫码登录接口（`POST /api/doubao_web/qr/start`、`GET /api/doubao_web/qr/poll`、`DELETE /api/doubao_web/qr`），在网关 WebUI 将登录优先级调整为 **扫码登录（首选） → 扩展同步（备选） → 手动导入（兜底）**，[test_gateway.py](../docker/r1-gateway/gateway/test_gateway.py) 覆盖新路由与流程测试。

- **真实延迟口径修正、`调高音量` NLU 规则与超时错误可读化（`v1.3.83` / `v46`）**：
  - **ASR 停说后真实耗时 `after_stop_ms`**：[app.py](../docker/r1-gateway/gateway/app.py) 在 `WS /asr_stream` 记录收到 `stop` 时刻并返回 `after_stop_ms`（同时保留 `elapsed_ms`）；[GatewayAsrStreamClient.java](../devcfg/src/main/java/com/r1/devcfg/GatewayAsrStreamClient.java) 优先采用 `after_stop_ms`，消除此前把整段说话时间计入 `asrMs` 的虚高问题。
  - **LLM / TTS 耗时拆分**：[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 在 `GW_AI`（`/nlu_stream`）模式下于首个 `sentence` 到达时记录 `llmMs`，TTS 耗时改为从首句就绪后起算。
  - **音量调节 NLU 规则补齐**：[nlu_engine.py](../docker/r1-gateway/gateway/nlu_engine.py) 与 [IntentRouter.java](../devcfg/src/main/java/com/r1/devcfg/IntentRouter.java) 双端 1:1 补齐 `调高音量 / 提高音量 / 音量调高 / 把音量调高 / 降低音量 / 声音高一点` 等句式，避免误走大模型。
  - **探活错误不再空白**：[app.py](../docker/r1-gateway/gateway/app.py) 在 `/api/test/asr` 与 `/api/test/llm` 捕获异常消息为空时回退异常类名（如 `ReadTimeout`）。

- **R1 资源占用优化与白名单冗余服务管理（`v1.3.82` / `v45`）**：
  - **后台轮询与线程栈回收**：[PlaybackWakeupSync.java](../devcfg/src/main/java/com/r1/devcfg/PlaybackWakeupSync.java) 改为 `2.5s`（播放）/ `5s`（待机）自适应轮询并缓存全部反射句柄与词表；[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 将 6 个常驻工作线程改为 `allowCoreThreadTimeOut(true)` 守护线程池（空闲 `45–60s` 自动回收）。
  - **灯效调度器合并与热路径缓存**：[LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java) 将 4 处 `new Timer(...)` 及 `hub-light-sync` 合并为单线程 `ScheduledExecutorService`（`hub-light-sched`），监测线程放宽为 `500ms/800ms`，律动热路径缓存 `rgbToHsv` 并将 `Volume.get()` 节流至每 10 帧一次。
  - **原厂冗余服务管理（可逆白名单）**：[SysAgent.java](../echohub/src/main/java/com/r1/hub/ops/SysAgent.java) 新增纯反射 `sys.bloat.list` / `sys.bloat.set`（严格限制 `otaservice`、`bugreport`、`airskill`、`productiontest` 4 个包），WebUI「设备维护」页新增开关与一键禁用/恢复卡片（[app.js](../echohub/src/main/assets/webui/app.js)），并正确区分 Android 5.1 `PERSISTENT` 空壳常驻态（实测重启后总独占 PSS 由 `23.1 MB` 降至 `8.1 MB`，省约 `15 MB`）。

- **全链路低延迟流式优化、灯光优先级与对话记录二级页（`v1.3.81` / `v44`）**：
  - **直连模式首句流式 TTS**：[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 新增 `streamFirstClaimed`（`AtomicBoolean`）控制，保持 `gw_llm_route="device"` 时第 1 句走 `POST /tts_request` + `GET /tts_stream` 边合成边播，第 2 句起后台并行预合成消除句间停顿；`SseSentenceSplitter` 首句刷新阈值收紧至 `i >= 4`。
  - **更快 Soft VAD 句尾判定**：[SoftVadWatcher.java](../devcfg/src/main/java/com/r1/devcfg/SoftVadWatcher.java) 轮询 `40ms` → `20ms`；[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) `stopAsrSafe` 兜底等待 `350ms` → `180ms`；默认与实机 `asrBackSilMs` 可下调至 `550ms`（最低 `400ms`）。
  - **灯光优先级调整**：[LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java) 确立 `demo > 播放中的音乐氛围灯 > 夜灯 > 待机常亮氛围灯` 优先级，并保留待机态解耦。
  - **最近对话记录二级页与音乐卡片**：新增 [DialogLog.java](../devcfg/src/main/java/com/r1/devcfg/DialogLog.java)（30 轮环形缓冲，记录 ASR/TTS 引擎、流式标记、延迟、LLM 模型耗时与播放曲目），[DevCfgServer.java](../devcfg/src/main/java/com/r1/devcfg/DevCfgServer.java) 暴露 `dialogList`/`dialogClear`；WebUI 屏幕页改为入口卡片打开二级页并支持歌曲卡片一键插队播放（[app.js](../echohub/src/main/assets/webui/app.js)、[app.css](../echohub/src/main/assets/webui/app.css)）。
  - **网关流式事件补齐**：[app.py](../docker/r1-gateway/gateway/app.py) 在 `/nlu_stream` 的 SSE `tts` 事件补齐 `"engine": primary_tts`。

- **纯夜灯/氛围灯彻底解耦、大模型控灯续期、实时 FFT 音乐律动与 MOSS 分句突破 16s（`v1.3.80` / `v43`）**：
  - **纯夜灯语音开启竞态修复**：[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 在 `lightLamp(light, true)` 正确置位 `factoryLoadingLightOn` 并于关闭 `LIGHT_ID_LOADING(203)` 后等待 `280ms`；[LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java) 先同步 `device` 再写灯色，并增加 `{400, 1200, 2400, 3800}ms` 静默补写（覆盖 `203` 在 `lights_effects.conf` 中的 `3300ms` 内核渐灭窗口）。
  - **氛围灯与夜灯完全解耦**：`syncHardwareState(boolean restoreNight)` 区分来源，所有普通氛围灯操作（`power`/`effect`/`brightness`/`speed`/`musicOnly`/播放态变化）绝不重发或点亮夜灯；静态 `mono/solid` 氛围灯新增 `+3800ms` 兜底补写；修复 WebUI [app.js](../echohub/src/main/assets/webui/app.js) 读取 `light.night.state` 的多一层解包问题。
  - **大模型控灯完整展示 10s**：[LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java) 新增 `renewDemo(durationMs)` 无缝续期（不闪烁重启）与首帧日志重置；[VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 流式首部提前触发 `light.demo` 时先给 `20s`，TTS 播完后发 `renew: true, durationMs: 10000`；[nlu_engine.py](../docker/r1-gateway/gateway/nlu_engine.py)、[config_store.py](../docker/r1-gateway/gateway/config_store.py)、[webui_html.py](../docker/r1-gateway/gateway/webui_html.py) 对齐 `light.demo` 与默认系统提示词。
  - **实时 FFT 音乐律动**：[LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java) 将 `pulse`/`spectrum` 升级为 15 珠独立动画（`85ms` 级帧率），通过反射挂载 `Visualizer(0)` 实时响应低/中/高频 FFT 能量，无信号时自动回退为双拍心跳 + 环形追光。
  - **MOSS 方案 A（突破 16s 上限 + 分句流式）**：[engines.py](../docker/r1-speech/engines.py) 改为外层 `split_for_stream(max_chars=28)` 分句 + 逐句独立帧预算 `[48, 180]` + `sample_mode="fixed"`（直调 `synthesize_single_chunk()` 免写 `/tmp`），并实现 `stream_synthesize()` 逐句输出 PCM；网关 `local_timeout_s` 上限放宽至 `180s`（实测 137 字长文 `28.68s` WAV / `RTF=1.51`）。

- **AirPlay/DLNA 服务启停修复、室内温湿度 HA NLU 与 `R1Console 1.5.12`（`v1.3.73`）**：
  - [DevAgent.java](../echohub/src/main/java/com/r1/hub/ops/DevAgent.java)：`setCast()` 改为优先调用 `startServer` / `stopServer`，修复 AirPlay/DLNA 打开后误调播放 `start()/stop()` 返回虚假成功的问题（实测监听 `5002` 并广播 `_raop._tcp.local.`）。
  - [IntentRouter.java](../devcfg/src/main/java/com/r1/devcfg/IntentRouter.java) & [nlu_engine.py](../docker/r1-gateway/gateway/nlu_engine.py)：双端 1:1 同步补充室内空间与气温/温度/湿度/几度/冷不冷热不热词表，配置 HA 时优先走 `HOME_ASSISTANT`。
  - [doubao_free.py](../docker/r1-gateway/gateway/doubao_free.py)：`frontierx` 1.5.10 改为收发并发 + 单调时钟 `2ms/帧` 微节流追帧 + `SessionFinished` 静默自动重试（重试放宽至 `4ms/帧`），实测 `/api/test/asr` 达 `11/11`。
  - **R1Console `1.5.12`**：全新 R1 主题启动图标（多密度 + Android 自适应图标）；ADB 文件管理支持操作后自动刷新、`⋯` 菜单/长按、文件夹增删改与防覆盖重命名。

- **Docker 镜像精简、上游直引与按路径增量 CI（`main` / `v1.3.71`）**：
  - [docker/r1-go-music-api](../docker/r1-go-music-api/docker-compose.yml)：移除无自研代码的包装 `Dockerfile`，直接引用上游官方双架构镜像 `guohuiyuan/go-music-api:latest`（通过 `working_dir` 持久化 `./data/cookies.json`）。
  - [.github/workflows/docker-images.yml](../.github/workflows/docker-images.yml)：仅保留 3 个自研/适配镜像（`r1-gateway`、`r1-qq-api`、`r1-kuwo-api`），并升级为**按改动路径增量构建**（`v*` 标签或 workflow 变更时全量构建）。
  - 对 3 个自研 `Dockerfile` 落实最小化瘦身与 `.dockerignore`（`r1-gateway` 改用 BuildKit bind mount 装 wheel 并排除测试文件；`r1-gateway`/`r1-kuwo-api` 剔除 `uvicorn[standard]` 冗余依赖；`r1-qq-api` 清理克隆产物 `.git`/文档/测试目录并启用 `PYTHONDONTWRITEBYTECODE=1`）。

- **全能 `r1-gateway` 语音网关升级、免费豆包双路 ASR/TTS 与中文 Edge 音色（`EchoService_MOD_v69` ~ `v71` + `Unisound_MOD_v31` ~ `v32`）**：
  - **免费豆包双 ASR + 网页 TTS**：在 [doubao_free.py](../docker/r1-gateway/gateway/doubao_free.py) 复刻免配置 **豆包输入法 ASR（`doubao_ime`）**（Protobuf + Opus，自动注册设备凭证并缓存）、**豆包网页账号 ASR（`doubao_web`）**（Passport 原生扫码登录，TLS 1.2 握手修复）与 **豆包网页账号 TTS（`doubao_web`）**（复用扫码 Cookie）。
  - **微软 Edge-TTS 音色精简校准**：结合 TalkifyTTS 目录与线上 `edge_tts.list_voices()` 实测筛选，保留 **14 款实测可用中文音色**（普通话 6、方言 2、粤语/台湾 6）。
  - **网关托管配置与端侧双路解耦**：重构 [app.py](../docker/r1-gateway/gateway/app.py)、[config_store.py](../docker/r1-gateway/gateway/config_store.py)、[speech_engines.py](../docker/r1-gateway/gateway/speech_engines.py)、[nlu_engine.py](../docker/r1-gateway/gateway/nlu_engine.py) 与 [webui_html.py](../docker/r1-gateway/gateway/webui_html.py)，支持容器侧统一托管凭证与多路竞速/主备，并与音箱端 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) / [LivePcmTailer.java](../devcfg/src/main/java/com/r1/devcfg/LivePcmTailer.java) 协同，明晰 HA/天气回交音箱执行的安全边界。
  - **WebUI 细节修复**：修正音乐页唱片指针播放/暂停状态反转与灯光设置页「保存并应用音乐灯效」按钮范围/样式（[app.js](../echohub/src/main/assets/webui/app.js)、[app.css](../echohub/src/main/assets/webui/app.css)），补充 [webui_assert.js](../tools/webui_assert.js) 离线断言。

- **修复主唤醒词偶发显示为「继续播放」等免唤醒词（`EchoService_MOD_v68`）**：
  - **根因**：播放音乐期间原厂/同步器会将「继续播放 / 暂停播放 / 上一首 / 停止播放」等免唤醒词写入 `UserPerferenceUtil.effectiveWakeupword`（无序 `SharedPreferences StringSet`）；而 [VoiceAgent.java](../echohub/src/main/java/com/r1/hub/ops/VoiceAgent.java) 此前优先读 `getEffectWakeupword` 且直接取第 0 个元素，导致集合首位碰巧出现 `"继续播放"` 时被误展示为当前生效唤醒词（甚至回填输入框）。
  - **修复**：调整 `readFactoryWakeWord()` 优先查询 `getActuallyMainWakeupWord` → `getWakeupWord` → `getEffectWakeupword`，并在 `pickWord()` 与 `noteWakeWord()` 中过滤播放期免唤醒控制词，确保只读取并展示真正的主唤醒词。

- **移除灯光/关于页重复的独立闹钟音量卡片 & 修复多容器酷我直连搜歌空结果（`EchoService_MOD_v67`）**：
  - [app.js](../echohub/src/main/assets/webui/app.js)：移除误置于「灯光」与「关于」页的「独立闹钟音量」重复卡片，仅保留在「闹钟与定时」页面；补充 `webui_assert.js` 离线断言覆盖。
  - [TlsHttp.java](../echohub/src/main/java/com/r1/hub/net/TlsHttp.java)：`request()` 改为手动跟踪 `301/302/303/307/308` 跳转（解决 `HttpURLConnection` 拒绝 `http:// → https://` 跨协议重定向的问题）。
  - [MusicAgent.java](../echohub/src/main/java/com/r1/hub/ops/MusicAgent.java)：酷我直连搜歌改为直连 `https://www.kuwo.cn/search/searchMusicBykeyWord` 并新增 `search.kuwo.cn/r.s` 兜底，消除原 `http://www.kuwo.cn` 返回 178B `301` HTML 导致多容器下「酷我」搜歌为空的故障。

- **修复纯夜灯常亮关不掉（`EchoService_MOD_v66` + `Unisound_MOD_v30`）**：
  - **根因**：原厂 `LedLight.setColor(long, int)` 仅使用单一静态 `mColor` 做同色去重而不区分 `ledMask`；当夜灯开启底部或上下灯环再关闭时，先写 `MASK_TOP = 0` 会把 `mColor` 置为 `0`，随后 `ledOff()` 写 `MASK_ALL = 0` 因 `mColor == 0` 被直接跳过，导致底部 15 颗灯珠保持常亮。
  - **修复**：
    - [LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java)：`setLedMaskColor` 改为优先直调原生 `LedLight.set_color(long, int)` 并重置 `mColor = -1` 哨兵（绕过单色缓存），确保 `bottom` / `top` / `both` 任意区域开关均可靠落到 JNI 硬件驱动；同时收敛 `syncHardwareState` 仅在关闭夜灯时清理 `MASK_TOP`，普通暂停不再误触顶部白灯。
    - [IntentRouter.java](../devcfg/src/main/java/com/r1/devcfg/IntentRouter.java) 与 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java)：扩展 `"把灯关掉/关掉灯"` 识别，并在夜灯开启期间语音说 `"关灯"` 时携带 `clearNight=true` 一并关闭夜灯。
    - [app.js](../echohub/src/main/assets/webui/app.js)：切换夜灯参数后同步刷新前端 `CFG['light.night.*']` 本地缓存。

- **纯 Java 喜马拉雅有声书直连 & 蜻蜓 FM QR 扫码直登（`EchoService_MOD_v64` ~ `v65`）**：
  - **喜马拉雅去 Docker 化**：新增 [XimalayaDirect.java](../echohub/src/main/java/com/r1/hub/auth/XimalayaDirect.java)，联合 [BookAgent.java](../echohub/src/main/java/com/r1/hub/ops/BookAgent.java) 与 [DirectMusicProxy.java](../echohub/src/main/java/com/r1/hub/ops/DirectMusicProxy.java) 实现纯 Java 在线搜索、选集、`/play?type=ximalaya` Range 流式代理与 App QR 扫码登录，彻底摆脱 `r1-ximalaya` 容器依赖（[docker/r1-music-stack/docker-compose.yml](../docker/r1-music-stack/docker-compose.yml) 已移除 `ximalaya` 服务）。
  - **蜻蜓 FM 扫码登录与我的收藏**：新增 [QingtingDirect.java](../echohub/src/main/java/com/r1/hub/auth/QingtingDirect.java)，配合 [AuthAgent.java](../echohub/src/main/java/com/r1/hub/ops/AuthAgent.java)、[NewsAgent.java](../echohub/src/main/java/com/r1/hub/ops/NewsAgent.java) 与 [app.js](../echohub/src/main/assets/webui/app.js) 新增蜻蜓扫码弹窗与 Cookie 持久化；登录后 `fm.categories` 自动注入 `-98`「我的蜻蜓收藏」分类，并支持 `-99` 自定义电台清单与语音/网页直搜点播。

- **参考小智 V2.0.8 体验升级与全向控增强（`EchoService_MOD_v63` + `Unisound_MOD_v28` ~ `v29`）**：
  - **「我的节目」收藏与按书断点续播**：`BookAgent` 新增 `prog.add`/`prog.has`/`prog.list`/`prog.remove`/`prog.play`，按书持久化分集与播放秒数（续播回退 5 秒防漏听）；`IntentRouter` 新增 `收藏这本书`/`取消收藏这本书`/`播放我的节目`/`继续听上次那本`/`继续听<书名>`。
  - **按歌手连播与在线随机池**：`MusicAgent` 与 `IntentRouter` 新增 `music.play.artist`（如 `放周杰伦的歌`/`来5首邓丽君`）与 `music.random`（`随机播放在线音乐`/`换一批`/WebUI「在线随机听」）。
  - **纯夜灯模式**：[LightAgent.java](../echohub/src/main/java/com/r1/hub/ops/LightAgent.java) 新增 `light.night.set`（顶部/底部/全环亮度与柔和色调节，夜灯态下自动抑制播放联动灯效与唤醒/加载白灯）。
  - **顶部实体键单双击增强 & 独立闹钟音量**：新增 [TopKeyController.java](../devcfg/src/main/java/com/r1/devcfg/TopKeyController.java) 与 [tools/patch/PhicommKeyEventController.smali](../tools/patch/PhicommKeyEventController.smali) 支持单击停止响铃闹钟、双击双向切换休眠闭麦；[ConfigAgent.java](../echohub/src/main/java/com/r1/hub/ops/ConfigAgent.java) 与 [AlarmBridge.java](../devcfg/src/main/java/com/r1/devcfg/AlarmBridge.java) 新增 `alarm.volume`（`alarm_volume`）独立响铃音量并自动保护恢复媒体音量。

- **落雪 Docker（`r1-lxserver`）聚合音源接入（`EchoService_MOD_v62` + `docker/r1-lxserver`）**：
  - 新增 [docker/r1-lxserver/docker-compose.yml](../docker/r1-lxserver/docker-compose.yml)（端口 `9527`，持久化 `./data`、`./music:/server/music`、`./logs`、`./cache`）及部署说明 [docker/r1-lxserver/README.md](../docker/r1-lxserver/README.md)。
  - [MusicAgent.java](../echohub/src/main/java/com/r1/hub/ops/MusicAgent.java)、[DockerAuthAgent.java](../echohub/src/main/java/com/r1/hub/ops/DockerAuthAgent.java) 与 `app.js` 在「聚合音乐 API」新增 `落雪 Docker · lxserver` 引擎，支持搜索、`songInfo` 完整传参取链与音质降级、多源歌词及四步链路自检。

- **全原生 Java 多引擎语音网关、AI 流式输出、天气兜底与暂停定位修复（`EchoService_MOD_v59` ~ `v61` + `Unisound_MOD_v24` ~ `v27`）**：
  - 新增 [DoubaoClient.java](../devcfg/src/main/java/com/r1/devcfg/DoubaoClient.java)、[EdgeTtsClient.java](../devcfg/src/main/java/com/r1/devcfg/EdgeTtsClient.java)、[XunfeiClient.java](../devcfg/src/main/java/com/r1/devcfg/XunfeiClient.java)、[WsClient.java](../devcfg/src/main/java/com/r1/devcfg/WsClient.java)，在端侧纯 Java 实现 ASR 与 TTS 自由组合及多主备配置（原厂云知声 / 硅基流动 / 讯飞 / 豆包 ASR + 原厂离线 / Edge-TTS / 讯飞 / 豆包 TTS），无需依赖容器即可完成高自然度识别与 AI 流式分段播报（`ai_stream`），并完善 WebUI 下拉发音人与外部凭证测试按钮（`ai.test` / `ha.test` / `voice.sf.test` / `voice.xf.test` / `voice.doubao.test`）。
  - 新增 [WeatherAgent.java](../echohub/src/main/java/com/r1/hub/ops/WeatherAgent.java)，支持和风天气与 Open-Meteo 天气查询兜底；对齐原厂等待拾音、说话收音与播歌灯效逻辑。
  - 修复 [PCtl.java](../echohub/src/main/java/com/r1/hub/ops/PCtl.java) 与 [tools/patch/NetPlayerService.smali](../tools/patch/NetPlayerService.smali) 在 WebUI 暂停后恢复从头播放及定位（`SEEK`）失败的缺陷。

- **屏蔽开机音效设置项 & 语音点歌默认相关度排序（`EchoService_MOD_v58` + `Unisound_MOD_v23`）**：
  - **新增「屏蔽开机音效（静音启动）」设置项**：
    - [ConfigAgent.java](../echohub/src/main/java/com/r1/hub/ops/ConfigAgent.java) 新增 `device.muteBootSound`（默认 `false`）并在 `toWebCfgPayload()` 同步为 `mute_boot_sound` 至 `device` 侧。
    - [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 将 `mute_boot_sound` 持久化写入 `gateway_prefs`；[DevCfgHook.java](../devcfg/src/main/java/com/r1/devcfg/DevCfgHook.java) 暴露 `isBootSoundMuted(ctx)`；[tools/patch/PhicommInitializeHandler.smali](../tools/patch/PhicommInitializeHandler.smali) 在 `playInitDoneTips()` 初始化就绪前检查该开关，开启时跳过 `bootloader_completed`（`0x7f040001`）开机提示音并直接完成业务初始化。
    - [app.js](../echohub/src/main/assets/webui/app.js) 在「设备维护 → 开机设置、定时重启与维护」卡片新增「屏蔽开机音效（静音启动）」开关。
  - **语音点歌默认按相关度排序，音源顺序仅保留给 WebUI 搜索**：
    - [MusicAgent.java](../echohub/src/main/java/com/r1/hub/ops/MusicAgent.java)：`music.search`（WebUI 搜索）继续走 `searchMulti` 按 `music.order` 顺序呈献多源结果；`music.demand`（语音点歌）改走新增 `searchDemandPool` 从所有已启用音源公平并行采样（不再因 `music.order` 与 `limit=12` 截断后端平台），并在 `rankDemandCandidates` / `scoreCandidate` 中移除 `music.order` 加权，按歌名精确度、歌手匹配、多源共识与平台内热门度重排（避免点歌 `"十年"` 被排序靠前的 `"五十年以后"` 抢占）。
    - [IntentRouter.java](../devcfg/src/main/java/com/r1/devcfg/IntentRouter.java) 与 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java)：扩展 `点歌/点播/我要听/...` 显式点歌前缀解析，并为兜底直连搜索补充 `sortFallbackTracksByRelevance` 相关度重排。

- **喜马拉雅搜书选集与直连兜底修复（`EchoService_MOD_v57` + `docker/r1-ximalaya`）**：
  - **根因**：喜马拉雅旧移动端接口 `mobile.ximalaya.com/mobile/v1/album/track/...` 全站返回 `ret=924`（`亲，该内容因故已下架，请您谅解`），而 `www.ximalaya.com/revision/album/v1/getTracksList` 在未登录下返回 `ret=401/407`，导致 `r1-ximalaya` `/api/ab/episodes` 返回空数组 `[]`。
  - **修复**：
    - [BookAgent.java](../echohub/src/main/java/com/r1/hub/ops/BookAgent.java)：`book.episodes` 与 `book.play` 统一经 `fetchEpisodesWithFallback` 拉取分集；当容器返回空列表时，自动通过 [TlsHttp.java](../echohub/src/main/java/com/r1/hub/net/TlsHttp.java) 直连 `revision/play/v1/show` 获取专辑正序/倒序最多 50 集，并复用容器 `/api/ab/stream` 或直解音频流，无需立即重启 NAS 容器即可选集点播。
    - [docker/r1-ximalaya/service/app.py](../docker/r1-ximalaya/service/app.py)：同步升级 `/api/ab/episodes`，支持已登录 Cookie 走 `getTracksList` 完整分页，未登录/`mobile/v1` 返回 `ret=924` 时自动回退 `revision/play/v1/show`。
    - [app.js](../echohub/src/main/assets/webui/app.js)：选集页每次拉取 `size=50` 并新增「正序 / 最新倒序」切换按钮。

- **播放态免唤醒「暂停播放」与防暂停后自动续播 / MiPlay 双流并发修复（`EchoService_MOD_v56` + `Unisound_MOD_v22`）**：
  - **修复播放期 `playState=6/7` 导致免唤醒词被清空**：`NetPlayer4` 流媒体播放进入 `MEDIA_BUFFERING_START(6)` / `MEDIA_BUFFERING_END(7)` 后，原厂 `NetPlayer4.isPlaying()` 返回 `false`，触发 `PlaybackWakeupSync` 误判退出播放态并移除 `"暂停播放"` / `"停止播放"` 等免唤醒词。现已通过 [tools/patch/NetPlayer4.smali](../tools/patch/NetPlayer4.smali)、[PCtl.java](../echohub/src/main/java/com/r1/hub/ops/PCtl.java) 与 [PlaybackWakeupSync.java](../devcfg/src/main/java/com/r1/devcfg/PlaybackWakeupSync.java) 将状态 `6/7` 纳入播放期判定与 `playing` 状态输出，保持全播放周期免唤醒词常驻，并同步修正 WebUI 播放/暂停按钮状态。
  - **修复 WebUI / 语音暂停后过一会儿自动续播**：
    - 通过 [tools/patch/NetPlayer4$16.smali](../tools/patch/NetPlayer4$16.smali) 与 [tools/patch/NetPlayer4.smali](../tools/patch/NetPlayer4.smali) 增加 `mPauseByFocusLoss` 标记：仅因瞬时音频焦点丢失（`AUDIOFOCUS_LOSS_TRANSIENT`）暂停时才允许在 `AUDIOFOCUS_GAIN` 恢复，用户主动 `pause()` / `stop()` 不会再被系统提示音/TTS 夺还焦点后强行拉起播放。
    - 通过 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 与 [HandlerRegistrar.java](../devcfg/src/main/java/com/r1/devcfg/HandlerRegistrar.java) 在执行 `"pause"` / `"stop"` 或观测到 `PCtl` 侧 `userPaused` / `pauseEpoch` 推进时，同步清除原厂 `DefaultMusicHandler` / `PhicommMusicHandler` / `PhicommExternalMusicHandler` 的 `shouldResume` 标记及 `musicPausedByWakeup`，防止唤醒超时会话结束后 `doResume` 自动续播。
  - **修复 MiPlay 妙播起播时误唤醒后台音乐导致双流同播**：
    - 通过 [tools/patch/EasyPlayer.smali](../tools/patch/EasyPlayer.smali) 补全 `MiPlayHost` 调用的 `miplaySessionStarted()`（暂停当前 `mOnlinePlayer` / `mNetPlayer` 并置位 `mMiPlaySessionActive`）与 `miplaySessionEnded()`，并在 `EasyPlayer.start()` 拦截来自 `com.xiaofei.miplay.*`（如起播前 `alone_state`）的自动起播请求；同时在 [MiPlay.java](../echohub/src/main/java/com/r1/hub/ops/MiPlay.java) 与 [PCtl.java](../echohub/src/main/java/com/r1/hub/ops/PCtl.java) 起播本地音乐前先调用 `disconnectActiveCast()` 断开活跃投屏，消除双音乐叠加。

- **全仓代码审查与全链路问题修复（`EchoService_MOD_v55` + `Unisound_MOD_v21` + `R1Console_1.5.10` + `docker`）**：
  - **`devcfg` 会话/线程/配置同步**：修复 `VoiceGateway.sessionStartMs` 结束后未归零导致首次唤醒后锁死 `PlaybackWakeupSync` 的缺陷；将 `AlarmBridge.dismiss()` 与 `VoiceGateway.restoreWakeup()` 中的网络请求与小爱未安装提示移至后台线程（消除主线程 `NetworkOnMainThreadException`）；修复 `AlarmBridge.fireRing()` 纯文本提醒不清除 `ringing` 标志、`/direct/qq` 响应解析、`playMusicQuery` 优先遵循 `music.order`、`playTtsSync` 校验 `gwEnabled`、`handleDirectHomeAssistant` 透传 `ha_agent`、`handleQWeather` 空值保护、`gw_xf_voice` 与 `ai_prompt` 同步、`EngineBridge.paramNames` Android 5.1 (API 22) 兼容、`Sp.get()` 与 `Ref` 线程安全。
  - **`echohub` & `WebUI` 功能与契约对齐**：修复 `PCtl.player.seek` `delta_ms` 读取 `position` 与 `setAlbumUrl` 透传；修复 `SoundAgent` 中文 EQ 预设（如摇滚/流行/爵士）与毫贝刻度检测；补全 `LightAgent` 对 `breath`/`marquee`/`aurora`/`spectrum`/`solid` 灯效实现；修复 `WebUI app.js` 进度毫秒转秒、当前歌曲收藏字段（`songName`/`singer`/`url`）、收藏索引对齐及过期封面清理；修复 `FavAgent`、`BookAgent`（切至 `TlsHttp` 支持 chunked/HTTPS）、`DirectMusicProxy`（补全酷我 `/play`）、`MusicAgent`（QQ Cookie 透传）、`DockerAuthAgent`、`VoiceAgent`（`voice.asr.opt`）、`HubServer`（分会话屏幕流停止与上传完整性校验）、`CapAgent`（捕获超时防护）与 `BusAgent`。
  - **`docker`、`R1Console` 与构建脚本**：修复 `r1-gateway` HA 鉴权头、`/tts?voice=`、`/ack` 原子写与流式 URL 规范化；修复 `r1-ximalaya` QR 轮询状态判定、`r1-kuwo-api` 微信 state 持久化和 `r1-qq-api` 异常连接释放；修复 `app` 中 `NetCtl` 硬编码占位 IP、`AdbActivity` 强制安装开关及 `MainActivity` 子资源错误误判；加固 `build_devcfg.sh` / `build_hub.sh`。

- **播放期免唤醒“暂停播放 / 停止播放 / 继续播放 / 切歌”全链路修复（`EchoService_MOD_v54` + `Unisound_MOD_v20`）**：
  - 新增 [PlaybackWakeupSync.java](../devcfg/src/main/java/com/r1/devcfg/PlaybackWakeupSync.java) 与 [EngineBridge.java](../devcfg/src/main/java/com/r1/devcfg/EngineBridge.java) `setWakeupWord` 桥接：在 `EchoService` 播放/暂停/缓冲期（`playing` 或 `playState=1/2/3`）自动将 `music_running_wakeup_words` 11 词及 **`停止播放`** 动态编入 `NativeANTEngine` 唤醒词表；停止/播完后恢复为主唤醒词（避开 ASR/TTS/休眠/外接音源期）。
  - 修复 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) `performAction` 与 `restoreWakeup`：`resume` / `next` / `prev` 改为优先调用 `EchoHub` `player.resume` / `player.next` / `player.prev`（修正此前因 `PhicommPlayer` 非空而跳过 `EchoHub` 且反射方法名误写为 `next`/`prev` 而非 `playNext`/`playPrev` 的缺陷），并在 `executeWakeFreeDecision` 后兜底保持唤醒态。
  - [PCtl.java](../echohub/src/main/java/com/r1/hub/ops/PCtl.java) `player.state` 新增 `brief` 轻量模式，支持高频低开销轮询播放态。

- **唤醒“我在”白灯保持与加载呼吸灯精确控制（`Unisound_MOD_v19`）**：
  - 修复 `v18` 中 `onTTSEventPlayingEnd` 在唤醒应答 `"我在"` 播完（即将进入 `doEnterASR` 听音）时误触发 `onInterrupt()` 熄灭白色唤醒听音灯的问题：通过 `factoryLoadingLightOn` 标记仅在当前轮经历过 `onASREventRecordingStop` 点亮加载灯后，才在原厂 TTS/Cancel 结束时调用 `PhicommLightListener.onTTSEnd()`（只灭加载灯，不灭唤醒白灯）。

- **“再见”等离线 NLU 混合指令与兜底灭灯修复（`Unisound_MOD_v18`）**：
  - 修复 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) `extractFactoryAsrText` 解析 `local_asr[].recognition_result` 嵌套 JSON（`mix` 模式如 `{"text":"再见", ...}`），使 `"再见"` 正确命中 `IntentRouter` 的 `exit_chat` 并通过 `restoreWakeup` 熄灭顶部加载呼吸灯。
  - 修复 [GatewayGuard.java](../devcfg/src/main/java/com/r1/devcfg/GatewayGuard.java)：拦截迟到的 `onASREventRecordingStop`（防止命令已接管后再点亮加载灯），并在 `onTTSEventPlayingEnd` / `onTTSEventStop` / `onASREventCancel` 兜底熄灭加载呼吸灯，防止原厂 `DefaultANTLaunchHandler` 提前吞掉事件导致灯效长亮。

- **语音点歌原唱精准匹配、呼吸灯懒解析灭灯与播放信息查询修复（`EchoService_MOD_v53` + `Unisound_MOD_v17`）**：
  - 修复语音点播（如 `"播放陈奕迅10年"`）误播翻唱问题：[MusicAgent.java](../echohub/src/main/java/com/r1/hub/ops/MusicAgent.java) 新增 ASR 中文数字还原（`10年→十年`，保留 4 位年份）、Navidrome 无空格「歌手+歌名」自动拆词检索，以及点播候选原唱/歌手/歌名精准度重排（大幅压低翻唱/伴奏/Remix）。
  - 修复呼吸灯持续闪烁问题：[HandlerRegistrar.java](../devcfg/src/main/java/com/r1/devcfg/HandlerRegistrar.java) 与 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 修复 `onEngineInitDone@head` 阶段尚未创建 `DefaultLightsHandler` 导致 `light=null` 的时序缺陷，改为首次交互懒解析 `PhicommLightListener` 并调用 `onInterrupt()` 关闭加载闪烁灯。
  - 修复“当前正在播放的歌曲”落入大模型回复获取不到：[IntentRouter.java](../devcfg/src/main/java/com/r1/devcfg/IntentRouter.java) 扩展 `P_PLAYER_INFO` 覆盖 `"当前正在播放的歌曲"` / `"现在播放的是什么歌"` / `"这首歌是谁唱的"` 等问法，并修复 [PCtl.java](../echohub/src/main/java/com/r1/hub/ops/PCtl.java) `player.info` 与 `handleFavCurrent` 读取 `title`/`artist`（应为 `songName`/`singer`）导致曲目为空的字段错位。
- **语音点歌起播与加载呼吸灯基础修复（`EchoService_MOD_v52` + `Unisound_MOD_v16`）**：
  - 修复 [PCtl.java](../echohub/src/main/java/com/r1/hub/ops/PCtl.java) 派发播放全部传入 `Boolean.FALSE` 导致卡死在 `MEDIA_PREPARING`（`playState=3`）不发声的问题：统一改为 `startSelf=true`，并通过 `EasyPlayer.play` 优先退出外接占用态；修复 `player.playlist` 对语音兜底对象数组 `[{title, artist, url}]` 的兼容；增加酷我旧接口非 JSON/HTML 响应防护。
  - 修复 [VoiceGateway.java](../devcfg/src/main/java/com/r1/devcfg/VoiceGateway.java) 在 `Route.MUSIC` 等无 TTS 回复路由下仅调用空实现 `SimpleLightListener.onRecognizeStop()` 导致顶部加载呼吸灯持续闪烁的问题：`lightLamp(light, false)` 改为同时触发 `onInterrupt()`（调用 `PhicommLightListener.turnOffLoadingLight()`），并将 `music.demand` 读超时提升至 `15000ms`。

- **普通问答控制隔离（`Unisound_MOD_v15`）**：「大模型是什么」「暂停播放是什么意思」「如何进入休眠」等疑问句直达 AI 问答，不再命中本地控制；普通问答中模型误输出的 `[CMD:...]` 设备指令会被忽略。真机已验证 6 组问题均为 `FALLBACK`，明确暂停、休眠、音量与点歌指令保持原路由。

- **喜马拉雅搜书入口整合至「音乐搜索」（`EchoService_MOD_v51`）**：
  - 移除「设备 → 音源 → 分类 3 · 有声书」设置页内嵌的搜书框与选集列表，仅保留服务配置、扫码授权与导引提示。
  - 在「音乐 → 更多功能 → 音乐搜索」芯片栏新增 **「喜马拉雅」** 选项卡，统一支持搜书（`book.search`）、查看专辑剧集（`book.episodes`）与直接点播（`book.play`）。
- **`r1-kuwo-api` 扫码登录与携权高音质解析全面增强（`EchoService_MOD_v50` + `docker/r1-kuwo-api`）**：
  - `r1-kuwo-api` 新增官方 QQ OAuth（`pt_3rd_aid=100243533`）与微信扫码（`appid=wx41c1275bb3e28427`）双通道登录、`/data/cookie.json` 持久化、`GET /auth/status`、`POST /auth/logout`、`POST /auth/cookie`、`GET /toplist`（热歌/新歌/飙升榜）及 `newlyric.kuwo.cn` XOR+zlib 逐字歌词兜底。
  - 播放链路升级为携用户登录 Cookie/`uid`/`sid` 的 `https://mobi.kuwo.cn/mobi.s` 主通道（支持 `320kmp3`/`192kmp3`/`128kmp3`/`flac`/`2000kflac`）+ `antiserver.kuwo.cn/anti.s` 兜底，搜索升级为 `www.kuwo.cn/search/searchMusicBykeyWord` 主用接口。
  - `DockerAuthAgent`、`AuthAgent`、`QqDirect`、`MusicAgent` 与 WebUI「酷我音乐」卡片打通：填入 `r1-kuwo-api` 地址后可点「酷我扫码登录」（QQ）或「微信扫码」直连容器扫码与同步登录态，地址留空自动退回设备直登；所有酷我请求均随带用户 Cookie。
- **`r1-qq-api` 切换为 `L-1124/QQMusicApi` 官方内核 + `EchoHub` 原生兼容（`EchoService_MOD_v49` + `docker/r1-qq-api`）**：
  - `docker/r1-qq-api` 改基于 `L-1124/QQMusicApi`（`v0.9.0` 官方 FastAPI Web 镜像，含完整 `zzc` 请求签名、QIMEI 设备指纹持久化、QRC 解密、SQLite 凭证池与自动续期，并在 `./data` / `./qq-data` 持久化状态），配合极薄 R1 兼容适配层继续提供 `:3300`、`/health`、`/stream`、`/lyric`、`/user/songlist` 与 JSON Cookie 自动转换。
  - `DockerAuthAgent`、`MusicAgent`、`QqDirect` 与 `DirectMusicProxy` 同步兼容上游 `L-1124/QQMusicApi` 原生整数扫码状态码（`0/1/2/3/4`）、`num` 搜索分页参数、`MP3_320`/`MP3_128`/`AAC_192` 音质枚举以及标准 HTTP Cookie 头转换。
- **免唤醒指令与扩展语音能力全量上线（`EchoService_MOD_v48` + `Unisound_MOD_v14`）**：
  - **免唤醒直控**：`GatewayGuard.onWakeupResult` / `VoiceGateway.onWakeupResult` 解析 `local_asr`，将非用户主唤醒词的固定切歌/音量控制命令直接交由 `IntentRouter` 静默执行（不打断当前音乐、不播报「我在」、不进入唤醒后 ASR 录音）。
  - **播放进度与状态**：新增 `player.seek` 相对/绝对快进快退（`快进1分钟`、`快退30秒`、`从2分30秒开始播放`）、`player.info`（`这是什么歌`/`查询播放信息`）与语音指令开关语音报时（`打开/关闭语音报时`）。
  - **云端红心同步与快捷切源**：`FavAgent` 收藏播放默认倒序（最新收藏先播），`fav.add`/`fav.remove` 异步调用 `NetEaseDirect.likeSong` 同步网易云红心；新增 `music.source.switch` 语音切源（QQ/网易云/酷我/本地）。
  - **网易云专属推荐与网易播客**：`MusicAgent` 新增 `music.special.play`（`liked`/`daily`/`fm`/`radar`/`radio`/`podcast`）与 `music.podcast.search`，WebUI「更多功能 → 我的歌单」新增 **「网易播客」** 标签与 `#pod-q` 搜索框，网易云歌单列表内置官方「私人雷达 / 新歌雷达 / 时光雷达」入口。
  - **新闻头条与广播电台**：新增 `NewsAgent`（`news.play` / `news.next` / `news.prev` / `radio.play`），接入人民网与中新网 RSS 头条及中国之声 / 经济之声 / 音乐之声 / 文艺之声广播直播流。
  - **Docker Compose 与项目文档完善**：保留完整编排 [docker/r1-music-stack/docker-compose.yml](../docker/r1-music-stack/docker-compose.yml)，并补全独立的 [docker/r1-navidrome/docker-compose.yml](../docker/r1-navidrome/docker-compose.yml) 与 [docker/r1-netease-api/docker-compose.yml](../docker/r1-netease-api/docker-compose.yml)；在 `README.md` 补充参考与致谢项目说明。

- **语音设置免网关模式优化（`EchoService_MOD_v47` + `Unisound_MOD_v13`）**：
  - WebUI「设备 → 语音设置」切换到 **「免网关 · 本机直连大模型」** 时，自动隐藏仅在容器网关下生效的 **③ 语音合成 TTS（Edge-TTS / 讯飞三件套 / 音色试听）** 与「测试网关连通」按钮，只保留硅基流动 ASR 与连续对话轮数配置。
  - `VoiceGateway.playTtsSync` 显式判断 `!"direct_ai".equals(gwMode)`，确保免网关模式下即使用户旧配置中残留了 `gwUrl` 也强制走音箱本地离线 TTS 播报。
- **喜马拉雅有声书扫码登录（`EchoService_MOD_v46` + `r1-ximalaya`）**：
  - `r1-ximalaya` 新增 `/api/ab/qr/get`、`/api/ab/qr/state`、`/api/ab/auth/status` 与 `/api/ab/auth/logout`，扫码后 VIP 登录态持久化保存至容器 `/data/cookie.json`。
  - `DockerAuthAgent`、`AuthAgent` 与 WebUI **分类 3 · 有声书** 新增 **「喜马拉雅扫码」** 按钮、实时登录态显示与退出登录入口。
- **简化在线音乐 WebUI 配置（`EchoService_MOD_v45`）**：
  - 在 **分类 1 在线音乐** 下精简为单层双选：**「多容器 API」** 与 **「聚合音乐 API」**（移除外层二级切换）。
  - 在 **多容器 API** 模式下，平台容器地址留空并点击「网易云扫码」「QQ 扫码」「酷我扫码登录」时，默认自动走音箱设备直登通道；填入了容器地址则走 Docker API 扫码与接口。
  - 将网易云多容器卡片按钮文案由「服务授权二维码」统一改为 **「网易云扫码」**。
- **三分类音源架构 + 原生 `go-music-api` 聚合模式（`EchoService_MOD_v44`）**：
  - WebUI「设备 → 音源」重排为 **分类 1 在线音乐**（`多容器 API` / `聚合音乐 API`）、**分类 2 NAS 音乐（Navidrome）**、**分类 3 有声书（在线喜马拉雅）**。
  - 原生对接 `go-music-api`（`/api/v1/system/qr_login/:source`、`cookies`、`/api/v1/music/search`、`/url`、`/stream`、`/lyric`、`/ranking/hot`、`/playlist/*`）；无论分平台多容器还是聚合 API 模式均保留扫码登录入口，聚合模式下自动对播放页「调整音乐源」与分平台排序提示「不适用」。
  - `DockerAuthAgent` 改用 `TlsHttp.request` 统一 HTTP/1.1 `POST/GET` 处理，消除 `Go net/http` 短连接下的 `ECONNRESET` 误报。
- **语音架构重构（`Unisound_MOD_v12` + `EchoService_MOD_v43+`）**：
  - 在非小爱模式下，即使关闭自建语音网关，原厂云知声 ASR 识别结果同样直连 `IntentRouter` 意图决策器执行本地全量技能；未命中技能时，若已配置 AI 大模型则由大模型兜底回答，未配置则放行回原厂链路。
  - 将「小爱同学 Lite 集成」从「AI 大模型」页面移至「语音设置」页面作为独立开关，彻底解除与 AI 大模型 API 的互斥关系。
- **连接稳定性修复（`EchoService_MOD_v43`）**：
  - 解决 WebSocket 多会话并发帧交错、TCP 监听器积压不足导致 WebUI 偶发「连接中」卡死的问题。
- **手机 APP 增强（`R1Console_1.5.9`）**：
  - `ADB 控制台 → 应用管理` 新增「安装本地 APK」以及第三方应用/更新一键卸载能力。
