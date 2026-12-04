# HomeBell — 家庭可视门铃 / 一对一视频通话系统

HomeBell 是一套面向家庭场景的一对一视频通话系统：手机端发起呼叫，Android TV 端自动接听并全屏显示门口画面，可用作可视门铃或远程看家。项目由三部分组成：Android 手机 App、Android TV App（小米电视 S65 实测，支持 USB UVC 摄像头）和 Spring Boot 信令后端。通话基于 WebRTC，默认局域网 P2P 直连、coturn 中继兜底，后端不转发媒体，因此一台低配机器即可部署。后端负责设备在线状态、呼叫信令、固定 Token 鉴权，以及通过 ADB 查询/唤醒电视；TV 端常驻信令服务，20 秒心跳、60 秒判离线，支持开机自启、ADB 广播复活与 WorkManager 兜底。系统没有账号体系和数据库，Redis 只保存设备心跳 TTL，整体轻量、可自托管。

---

## 功能特性

| 端 | 能力 |
|---|---|
| **手机 App** | 呼叫 TV、挂断；通话中切换前后摄像头；本地/远端画面全屏与小窗切换；通话画面跟随手机物理方向（横屏/竖屏）；首页展示 TV 在线、ADB 可达、前台、亮屏状态，支持手动刷新与一键唤起 TV |
| **TV App** | 来电免确认自动接通；远端画面全屏 + 本地小窗悬浮 + 挂断按钮；挂断后退出整个应用；USB UVC 摄像头预览；无摄像头时降级为占位/语音 |
| **后端** | WebSocket 信令 + 心跳；Redis 设备在线状态（TTL 自动过期）；固定 Token 接口鉴权；ADB 查询/亮屏拉起 TV；心跳超时后 ADB 广播兜底复活 |

---

## 架构总览

```
┌────────────┐   WebSocket /ws :8080   ┌─────────────────────┐   TTL 120s   ┌──────────┐
│ Android    │ ◄─────────────────────► │ HomeBell Backend    │ ◄──────────► │ Redis 7  │
│ Phone      │  REGISTER / HEARTBEAT   │ Spring Boot (Java)  │              │          │
│ ("phone")  │  CALL / RING / SDP /ICE │                     │              └──────────┘
└─────┬──────┘  ACCEPT / HANGUP       └──────────┬──────────┘
      │                                          │ ADB（心跳停了才用）
      │ WebRTC P2P（局域网优先，coturn 兜底）      │ am broadcast / am start
      ▼                                          ▼
┌────────────┐   STUN/TURN :3478       ┌──────────────────────┐
│ Android TV │ ◄─────────────────────► │ Coturn（可选）        │
│ ("tv")     │                         │ docker / 独立部署     │
└────────────┘                         └──────────────────────┘
```

核心设计：

- **媒体走 P2P，后端只做信令** —— 服务器不承担媒体带宽，家庭宽带即可跑。
- **双人固定拓扑**（`phone` + `tv`）—— 无账号、无房间、无数据库。
- **优雅恢复而非永久在线** —— TV 被系统杀掉或深度休眠时，依赖 ADB 广播 / WorkManager 尽力救回。
- **配置分级** —— 编译期默认值在 `FeatureFlags`，运行期可改项在 App 内设置（`AppSettings`）。

---

## 目录结构

```
client/
├── core/      # 共享模块：信令客户端、WebRTC 引擎、通话状态机、配置
├── mobile/    # 手机 App
└── tv/        # Android TV App（Leanback）
backend/       # Spring Boot 信令服务 + 部署脚本（homebell.sh / install-deps.sh）
mediasoup/     # 可选 SFU sidecar（当前默认 p2p，未启用）
```

---

## 环境依赖

| 依赖 | 版本 | 用途 |
|---|---|---|
| JDK | 17+ | 后端编译与运行 |
| Maven | 3.9+ | 后端打包 |
| Redis | 6+ | 设备心跳与在线状态 |
| Android SDK | API 35 / Build Tools 36 | 编译客户端 |
| adb | 最新 platform-tools | 安装 APK、TV 查询/唤醒 |
| Docker Compose | 可选 | 一键启动后端 + Redis + coturn |

