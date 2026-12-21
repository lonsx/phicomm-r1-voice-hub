# 05 - 配套 Docker 服务部署指南

本项目在核心音箱端 APK 之外，提供配套 Docker 服务栈（位于仓库 [docker/](../docker/) 目录）。自研镜像已接入 **GitHub Actions 云端多架构流水线**（[.github/workflows/docker-images.yml](../.github/workflows/docker-images.yml)），自动构建并发布 **`linux/amd64` 与 `linux/arm64`** 在线镜像至 GitHub Container Registry（GHCR），飞牛 / 群晖 / 极空间 / 威联通 / Linux 服务器均**无需拉取源码、开箱直接拉取启动**。

> **首次公开拉取提示**：仓库所有者只需在 GitHub → **Packages** 中将 **3 个自研镜像包**（`r1-gateway`、`r1-qq-api`、`r1-kuwo-api`）的 Visibility 设为 **Public**，之后任意用户均可免登录直接 `docker pull`。`r1-go-music-api`、`r1-navidrome`、`r1-netease-api`、`r1-lxserver` 均直接引用上游官方镜像，无需自建。

## 服务与在线镜像总览

| 目录 | 容器名称 | 在线镜像（`amd64` + `arm64`） | 默认端口 | 作用 | 是否必选 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| [docker/r1-gateway](../docker/r1-gateway/) | `r1-gateway` | `ghcr.io/lonsx/r1-gateway:latest` | `8090` | 自建全能语音网关（5 路 ASR 竞速/主备 + 4 路 TTS 主备 + 全量 NLU + 大模型兜底 + 自包含 Web 设置后台） | **可选**（使用自建语音网关时） |
| [docker/r1-qq-api](../docker/r1-qq-api/) | `r1-qq-api` | `ghcr.io/lonsx/r1-qq-api:latest` | `3300` | 基于 `L-1124/QQMusicApi` 内核的 QQ 音乐服务 + R1 兼容适配层（支持 QQ/微信/App 扫码与凭证续期） | **可选**（多容器模式按需单启） |
| [docker/r1-kuwo-api](../docker/r1-kuwo-api/) | `r1-kuwo-api` | `ghcr.io/lonsx/r1-kuwo-api:latest` | `3301` | 酷我音乐增强代理（QQ/微信双通道扫码、`mobi.s` 高音质解析、Range 流代理） | **可选**（留空直连 / 填地址支持扫码） |
| [docker/r1-go-music-api](../docker/r1-go-music-api/) | `r1-go-music-api` | `guohuiyuan/go-music-api:latest` | `3302` | 多平台聚合音乐 API（**直接引用上游官方双架构镜像**，通过 `working_dir` 持久化 `./data/cookies.json`） | **可选**（聚合音乐 API 模式按需启用） |
| [docker/r1-navidrome](../docker/r1-navidrome/) | `r1-navidrome` | `deluan/navidrome:latest` | `4533` | Navidrome 私有本地无损曲库（官方镜像，自动转 MP3） | **按需单启**（使用 NAS 本地曲库时） |
| [docker/r1-netease-api](../docker/r1-netease-api/) | `r1-netease-api` | `binaryify/netease_cloud_music_api:latest` | `3000` | 网易云音乐独立容器 API（官方镜像） | **可选**（多容器模式按需单启，也可留空直登） |
| [docker/r1-lxserver](../docker/r1-lxserver/) | `r1-lxserver` | `xcq0607/lxserver:latest` | `9527` | 落雪音乐 Docker 服务（支持自定义订阅源脚本与 API Token） | **可选**（聚合音乐 API - 落雪模式） |
| [docker/r1-music-stack](../docker/r1-music-stack/) | 上述 4 个音乐服务 | 复用上述 GHCR / 官方镜像 | `4533`/`3000`/`3300`/`3301` | 一站式音乐容器编排栈（统一 `r1-` 前缀） | **整栈或单容器按需选用** |
| [docker/r1-ximalaya](../docker/r1-ximalaya/) | `r1-ximalaya` | *已归档，不再构建镜像* | `8091` | **已归档**（`v1.3.64+` 起喜马拉雅与蜻蜓 FM 已全部内置纯 Java 直连） | **无需部署** |

