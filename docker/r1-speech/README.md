# r1-speech（本地 CPU 小模型语音容器，v0.4.0）

为斐讯 R1 Docker 语音网关（`docker/r1-gateway`）提供**纯 CPU、无 GPU** 的本地 ASR 与 TTS 服务，默认监听 `0.0.0.0:8099`（`network_mode: host`）。

## 文件清单

- `app.py`：FastAPI 服务入口（`/health`、`/api/config`、`/api/voices`、`/asr`、`/tts`、`/tts_stream`、`/tts/stream`、`/warmup`、`/unload`、`/metrics`）
- `engines.py`：引擎实现（`paraformer`、`qwen3`、`melo`、`suxin`、`moss`、`edge`）
- `router.py`：主备路由、音色解析、内存预算闸门与空闲卸载
- `web_ui.py`：单页 Web 控制台（`http://<server-ip>:8099/`）
- `docker-compose.yml`：生产编排（默认 `network_mode: host`、`mem_limit: 10000m`、`OMP_NUM_THREADS=8`）
- `Dockerfile` / `constraints.txt`：构建与依赖记录（实际部署依赖预先准备好的 `wheels/` 与挂载 `/models`）

## 引擎与流式能力

| 类型 | 引擎 ID | 模型 / 说明 | 流式能力 |
| --- | --- | --- | --- |
| ASR | `paraformer` | Paraformer zh small int8（~200MB，RTF ~0.02） | 非流式（整段上传） |
| ASR | `qwen3` | Qwen3-ASR-0.6B int8 ONNX（~1.63GB，RTF ~0.45，带标点/方言） | 非流式（整段上传） |
| TTS | `suxin` | Suxin-Light int8（~230MB，22.05k，RTF ~0.044） | **原生流式**（`/tts_stream`） |
| TTS | `melo` | MeloTTS zh_en（~450MB，44.1k，RTF ~0.45） | **分句流式**（`/tts_stream`） |
| TTS | `moss` | MOSS-TTS-Nano ONNX（~2.1GB，48k，18 音色 + 零样本克隆） | 非流式（整段单块） |

> 本容器仅提供**纯本地离线小模型**（已移除内置云端 `edge` 兜底）；当本地服务不可用或失败时，由 `r1-gateway` 统一自动回退至在线 TTS/ASR 链路。

## 启动与与 `r1-gateway` 联动

1. 启动服务：
   ```bash
   cd docker/r1-speech
   docker compose up -d --no-build
   ```
2. 防火墙（若宿主机启用 `ufw` 且 `r1-gateway` 使用 bridge 网络而非 host 网络）：
   ```bash
   ufw allow 8099/tcp from 192.168.1.0/24 comment 'r1-speech LAN'
   ufw allow from 172.16.0.0/12 to any port 8099 proto tcp comment 'r1-speech docker bridges'
   ```
3. 在 `r1-gateway` Web 控制台填写入「本地语音模型服务地址」，例如 `http://192.168.1.11:8099`，点击「探测本地服务与流式能力」，然后按需将「本地模型（r1-speech）」加入 ASR / TTS 优先级链即可。

> 注：本目录不包含任何模型权重（请单独挂载 `/opt/r1-speech/models:/models:ro`）。控制台无登录认证，请仅在局域网内开放 `8099`。