TV 需要固定局域网 IP，并开启开发者选项 → USB 调试（默认端口 5555）。

---

## 快速开始

### 1. 启动后端（本地 JAR，推荐）

```bash
cd backend

# 首次：安装 JDK17+ / adb / curl（macOS、Debian/Ubuntu、Fedora、Arch）
./install-deps.sh

# 打包
mvn -DskipTests package

# 启动（默认端口 8080，Redis localhost:6379）
./homebell.sh start

# 查看状态 / 停止 / 重启
./homebell.sh status
./homebell.sh stop
./homebell.sh restart
```

`homebell.sh` 支持的环境变量：

| 变量 | 默认值 | 说明 |
|---|---|---|
| `PORT` | 8080 | 服务端口 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | localhost / 6379 / 空 | Redis 连接 |
| `HOMBELL_API_TOKEN` | 空 | 接口鉴权 Token；留空时启动自动生成 UUID 并打印到日志 |
| `HOMBELL_TV_ADB_SERIAL` | 空 | 电视 ADB 地址，如 `192.0.2.10:5555` |
| `HOMBELL_REVIVE_TV_IP` | 空 | 电视固定局域网 IP（ADB 复活用） |
| `HOMBELL_TURN_PASSWORD` | 空 | coturn 凭据 |
| `JAVA_OPTS` | 空 | 如 `-Xms256m -Xmx512m` |
| `APP_ARGS` | 空 | 额外 Spring 参数 |
| `JAR` / `PID_FILE` / `LOG_FILE` | target 下默认 | 自定义路径 |

示例：

```bash
HOMBELL_API_TOKEN="你的Token" \
HOMBELL_TV_ADB_SERIAL="192.0.2.10:5555" \
HOMBELL_REVIVE_TV_IP="192.0.2.10" \
HOMBELL_TURN_PASSWORD="你的TURN密码" \
./homebell.sh start
```

Docker 方式（含 Redis + coturn，以下变量必填）：

```bash
TV_IP=192.0.2.10 TURN_PASSWORD="你的TURN密码" API_TOKEN="你的Token" ./run-compose.sh
docker compose -f backend/docker-compose.yml ps
```

### 2. 编译客户端

```bash
./build-client.sh
# 或手动
cd client
./gradlew :mobile:assembleDebug :tv:assembleDebug
```

产物：

```
client/mobile/build/outputs/apk/debug/mobile-debug.apk
client/tv/build/outputs/apk/debug/tv-debug.apk
```

### 3. 安装与使用

```bash
adb connect <TV_IP>:5555
adb install -r client/tv/build/outputs/apk/debug/tv-debug.apk
adb install -r client/mobile/build/outputs/apk/debug/mobile-debug.apk
```

使用流程：

1. TV 端打开 HomeBell，信令服务常驻，保持其屏幕状态可唤醒。
2. 手机首页查看 TV 状态；不在线时先“打开电视”，在线后发起呼叫。
3. TV 收到 RING 后**免确认**直接进入通话界面。
4. 通话中可切换前后摄像头；手机旋转时 TV 画面同步横屏/竖屏。
5. 任意一侧挂断：手机返回首页；TV 结束通话并退出应用。

---

## 构建

### 环境要求

| 组件 | 要求 |
|---|---|
| JDK | 17+ |
| Maven | 3.9+ |
| Android SDK | API 35 + Build Tools 36 |
| Gradle | 使用仓库自带 wrapper（`./gradlew`），无需单独安装 |

### 后端

```bash
cd backend

# Maven 打包（跳过测试）
mvn clean package -DskipTests

# 产物
# target/homebell-backend-0.1.0-SNAPSHOT.jar
```

也可以使用根目录脚本：

```bash
./build-backend.sh              # 仅 Maven 打包
DOCKER=1 ./build-backend.sh     # Maven 打包 + 构建 Docker 镜像
```