> 若网络环境拉取 `ghcr.io` 较慢，各仓库目录下均保留了完整 `Dockerfile`（默认配置国内阿里云 / `goproxy.cn` 加速源），只需在对应 `docker-compose.yml` 中取消 `# build:` 注释并执行 `docker compose up -d --build` 即可本地源码构建。

---

## 一、`r1-gateway` 自建全能语音网关（免凭据透传 · Web 后台托管）

### 1.1 核心能力
[docker/r1-gateway](../docker/r1-gateway/) 为去暗桩、零激活码校验的 FastAPI 语音网关，支持把所有语音/大模型配置集中托管在容器侧（持久化于 `/data/gateway_config.json`），R1 音箱仅需填网关 URL 即可直接调用：

- **5 路 ASR（支持 `race` 多路并发竞速 & `priority` 顺序主备）**：
  1. **豆包官方 SAUC**：火山引擎双向流式大模型识别（需 App ID / Token）
  2. **豆包输入法免费 ASR（`doubao_ime`）**：复刻 `RayMorTwinkle/doubao-asr-free`（**已升级至豆包输入法 1.5.10 `frontierx` 协议**：`wss://frontierx-audio-ime.doubao.com/api/v1/ws` + 内置 SDK Key `OrnqKvSSrs` + `sdk-version=2` / `x-tt-e-k` 头 + 单调时钟 2ms/帧微节流追帧 + `packet_number: 3` 静默结束自动重试），**免账号免密钥自动注册虚拟设备**并缓存至 `/data/doubao_ime_creds.json`；相比旧版 1.1.2 匿名 `app_key` 通道显著减少 `50700000` / `40200011` 报错与静默超时
  3. **豆包网页账号 ASR（`doubao_web`）**：复刻 `quanru/doubao-say`（`ws-samantha.doubao.com` 裸 PCM 流式识别），由网关动态提供预填地址的 Chrome/Edge 扩展（`GET /api/doubao_web/extension.zip`），在真实浏览器登录豆包后自动回填 Cookie 至暂存区，手动点击保存生效（会话保存在 `/data/doubao_web_session.json`）
  4. **硅基流动 ASR**：推荐免费 `SenseVoiceSmall`（支持多 Key / 主备模型）
  5. **科大讯飞 IAT**：支持多组三元组主备
- **4 路 TTS（支持主备顺序故障转移 + 300 句级 LRU 缓存）**：
  1. **豆包大模型 V3 TTS**：官方 `seed-tts-2.0` / `seed-tts-1.0`
  2. **豆包网页账号 TTS（`doubao_web`）**：复刻 `callmerio/doubao-tts` 与 `VanillaNahida/doubao-tts-webui`，**与网页 ASR 复用同一份登录 Cookie**（一次登录同时解锁 ASR + TTS），内置 9 款音色、语速/音调调节，统一输出服务端原生支持的 **ADTS AAC** 格式
  3. **微软 Edge-TTS**：完全免费免密钥，内置经实测可用的 **14 款中文音色**（普通话 6、方言 2、粤语/台湾 6）主备下拉选择
  4. **科大讯飞在线 TTS**：复用讯飞三件套
- **全量 NLU 与大模型兜底（安全边界清晰）**：
  - 1:1 复刻音箱 `IntentRouter` 规则；命中家居控制（`HOME_ASSISTANT`）与天气查询（`WEATHER`）时仅返回结构化意图，**交回音箱侧用本地凭据执行**（容器内不存放 HA/天气密钥）；
  - NLU 未命中时自动进入容器主/备 OpenAI 兼容大模型兜底（支持流式分段输出）。
- **自包含 Web 管理后台**：风格与音箱 `8080` WebUI 统一（深浅色主题、左右滑动圆钮开关、全量下拉选择与新手引导），内置本地固定 16kHz 真实语音样本（`asr_probe_sample.wav`，不依赖任何登录态即可测试全部 5 路 ASR）、TTS 在线试听、豆包扩展引导弹窗与 NLU 在线演练。

