# r1-speech 单容器 v0.4.0 —— 参考 Dockerfile（记录镜像来源与依赖，不是可重复构建入口）
#
# 当前架构（详见 docs/R1语音服务-最新架构-2026-12-25.md）：
#   ASR = paraformer(主, Paraformer zh small int8) + qwen3(Qwen3-ASR-0.6B int8 ONNX)
#   TTS = melo(主, MeloTTS 44.1k) + suxin(备用, Suxin-Light 22.05k 原生流式) + moss(克隆/多音色, 常驻) + edge(兜底)
#   Web 控制台 + /tts /tts_stream /tts/stream /asr /api/config /api/voices ...；线程 8；内存上限 10G
# 已下线：CosyVoice2 / Qwen3-TTS / SenseVoiceSmall / whisper_stub / pyworld_stub / funasr 运行时。
#
# ⚠️ 生产镜像 r1-speech:0.4.0（3.47GB）由运行中的容器 docker commit 产生；
#    后续依赖（sherpa-onnx 2.0.4 / piper-tts 1.9.2 / edge-tts 等）在 COMMIT 层追加，构建上下文也缺 wheels/。
#    因此本文件仅作历史来源与依赖清单，请勿直接 `docker compose build`；
#    重建/回滚方式见架构报告 §7/§9/§12（docker commit + compose image 标签 + 旧镜像 0.1~0.3.2 保留）。
#
# 关键点（原始构建）：
#  * torch/torchaudio 用 CPU wheel（预下载在 ./wheels/），用 constraints.txt 钉死版本，避免拉 CUDA 版。
#  * pip 走阿里云镜像，加大超时与重试；apt 只装运行时必需的 5 个包。
#  * espeak-ng-data 由 piper-tts 包自带（MeloTTS 用）；MOSS 文本归一化 enable_wetext=False。
FROM python:3.11-slim

ARG APT_MIRROR=mirrors.tuna.tsinghua.edu.cn
ARG PYPI_MIRROR=https://mirrors.aliyun.com/pypi/simple

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    OMP_NUM_THREADS=4 \
    MKL_NUM_THREADS=4 \
    HF_ENDPOINT=https://hf-mirror.com \
    MODELSCOPE_OFFLINE=1 \
    PIP_DEFAULT_TIMEOUT=120 \
    PIP_RETRIES=5

# ---- 系统依赖（仅运行时必需，不装 build-essential）----
RUN sed -i "s|deb.debian.org|${APT_MIRROR}|g" /etc/apt/sources.list.d/debian.sources 2>/dev/null || true \
 && apt-get update -qq && apt-get install -y --no-install-recommends \
      ffmpeg libsndfile1 espeak-ng libopus0 curl ca-certificates \
 && rm -rf /var/lib/apt/lists/*

# ---- CPU 版 PyTorch：本地 wheel（预下载）----
COPY wheels/ /tmp/wheels/
COPY constraints.txt /tmp/constraints.txt
RUN pip install --no-cache-dir --no-deps /tmp/wheels/torch-*.whl /tmp/wheels/torchaudio-*.whl \
 && rm -rf /tmp/wheels

# ---- 其余依赖：带约束安装（torch 钉死 CPU wheel），走阿里云镜像 ----
RUN pip install --no-cache-dir -i "${PYPI_MIRROR}" -c /tmp/constraints.txt \
      "fastapi==0.115.6" "uvicorn==0.34.0" "uvloop==0.21.0" "httptools==0.6.4" \
      "httpx==0.28.1" "python-multipart==0.0.20" \
      "soundfile==0.12.1" "onnxruntime==1.20.1" "websockets==14.1" \
      "edge-tts==7.4.2" "transformers==5.27.1" \
      "funasr==1.1.12" "modelscope==1.23.0" "numpy==1.26.4" "scipy==1.14.1" \
      "sentencepiece==0.2.3"

# ---- TTS 运行时：sherpa-onnx（MeloTTS）+ 文本前端 ----
RUN pip install --no-cache-dir -i "${PYPI_MIRROR}" -c /tmp/constraints.txt \
      "sherpa-onnx==2.0.4" "sherpa-onnx-core==2.0.4" \
      "piper-tts==1.9.2" \
 && rm -f /tmp/constraints.txt

WORKDIR /app
COPY . /app
EXPOSE 8099
ENV R1_LOAD=hot \
    PYTHONPATH="/app"
CMD ["python","-m","uvicorn","app:app","--host","0.0.0.0","--port","8099"]
