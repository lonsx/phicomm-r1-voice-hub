# r1-lxserver —— 落雪音乐聚合服务 Docker 编排（:9527）

基于 [XCQ0607/lxserver](https://hub.docker.com/r/xcq0607/lxserver) 多架构镜像（支持 `x86_64` 与飞牛/群晖 `arm64` NAS），内置落雪桌面版同款 `musicSdk` 与自定义订阅源沙箱，可作为本项目的 **聚合音乐 API** 后端使用。

---

## 一、启动容器

```bash
cd docker/r1-lxserver
docker compose up -d
```

查看运行状态与日志：

```bash
docker compose logs -f --tail=50
```

> 已默认添加 `com.centurylinklabs.watchtower.enable=false` 标签，防止 NAS 上的 Watchtower 自动重建导致配置中断；并将 `./data`（配置/用户/自定义源）、`./music`（`/server/music` 曲库与上传音乐）、`./logs`、`./cache` 全部映射出来持久化。

---

## 二、初始化后台与配置订阅源（必做）

1. 浏览器访问：`http://<NAS_IP>:9527/admin`
   - 默认管理员密码为 `123456`，**首次登录后请立即修改密码**。
2. **添加自定义音源（订阅源）**：
   - 在后台导入你的落雪自定义音源脚本（`.js`，与落雪桌面版 / 手机版通用）。
3. **关于公开用户与 API Token**：
   - 局域网自用时，`lxserver` 默认允许公开用户 `open` 免密调用，音箱 WebUI 中的「用户名 / API Token」留空即可。
   - 若你在后台开启了 **禁止公开用户访问** 或把订阅源设为非公开，请在后台为用户生成一条 **持久化 API Token**，并在音箱 WebUI 中填写该用户名和 Token（请求将通过 `x-user-name` / `x-user-token` 头透传）。

---

## 三、在音箱 WebUI 接入

1. 打开音箱控制台 `http://<音箱IP>:8080/` → **设备 → 音源 → 分类 1 · 在线音乐**。
2. 在线音乐模式选择 **「聚合音乐 API」**。
3. 聚合服务引擎选择 **「落雪 Docker · lxserver（自定义订阅源）」**。
4. 填写服务地址，例如：`http://192.168.1.x:9527`。
5. 若使用公开用户 `open`，用户名和 Token 留空；若启用了鉴权，填入后台创建的用户名和 API Token。
6. 默认音质建议选 **128k（最稳最快）** 或 **auto（320k→192k→128k 自动降级）**。
7. 点击 **「测试聚合服务连通性」**（将依次校验：`① 落雪首页` → `② 搜歌` → `③ 传入完整 songInfo 取链` → `④ 音频直链可达性`），全部绿灯后点击 **「保存配置」**。

---

## 四、常用自检命令

```bash
# 1. 检查管理页面是否存活
curl -I http://<NAS_IP>:9527/

# 2. 检查搜索接口（注意：参数名必须是 name，不能是 keyword）
curl "http://<NAS_IP>:9527/api/music/search?source=kw&name=%E6%99%B4%E5%A4%A9&limit=2"

# 3. 检查取链接口（open 公开用户免 Token，带完整 songInfo）
curl -X POST http://<NAS_IP>:9527/api/music/url \
  -H "Content-Type: application/json" \
  -d '{"songInfo":{"source":"kw","songmid":"659200234","name":"晴天","singer":"周杰伦"},"quality":"128k","enableAutoSwitchApiSource":true}'
```
