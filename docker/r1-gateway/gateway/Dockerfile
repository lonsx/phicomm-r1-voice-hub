FROM python:3.11-slim

ARG PYPI_MIRROR=https://mirrors.aliyun.com/pypi/simple/
ARG APT_MIRROR=mirrors.aliyun.com

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

# 使用 BuildKit bind mount 安装内置 edge-tts wheel，避免镜像历史层残留 wheel 文件；
# 用精简包替代 uvicorn[standard]，剔除生产无用的 watchfiles / python-dotenv / pyyaml。
RUN --mount=type=bind,source=wheels,target=/tmp/wheels,ro \
    if [ "${APT_MIRROR}" != "deb.debian.org" ]; then \
      sed -i "s|deb.debian.org|${APT_MIRROR}|g" /etc/apt/sources.list.d/debian.sources 2>/dev/null || \
      sed -i "s|deb.debian.org|${APT_MIRROR}|g" /etc/apt/sources.list 2>/dev/null || true; \
    fi && \
    apt-get update && apt-get install -y --no-install-recommends libopus0 && \
    rm -rf /var/lib/apt/lists/* && \
    pip install --no-cache-dir --no-compile -i "${PYPI_MIRROR}" \
      fastapi uvicorn uvloop httptools websockets httpx aiohttp python-multipart opuslib certifi typing-extensions && \
    pip install --no-cache-dir --no-compile --no-deps --force-reinstall /tmp/wheels/edge_tts-*.whl

WORKDIR /app
COPY app.py config_store.py doubao_ext.py doubao_free.py nlu_engine.py speech_engines.py webui_html.py asr_probe_sample.wav /app/
RUN chmod 644 /app/*.py /app/asr_probe_sample.wav

EXPOSE 8090
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8090"]
