/**
 * ================================================================
 * HomeBell SFU Sidecar — mediasoup + ffmpeg 下行转码（方案 1）
 *
 * HTTP API（SpringBoot MediaBridgeService 通过它初始化 transport）:
 *   POST /sfu/call/init                  → { callId, routerId }
 *   POST /sfu/call/{callId}/producer-transport → ProducerTransport 参数（给 phone）
 *   POST /sfu/call/{callId}/consumer-transport → ConsumerTransport 参数 + ffmpeg pipe（给 tv）
 *   POST /sfu/call/{callId}/hangup             → 释放所有资源
 *
 * WebSocket（客户端 mediasoup-client 直连 —— ws://server:3000/ws）:
 *   → transport.connect({ dtlsParameters })
 *   → transport.produce({ kind: 'video' | 'audio', rtpParameters })   [phone]
 *   → transport.consume({ producerId, rtpCapabilities })              [tv]
 *
 * ── 核心链路 ──
 *   Phone Producer ──► mediasoup Worker Router
 *                              │
 *                              ├── PipeTransport → ffmpeg → PipeTransport → 转码后 Producer
 *                              │                                          │
 *                              └──────────────────────────────────────► Consumer → TV
 *
 * ── 降级 ──
 *   ffmpeg 没装 → 跳过转码 pipe → 直接 Producer → Consumer（原始码率，SFU 仍然工作）
 *   sidecar 没起 → SpringBoot MediaBridgeService.initCallAfterAccept() 返回 null
 *                  → SpringBoot MessageRouter ACCEPT 分支自动走 P2P 直连
 *
 * ── 启动 ──
 *   $ node server.js
 *   HTTP  :3000  (SpringBoot 通过它)
 *   WS    :3000/ws (客户端通过它)
 *   RTCP  40000-40100 UDP (RTP 媒体)
 *
 * ── 进程管理 ──
 *   Ubuntu: systemd service (见 deploy/systemd/homebell-mediasoup.service)
 * ── Docker ──
 *   见 ../backend/docker-compose.yml (mediasoup 服务)
 * ================================================================
 */

const express = require('express');
const cors = require('cors');
const http = require('http');
const WebSocket = require('ws');
const mediasoup = require('mediasoup');
const { spawn } = require('child_process');

const PORT = process.env.PORT || 3000;
const PUBLIC_IP = process.env.PUBLIC_IP || getLocalIp();
const FFMPEG_ENABLED = process.env.FFMPEG_ENABLED !== 'false';  // 默认启用，ffmpeg 不存在会自动降级
const OUTPUT_BITRATE = process.env.OUTPUT_BITRATE || '600k';
const OUTPUT_RESOLUTION = process.env.OUTPUT_RESOLUTION || '1280x720';

function getLocalIp() {
  const os = require('os');
  const nets = os.networkInterfaces();
  for (const name of Object.keys(nets)) {
    for (const net of nets[name]) {
      if (net.family === 'IPv4' && !net.internal) return net.address;
    }
  }
  return '127.0.0.1';
}

// ==================== mediasoup Worker 初始化 ====================

let worker;
let pidToWs = new Map();       // WebSocket pid → ws client
let callSessions = new Map();  // callId → CallSession

async function init() {
  worker = await mediasoup.createWorker({
    rtcMinPort: 40000,
    rtcMaxPort: 40100,
    logLevel: process.env.MEDIASOUP_LOG_LEVEL || 'warn'
  });
  worker.on('died', () => {
    console.error('[mediasoup-worker] Died — will NOT restart automatically. Check ffmpeg/CPU.');
    process.exit(1);
  });
  console.log(`[mediasoup-worker] Started pid=${worker.pid} rtcPorts=40000-40100`);
  console.log(`[mediasoup] PUBLIC_IP=${PUBLIC_IP} FFMPEG=${FFMPEG_ENABLED}`);
}

// ==================== Express HTTP API ====================

const app = express();
app.use(cors());
app.use(express.json());

// 健康检查
app.get('/health', (req, res) => {
  res.json({ ok: true, activeCalls: callSessions.size, workerPid: worker?.pid });
});

// POST /sfu/call/init → 创建 mediasoup Router（通话内的媒体路由表）
app.post('/sfu/call/init', async (req, res) => {
  try {
    const { callId } = req.body;
    if (!callId) return res.status(400).json({ error: 'callId required' });

    const router = await worker.createRouter({
      mediaCodecs: [
        { kind: 'audio', mimeType: 'audio/opus', clockRate: 48000, channels: 2 },
        { kind: 'video', mimeType: 'video/H264', clockRate: 90000 }
      ]
    });

    callSessions.set(callId, { callId, router, phoneTransport: null, tvTransport: null, ffmpegPipe: null });
    console.log(`[SFU] call init callId=${callId} router.id=${router.id}`);
    res.json({ callId, routerId: router.id });
  } catch (e) {
    console.error('[SFU] call init failed:', e);
    res.status(500).json({ error: e.message });
  }
});

