#!/usr/bin/env bash
# =======================================================
# run-compose.sh — Start all services via Docker Compose
# =======================================================
# Services: backend + redis + coturn
#
# Usage:
#   TV_IP=192.0.2.10 TURN_PASSWORD=*** API_TOKEN=*** ./run-compose.sh
#   # TV_ADB_SERIAL 可选，默认使用 TV_IP:5555
# =======================================================

set -euo pipefail
cd "$(dirname "$0")"

: "${TV_IP:?请设置 TV_IP（电视局域网地址，如 192.0.2.10）}"
: "${TURN_PASSWORD:?请设置 TURN_PASSWORD（coturn 凭据）}"
: "${API_TOKEN:?请设置 API_TOKEN（接口鉴权 Token）}"
export TV_IP TURN_PASSWORD API_TOKEN
export TV_ADB_SERIAL=${TV_ADB_SERIAL:-}

echo "=========================================="
echo "  HomeBell — Docker Compose"
echo "=========================================="
echo "  TV_IP for ADB revive: ${TV_IP}"
echo ""

cd backend

echo "[1/2] Checking if images need building..."
if ! docker compose -f docker-compose.yml images --quiet | grep -q .; then
    echo "  No images found, building..."
    docker compose -f docker-compose.yml build
else
    echo "  Images already exist"
fi

echo ""
echo "[2/2] Starting services (backend + redis + coturn)..."
docker compose -f docker-compose.yml up -d

echo ""
echo "=========================================="
echo "  ✓ All services started"
echo "=========================================="
echo "  Backend API:  http://localhost:8080"
echo "  Redis:        localhost:6379"
echo "  Coturn:       :3478 (host network)"
echo ""
echo "  Logs:  docker compose -f backend/docker-compose.yml logs -f"
echo "  Stop:  docker compose -f backend/docker-compose.yml down"
echo "  TV_IP override:  TV_IP=x.x.x.x ./run-compose.sh"
echo "=========================================="
