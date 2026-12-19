FROM python:3.11-slim

ARG PYPI_MIRROR=https://mirrors.aliyun.com/pypi/simple/
ARG APT_MIRROR=mirrors.aliyun.com

COPY wheels/ /tmp/wheels/
RUN pip install --no-cache-dir -i "${PYPI_MIRROR}" \
    fastapi "uvicorn[standard]" websockets httpx aiohttp python-multipart && \
    pip install --no-cache-dir --no-deps --force-reinstall /tmp/wheels/edge_tts-*.whl && \
    rm -rf /tmp/wheels

# 安装 libopus0 + opuslib 供 doubao-asr-free（豆包输入法免费 ASR）Opus 编码使用
RUN if [ "${APT_MIRROR}" != "deb.debian.org" ]; then \
      sed -i "s|deb.debian.org|${APT_MIRROR}|g" /etc/apt/sources.list.d/debian.sources 2>/dev/null || \
      sed -i "s|deb.debian.org|${APT_MIRROR}|g" /etc/apt/sources.list 2>/dev/null || true; \
    fi && \
    apt-get update && apt-get install -y --no-install-recommends libopus0 && \
    rm -rf /var/lib/apt/lists/* && \
    pip install --no-cache-dir -i "${PYPI_MIRROR}" opuslib

WORKDIR /app
COPY *.py /app/
RUN chmod 644 /app/*.py

EXPOSE 8090
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8090"]
