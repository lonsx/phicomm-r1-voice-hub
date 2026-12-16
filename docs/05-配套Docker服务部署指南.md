# 05 - 配套 Docker 服务部署指南

本项目在核心音箱端 APK 之外，同步提供**无暗桩、可独立源码构建**的配套 Docker 服务栈（位于仓库 [docker/](../docker/) 目录），所有宿主机挂载与构建上下文均使用**相对路径**，可按需单独或整栈部署在局域网 NAS（ARM64 / x86_64 通用）、Linux 服务器或 PC 上：

| 目录 | 容器名称 | 默认端口 | 作用 | 是否必选 |
| :--- | :--- | :--- | :--- | :--- |
| [docker/r1-gateway](../docker/r1-gateway/) | `r1-gateway` | `8090` | 自建语音网关（`/asr`、`/nlu`、`/tts`、`/tts_stream`、`/ack`） | **可选**（仅选「自建语音网关容器」时需要） |
| [docker/r1-ximalaya](../docker/r1-ximalaya/) | `r1-ximalaya` | `8091` | **已归档**（`v1.3.64+` 起在线喜马拉雅搜索/选集/流代理/扫码均已改为纯 Java 内置直连；本目录仅作本地有声书或历史参考，NAS 栈已移除） | **无需部署** |
| [docker/r1-navidrome](../docker/r1-navidrome/) | `r1-navidrome` | `4533` | Navidrome 私有本地无损曲库独立编排（自动转 MP3） | **按需单启**（使用 NAS 本地音乐库时） |
| [docker/r1-netease-api](../docker/r1-netease-api/) | `r1-netease-api` | `3000` | 网易云音乐独立容器 API 编排 | **可选**（多容器模式按需单启，也可留空直登） |
| [docker/r1-qq-api](../docker/r1-qq-api/) | `r1-qq-api` | `3300` | 基于 `L-1124/QQMusicApi` 官方内核的 QQ 音乐服务 + R1 兼容适配层（支持 `zzc` 签名、QIMEI 指纹、QQ/微信/App 扫码及凭证刷新） | **可选**（多容器模式按需单启，也可留空直登） |
| [docker/r1-kuwo-api](../docker/r1-kuwo-api/) | `r1-kuwo-api` | `3301` | 酷我音乐增强代理（QQ/微信双通道扫码、`/data/cookie.json` 持久化、`mobi.s` 携权高音质解析、榜单/逐字歌词、Range 流） | **可选**（留空直连 / 填地址支持扫码与统一代理） |
| [docker/r1-go-music-api](../docker/r1-go-music-api/) | `r1-go-music-api` | `3302` | 多平台聚合音乐 API（基于 `guohuiyuan/go-music-api`，支持统一搜索/转流/多平台扫码） | **可选**（选「聚合音乐 API - go-music-api」模式时需要） |
| [docker/r1-lxserver](../docker/r1-lxserver/) | `r1-lxserver` | `9527` | 落雪音乐 Docker 服务（基于 `xcq0607/lxserver:latest`，支持自定义订阅源脚本与 API Token） | **可选**（选「聚合音乐 API - 落雪 Docker」模式时需要） |
| [docker/r1-music-stack](../docker/r1-music-stack/) | `r1-navidrome` / `r1-netease-api` / `r1-qq-api` / `r1-kuwo-api` | `4533` / `3000` / `3300` / `3301` | 一站式音乐容器编排栈（统一 `r1-` 容器前缀；以上各单容器目录亦均可独立启停） | **整栈或单容器按需选用** |

---

## 一、`r1-gateway` 自建语音网关（去暗桩版源码）

### 1.1 去暗桩与安全设计

[docker/r1-gateway/gateway/app.py](../docker/r1-gateway/gateway/app.py) 为纯 FastAPI 开源实现，**不含任何激活码校验、设备序列号限制或外部授权服务器心跳**：
- **配置零落盘、请求头动态透传**：所有硅基流动 Key、讯飞三件套、AI 大模型参数和 Home Assistant Token 均由你在 R1 `8080` WebUI 填写，再由音箱通过 `X-SF-ApiKey`、`X-XF-*`、`X-AI-*`、`X-HA-*` 请求头按次透传（请求头未提供时才回退容器环境变量）。
- **语音链路特性**：硅基流动 `SenseVoiceSmall` + 讯飞语音听写双引擎竞速 ASR；内置离线 `edge_tts-7.2.8` wheel 包支持 Edge-TTS 主力（含 300 条句级 LRU 缓存与流式 `/tts_request` + `/tts_stream`）与讯飞降级；启动自动缓存 `/data/ack` 应答声。

### 1.2 构建与验证

