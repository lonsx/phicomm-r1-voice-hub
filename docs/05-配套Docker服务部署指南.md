# 05 - 配套 Docker 服务部署指南

本项目在核心音箱端 APK 之外，同步提供**无暗桩、可独立源码构建**的配套 Docker 服务栈（位于仓库 [docker/](../docker/) 目录），按需部署在局域网 NAS、Linux 服务器或 PC 上：

| 目录 | 容器名称 | 默认端口 | 作用 | 是否必选 |
| :--- | :--- | :--- | :--- | :--- |
| [docker/r1-gateway](../docker/r1-gateway/) | `r1-gateway` | `8090` | 自建语音网关（`/asr`、`/nlu`、`/tts`、`/tts_stream`、`/ack`） | **可选**（仅 WebUI 选择「自建语音网关 · 容器模式」时需要） |
| [docker/r1-music-stack](../docker/r1-music-stack/) | `navidrome` / `netease-api` | `4533` / `3000` | 私有音乐库 & Docker 版网易云接口 | **可选**（网易云/QQ 均支持音箱内置直登，用本地曲库时才需 Navidrome） |

---

## 一、`r1-gateway` 自建语音网关（去暗桩版源码）

### 1.1 去暗桩与安全设计说明

[docker/r1-gateway/gateway/app.py](../docker/r1-gateway/gateway/app.py) 为纯 FastAPI 开源实现，**不含任何激活码校验、设备序列号限制或外部授权服务器心跳**：
- **配置零落盘、请求头动态透传**：网关本身默认不保存任何密钥，所有硅基流动 Key、讯飞三件套、AI 大模型参数和 Home Assistant Token 均由你在 R1 `8080` WebUI 填写，再由音箱通过 `X-SF-ApiKey`、`X-XF-*`、`X-AI-*`、`X-HA-*` 请求头按次透传（仅当请求头未提供时才回退读取容器环境变量）。
- **语音链路特性**：
  - **ASR**：硅基流动 `SenseVoiceSmall`（主力）与讯飞语音听写（备用）双引擎竞速；内置无声/纯外文误识别过滤与 RIFF/WAVE 扩展头剥离；
  - **TTS**：内置离线 `edge_tts-7.2.8` wheel 包，支持 **Edge-TTS 主力（含 300 条句级 LRU 缓存与流式 `/tts_request` + `/tts_stream`）** 与 **讯飞在线语音合成（失败自动降级）**；
  - **NLU**：规则快速匹配 + AI 大模型对话代理 + Home Assistant Conversation 兜底；
  - **提示音**：启动时自动用 Edge-TTS 预生成 `/data/ack` 唤醒应答声与兜底提示音。

---

### 1.2 从源码构建与启动

1. 进入目录：
   ```bash
   cd docker/r1-gateway
   ```
2. 检查 [docker-compose.yml](../docker/r1-gateway/docker-compose.yml)（已去除个人 NAS 路径，默认挂载当前目录下 `./data:/data`）：
   ```yaml
   services:
     gateway:
       build: ./gateway
       image: r1-gateway:local
       container_name: r1-gateway
       restart: unless-stopped
       ports:
         - "8090:8090"
       volumes:
         - ./data:/data
       environment:
         - TZ=Asia/Shanghai
         - HA_TIMEOUT_MS=12000
         - ASR_TIMEOUT_S=3
         - TTS_TIMEOUT_S=5
         - EDGE_VOICE=zh-CN-XiaoxiaoNeural
   ```
3. 执行源码构建并后台启动（[Dockerfile](../docker/r1-gateway/gateway/Dockerfile) 基于 `python:3.11-slim`，已配置国内 PyPI 镜像及内置 `gateway/wheels/edge_tts-7.2.8-py3-none-any.whl`）：
   ```bash
   docker compose up -d --build
   ```
4. 如需确认构建与运行日志：
   ```bash
   docker compose logs -f gateway
   ```

---

### 1.3 常用环境变量说明

