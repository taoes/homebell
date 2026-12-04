# =====================================================
# HomeBell Mediasoup Sidecar — Dockerfile
# =====================================================
# Multi-stage: Node base → npm install → ffmpeg → run
#
# mediasoup 3.x 的 C++ addon 必须在目标架构上编译。
# 本 Dockerfile 用于 x86_64 Ubuntu 笔记本。
# 如果是 Raspberry Pi / ARM：改用 node:20-bullseye-slim + --platform linux/arm64
# =====================================================

FROM node:20-bookworm-slim AS builder

# mediasoup 编译需要的 native 依赖
RUN apt-get update && apt-get install -y --no-install-recommends \
    python3 make g++ pkg-config \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY package*.json ./
RUN npm ci --omit=dev

# =====================================================
# 运行阶段（含 ffmpeg 下行转码）
# =====================================================
FROM node:20-bookworm-slim AS runner

# ffmpeg（用于方案 1 下行 H.264 转码）+ 基础工具
RUN apt-get update && apt-get install -y --no-install-recommends \
    ffmpeg curl ca-certificates tini \
    && rm -rf /var/lib/apt/lists/* \
    && ffmpeg -version | head -1

# 非 root 用户
RUN useradd -m -u 1000 homebell
WORKDIR /app
COPY --from=builder /app/node_modules ./node_modules
COPY server.js ./

RUN chown -R homebell:homebell /app
USER homebell

EXPOSE 3000/tcp 40000-40100/udp

HEALTHCHECK --interval=10s --timeout=3s --retries=3 \
    CMD curl -s http://localhost:3000/health || exit 1

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["node", "server.js"]