### 1.2 一键部署（推荐直接拉取 GHCR 在线镜像）

**方式 A：Docker Compose（推荐）**
```bash
# 下载或在 NAS/服务器新建 docker-compose.yml（内容见仓库 docker/r1-gateway/docker-compose.yml）
docker compose up -d
```

**方式 B：单条 `docker run` 命令**
```bash
docker run -d --name r1-gateway \
  --restart unless-stopped \
  -p 8090:8090 \
  -v $(pwd)/r1-gateway-data:/data \
  -e TZ=Asia/Shanghai \
  ghcr.io/lonsx/r1-gateway:latest
```

**方式 C：本地源码构建（可选，默认使用国内镜像源）**
```bash
cd docker/r1-gateway
# 编辑 docker-compose.yml 取消 "# build: ./gateway" 注释
docker compose up -d --build
```

**验证与接入 R1**：
1. 浏览器打开 `http://<宿主机IP>:8090/`，在「1. 语音识别 ASR」「2. 语音合成 TTS」「3. NLU 与大模型」按需开启引擎、扫码或填入 Key，点击 **测试/试听** 通过后点底部 **「保存全部设置」**。
2. 检查健康状态：`curl http://<宿主机IP>:8090/health`
3. 打开音箱 `http://<音箱IP>:8080/` → **设备 → 语音设置 → 自建语音网关** → 填入 `http://<宿主机IP>:8090` 并保存；如需由网关托管大模型，在 **AI 大模型** 将决策路径切至「由 Docker R1 网关 `/nlu` 托管对话」。

> **说明**：若旧版 APK 仍需通过 HTTP 请求头临时覆盖密钥，可在网关 WebUI **「5. 接入说明」** 中按需打开 `allow_header_override` 开关（默认关闭，彻底由容器侧托管）。

---

## 二、音乐源 Docker 服务与一键编排栈

### 2.1 `r1-qq-api`（QQ 音乐服务 · 默认端口 `3300`）

