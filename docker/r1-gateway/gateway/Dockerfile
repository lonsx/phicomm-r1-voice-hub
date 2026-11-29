FROM python:3.11-slim

COPY wheels/ /tmp/wheels/
RUN pip install --no-cache-dir -i https://mirrors.aliyun.com/pypi/simple/ \
    fastapi "uvicorn[standard]" websockets httpx aiohttp python-multipart && \
    pip install --no-cache-dir --no-deps --force-reinstall /tmp/wheels/edge_tts-*.whl && \
    rm -rf /tmp/wheels

WORKDIR /app
COPY app.py /app/app.py

EXPOSE 8090
CMD ["uvicorn", "app:app", "--host", "0.0.0.0", "--port", "8090"]
