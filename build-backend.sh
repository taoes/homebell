#!/usr/bin/env bash
# =======================================================
# build-backend.sh — Build Java SpringBoot backend
# =======================================================
# Runs Maven package → produces fat jar
# Then optionally builds Docker image (set DOCKER=1)
#
# Usage:
#   ./build-backend.sh          # Maven only
#   DOCKER=1 ./build-backend.sh # Maven + Docker image
# =======================================================

set -euo pipefail
cd "$(dirname "$0")"

echo "=========================================="
echo "  HomeBell Backend Build (Java + Maven)"
echo "=========================================="

cd backend

echo ""
echo "[1/2] Running Maven package (skip tests)..."
mvn clean package -DskipTests -B

echo ""
echo "✓ Maven build complete"
echo "  Fat JAR: backend/target/homebell-backend-0.1.0-SNAPSHOT.jar"

# Optional Docker build
if [ "${DOCKER:-0}" = "1" ]; then
    echo ""
    echo "[2/2] Building Docker image..."
    docker build -t homebell-backend:latest .
    echo "✓ Docker image: homebell-backend:latest"
fi

echo ""
echo "=========================================="
echo "  Build complete"
echo "  Next: ./run-compose.sh (Docker) or mvn spring-boot:run"
echo "=========================================="
