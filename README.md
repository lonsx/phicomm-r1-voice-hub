# Phicomm R1 Voice Hub（斐讯 R1 开放语音中枢）

无激活码、无外部授权依赖、全链路开放的斐讯 R1 智能音箱重构套件。  
在保留原厂声卡、灯效、多房间音频与云知声 ASR 兼容能力的同时，内置 **EchoHub（8080 WebUI/WebSocket 中枢）**、**DeviceCfg + IntentRouter（本地意图决策与语音网关）** 及 **R1Console（Android 伴侣/ADB 控制台）**。

---

## 核心特性

- **三态融合语音链路（小爱 / 自建网关 / 原厂云知声互通）**
  - **小爱同学 Lite 独立接管**：在「语音设置」独立开关控制，与 AI 大模型配置彻底解耦（不再二选一）。
  - **非小爱模式统一意图决策（`IntentRouter`）**：无论语音转文字来自 **原厂云知声 ASR**（未开自建网关）还是 **自建语音网关 / 硅基流动 SenseVoiceSmall**（开启自建网关），识别文本均先经过音箱本地意图决策器直达本地技能；未命中时自动交由 **AI 大模型 API**（OpenAI / DeepSeek / 硅基流动 / Ollama，支持 `[CMD:...]` 指令回流）或自建 `/nlu` 容器；若未启用大模型且未开网关，则完整放行给原厂管线处理。
- **全本地 Web 控制台（`http://<音箱IP>:8080`）**
  - 原生兼容 Android 5.1 WebView（严格 ES5 + Flexbox），无需部署外部前端或授权服务。
  - **三分类音源架构 + 双在线模式 + 双聚合引擎**：
    - **在线音乐**：支持 **多容器 API**（`r1-netease-api` + `r1-qq-api` + `r1-kuwo-api`；URL 留空自动走音箱直登）与 **聚合音乐 API**（原生兼容 **`go-music-api`** 及 **`落雪 Docker · lxserver`** 自定义订阅源，支持完整 `songInfo` 透传、音质降级、多源歌词与四步自检）；
    - **NAS 音乐**：独立 `Navidrome` 本地曲库配置与搜索优先开关；
    - **有声书与电台 FM（零容器直连）**：内置 **喜马拉雅有声书**（纯 Java 专辑搜集、Range 流代理、App 扫码登录、「我的节目」收藏与按书断点续播）与 **蜻蜓 FM** 在线电台直播 / 分类浏览 / App 扫码直登与收藏同步 / 语音搜台（兼容自定义 `radios.json`）。
  - **硬件与智能家居集成**：20 多种氛围灯效（含音乐律动与开关机）、均衡器/低音增强/响度、蓝牙/DLNA/AirPlay 开关、闹钟、报时、Home Assistant 对话代理与和风天气（含新版 Ed25519 JWT 签名）。
  - **内置 Web ADB 控制台**：浏览器直接执行 Shell / 查看设备日志 / 安装管理。
- **Android 手机端控制台（`R1Console`）**
  - 局域网音箱发现、配网辅助、基础控制以及移动端 **ADB 控制台（支持从手机上传安装本地 APK 到音箱、第三方应用/更新一键卸载或停用）**。

---

## 整体架构

> 点击下方架构图可打开高清无损矢量 SVG，支持任意缩放查看细节；底部同时保留可交互的 Mermaid 流程图。

[![系统整体架构图（点击放大查看高清矢量图）](docs/assets/architecture-overview.svg)](docs/assets/architecture-overview.svg)

<details>
<summary>展开交互式 Mermaid 架构图（GitHub 原生支持平移/缩放）</summary>

```mermaid
flowchart LR
    U["WebUI (:8080) / R1Console (v1.5.12)"] <-->|"HTTP & WS :8080"| HUB["EchoHub v73\n(com.phicomm.speaker.player)"]
    CAST["iPhone / 小米投屏"] -->|"AirPlay :5002 / DLNA / MiPlay"| HUB
    HUB <-->|"127.0.0.1:18080\n/webcfg /gateway /engine"| DEV["DeviceCfg + IntentRouter v34\n(com.phicomm.speaker.device)"]

    subgraph NAS["NAS Docker 栈 (192.168.1.12)"]
        GW["r1-gateway :8090\n5 路 ASR / 4 路 TTS / NLU / LLM"]
        MS["lxserver :9527 · go-music :3302\nNavidrome :4533 · NetEase :3000\nr1-qq-api :3300 · r1-kuwo :3301"]
    end

    DEV -->|"可选 /asr /tts /nlu"| GW
    HUB -.->|"搜歌 / 取链 / 扫码"| MS
    DEV -->|"本地凭据直连"| EXT["Home Assistant（家电+室内温湿度）\n和风天气(Ed25519) / Open-Meteo\nOpenAI 兼容大模型 [CMD:...]"]
    HUB -.->|"免容器直连"| DIR["喜马拉雅 / 蜻蜓 FM / 网易云 / QQ / 酷我"]
```

