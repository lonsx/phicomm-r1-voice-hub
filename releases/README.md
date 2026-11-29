# 发布产物说明（Releases）

本目录汇总当前经过验证的最新可安装 APK 产物清单。  
由于 `Unisound_MOD` 体积约 30 MB 且包含与系统语音框架合并后的 DEX，为保持 Git 源码仓库轻量，`.apk` 二进制文件通过 GitHub Releases 页面发布，源码包则保留完整的构造脚本（见 [04 - 二次开发与构建指南](../docs/04-二次开发与构建指南.md)）。

## 当前版本清单

| 文件名 | 目标设备/进程 | 版本 | 大小 | MD5 |
| :--- | :--- | :--- | :--- | :--- |
| `EchoService_MOD_v43.apk` | 斐讯 R1（`com.phicomm.speaker.player`） | `v1.3.43`（`hubCode=43`） | `6,928,843 B` | `a4d27acabd3bf5f4259da0fd1bfc0913` |
| `Unisound_MOD_v12.apk` | 斐讯 R1（`com.phicomm.speaker.device`） | `v12` | `31,216,563 B` | `0dd69a959ccf1b78dadc360edb7e476d` |
| `R1Console_1.5.9.apk` | Android 手机 / WSA（`com.r1.app`） | `v1.5.9`（`appCode=9`） | `139,196 B` | `bcb47971d3d61e4f6cefdc1f302c85e6` |

## 更新内容摘要（截至 `v1.3.43` / `v12` / `v1.5.9`）

- **语音架构重构（`Unisound_MOD_v12` + `EchoService_MOD_v43`）**：
  - 在非小爱模式下，即使关闭自建语音网关，原厂云知声 ASR 识别结果同样直连 `IntentRouter` 意图决策器执行本地全量技能；未命中技能时，若已配置 AI 大模型则由大模型兜底回答，未配置则放行回原厂链路。
  - 将「小爱同学 Lite 集成」从「AI 大模型」页面移至「语音设置」页面作为独立开关，彻底解除与 AI 大模型 API 的互斥关系。
- **连接稳定性修复（`EchoService_MOD_v43`）**：
  - 解决 WebSocket 多会话并发帧交错、TCP 监听器积压不足导致 WebUI 偶发「连接中」卡死的问题。
- **手机 APP 增强（`R1Console_1.5.9`）**：
  - `ADB 控制台 → 应用管理` 新增「安装本地 APK」以及第三方应用/更新一键卸载能力。
