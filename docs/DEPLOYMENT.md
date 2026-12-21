# 部署与联调指南（方案 A：公网 HTTPS 反代 + 异步媒体网关）

本指南覆盖后端异步网关部署、方案 A 反向隧道与无日志 Nginx 反代、以及 Prism Task Android 客户端的安装与联调。

> **安全边界**：推理主机始终保持单任务隔离、只读容器根、零磁盘任务历史与回环监听；公网入口仅通过 HTTPS + 32 位以上随机 Bearer Token 鉴权，高级视频工坊使用独立 `MEDIA_STUDIO_KEY` 与每次显式 `consent: true`。切勿将任何密钥、私钥或真实 Token 提交到仓库。

---

## 一、部署后端异步网关（推理主机）

### 1. 快进部署已验证代码

在 Windows 仓库根目录（`ComfyUI_windows_portable`，已包含异步网关提交 `7101cc0`）检查并应用更新：

```powershell
python media_gateway/deploy_l20.py
python media_gateway/deploy_l20.py --apply
```

### 2. 安装并启动异步移动网关服务（回环 `127.0.0.1:9012`）

登录推理主机，复用现有 `/data/wayne/personal/comfyui/.transfer/session.env`（内含 `MEDIA_KEYS` 及可选独立 `MEDIA_STUDIO_KEY`）：

```bash
cd ~/wayne/work/code/project/personal/ComfyUI_windows_portable/media_gateway
cp wayne-async-media.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now wayne-async-media
systemctl --user status wayne-async-media --no-pager
```

验证本机回环健康与鉴权：

```bash
curl -fsS http://127.0.0.1:9012/v1/health
# 匿名请求应返回 401
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:9012/v1/catalog
```

### 3. （可选）配置抖音链接视频提取独立环境

如希望在 App 内使用“从抖音链接提取视频”，在推理主机独立 venv 安装 `yt-dlp` 与 `ffmpeg`（不污染系统 Python 与 ComfyUI 推理容器）：

```bash
python3 -m venv /data/wayne/personal/comfyui/.extract-venv
/data/wayne/personal/comfyui/.extract-venv/bin/pip install --upgrade yt-dlp
# 确认 ffmpeg 可用；若系统 PATH 无 ffmpeg，可将静态版放到同目录并在 session.env 配置 FFMPEG_BIN
```

在 `session.env` 中可按需配置：

```text
YTDLP_BIN=/data/wayne/personal/comfyui/.extract-venv/bin/yt-dlp
FFMPEG_BIN=/usr/bin/ffmpeg
```

修改 `session.env` 后重启：`systemctl --user restart wayne-async-media`。

---

## 二、方案 A 公网 HTTPS 入口（`https://wangye.xin/services/media`）

### 1. 建立从推理主机到中转机的反向 SSH 隧道

在推理主机上把本机回环 `127.0.0.1:9012` 映射到 `wangye.xin` 的回环 `127.0.0.1:19012`（建议使用 systemd + `autossh` 或 `ssh -o ServerAliveInterval=30 -o ExitOnForwardFailure=yes` 保活）：

```bash
ssh -N -T \
  -o ServerAliveInterval=30 \
  -o ServerAliveCountMax=3 \
  -o ExitOnForwardFailure=yes \
  -R 127.0.0.1:19012:127.0.0.1:9012 \
  YOUR_PROXY_USER@wangye.xin
```

### 2. 在 `wangye.xin` 的 Nginx 配置无日志流式透传

在现有 `wangye.xin` 的 HTTPS `server { ... }` 块中新增：

```nginx
location /services/media/ {
    access_log off;
    proxy_pass http://127.0.0.1:19012/;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header Connection "";

    # 允许最大 64 MiB 异步任务提交（与 async_http.py 一致）
    client_max_body_size 64m;

    # 关闭磁盘缓冲，仅内存流式转发，不在中转机落盘
    proxy_request_buffering off;
    proxy_buffering off;

    proxy_connect_timeout 15s;
    proxy_send_timeout 120s;
    proxy_read_timeout 120s;
}
```

重载并验证：

```bash
sudo nginx -t && sudo systemctl reload nginx
curl -fsS https://wangye.xin/services/media/v1/health
```

> 说明：由于新网关已全面异步化（提交返回 `202` + 短轮询 + 分离二进制下载），Nginx 不再需要保持数分钟的长连接。

---

## 三、构建与安装 Android 客户端（`prism-task`）

### 1. 构建带离线 SOTA 语音识别（SenseVoice-Small）的完整包

先在本地放置经 SHA-256 校验的 `sherpa-onnx` AAR（见 [phase-2-core.md](phase-2-core.md)），再执行构建：

```powershell
.\gradlew.bat --no-daemon testDebugUnitTest lintDebug assembleDebug
```

- 含离线语音识别引擎包：`app/build/outputs/apk/debug/app-debug.apk`（`build/phase4/prism-debug-sherpa.apk`，约 48 MB，内置 ARM64/ARMv7 原生库，不含权重）
- 轻量回退包（不含 Sherpa 原生库，约 5.8 MB）：
  ```powershell
  .\gradlew.bat --no-daemon -PprismWithoutSherpa testDebugUnitTest lintDebug assembleDebug
  ```

### 2. 手机端首次配置

1. 打开 **连接** 页：
   - **CodexTask**：填写 `https://wangye.xin/services/codex-task` 与设备 Token。
   - **媒体工坊**：填写 `https://wangye.xin/services/media` 与普通密钥（如需使用高级视频换脸/精修，展开填写独立的 Studio 密钥）。
   - **本地模型**：默认勾选“复用媒体工坊地址与密钥”，保存后即可拉取 6 档模型实时就绪状态。
   - **离线语音识别**：点击下载 SenseVoice-Small (INT8) 模型包（约 228 MB，自动校验 SHA-256，下载后离线毫秒级转写）；未下载时自动可用 Android 系统语音输入。
   - **作品保留策略**：按需切换“保留最近 30 条”或“保留全部作品”。

### 3. 实机验收清单

- [ ] **CodexTask**：生文 / 生图 / 识图零回归，全屏图库缩放保存正常。
- [ ] **媒体工坊**：文生图（切换 FLUX.3 / Qwen / 写实 + 勾选超清）、图生图、多图生视频（1–6 张）、视频续写、V4 视频换脸（独立密钥 + 授权确认）、ASR（录音/文件/外部 App 分享）与 TTS 播放。
- [ ] **本地模型**：查看就绪/下载中状态，使用已就绪模型完成单次文本推理。
- [ ] **抖音提取**：在视频输入区粘贴整段抖音分享文案，提取 MP4 后预览裁剪并提交续写/换脸。
- [ ] **三大工作流**：
  - 导演模式：添加多角色 + 分镜剧本 + 勾选超清生成视频；
  - 小朋友模式：在 IP 素材库用 CodexTask 或本地生图生成/增删改角色，跨 IP 选角并勾选“自动扩展剧情”成片；
  - 剧本生成：生成结构化剧本后一键导入导演模式或小朋友模式。
