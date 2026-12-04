#!/usr/bin/env bash
# ============================================================
# HomeBell 后端服务管理脚本
#   用法: ./homebell.sh {start|stop|restart|status}
#
# 可覆盖的环境变量:
#   JAR        默认 target/homebell-backend-0.1.0-SNAPSHOT.jar
#   PORT       默认 8080
#   PID_FILE   默认 run/homebell.pid
#   LOG_FILE   默认 logs/homebell.log
#   JAVA_BIN   默认 java（JDK 17+）
#   JAVA_OPTS     额外 JVM 参数，如 "-Xms256m -Xmx512m"
#   APP_ARGS      额外 Spring 参数，如 "--homebell.security.api-token=xxx"
#   REDIS_HOST    Redis 地址，如 127.0.0.1（不填用 application.yml 的 localhost）
#   REDIS_PORT    Redis 端口，如 6379
#   REDIS_PASSWORD Redis 密码（无密码可不填）
# ============================================================
set -euo pipefail

BASE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAR="${JAR:-$BASE_DIR/target/homebell-backend-0.1.0-SNAPSHOT.jar}"
PID_FILE="${PID_FILE:-$BASE_DIR/run/homebell.pid}"
LOG_FILE="${LOG_FILE:-$BASE_DIR/logs/homebell.log}"
PORT="${PORT:-8080}"
JAVA_BIN="${JAVA_BIN:-java}"
JAVA_OPTS="${JAVA_OPTS:-}"
APP_ARGS="${APP_ARGS:-}"
REDIS_HOST="${REDIS_HOST:-}"
REDIS_PORT="${REDIS_PORT:-}"
REDIS_PASSWORD="${REDIS_PASSWORD:-}"

mkdir -p "$(dirname "$PID_FILE")" "$(dirname "$LOG_FILE")"

# 组装 Redis 连接参数（未设置则使用 application.yml 默认值）
redis_args() {
    local args=""
    [ -n "$REDIS_HOST" ] && args="$args --spring.data.redis.host=$REDIS_HOST"
    [ -n "$REDIS_PORT" ] && args="$args --spring.data.redis.port=$REDIS_PORT"
    [ -n "$REDIS_PASSWORD" ] && args="$args --spring.data.redis.password=$REDIS_PASSWORD"
    printf '%s' "$args"
}

current_pid() { cat "$PID_FILE" 2>/dev/null || true; }

is_running() {
    [ -f "$PID_FILE" ] || return 1
    local pid
    pid="$(current_pid)"
    [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null
}

# 访问根路径探测端口（未鉴权、响应快）；000 表示未响应
http_code() {
    local code
    code="$(curl -s -o /dev/null -m 3 -w '%{http_code}' "http://127.0.0.1:$PORT/" 2>/dev/null || true)"
    echo "${code:-000}"
}

start() {
    if is_running; then
        echo "已在运行 (PID $(current_pid), 端口 $PORT)"
        return 0
    fi

    if [ ! -f "$JAR" ]; then
        echo "未找到 JAR: $JAR"
        echo "请先打包: (cd \"$BASE_DIR\" && mvn -DskipTests package)"
        return 1
    fi

    local extra_args redis_desc=""
    extra_args="$(redis_args)"
    if [ -n "$REDIS_HOST" ] || [ -n "$REDIS_PORT" ]; then
        redis_desc=", Redis ${REDIS_HOST:-localhost}${REDIS_PORT:+:$REDIS_PORT}"
    fi
    echo "启动中: $JAR (端口 $PORT$redis_desc)"
    # shellcheck disable=SC2086
    nohup "$JAVA_BIN" $JAVA_OPTS -jar "$JAR" --server.port="$PORT" $extra_args $APP_ARGS >> "$LOG_FILE" 2>&1 &
    local pid=$!
    echo "$pid" > "$PID_FILE"

    local i code
    for i in $(seq 1 30); do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "启动失败，进程已退出。最近日志："
            tail -n 20 "$LOG_FILE" || true
            rm -f "$PID_FILE"
            return 1
        fi
        code="$(http_code)"
        if [ "$code" != "000" ]; then
            echo "启动成功 (PID $pid, 端口 $PORT, HTTP $code)"
            return 0
        fi
        sleep 1
    done

    echo "进程已启动 (PID $pid)，但端口 $PORT 暂未响应，请查看日志: $LOG_FILE"
}

stop() {
    if ! is_running; then
        echo "未在运行"
        rm -f "$PID_FILE"
        return 0
    fi

    local pid
    pid="$(current_pid)"
    echo "停止中 (PID $pid)..."
    kill "$pid" 2>/dev/null || true

    local i
    for i in $(seq 1 20); do
        if ! kill -0 "$pid" 2>/dev/null; then
            rm -f "$PID_FILE"
            echo "已停止"
            return 0
        fi
        sleep 0.5
    done

    echo "优雅停止超时，强制结束"
    kill -9 "$pid" 2>/dev/null || true
    rm -f "$PID_FILE"
    echo "已停止"
}

status() {
    if is_running; then
        local pid code
        pid="$(current_pid)"
        code="$(http_code)"
        echo "运行中: PID $pid | 端口 $PORT | HTTP $code"
        if [ -n "$REDIS_HOST" ] || [ -n "$REDIS_PORT" ]; then
            echo "Redis: ${REDIS_HOST:-localhost}${REDIS_PORT:+:$REDIS_PORT}"
        else
            echo "Redis: application.yml（默认 localhost:6379）"
        fi
        echo "JAR:  $JAR"
        echo "日志: $LOG_FILE"
    else
        echo "未运行 (端口 $PORT)"
        [ -f "$JAR" ] || echo "提示: 未找到 JAR ($JAR)，请先打包"
    fi
}

case "${1:-}" in
    start)   start ;;
    stop)    stop ;;
    restart) stop; start ;;
    status)  status ;;
    *)
        echo "用法: $0 {start|stop|restart|status}"
        echo "可覆盖环境变量: JAR, PORT, PID_FILE, LOG_FILE, JAVA_BIN, JAVA_OPTS, APP_ARGS"
        echo "               REDIS_HOST, REDIS_PORT, REDIS_PASSWORD"
        exit 1
        ;;
esac
