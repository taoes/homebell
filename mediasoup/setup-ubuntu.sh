#!/usr/bin/env bash
# =====================================================
# HomeBell SFU Mediasoup Sidecar — Ubuntu 一键部署
# =====================================================
# 在你的 Ubuntu 笔记本（跑 SpringBoot 的那台）上执行：
#   curl -sSf https://your-server/homebell/setup-mediasoup.sh | bash
# 或手动：
#   git clone ... homebell && cd homebell/mediasoup && bash setup-ubuntu.sh
#
# 做了什么：
#   1. install Node 20 + ffmpeg
#   2. npm ci mediasoup + express + ws
#   3. 生成 systemd service（开机自启）
#   4. 启动 & 健康检查
#
# ⚠️ 转码 GPU 检查：
#   $ lspci | grep -i vga
#     Intel UHD → ffmpeg -c:v h264_qsv (QuickSync)
#     AMD → ffmpeg -c:v h264_vaapi
#     NVIDIA → ffmpeg -c:v h264_nvenc
#   没 GPU 也能跑 —— ffmpeg 用 libx264（CPU 编码，4 核够用）
# =====================================================

set -euo pipefail

INSTALL_DIR="/opt/homebell-mediasoup"
SYSTEMD_FILE="/etc/systemd/system/homebell-mediasoup.service"
LOG_DIR="/var/log/homebell"

echo "[$(date)] HomeBell Mediasoup Sidecar 部署开始"

# -------- 1. install Node 20 + ffmpeg --------
if ! command -v node &>/dev/null || [[ "$(node -v)" != v2* ]]; then
    echo "→ 安装 Node.js 20 (NodeSource)"
    curl -fsSL https://deb.nodesource.com/setup_20.x | sudo -E bash -
    sudo apt-get install -y nodejs
fi

if ! command -v ffmpeg &>/dev/null; then
    echo "→ 安装 ffmpeg"
    sudo apt-get update && sudo apt-get install -y ffmpeg
fi

echo "→ node=$(node -v) npm=$(npm -v) ffmpeg=$(ffmpeg -version | head -1)"

# -------- 2. create install dir --------
sudo mkdir -p "$INSTALL_DIR" "$LOG_DIR"
sudo chown -R "$USER:$USER" "$INSTALL_DIR"

cp server.js package.json "$INSTALL_DIR/"
cd "$INSTALL_DIR"
npm ci --omit=dev  # 跳过 devDependencies（当前只有 express/cors/mediasoup/ws 运行时）

# -------- 3. generate systemd service --------
# 检测本地 IP（用在 PUBLIC_IP）
LOCAL_IP=$(hostname -I | awk '{print $1}')

sudo tee "$SYSTEMD_FILE" > /dev/null << EOF
[Unit]
Description=HomeBell SFU Mediasoup Sidecar (方案1 下行转码)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$USER
WorkingDirectory=$INSTALL_DIR
Environment=NODE_ENV=production
Environment=PUBLIC_IP=$LOCAL_IP
Environment=PORT=3000
Environment=FFMPEG_ENABLED=true
Environment=OUTPUT_BITRATE=600k
Environment=OUTPUT_RESOLUTION=1280x720
Environment=NODE_OPTIONS="--max-old-space-size=1024"
ExecStart=$(which node) $INSTALL_DIR/server.js
Restart=on-failure
RestartSec=5
StandardOutput=append:$LOG_DIR/mediasoup.log
StandardError=append:$LOG_DIR/mediasoup.err.log

[Install]
WantedBy=multi-user.target
EOF

echo "→ systemd service 写入 $SYSTEMD_FILE (PUBLIC_IP=$LOCAL_IP)"

# -------- 4. 启动 --------
sudo systemctl daemon-reload
sudo systemctl enable --now homebell-mediasoup

# 等启动
sleep 3

echo ""
echo "==============================================="
echo " 部署完成！"
echo "==============================================="
echo ""
echo " 状态检查:"
echo "  sudo systemctl status homebell-mediasoup"
echo "  curl http://localhost:3000/health"
echo "  sudo journalctl -u homebell-mediasoup -f"
echo ""
echo " 配合 SpringBoot:"
echo "  HomeBellProperties.media-bridge.url = http://localhost:3000"
echo "  HomeBellProperties.media-bridge.ws-url = ws://$LOCAL_IP:3000/ws"
echo ""
echo "  GPU 转码（可选，大幅提升转码效率）:"
echo "  lspci | grep -i vga                    # 看什么 GPU"
echo "  ffmpeg -encoders | grep -E 'h264_|libx264'  # 看可用编码器"
echo ""

# 健康检查
if curl -sf http://localhost:3000/health > /tmp/mediasoup-health.json; then
    echo "✅ mediasoup sidecar 健康!"
    cat /tmp/mediasoup-health.json
else
    echo "❌ 健康检查失败 — 看日志:"
    sudo journalctl -u homebell-mediasoup -n 20 --no-pager
fi
