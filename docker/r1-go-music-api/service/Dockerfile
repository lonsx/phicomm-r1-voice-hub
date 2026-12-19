FROM golang:1.25 AS builder

ARG GOPROXY=https://goproxy.cn,direct
ENV GOPROXY=${GOPROXY} \
    CGO_ENABLED=0 \
    GOOS=linux

WORKDIR /src
RUN git clone --depth 1 https://github.com/guohuiyuan/go-music-api.git . && \
    go mod download && \
    go build -o go-music-api .

FROM alpine:latest

ARG APK_MIRROR=mirrors.aliyun.com
RUN if [ "${APK_MIRROR}" != "dl-cdn.alpinelinux.org" ]; then \
      sed -i "s/dl-cdn.alpinelinux.org/${APK_MIRROR}/g" /etc/apk/repositories; \
    fi && \
    apk --no-cache add ca-certificates tzdata && \
    adduser -D -s /bin/sh appuser

WORKDIR /home/appuser
COPY --from=builder /src/go-music-api /home/appuser/go-music-api
RUN mkdir -p /home/appuser/data /home/appuser/downloads && \
    chown -R appuser:appuser /home/appuser

USER appuser
EXPOSE 8080

# 把工作目录切到 /home/appuser/data 使 cookies.json 持久化在挂载卷内
CMD ["sh", "-c", "cd /home/appuser/data && exec /home/appuser/go-music-api web --port 8080"]