### 客户端

```bash
cd client

# 同时构建手机端与 TV 端
./gradlew :mobile:assembleDebug :tv:assembleDebug

# 或使用根目录脚本
./build-client.sh
```

产物：

```
client/mobile/build/outputs/apk/debug/mobile-debug.apk   # 手机
client/tv/build/outputs/apk/debug/tv-debug.apk           # 电视
```

### 构建说明

- 信令地址、接口 Token 等默认值位于 `client/core/.../config/FeatureFlags.kt`，也可在 App 设置页运行期修改。
- 仓库未包含签名文件；如需 Release 包，请在 `client/*/build.gradle.kts` 中自行配置 `signingConfigs`。
- 首次构建会下载 Gradle 与 Android 依赖，耗时较长。

---

## 配置说明

### 客户端网络预设

位置：`client/core/src/main/java/com/homebell/core/config/AppSettings.kt`（App 设置页可直接选择或手填）。

| 环境 | 信令地址（示例，请替换） |
|---|---|
| 生产 | `wss://<你的域名>/ws` |
| 测试 | `ws://192.0.2.10:8080/ws` |
| 开发 | `ws://192.0.2.11:8080/ws` |

默认值在 `FeatureFlags.SIGNALING_SERVER_URL`，运行期修改会写入 SharedPreferences 并立即生效。

### 接口鉴权（固定 Token）

所有 `/api/**` 请求需携带：

```
X-Auth-Token: <token>
# 或 Authorization: Bearer <token>
```

Token 在服务启动时确定，永不过期，规则如下：

1. 环境变量 `HOMBELL_API_TOKEN` 有值 → 使用该值；
2. 未配置 → 启动时自动生成一个 UUID，并打印到日志。

```bash
# 方式一：启动时指定（推荐，重启后保持不变）
HOMBELL_API_TOKEN="你的Token" ./homebell.sh start

# 方式二：不指定，从启动日志中获取自动生成的 Token
grep "\[AUTH\]" backend/logs/homebell.log | tail -1
# [AUTH] 未配置 HOMBELL_API_TOKEN，已自动生成接口 Token: 3f2c...
```

⚠️ 自动生成的 Token 仅对本次启动有效，重启后会变化；如需固定值请使用环境变量。

手机端在“设置 → 接口 Token”填写相同值（可理解为密码）。

### 关键配置项

`FeatureFlags.kt`：

| 开关 | 默认值 | 说明 |
|---|---|---|
| `SIGNALING_SERVER_URL` | `ws://192.0.2.10:8080/ws`（占位） | 信令地址 |
| `API_TOKEN` | 空 | 接口鉴权 Token（需与后端一致） |
| `MEDIA_BRIDGE_ENABLED` / `MEDIA_BRIDGE_MODE` | true / `sfu-half` | 媒体桥；sidecar 不可用时自动降级 P2P |
| `HEARTBEAT_INTERVAL_MS` | 20000 | 心跳间隔 |
| `LAN_PREFERRED` | true | ICE 候选局域网优先 |

`backend/src/main/resources/application.yml`：

| 属性 | 默认值 | 说明 |
|---|---|---|
| `spring.data.redis.host` | localhost | Redis 地址 |
| `homebell.security.api-token` | `${HOMBELL_API_TOKEN}`（空） | 接口 Token |
| `homebell.tv.adb-serial` | `${HOMBELL_TV_ADB_SERIAL}`（空） | 后端执行 ADB 的目标电视 |
| `homebell.revive.enabled` | true | ADB 复活总开关 |
| `homebell.revive.tv-ip` | `${HOMBELL_REVIVE_TV_IP}`（空） | TV 固定 IP |
| `homebell.revive.schedule.cron` | `0 */5 * * * *` | 复活任务节奏 |
| `homebell.media-bridge.mode` | `p2p` | 当前生效的媒体模式 |

---

