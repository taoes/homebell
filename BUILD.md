# HomeBell 构建与部署指南

按顺序做完，就能在家里跑通"手机呼叫电视"的整套方案。原理和组件说明见 [README](README.md)。

## 0. 准备清单

**硬件**

- 一台 Android 手机（发起呼叫）。
- 一台 Android 电视或电视盒子（接收画面）。本项目在小米电视 S65 上验证。
- 一台常开的电脑、NAS 或树莓派，用来跑后端和 Redis，需要和电视在同一个局域网。
- 可选：USB 摄像头。电视自带摄像头或只做语音时可以不加。

**软件**

- JDK 17 或更高版本（跑后端）。
- Redis 6+（记录设备在线状态）。
- Android SDK（只在自己编译 APK 时需要，装 Android Studio 最省事）。
- adb（安装 APK、查询和唤醒电视）。
- 可选：Docker + Docker Compose（用容器方式跑后端、Redis、coturn）。
- 可选：coturn（手机和电视不在同一局域网时，用来中继音视频）。

> 关键前提：后端所在机器必须能通过 ADB 访问电视，所以先让它们处在同一局域网。

## 1. 安装依赖

后端目录里提供了一个安装脚本，支持 macOS、Debian/Ubuntu、Fedora、Arch：

- 进入 `backend` 目录执行 `./install-deps.sh`。
- 脚本会检查并安装 JDK 17+、adb、curl，安装完会打印版本。
- Redis 不在脚本里，需要单独安装，或直接用 Docker 启动。

如果只想手动安装：Java 17、Maven（仅编译时需要）、Redis、Android platform-tools（adb）。装完用 `java -version`、`adb version`、`redis-cli ping` 确认。

## 2. 让电视可以被找到

1. 电视上打开"开发者选项"：设置 → 关于 → 连续点击版本号。
2. 在开发者选项里打开 USB 调试 / 网络调试。
3. 在路由器里给电视绑定固定 IP。ADB 唤醒依赖这个固定地址，不绑定的话重启后 IP 变了就会失效。
4. 在电脑上执行 `adb connect <电视IP>:5555`，再用 `adb devices` 确认状态是 device。
5. 记下电视 IP，后面配置后端和 App 都要用。

## 3. 准备 Redis

两种方式任选：

- **本机安装**：macOS 用 `brew install redis`，Ubuntu 用 `apt install redis-server`，启动后默认监听 6379。
- **Docker**：启动一个 `redis:7-alpine` 容器，把 6379 端口映射出来即可。

不需要建库建表。后端会把"设备在线"写进 Redis，并设置 120 秒过期，离线设备会自动消失。

## 4. 启动后端

**先打包**：在 `backend` 目录执行 `mvn -DskipTests package`，或者直接运行根目录的 `./build-backend.sh`。产物是 `target/homebell-backend-0.1.0-SNAPSHOT.jar`。

**再配置**：全部通过环境变量，不需要改代码。

| 变量 | 是否必填 | 说明 |
|---|---|---|
| `HOMBELL_API_TOKEN` | 建议 | 接口 Token。不填则启动时自动生成，可在日志里查看 |
| `HOMBELL_TV_ADB_SERIAL` | 建议 | 电视 ADB 地址，如 `<电视IP>:5555` |
| `HOMBELL_REVIVE_TV_IP` | 建议 | 电视固定 IP，用于离线唤醒 |
| `HOMBELL_TURN_PASSWORD` | 可选 | coturn 凭据，没有 coturn 可忽略 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | 可选 | 默认本机 6379 |
| `PORT` | 可选 | 后端端口，默认 8080 |

**最后启动**：在 `backend` 目录执行 `./homebell.sh start`。另外支持 `status`、`stop`、`restart`。

**拿 Token**：如果没有设置 `HOMBELL_API_TOKEN`，启动日志里会打印一行自动生成的 Token。用 `grep "\[AUTH\]" backend/logs/homebell.log` 查看，把它抄下来，手机和电视都要填同一个值。

**验证**：确认机器防火墙放行 8080，然后在同一局域网访问后端的 `/api/tv/state`（记得带 Token）。能看到电视状态就说明后端、Redis、ADB 都通了。

## 5. 编译并安装 App

如果已经有现成 APK，直接跳到安装。

**自己编译**：安装 Android Studio 或 Android SDK 后，在 `client` 目录执行 `./gradlew :mobile:assembleDebug :tv:assembleDebug`，或者用根目录的 `./build-client.sh`。