| 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- |
| `TZ` | `Asia/Shanghai` | 容器时区（用于提醒、日期相关上下文） |
| `EDGE_VOICE` | `zh-CN-XiaoxiaoNeural` | 默认 Edge-TTS 发音人（会被 8080 面板请求头覆盖） |
| `TTS_TIMEOUT_S` | `5` | Edge-TTS 单次合成超时秒数，超时自动切备用引擎 |
| `ASR_TIMEOUT_S` | `3` | 硅基流动 ASR 请求超时秒数 |
| `HA_TIMEOUT_MS` | `12000` | Home Assistant 对话代理兜底超时毫秒数 |
| `XF_IAT_PACE_S` | `0.005` | 讯飞 IAT 帧发送间隔秒数（若遇到讯飞限速报错可调为 `0.02`） |
| `XF_VCN` | `xiaoyan` | 默认讯飞备用发音人 |
| `SF_BASE` / `SF_ASR_MODEL` / `SF_API_KEY` | `https://api.siliconflow.cn` / `FunAudioLLM/SenseVoiceSmall` / 空 | 可选：容器级硅基流动 ASR 兜底配置 |
| `HA_URL` / `HA_TOKEN` | 空 | 可选：容器级 Home Assistant 兜底配置 |
| `ACK_DIR` | `/data/ack` | 预生成应答提示音缓存目录 |

---

### 1.4 网关独立验证与音箱联调

1. **接口健康检查**：
   ```bash
   curl http://<宿主机IP>:8090/health
   ```
   正常应返回 JSON，包含 `ack_cached`、`fallback_cached` 等状态字段。
2. **使用内置测试脚本验证 TTS / ASR**：
   ```bash
   python docker/r1-gateway/gateway/test_asr.py http://<宿主机IP>:8090 --tts "语音网关测试正常"
   ```
   当前目录生成 `tts_out.wav` 且能正常播放即说明 Edge-TTS 通路正常。
3. **接入 R1 音箱**：
   打开 `http://<音箱IP>:8080/` → **设备 → 语音设置 → 自建语音网关** → 模式选「自建语音网关容器」→ 填入 `http://<宿主机IP>:8090` → 点击 **「测试网关连通」** 并保存，最后打开「自建语音模式」开关。

---

## 二、配套音乐服务 Docker 栈（`r1-music-stack`）

目录 [docker/r1-music-stack](../docker/r1-music-stack/) 提供了 [docker-compose.yml](../docker/r1-music-stack/docker-compose.yml)，包含两个常用音乐容器：

1. **Navidrome（私有本地音乐库，端口 `4533`）**：
   - 将你的无损/MP3 曲库目录放到 `docker/r1-music-stack/music`（或将 `./music:/music:ro` 改为你 NAS 上的实际音乐文件夹路径）；
   - 启动：
     ```bash
     cd docker/r1-music-stack
     docker compose up -d navidrome
     ```
   - 浏览器打开 `http://<宿主机IP>:4533` 创建管理员账号后，在 R1 WebUI **「音乐 → 音源设置 → Navidrome 本地库」** 填入地址、用户名与密码。

2. **NeteaseCloudMusicApi（网易云 Docker 代理，端口 `3000`）**：
   - 仅当你在 WebUI 「音源设置 → 网易云音乐」选择 **「自建 Docker API」** 接入方式时才需要部署（若使用默认「设备直登」模式，音箱内置 EchoHub 已直接代理，无需启动此容器）。
   - 启动：
     ```bash
     cd docker/r1-music-stack
     docker compose up -d netease-api
     ```
   - 随后在 R1 WebUI 填写 `http://<宿主机IP>:3000` 并通过扫码绑定账号。

3. **QQ 音乐容器（可选）**：
   - 本项目已内置免容器 **「设备直登」** 扫码与解析代理；如需自建容器接口，可自行部署兼容 `QQMusicApi` 协议的 Docker 服务监听 `3300` 端口，并在 WebUI 选择「自建 Docker API」填入 `http://<宿主机IP>:3300`。