## HTTP 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/coturn` | 下发 STUN/TURN 与媒体桥配置 |
| GET | `/api/tv/state` | 返回 `online / adbOk / foreground / resumed` |
| POST | `/api/tv/open` | 通过 ADB 亮屏并拉起 TV 主界面 |

示例：

```bash
TOKEN="你的Token"
curl -H "X-Auth-Token: $TOKEN" http://127.0.0.1:8080/api/tv/state
curl -X POST -H "X-Auth-Token: $TOKEN" http://127.0.0.1:8080/api/tv/open
```

---

## 信令协议

核心 10 种（P2P 路径）：

| 类型 | 方向 | 用途 |
|---|---|---|
| REGISTER | client → server | 设备注册（含 localIp/publicIp） |
| HEARTBEAT | client → server | 每 20s，续 Redis TTL |
| CALL | phone → server → tv | 发起呼叫 |
| RING | server → tv | TV 进入来电/接通流程 |
| ACCEPT / REJECT | tv → server → phone | 接受 / 拒绝 |
| SDP_OFFER / SDP_ANSWER | phone ↔ tv | P2P 媒体协商 |
| ICE_CANDIDATE | 双向 | 候选交换 |
| HANGUP | 双向 | 结束通话 |

可选 SFU 4 种（`media-bridge.mode != p2p` 时使用）：`MEDIA_TRANSPORT_CONFIG`、`MEDIA_PRODUCER_READY`、`MEDIA_CONSUMER_READY`、`MEDIA_BRIDGE_ERROR`。

---

## TV 保活策略

```
开机 → BootReceiver（尽力而为，OEM 可能拦截）→ SignalingService
        • WebSocket + 20s 心跳 + 指数退避重连
        • 空闲不启前台服务；振铃/通话才 startForeground + WakeLock
心跳中断 60s → 后端 ReviveService（每 5min 扫描，同设备 30min 冷却）
        → adb connect + am broadcast com.homebell.REVIVE_SIGNAL
TV 收到广播 → 只恢复 WebSocket，不拉起界面、不抢 WakeLock
备用：WorkManagerGuardian 每 15min 检查连接并按需重启
```

| 场景 | 结果 |
|---|---|
| 深度休眠 / Doze | ADB 可能不可达 → 接受，用户手动打开 |
| OEM 激进杀进程 | 依赖 ADB + WorkManager 最终恢复 |
| TV 重启 | BootReceiver 可能被拦截 → 用户手动打开 |

原则：**没有永久在线，只做优雅恢复。**

---

## 常见问题

**电视一直显示离线？**

```bash
adb connect <TV_IP>:5555
./homebell.sh status
grep -E "\[WS\]|\[HEARTBEAT\]" backend/logs/homebell.log | tail -20
```

**接口返回 401？** 检查请求头 `X-Auth-Token` 与后端 `homebell.security.api-token`、手机端设置里的 Token 是否一致。

**WebSocket 连不上？** 核对 App 里的信令地址与后端端口；确认 8080 未被防火墙拦截；`ws://` 对应 HTTP，`wss://` 对应 HTTPS。

**通话黑屏 / ICE 失败？** 先确认两台设备在同一 Wi-Fi；`nc -zv coturn.local 3478` 检查 coturn；必要时把 `LAN_PREFERRED` 设为 `false` 优先走 TURN。

**ADB 复活不生效？** 手动验证：

```bash
adb shell am broadcast -a com.homebell.REVIVE_SIGNAL
adb logcat -s ReviveReceiver SignalingClient
```

**TV 桌面图标仍是旧图？** 小米桌面会缓存 banner，重启电视或清除桌面缓存即可刷新。

---

## 已知限制

- 仅支持一对设备（`phone` ↔ `tv`），无多房间与账号体系。
- TV 深度休眠时无法保证呼入可达。
- 后端 ADB 相关能力要求其运行在能访问电视的同一局域网内。
- mediasoup SFU 半中继尚未启用，当前固定为 P2P 直连。

---

## 许可证

MIT — 极简、家用、自托管，不保证稳定。