</details>

---

## 目录结构

```text
r1-voice-hub/
├── app/                     # Android 伴侣应用 R1Console 源码（含移动 ADB 文件与应用管理）
├── devcfg/                  # 音箱 device 进程模块：DeviceCfgServer、IntentRouter、VoiceGateway、GatewayGuard
├── echohub/                 # 音箱 player 进程模块：EchoHub (:8080)、WebUI (ES5)、音源代理与系统控制
├── docker/                  # 配套 Docker 源码与编排（r1-gateway + r1-qq-api + r1-kuwo-api + r1-go-music-api + r1-lxserver + r1-music-stack；r1-ximalaya 仅作可选归档）
├── tools/                   # 构建、DEX 合并与 Janus 打包脚本、WebUI 断言及调试工具
├── docs/                    # 部署、语音链路原理、使用手册、二次开发与 Docker 构建指南
├── releases/                # 最新编译验证产物与校验信息（二进制 APK 请见 GitHub Releases）
├── build.gradle             # Gradle 多模块配置
├── settings.gradle
├── gradle.properties
├── version.properties       # 版本号统一管理
└── local.properties.example
```

---

## 最新交付版本

> 最新二进制安装包位于本仓库的 [GitHub Releases](https://github.com/lonsx/phicomm-r1-voice-hub/releases)（本地整理包中位于 `releases/` 目录）：

| 组件 | 版本 | 文件名 | 大小 | MD5 |
| :--- | :--- | :--- | :--- | :--- |
| **EchoService_MOD**（音箱 `player` 端 + WebUI / AirPlay 修复） | `v1.3.73` | `EchoService_MOD_v73.apk` | `7,321,619 B` | `80bbe7361d5d1abc6c9abdb147a33775` |
| **Unisound_MOD**（音箱 `device` 端 + HA 室内温湿度 NLU） | `v34` | `Unisound_MOD_v34.apk` | `31,522,395 B` | `5f12e22e14a20670cc78257242a42d42` |
| **R1Console**（Android 手机伴侣 APP · R1 新图标 + ADB 文件管理） | `v1.5.12` | `R1Console_1.5.12.apk` | `642,838 B` | `ef91cd5ca51c2ac124a7926373131ba5` |

### 在线 Docker 镜像（GitHub Actions 增量构建 · `amd64` + `arm64`）

自研镜像（3 个，按改动路径增量触发构建并发布至 GHCR）：

| 服务 | 在线镜像 | 默认端口 |
| :--- | :--- | :--- |
| **R1 语音网关**（5 路 ASR + 4 路 TTS + NLU + LLM + Web 后台） | `ghcr.io/lonsx/r1-gateway:latest` | `8090` |
| **QQ 音乐服务**（`L-1124/QQMusicApi` + R1 兼容适配层） | `ghcr.io/lonsx/r1-qq-api:latest` | `3300` |
| **酷我音乐代理**（QQ/微信双扫码 + 高音质解析） | `ghcr.io/lonsx/r1-kuwo-api:latest` | `3301` |

纯上游官方镜像（直接拉取，无需自建）：`guohuiyuan/go-music-api:latest`（`:3302`）、`deluan/navidrome:latest`（`:4533`）、`binaryify/netease_cloud_music_api:latest`（`:3000`）、`xcq0607/lxserver:latest`（`:9527`）。

> 完整部署命令、环境变量与本地源码构建说明见 [05 - 配套 Docker 服务部署指南](docs/05-配套Docker服务部署指南.md)。

---

## 文档导航

- [01 - 部署与刷机指南](docs/01-部署与刷机指南.md)：ADB / WebUI 安装升级步骤、版本核验与原厂包回滚。
- [02 - 语音链路与意图决策原理](docs/02-语音链路与意图决策原理.md)：小爱独立接管、原厂 ASR / 自建网关共用意图决策器与兜底流转全解。
- [03 - 配置与功能使用手册](docs/03-配置与功能使用手册.md)：AI 大模型、和风天气、Home Assistant、四大音源及手机 APP ADB 应用管理操作说明。
- [04 - 二次开发与构建指南](docs/04-二次开发与构建指南.md)：环境准备、单测/WebUI 门禁与从源码重新构建 Janus 拼包流程。
- [05 - 配套 Docker 服务部署指南](docs/05-配套Docker服务部署指南.md)：去暗桩 `r1-gateway` 语音网关、`r1-qq-api`、`r1-kuwo-api`、`r1-go-music-api`、`r1-lxserver` 与 `r1-navidrome`/`r1-netease-api` 单容器及 `r1-music-stack` 一站式编排部署（含 `r1-ximalaya` 归档说明）。

---

## 参考与致谢项目

本项目在协议逆向、端侧改造架构与自托管音乐/有声书生态对接中，参考或集成了以下开源/社区方案与上游项目：

| 项目 / 方案 | 参考内容与在本项目中的作用 |
| :--- | :--- |
| **老汪 `unisound_MOD` / `r1-gateway` 方案** | 启发了 `EchoHub` / `DeviceCfg` 双进程架构、Janus 拼包方案及自建语音网关 `/asr` / `/nlu` / `/tts` 接口协议；本项目对应源码 [r1-gateway](docker/r1-gateway/) 与端侧引擎均彻底重构去除了激活码与设备锁校验，并新增免网关 `direct_ai` 与原厂 ASR 分流兜底 |
| **小飞 `EchoService_MOD` / `Unisound_MOD`** | 参考了原厂播放器增强路线、MiPlay 妙播迁移思路及「修改版小讯」语音交互矩阵（多音源点播、雷达/私人FM/歌单/播客、快进快退、播放期免唤醒指令、云端收藏同步、新闻/广播电台与语音报时）；在本项目中已全部重构为本地开源实现并去除授权服务端依赖 |
| **小智 R1 改造方案** | 参考了喜马拉雅有声书与 NAS 本地有声书 `/api/ab/*` & `/api/abl/*` 协议结构、蜻蜓 FM 电台、「我的节目」按书续播、按歌手连播/随机听、纯夜灯模式、独立闹钟音量、顶部实体键单双击逻辑及 `msgcenter` 唤醒词监听思路（对应 [BookAgent.java](echohub/src/main/java/com/r1/hub/ops/BookAgent.java)、[XimalayaDirect.java](echohub/src/main/java/com/r1/hub/auth/XimalayaDirect.java)、[QingtingDirect.java](echohub/src/main/java/com/r1/hub/auth/QingtingDirect.java) 与 [TopKeyController.java](devcfg/src/main/java/com/r1/devcfg/TopKeyController.java)） |
| **go-music-api** ([guohuiyuan/go-music-api](https://github.com/guohuiyuan/go-music-api)) | 多平台在线音乐统一聚合 API 与六通道扫码授权（对应 [docker/r1-go-music-api](docker/r1-go-music-api/)） |
| **NeteaseCloudMusicApi** ([Binaryify/NeteaseCloudMusicApi](https://github.com/Binaryify/NeteaseCloudMusicApi)) | 网易云多容器独立 API 与扫码接口规范（对应 [docker/r1-netease-api](docker/r1-netease-api/)） |
| **QQMusicApi** ([L-1124/QQMusicApi](https://github.com/L-1124/QQMusicApi)) | QQ 音乐官方协议级容器引擎（`zzc` 签名、QIMEI 设备指纹、QRC 解密、凭证自动刷新与 QQ/微信/App 扫码；[docker/r1-qq-api](docker/r1-qq-api/) 已切换为其核心驱动并保留 R1 兼容层） |
| **Navidrome** ([navidrome/navidrome](https://github.com/navidrome/navidrome)) | NAS 私有无损曲库与 Subsonic 转流服务（对应 [docker/r1-navidrome](docker/r1-navidrome/)） |
| **其他多源聚合参考** | [MoTeam-cn/Music-Api](https://github.com/MoTeam-cn/Music-Api)、[cdyUuu/kuwo-music-relay](https://github.com/cdyUuu/kuwo-music-relay)（酷我/多平台代理与流转设计参考） |
| **豆包免费 ASR / TTS 生态参考** | [RayMorTwinkle/doubao-asr-free](https://github.com/RayMorTwinkle/doubao-asr-free)（豆包输入法 1.5.10 `frontierx` 免配置 Protobuf+Opus ASR）、[quanru/doubao-say](https://github.com/quanru/doubao-say)（豆包网页账号 PCM 流式 ASR，支持扩展自动回填 Cookie）、[callmerio/doubao-tts](https://github.com/callmerio/doubao-tts) & [VanillaNahida/doubao-tts-webui](https://github.com/VanillaNahida/doubao-tts-webui)（豆包网页账号 AAC TTS）、[LonePheasantWarrior/TalkifyTTS](https://github.com/LonePheasantWarrior/TalkifyTTS)（微软 TTS 中文音色目录参考） |

---

## 免责声明与脱敏说明

- 本仓库仅包含自主研发模块源码、开源/自研构建工具链及项目使用指引文档，不包含任何原厂固件私有镜像、第三方商业 DEX、个人密钥、Cookie 或真实内网环境凭证。
- 修改音箱系统应用存在一定风险，操作前请做好原厂 APK 备份。