产物位置：

- 手机：`client/mobile/build/outputs/apk/debug/mobile-debug.apk`
- 电视：`client/tv/build/outputs/apk/debug/tv-debug.apk`

**安装**：手机用 `adb install -r` 安装；电视可以同样用 adb 安装，也可以把 APK 拷到 U 盘，在电视文件管理器里安装（需要允许"未知来源"）。

## 6. 在 App 里配置

**手机端**

- 打开设置，填写信令地址：`ws://<后端IP>:8080/ws`。如果后端走了 HTTPS 反向代理，就填 `wss://<域名>/ws`。
- 填写接口 Token，与后端保持一致。
- 点"测试连接"，看到成功和延迟即可。
- 授予摄像头、麦克风权限。

**电视端**

- 同样填写信令地址和 Token。
- 授予摄像头权限；使用 USB 摄像头时按电视提示授权。
- 保持 App 运行。部分电视需要允许"自启动"和"后台运行"。

## 7. 打通第一次通话

1. 电视上打开 HomeBell，确认界面显示在线。
2. 手机首页确认电视在线；如果显示离线，先点"打开电视"，后端会通过 ADB 亮屏并启动电视 App。
3. 手机上点"呼叫电视"。
4. 电视自动进入通话界面，不需要遥控器确认。
5. 手机应看到电视摄像头的画面，电视应看到手机画面。
6. 依次测试挂断、切换前后摄像头、手机旋转后电视画面同步横竖屏。

## 8. 长期稳定运行

- **电视端**：允许自启动和后台运行；在系统设置里关闭对该应用的省电限制。
- **后端唤醒**：配置 `HOMBELL_REVIVE_TV_IP` 后，后端每 5 分钟检查心跳；电视心跳停了就尝试 ADB 广播唤醒。
- **兜底重连**：电视端 WorkManager 每 15 分钟检查一次连接，断了就重启信令服务。
- **接受边界**：电视深度休眠时 ADB 也可能不可达，这时只能手动打开 App。系统的目标是自动恢复，不是永久在线。

## 9. 手机不在家时（可选）

如果要在外网呼叫电视，需要额外准备：

- 一个域名或公网 IP，以及端口映射或内网穿透。
- 为信令服务加上 TLS（`wss://`），避免 Token 明文传输。
- 部署 coturn，并放行 3478 端口和配置的中继端口段。
- 把两端 App 设置里的地址改成 `wss://<域名>/ws`。

建议先把同一局域网的链路跑稳，再考虑公网场景。

## 10. 用 Docker 一键部署（可选）

根目录的 `run-compose.sh` 会启动后端、Redis、coturn（以及可选的 mediasoup sidecar）。

需要提前准备好三个必填变量：电视 IP、coturn 密码、接口 Token；用 `TV_IP`、`TURN_PASSWORD`、`API_TOKEN` 传入即可。脚本和 compose 文件在变量缺失时会直接报错提示。

如果不需要媒体转码，可以忽略 mediasoup；当前默认就是手机与电视 P2P 直连。

## 11. 常见问题

- **电视显示离线**：确认电视 App 在运行、后端地址和端口正确、Token 一致；在后端日志里看 `[WS]` 和 `[HEARTBEAT]` 记录。
- **接口返回 401**：两端 Token 与后端不一致。重新从启动日志里获取，或统一设置 `HOMBELL_API_TOKEN`。
- **WebSocket 连不上**：检查地址、端口和防火墙；`ws://` 对应 HTTP，`wss://` 对应 HTTPS。
- **通话黑屏**：先确认手机和电视在同一 Wi-Fi；再检查 coturn 是否可达；必要时关闭局域网优先，强制走中继。
- **ADB 唤醒无效**：手动执行 `adb connect <电视IP>:5555`，再发送 `com.homebell.REVIVE_SIGNAL` 广播验证；电视休眠或 IP 变化都会导致失败。
- **电视桌面图标不更新**：桌面会缓存 banner，重启电视或清除桌面缓存即可。

## 12. 升级、停止与卸载

- **停止后端**：在 `backend` 目录执行 `./homebell.sh stop`。
- **升级**：重新打包后端并重启；重新编译或替换两个 APK。
- **数据**：Redis 里只有在线状态，清空不影响任何业务数据。
- **卸载**：分别在两端卸载 App；删除后端目录即可，没有残留数据库。
