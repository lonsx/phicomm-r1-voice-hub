# 05 - 配套 Docker 服务部署指南

本项目在核心音箱端 APK 之外，同步提供**无暗桩、可独立源码构建**的配套 Docker 服务栈（位于仓库 [docker/](../docker/) 目录），所有宿主机挂载与构建上下文均使用**相对路径**，可按需单独或整栈部署在局域网 NAS（ARM64 / x86_64 通用）、Linux 服务器或 PC 上：

| 目录 | 容器名称 | 默认端口 | 作用 | 是否必选 |
| :--- | :--- | :--- | :--- | :--- |
| [docker/r1-gateway](../docker/r1-gateway/) | `r1-gateway` | `8090` | 自建语音网关（`/asr`、`/nlu`、`/tts`、`/tts_stream`、`/ack`） | **可选**（仅选「自建语音网关容器」时需要） |
| [docker/r1-ximalaya](../docker/r1-ximalaya/) | `r1-ximalaya` | `8091` | 喜马拉雅在线 + NAS 本地有声书服务（兼容小智 `/api/ab/*` & `/api/abl/*`） | **使用有声书时推荐** |
| [docker/r1-kuwo-api](../docker/r1-kuwo-api/) | `r1-kuwo-api` | `3301` | 酷我音乐 REST 代理与 HTTP Range 流服务（源码构建，ARM64 友好） | **可选**（音箱默认直连酷我接口） |
| [docker/r1-music-stack](../docker/r1-music-stack/) | `navidrome` / `netease-api` 等 | `4533` / `3000` / `3301` / `8091` | 一站式音乐与有声书容器编排栈 | **按需组合启用** |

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

## 二、`r1-ximalaya` 喜马拉雅有声书服务（参考小智协议）

音箱端 [BookAgent.java](../echohub/src/main/java/com/r1/hub/ops/BookAgent.java) 对接了与「小智」项目同构的 `/api/ab/*`（在线专辑与分集）与 `/api/abl/*`（NAS 本地书库与进度记忆）协议，[docker/r1-ximalaya](../docker/r1-ximalaya/) 提供了完整可构建实现。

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

音箱端启用：**WebUI → 音乐 → 音源设置 → 有声书（喜马拉雅）** → 打开开关，地址填入 `http://<宿主机IP>:8091`，点击 **「测试有声书服务」** 并保存；之后即可在网页选集播放，或直接语音说「听有声书三体」「播放喜马拉雅郭德纲」。

---

## 三、音乐源 Docker 服务与酷我音乐方案

### 3.1 `r1-kuwo-api`（自研源码构建酷我服务 · 默认端口 `3301`）

音箱内置 `MusicAgent` 已可直接请求酷我搜索与解析；针对需要统一在 NAS 侧集中代理、解决 Android 5.1 HTTPS 播放兼容性或与第三方播放器共用的场景，项目新增 [docker/r1-kuwo-api](../docker/r1-kuwo-api/)：

- **构建启动**：
  ```bash
  cd docker/r1-kuwo-api
  docker compose up -d --build
  ```
- **提供端点**：
  - `GET /search?q=<关键字>&limit=20`（兼容 `/cloudsearch`、`/kuwo/search`）
  - `GET /url?id=<rid>&br=192kmp3`（支持 `320kmp3` / `192kmp3` / `128kmp3` 降级）
  - `GET|HEAD /stream?id=<rid>&br=192kmp3`（HTTP `206` Range 音频流代理）
  - `GET /lyric?id=<rid>`、 `GET /health`

#### 其他开源酷我 / 聚合音乐 Docker 参考项目

如果希望在一个容器内同时聚合多平台或使用现成开源生态，社区中也有以下代表性项目可供选型：
- **`guohuiyuan/go-music-api`**：Go 语言多平台聚合 REST API（含酷我、网易云、QQ、酷狗，自带 Swagger UI 文档与音频流代理，适合源码 `docker build` 构建）。
- **`MoTeam-cn/Music-Api`**：Node.js + TypeScript 统一多平台只读 REST API（支持酷我、网易云、QQ、酷狗）。
- **`cdyUuu/kuwo-music-relay`**：轻量 PHP 中转解密服务，侧重酷我 `.mflac` / `.mgg` 等加密音频实时解密流转。

### 3.2 `r1-music-stack` 一站式编排（Navidrome / 网易云 / 酷我 / 喜马拉雅）

[docker/r1-music-stack/docker-compose.yml](../docker/r1-music-stack/docker-compose.yml) 使用相对路径把 **Navidrome（`:4533`）**、**NeteaseCloudMusicApi（`:3000`）**、**r1-kuwo-api（`:3301`）** 与 **r1-ximalaya（`:8091`）** 整合在一起，可按服务名按需启动或一次全栈拉起：

```bash
cd docker/r1-music-stack

# 全栈构建并启动
docker compose up -d --build

# 或仅启动部分所需服务（例如仅启动本地曲库与喜马拉雅）
docker compose up -d --build navidrome ximalaya
```

- **Navidrome（`4533`）**：将本地 MP3/FLAC 曲库放入 `docker/r1-music-stack/music/`，打开 `http://<宿主机IP>:4533` 创建账号后填入 WebUI「Navidrome 本地音乐库」。
- **网易云音乐 Docker（`3000`） & QQ 音乐 Docker（`3300`）**：
  - 仅在 WebUI「音源设置」选择 **「自建 Docker API」** 时才需要填写对应容器地址（QQ 可自行部署开源 `jsososo/QQMusicApi` 对外暴露 `3300` 端口）；
  - 若使用 R1 内置的 **「设备直登」** 模式，直接网页弹窗扫码即可，无需部署这两个 Docker 容器。
