# 发布产物说明（Releases）

本目录汇总当前经过验证的最新可安装 APK 产物清单。  
由于 `Unisound_MOD` 体积约 30 MB 且包含与系统语音框架合并后的 DEX，为保持 Git 源码仓库轻量，`.apk` 二进制文件通过 GitHub Releases 页面发布，源码包则保留完整的构造脚本（见 [04 - 二次开发与构建指南](../docs/04-二次开发与构建指南.md)）。

## 当前版本清单

| 文件名 | 目标设备/进程 | 版本 | 大小 | MD5 |
| :--- | :--- | :--- | :--- | :--- |
| `EchoService_MOD_v51.apk` | 斐讯 R1（`com.phicomm.speaker.player`） | `v1.3.51`（`hubCode=51`） | `6,998,835 B` | `76a2cf8465526c520b3a8535e0ff7ca7` |
| `Unisound_MOD_v15.apk` | 斐讯 R1（`com.phicomm.speaker.device`） | `v15` | `31,226,803 B` | `28c17eb750708fb5da832a435a7cc92e` |
| `R1Console_1.5.9.apk` | Android 手机 / WSA（`com.r1.app`） | `v1.5.9`（`appCode=9`） | `139,196 B` | `bcb47971d3d61e4f6cefdc1f302c85e6` |

## 更新内容摘要（截至 `v1.3.51` / `v15` / `v1.5.9`）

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
