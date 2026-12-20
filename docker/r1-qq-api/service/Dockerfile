FROM python:3.12-slim AS builder

ARG QQMUSIC_REF=v0.9.0
ARG PYPI_MIRROR=https://mirrors.aliyun.com/pypi/simple/

ENV UV_COMPILE_BYTECODE=0 \
    UV_LINK_MODE=copy \
    UV_NO_DEV=1 \
    UV_PYTHON_DOWNLOADS=0 \
    UV_DEFAULT_INDEX=${PYPI_MIRROR}

RUN apt-get update && \
    apt-get install -y --no-install-recommends git ca-certificates && \
    rm -rf /var/lib/apt/lists/* && \
    pip install --no-cache-dir -i ${PYPI_MIRROR} uv

WORKDIR /app

RUN git clone --depth 1 --branch "${QQMUSIC_REF}" https://github.com/L-1124/QQMusicApi.git /app && \
    uv sync --group web --frozen --no-install-project && \
    uv sync --group web --frozen && \
    uv pip install --python /app/.venv/bin/python httpx uvloop && \
    rm -rf /app/.git /app/.github /app/.agents /app/docs /app/examples /app/tests /app/web/tests /app/assets /app/scripts /app/uv.lock && \
    find /app -type d -name __pycache__ -exec rm -rf {} +

FROM python:3.12-slim

RUN groupadd --system --gid 999 appuser && \
    useradd --system --gid 999 --uid 999 --create-home appuser

COPY --from=builder --chown=appuser:appuser /app /app
COPY --chown=appuser:appuser app.py /app/app.py
# Ensure app.py is readable even if copied from a host with restrictive umask
RUN chmod 644 /app/app.py && mkdir -p /app/web/data && chown -R appuser:appuser /app/web/data

ENV PATH="/app/.venv/bin:$PATH" \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    QQMUSIC_SERVER_HOST=0.0.0.0 \
    QQMUSIC_SERVER_PORT=3300

USER appuser
WORKDIR /app

EXPOSE 3300
CMD ["python", "/app/app.py"]