```bash
cd docker/r1-gateway
docker compose up -d --build
curl http://<宿主机IP>:8090/health
python gateway/test_asr.py http://<宿主机IP>:8090 --tts "语音网关测试正常"
```

接入 R1：打开 `http://<音箱IP>:8080/` → **设备 → 语音设置 → 自建语音网关** → 模式选「自建语音网关容器」→ 填入 `http://<宿主机IP>:8090` → 点击 **「测试网关连通」** 并保存。

---

## 二、`r1-ximalaya`（已内置纯 Java 直连 · 本容器仅作归档参考）

> **说明（`v1.3.64+`）**：喜马拉雅在线搜索、选集、`/play?type=ximalaya` Range 流式代理与喜马拉雅 App 扫码登录已全部内置为音箱端 **EchoHub 纯 Java 实现**（[XimalayaDirect.java](../echohub/src/main/java/com/r1/hub/auth/XimalayaDirect.java)、[BookAgent.java](../echohub/src/main/java/com/r1/hub/ops/BookAgent.java)），与蜻蜓 FM 一样**开箱即用、零 Docker 容器依赖**；在 WebUI **「设备 → 音源 → 分类 3 · 有声书与电台 FM」** 直接开关、测试连通与扫码即可。[docker/r1-ximalaya](../docker/r1-ximalaya/) 仅保留作外部 HTTP 协议兼容参考，日常使用无需部署。

### 2.1 核心特性与端点清单

- **纯源码轻量构建**：基于 `python:3.11-slim` + FastAPI，内置阿里云 PyPI 镜像，兼容 x86_64 与 ARM64（飞牛/N1 等 NAS）。
- **在线搜索与选集**：
  - `GET /api/ab/search?q=<关键词>&n=20`：检索喜马拉雅在线专辑；
  - `GET /api/ab/episodes?albumId=<id>&page=1&size=30`：获取分集列表并生成本机代理播放地址；
  - `GET|HEAD /api/ab/stream?trackId=<id>`：**HTTP Range 流式代理（206 Partial Content）**，把上游 `.xmcdn.com` HTTPS 音频流转为局域网 HTTP，避免 R1 Android 5.1 底层 `MediaPlayer` 因 TLS 套件或防盗链失败，同时附带 30 分钟解析缓存。
- **NAS 本地有声书与进度保存（小智 `/api/abl/*`）**：
  - 挂载 `./audiobooks:/audiobooks:ro`，按子目录自动扫描 `.mp3` / `.m4a` / `.aac` / `.wav` / `.flac` / `.opus`：
  - `GET /api/abl/books?q=<关键词>`、`GET /api/abl/eps?id=<id>&page=1&size=100`、`GET|HEAD /api/abl/stream?file=<相对路径>`；
  - `GET /api/abl/pos?id=<id>&ep=<idx>&pos=<sec>&title=<title>` 与 `GET /api/ab/resume`：持久化记录收听进度到 `./data/progress.json`。

### 2.2 构建与音箱接入

```bash
cd docker/r1-ximalaya
docker compose up -d --build
```

验证接口：
```bash
curl "http://<宿主机IP>:8091/health"
curl "http://<宿主机IP>:8091/api/ab/search?q=%E4%B8%89%E4%BD%93&n=3"
```

音箱端启用：**WebUI → 设备 → 音源 → 分类 3 · 有声书（在线喜马拉雅）** → 打开开关，地址填入 `http://<宿主机IP>:8091`，点击 **「测试连通性」** 并保存；若需收听 VIP / 已购专辑，可点击 **「喜马拉雅扫码」** 用手机喜马拉雅 App 扫码授权（服务提供 `/api/ab/qr/get`、`/api/ab/qr/state`、`/api/ab/auth/status` 与 `/api/ab/auth/logout`，Cookie 自动持久化在容器 `./data/cookie.json`）。之后即可在 **「音乐 → 更多功能 → 音乐搜索 → 喜马拉雅」** 搜书选集播放，或直接语音说「听有声书三体」「播放喜马拉雅郭德纲」。

---

## 三、音乐源 Docker 服务与编排栈

### 3.1 `r1-qq-api`（基于 `L-1124/QQMusicApi` 的 QQ 音乐服务 · 默认端口 `3300`）