基于 [L-1124/QQMusicApi](https://github.com/L-1124/QQMusicApi)（`v0.9.0`）官方内核 + R1 兼容适配层：

```bash
docker run -d --name r1-qq-api \
  --restart unless-stopped \
  -p 3300:3300 \
  -v $(pwd)/r1-qq-data:/app/web/data \
  -e TZ=Asia/Shanghai \
  ghcr.io/lonsx/r1-qq-api:latest
```

或使用 `docker/r1-qq-api/docker-compose.yml` 执行 `docker compose up -d`。接入 R1：WebUI → **设备 → 音源 → 分类 1 · 在线音乐（多容器 API）** → QQ 音乐地址填 `http://<宿主机IP>:3300` → 支持 **QQ 扫码 / 微信扫码**。

### 2.2 `r1-kuwo-api`（酷我增强代理 · 默认端口 `3301`）

支持 QQ / 微信双通道扫码、`./data/cookie.json` 持久化、`mobi.s` 携权高音质解析、榜单/歌词与 HTTP `206` Range 流代理：

```bash
docker run -d --name r1-kuwo-api \
  --restart unless-stopped \
  -p 3301:3301 \
  -v $(pwd)/r1-kuwo-data:/data \
  -e TZ=Asia/Shanghai -e DATA_DIR=/data -e KUWO_DEFAULT_BR=320kmp3 -e PROXY_AUDIO=1 \
  ghcr.io/lonsx/r1-kuwo-api:latest
```

或使用 `docker/r1-kuwo-api/docker-compose.yml` 执行 `docker compose up -d`。

### 2.3 `r1-go-music-api`（单容器聚合音乐 API · 默认端口 `3302`）

直接引用上游 [guohuiyuan/go-music-api](https://github.com/guohuiyuan/go-music-api) 官方多架构镜像（`linux/amd64` + `linux/arm64`，不再自建），涵盖 13 个在线音乐源与多平台扫码授权：

```bash
docker run -d --name r1-go-music-api \
  --restart unless-stopped \
  --user 1000:1000 \
  -w /home/appuser/data \
  -p 3302:8080 \
  -v $(pwd)/r1-go-music-data:/home/appuser/data \
  -e TZ=Asia/Shanghai \
  guohuiyuan/go-music-api:latest \
  /home/appuser/go-music-api web --port 8080
```

> 宿主机 `./r1-go-music-data` 目录需确保 UID `1000` 可写，以正常保存 `cookies.json`。也可直接用 [docker/r1-go-music-api/docker-compose.yml](../docker/r1-go-music-api/docker-compose.yml) 执行 `docker compose up -d`。

验证：`curl "http://<宿主机IP>:3302/api/v1/system/qr_login/sources"`。接入 R1：WebUI → **设备 → 音源 → 在线音乐 → 聚合音乐 API** → 填入 `http://<宿主机IP>:3302`。

### 2.4 `r1-lxserver`（落雪音乐 Docker · 默认端口 `9527`）

直接使用上游多架构镜像 `xcq0607/lxserver:latest`，见 [docker/r1-lxserver/README.md](../docker/r1-lxserver/README.md)：

```bash
cd docker/r1-lxserver
docker compose up -d
```

### 2.5 `r1-music-stack` 一站式音乐编排栈

[docker/r1-music-stack/docker-compose.yml](../docker/r1-music-stack/docker-compose.yml) 统一编排 `r1-navidrome:4533`、`r1-netease-api:3000`、`r1-qq-api:3300` 与 `r1-kuwo-api:3301`：

```bash
cd docker/r1-music-stack

# 一键拉取并启动全栈
docker compose up -d

# 或仅启动所需服务（如本地曲库与 QQ 音乐）
docker compose up -d navidrome qq-api
```

---

## 三、镜像更新与 GitHub Actions 云端构建

### 3.1 日常升级已部署容器
```bash
docker compose pull && docker compose up -d
```

### 3.2 云端增量自动构建说明
仓库配置了 [.github/workflows/docker-images.yml](../.github/workflows/docker-images.yml)，仅维护构建 **3 个自研/适配镜像**（`r1-gateway`、`r1-qq-api`、`r1-kuwo-api`）：
- **按改动路径增量构建**：推送到 `main` 且涉及上述 3 个目录时，流水线通过 `git diff` 识别实际变更的服务，**仅构建并推送有改动的镜像**（若修改 workflow 文件或推送 `v*` 发布标签，则全量构建全部 3 个镜像并写入对应语义版本标签）。
- **门禁测试**：仅当 `r1-gateway` 在本次构建列表内时，先执行 `py_compile` 与 `test_nlu.py` / `test_gateway.py` 单元测试，通过后再构建发布。
- **最小化镜像构建**：所有自研 `Dockerfile` 均配置 `.dockerignore`、`PYTHONDONTWRITEBYTECODE=1`、精简运行依赖（移除生产无用的 `uvicorn[standard]` 额外包与测试文件）；`r1-gateway` 采用 BuildKit bind mount 安装内置 `edge-tts` wheel 不留历史层；`r1-qq-api` 在构建阶段清理 `.git` / 文档 / 测试目录。
- 也可随时在 GitHub 仓库 → **Actions → Build & Publish Docker Images → Run workflow** 中手动指定构建全部或单个镜像。
- GitHub Actions 构建时通过 `--build-arg` 自动使用官方 `pypi.org` / `deb.debian.org`；本地构建则默认保留国内镜像源，互不干扰。

---

## 四、`r1-ximalaya`（已归档参考）

`v1.3.64+` 起喜马拉雅在线搜索、选集、`/play?type=ximalaya` Range 流式代理与 App 扫码登录已全部内置为音箱端 **EchoHub 纯 Java 实现**，与蜻蜓 FM 一样**零 Docker 容器依赖**。[docker/r1-ximalaya](../docker/r1-ximalaya/) 仅作历史与本地有声书协议参考，不再构建在线镜像，日常使用无需部署。