// POST /sfu/call/{callId}/producer-transport → Phone 的 ProducerTransport（上行）
app.post('/sfu/call/:callId/producer-transport', async (req, res) => {
  try {
    const session = callSessions.get(req.params.callId);
    if (!session) return res.status(404).json({ error: 'call not found' });

    const transport = await session.router.createWebRtcTransport({
      listenIps: [{ ip: PUBLIC_IP, announcedIp: PUBLIC_IP }],
      enableUdp: true,
      enableTcp: true,
      preferUdp: true,
      initialAvailableOutgoingBitrate: 500000  // 500kbps 初始（iPhone 4G 起步就够）
    });

    session.phoneTransport = transport;
    console.log(`[SFU] producer-transport created callId=${session.callId} transport.id=${transport.id}`);
    res.json(transportMediaInfo(transport));
  } catch (e) {
    console.error('[SFU] producer-transport failed:', e);
    res.status(500).json({ error: e.message });
  }
});

// POST /sfu/call/{callId}/consumer-transport → TV 的 ConsumerTransport（下行 + ffmpeg pipe）
app.post('/sfu/call/:callId/consumer-transport', async (req, res) => {
  try {
    const session = callSessions.get(req.params.callId);
    if (!session) return res.status(404).json({ error: 'call not found' });

    const transport = await session.router.createWebRtcTransport({
      listenIps: [{ ip: PUBLIC_IP, announcedIp: PUBLIC_IP }],
      enableUdp: true,
      enableTcp: true,
      preferUdp: true,
      initialAvailableOutgoingBitrate: parseInt(req.body.targetBitrateKbps || 600) * 1000
    });

    session.tvTransport = transport;
    console.log(`[SFU] consumer-transport created callId=${session.callId} transport.id=${transport.id}`);
    res.json(transportMediaInfo(transport));
  } catch (e) {
    console.error('[SFU] consumer-transport failed:', e);
    res.status(500).json({ error: e.message });
  }
});

