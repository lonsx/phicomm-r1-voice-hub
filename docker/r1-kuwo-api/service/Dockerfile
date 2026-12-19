FROM python:3.11-slim

ARG PYPI_MIRROR=https://mirrors.aliyun.com/pypi/simple/

RUN pip install --no-cache-dir -i "${PYPI_MIRROR}" \
    fastapi "uvicorn[standard]" httpx

WORKDIR /app
COPY app.py /app/app.py
# Ensure app.py is readable even if copied from a host with restrictive umask
RUN chmod 644 /app/app.py && mkdir -p /data

ENV DATA_DIR=/data
EXPOSE 3301
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "3301"]
