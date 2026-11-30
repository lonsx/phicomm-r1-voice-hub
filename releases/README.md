# 发布产物说明（Releases）

本目录汇总当前经过验证的最新可安装 APK 产物清单。  
由于 `Unisound_MOD` 体积约 30 MB 且包含与系统语音框架合并后的 DEX，为保持 Git 源码仓库轻量，`.apk` 二进制文件通过 GitHub Releases 页面发布，源码包则保留完整的构造脚本（见 [04 - 二次开发与构建指南](../docs/04-二次开发与构建指南.md)）。

## 当前版本清单

| 文件名 | 目标设备/进程 | 版本 | 大小 | MD5 |
| :--- | :--- | :--- | :--- | :--- |
| `EchoService_MOD_v47.apk` | 斐讯 R1（`com.phicomm.speaker.player`） | `v1.3.47`（`hubCode=47`） | `6,961,647 B` | `a132a3cd579d473324a971fc9e93c5ed` |
| `Unisound_MOD_v13.apk` | 斐讯 R1（`com.phicomm.speaker.device`） | `v13` | `31,216,583 B` | `5db1bcc4a427fd4ff9be6e3539989639` |
| `R1Console_1.5.9.apk` | Android 手机 / WSA（`com.r1.app`） | `v1.5.9`（`appCode=9`） | `139,196 B` | `bcb47971d3d61e4f6cefdc1f302c85e6` |

## 更新内容摘要（截至 `v1.3.47` / `v13` / `v1.5.9`）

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