[docker/r1-qq-api](../docker/r1-qq-api/) 基于 [L-1124/QQMusicApi](https://github.com/L-1124/QQMusicApi)（`v0.9.0` 官方 FastAPI Web 镜像架构 + `python:3.12-slim`）源码构建，并通过极薄 R1 兼容适配层挂载 `/health`、`/stream`、`/lyric`、`/user/songlist` 与 JSON `Cookie` 自动归一化：

- **构建启动**：
  ```bash
  cd docker/r1-qq-api
  docker compose up -d --build
  ```
- **核心优势（vs 简化自研代理）**：
  - 完整 **QQ 音乐 `zzc` 签名 + QIMEI 设备指纹持久化（`./data:/app/web/data`）**，显著提升高码率 / VIP 曲目解析与搜索抗风控稳定性；
  - 支持 **QQ / 微信 / QQ 音乐 App 扫码**、短信验证码登录、SQLite 多账号凭证池与自动 `refresh_credential` 续期，以及 QRC 逐字歌词解密与全量榜单/雷达/推荐接口；
  - 同时若你在局域网已有原生未改动的 `L-1124/QQMusicApi` Web 容器（默认 `:8080`），新版 `EchoHub`（`v1.3.49+`）也已原生兼容其整数扫码状态码（`0/1/2/3/4`）与标准 `Cookie` 认证，可直接填写使用。
- **核心兼容端点**：
  - `GET /recommend/get_recommend_newsong` / `GET /health`：健康检查与 Docker 服务探测（`auth.docker.ping`）。
  - `GET /search/general_search?keyword=<关键字>&page=1&num=20`（自动兼容 `?limit=` / `?q=`）：曲库搜索。
  - `GET /song/get_cdn_dispatch` & `GET /song/{mid}/url?file_type=12&media_mid=<mmid>`：解析 CDN 与播放 `purl`（支持 `320k MP3` / `128k MP3` / `AAC` / `FLAC` 等）。
  - `GET /login/qrcode/qq` & `GET /login/qrcode/qq/status?identifier=<id>`：QQ 扫码登录并换取完整 `Credential` 凭据。
  - `GET /login/qrcode/wx` & `GET /login/qrcode/wx/status?identifier=<id>`：微信扫码登录 QQ 音乐并换取凭证。
  - `GET|HEAD /stream?mid=<mid>&file_type=12`：HTTP `206` Range 音频流代理。

接入 R1：打开 WebUI → **设备 → 音源 → 分类 1 · 在线音乐（多容器 API）** → 将 QQ 音乐地址填入 `http://<宿主机IP>:3300` → 点击 **「QQ 扫码」/「微信扫码」** 并保存（若留空地址点击「QQ 扫码」则走音箱直登通道）。

### 3.2 `r1-kuwo-api`（自研增强版酷我服务 · 默认端口 `3301`）

参考 `guohuiyuan/go-music-api`（`music-lib/kuwo`）等开源实现重构，提供 [docker/r1-kuwo-api](../docker/r1-kuwo-api/)：支持官方 QQ / 微信双通道扫码登录与 `./data/cookie.json` 持久化，并在登录后携用户酷我会员 Cookie 解析高音质与账号授权曲目：

- **构建启动**：
  ```bash
  cd docker/r1-kuwo-api
  docker compose up -d --build
  ```
- **提供端点**：
  - `GET /search?q=<关键字>&limit=20`（主用 `www.kuwo.cn/search/searchMusicBykeyWord` + `r.s` 兜底）
  - `GET /url?id=<rid>&br=320kmp3`（主用 `mobi.kuwo.cn/mobi.s` 携用户 `uid`/`sid`/`Cookie` 解析，支持 `320kmp3` / `192kmp3` / `128kmp3` / `flac` / `2000kflac`，`antiserver.kuwo.cn/anti.s` 兜底）
  - `GET|HEAD /stream?id=<rid>&br=320kmp3`（HTTP `206` Range 音频流代理）
  - `GET /toplist?id=16&limit=30`（酷我榜单：`16` 热歌 / `17` 新歌 / `93` 飙升）
  - `GET /lyric?id=<rid>`（支持 `m.kuwo.cn` 与 `newlyric.kuwo.cn` XOR+zlib 歌词解码兜底）
  - `GET /login/qr/qq`、`GET /login/qr/wx`、`GET /login/qr/state?key=...`、`GET /auth/status`、`POST /auth/logout`、`POST /auth/cookie`、`GET /health`

> 说明：酷我仅向**已登录且拥有对应会员权益的本人账号**授权 VIP / 无损音频流；`r1-kuwo-api` 通过官方扫码链路携带用户账号 Cookie 鉴权，不包含任何破解或绕过付费校验机制。

#### `r1-go-music-api`（单容器聚合音乐 API · 默认端口 `3302`）

如需使用单容器替代多平台容器（涵盖网易云、QQ、酷我、酷狗、咪咕、汽水音乐、B站等 13 个在线音乐源，不支持喜马拉雅及 Navidrome），可使用 [docker/r1-go-music-api](../docker/r1-go-music-api/) 一键从源码构建：

```bash
cd docker/r1-go-music-api
docker compose up -d --build
curl "http://<宿主机IP>:3302/api/v1/system/qr_login/sources"
```

- **原生音箱接入（`EchoService_MOD` `v1.3.44+` / `v1.3.45+` 简化版）**：打开 `http://<音箱IP>:8080/` → **设备 → 音源 → 在线音乐** → 选择 **「聚合音乐 API」** → 填入 `http://<宿主机IP>:3302` → 点 **「测试聚合服务连通性」** 并保存；页面内同时提供 **网易云 / QQ / 微信 / 酷狗 / 汽水 / B 站** 六通道扫码登录，凭证自动持久化到 `./data/cookies.json`。若选 **「多容器 API」** 且某平台 URL 留空，点击「网易云扫码」「QQ 扫码」等按钮会自动走音箱直登通道。
- **与分平台容器配合**：即使选择聚合模式，**分类 2 NAS 音乐（`r1-navidrome :4533`）** 与 **分类 3 有声书与电台 FM（喜马拉雅 / 蜻蜓 FM 纯 Java 内置直连，零容器依赖）** 仍各自独立生效。

#### `r1-lxserver`（落雪音乐 Docker · 默认端口 `9527`）

若希望直接复用落雪音乐（LX Music）生态丰富的自定义订阅源脚本，可使用 [docker/r1-lxserver](../docker/r1-lxserver/) 一键部署（基于 `xcq0607/lxserver:latest`，兼容 `x86_64` 与 `arm64` NAS，已默认持久化 `./data`、`./music:/server/music`、`./logs` 与 `./cache`）：

```bash
cd docker/r1-lxserver
docker compose up -d
curl "http://<宿主机IP>:9527/api/music/search?source=kw&name=%E6%99%B4%E5%A4%A9&limit=2"
```

1. 打开 `http://<宿主机IP>:9527/admin`（初始管理员密码 `123456`，首次登录请修改），导入你的落雪自定义音源 `.js` 脚本；如需复用后台预置的 `admin` 数据同步账户，可在管理员页面查看或重置对应用户密码/API Token。
2. 局域网开放使用可用默认公开用户 `open`（音箱侧用户名/Token 留空）；如在后台限制公开用户，可创建持久化 API Token 并填到音箱 WebUI。
3. 在音箱 WebUI → **设备 → 音源 → 分类 1 · 在线音乐** 切到 **「聚合音乐 API」**，引擎选择 **「落雪 Docker · lxserver」**，填入 `http://<宿主机IP>:9527`，点击 **「测试聚合服务连通性」** 完成四步自检并保存。详细操作见 [docker/r1-lxserver/README.md](../docker/r1-lxserver/README.md)。

#### 其他可参考的多源聚合项目

- **`MoTeam-cn/Music-Api`**：Node.js + TypeScript 统一多平台只读 REST API（支持酷我、网易云、QQ、酷狗）。
- **`cdyUuu/kuwo-music-relay`**：轻量 PHP 中转解密服务，侧重酷我 `.mflac` / `.mgg` 等加密音频实时解密流转。

### 3.3 `r1-music-stack` 一站式编排（全容器统一 `r1-` 前缀）

[docker/r1-music-stack/docker-compose.yml](../docker/r1-music-stack/docker-compose.yml) 使用相对路径把 **Navidrome（`r1-navidrome:4533`）**、**NeteaseCloudMusicApi（`r1-netease-api:3000`）**、**QQ 音乐代理（`r1-qq-api:3300`）** 与 **酷我代理（`r1-kuwo-api:3301`）** 整合在一起，可按服务名按需启动或一次全栈拉起（注：喜马拉雅已内置于 `EchoHub` 纯 Java 实现，`r1-music-stack` 不再包含 `r1-ximalaya`）：

```bash
cd docker/r1-music-stack

# 全栈构建并启动
docker compose up -d --build

# 或仅启动部分所需服务（例如仅启动本地曲库与 QQ）
docker compose up -d --build navidrome qq-api
```

- **`r1-navidrome`（`4533`）**：将本地 MP3/FLAC 曲库放入 `docker/r1-music-stack/music/`，打开 `http://<宿主机IP>:4533` 创建账号后填入 WebUI「Navidrome 本地音乐库」。
- **`r1-netease-api`（`3000`） & `r1-qq-api`（`3300`）**：
  - 在 WebUI「音源设置」选择 **「自建 Docker API」** 时填入对应容器地址即可走容器搜索与扫码；
  - 若使用 R1 内置的 **「设备直登」** 模式，直接网页弹窗扫码即可，无需部署这两个 Docker 容器。