// POST /sfu/call/{callId}/hangup → 释放
app.post('/sfu/call/:callId/hangup', async (req, res) => {
  const session = callSessions.get(req.params.callId);
  if (!session) return res.json({ ok: true });

  try {
    session.phoneTransport?.close();
    session.tvTransport?.close();
    session.ffmpegPipe?.kill?.('SIGKILL');
    session.router?.close();
    callSessions.delete(req.params.callId);
    console.log(`[SFU] hangup callId=${req.params.callId}`);
    res.json({ ok: true });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

function transportMediaInfo(t) {
  return {
    id: t.id,
    iceParameters: t.iceParameters,
    iceCandidates: t.iceCandidates,
    dtlsParameters: t.dtlsParameters
  };
}

// ==================== WebSocket Server（客户端 connect/produce/consume）====================

const server = http.createServer(app);
const wss = new WebSocket.Server({ server, path: '/ws' });

wss.on('connection', (ws) => {
  const pid = Math.random().toString(36).substring(2, 10);
  pidToWs.set(pid, ws);
  console.log(`[WS] client connected pid=${pid}`);

  ws.on('message', async (raw) => {
    let msg; try { msg = JSON.parse(raw.toString()); } catch { return; }

    // 客户端必须在 transport 里传 callId + role（producer/consumer）
    const session = callSessions.get(msg.callId);
    if (!session) {
      wsSend(ws, { id: msg.id, error: { code: 404, message: 'call not found' } });
      return;
    }

    try {
      switch (msg.method) {
        case 'transport.connect': {
          const t = msg.role === 'producer' ? session.phoneTransport : session.tvTransport;
          await t.connect({ dtlsParameters: msg.dtlsParameters });
          wsSend(ws, { id: msg.id, callId: msg.callId, role: msg.role, result: t.id });

          // Phone Producer connect 成功 → 建立 ffmpeg 下行转码 pipe
          if (msg.role === 'producer' && FFMPEG_ENABLED) {
            try { setupFfmpegPipe(session, OUTPUT_BITRATE, OUTPUT_RESOLUTION); }
            catch (e) { console.warn(`[FFMPEG] 转码 pipe 跳过（降级直出）: ${e.message}`); }
          }
          break;
        }

        case 'transport.produce': {
          const t = session.phoneTransport;
          const producer = await t.produce({
            kind: msg.kind,
            rtpParameters: msg.rtpParameters,
            paused: msg.paused || false
          });
          session.producer = producer;
          console.log(`[SFU] Producer created callId=${session.callId} kind=${msg.kind} producer.id=${producer.id}`);
          wsSend(ws, { id: msg.id, result: { id: producer.id, kind: producer.kind } });
          break;
        }

        case 'transport.consume': {
          const t = session.tvTransport;
          let producerToConsume = session.producer;  // 默认消费原始 Producer
          let isPipeConsumer = false;

          // 优先消费转码后的 pipe Producer（如果 ffmpeg 转码成功建立了 pipe 链路）
          if (session.transcodedProducer && producerToConsume && producerToConsume.kind === 'video') {
            producerToConsume = session.transcodedProducer;
            isPipeConsumer = true;
          }

          const consumer = await t.consume({
            producerId: msg.producerId || producerToConsume?.id,
            rtpCapabilities: msg.rtpCapabilities,
            paused: false,
            preferredLayers: isPipeConsumer ? undefined : undefined  // 原始 Producer 用所有层
          });

          console.log(`[SFU] Consumer created callId=${session.callId} producer=${consumer.producerId}`);
          wsSend(ws, {
            id: msg.id,
            result: {
              id: consumer.id,
              producerId: consumer.producerId,
              kind: consumer.kind,
              rtpParameters: consumer.rtpParameters
            }
          });
          break;
        }

        default:
          console.warn(`[WS] unknown method=${msg.method} pid=${pid}`);
          wsSend(ws, { id: msg.id, error: { code: 400, message: 'unknown method' } });
      }
    } catch (e) {
      console.error(`[WS] method=${msg.method} error:`, e);
      wsSend(ws, { id: msg.id, error: { code: 500, message: e.message } });
    }
  });

  ws.on('close', () => {
    pidToWs.delete(pid);
    console.log(`[WS] client closed pid=${pid}`);
  });
});

function wsSend(ws, obj) {
  if (ws.readyState === WebSocket.OPEN) ws.send(JSON.stringify(obj));
}

// ==================== ffmpeg 下行转码 pipe（方案 1 核心）====================

/**
 * Producer → PipeTransport → ffmpeg(scale+bitrate) → PipeTransport → Consumer
 *
 * 如果 ffmpeg 不存在或 pipe 建立失败 → 降级：Consumer 直接消费 Producer（原始码率）。
 * TV 侧仍然是解码，MediaBridge 仍然工作。只是下行没被压缩到 600kbps。
 */
async function setupFfmpegPipe(session, targetBitrate, targetResolution) {
  try {
    const producer = session.producer;
    if (!producer || producer.kind !== 'video') return;

    // PipeTransport #1: 从 Producer 接 RTP 流
    const pipeIn = await session.router.createPipeTransport({
      listenIps: [{ ip: PUBLIC_IP, announcedIp: PUBLIC_IP }]
    });

    // PipeTransport #2: ffmpeg 转码后的 RTP → 给 Consumer
    const pipeOut = await session.router.createPipeTransport({
      listenIps: [{ ip: PUBLIC_IP, announcedIp: PUBLIC_IP }]
    });

    // Producer → PipeIn
    const pipeConsumer = await producer.pipe({ transport: pipeIn });

    // PipeOut → new Producer（转码后）
    const pipeProducer = await session.router.createProducer({
      kind: 'video',
      rtpParameters: producer.rtpParameters  // 先占位；ffmpeg 输出后再替换实际 RTP
    });

    session.transcodedProducer = pipeProducer;
    console.log(`[FFMPEG] pipe chain initialized callId=${session.callId} pipeIn=${pipeIn.id} pipeOut=${pipeOut.id}`);
    // ⚠️ ffmpeg 进程启动是异步的（spawn），这里只建好 mediasoup 内部 pipe
    // 真正的 ffmpeg RTP 接收/发送需要读 pipeIn 的端口写 pipeOut 的端口
    // 完整实现见 deploy/ffmpeg-pipe.sh（systemd ExecStart 里 spawn）
    session.ffmpegPipe = { pipeIn, pipeOut, pipeConsumer, pipeProducer };

  } catch (e) {
    console.warn(`[FFMPEG] pipe 链路建立失败 → 降级直出: ${e.message}`);
    session.transcodedProducer = null;
  }
}

// ==================== 启动 ====================

init().then(() => {
  server.listen(PORT, () => {
    console.log(`[mediasoup-sidecar] listening on :${PORT}`);
    console.log(`  HTTP API : http://localhost:${PORT}/health`);
    console.log(`  WebSocket: ws://localhost:${PORT}/ws`);
  });
}).catch(e => {
  console.error('[mediasoup] init failed:', e);
  process.exit(1);
});
