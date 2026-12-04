#!/usr/bin/env bash
# ============================================================
# HomeBell 后端运行依赖安装脚本
#   - JDK 17+（运行后端 JAR）
#   - adb（Android platform-tools，用于远程控制 TV）
#   - curl（homebell.sh 端口健康检查使用）
#
# 支持: macOS(Homebrew) / Debian·Ubuntu(apt) / Fedora·RHEL(dnf/yum) / Arch(pacman)
# 用法: ./install-deps.sh
# ============================================================
set -euo pipefail

info() { printf '\033[1;34m[INFO]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[WARN]\033[0m %s\n' "$*"; }
err()  { printf '\033[1;31m[ERR]\033[0m  %s\n' "$*"; }

java_major() {
    command -v java >/dev/null 2>&1 || return 1
    local v major
    v="$(java -version 2>&1 | head -n1)"
    major="$(printf '%s' "$v" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
    [ -n "$major" ] || return 1
    echo "$major"
}

has_java17() {
    local m
    m="$(java_major || true)"
    [ -n "$m" ] && [ "$m" -ge 17 ] 2>/dev/null
}

has_adb()  { command -v adb  >/dev/null 2>&1; }
has_curl() { command -v curl >/dev/null 2>&1; }

install_macos() {
    if ! command -v brew >/dev/null 2>&1; then
        err "未检测到 Homebrew，请先安装："
        echo '  /bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"'
        exit 1
    fi

    if has_java17; then
        info "已安装 JDK 17+，跳过"
    else
        info "安装 OpenJDK 17 ..."
        brew install openjdk@17
    fi

    if has_adb; then
        info "已安装 adb，跳过"
    else
        info "安装 Android platform-tools (adb) ..."
        brew install android-platform-tools
    fi

    if has_curl; then
        info "已安装 curl，跳过"
    else
        info "安装 curl ..."
        brew install curl
    fi

    # openjdk@17 是 keg-only，未 link 时需手动配置 PATH
    if ! command -v java >/dev/null 2>&1; then
        local prefix
        prefix="$(brew --prefix openjdk@17 2>/dev/null || true)"
        if [ -n "$prefix" ] && [ -d "$prefix/bin" ]; then
            warn "java 不在 PATH 中，请把以下内容加入 ~/.zshrc 或 ~/.bash_profile："
            echo "  export JAVA_HOME=\"$prefix\""
            echo "  export PATH=\"\$JAVA_HOME/bin:\$PATH\""
        fi
    fi
}

install_linux() {
    local SUDO=""
    [ "$(id -u)" -ne 0 ] && SUDO="sudo"

    if command -v apt-get >/dev/null 2>&1; then
        $SUDO apt-get update -y
        if ! has_java17; then
            info "安装 OpenJDK 17 ..."
            if apt-cache show openjdk-17-jdk-headless >/dev/null 2>&1; then
                $SUDO apt-get install -y openjdk-17-jdk-headless
            else
                $SUDO apt-get install -y openjdk-17-jdk
            fi
        else
            info "已安装 JDK 17+，跳过"
        fi

        if ! has_adb; then
            info "安装 adb ..."
            local p
            for p in adb android-tools-adb; do
                if apt-cache show "$p" >/dev/null 2>&1; then
                    $SUDO apt-get install -y "$p"
                    break
                fi
            done
        else
            info "已安装 adb，跳过"
        fi

        has_curl || $SUDO apt-get install -y curl

    elif command -v dnf >/dev/null 2>&1; then
        has_java17 || $SUDO dnf install -y java-17-openjdk-headless
        has_adb    || $SUDO dnf install -y android-tools
        has_curl   || $SUDO dnf install -y curl

    elif command -v yum >/dev/null 2>&1; then
        has_java17 || $SUDO yum install -y java-17-openjdk-headless
        has_adb    || $SUDO yum install -y android-tools
        has_curl   || $SUDO yum install -y curl

    elif command -v pacman >/dev/null 2>&1; then
        has_java17 || $SUDO pacman -Sy --noconfirm jdk17-openjdk
        has_adb    || $SUDO pacman -Sy --noconfirm android-tools
        has_curl   || $SUDO pacman -Sy --noconfirm curl

    else
        err "未识别的包管理器，请手动安装 JDK 17+、adb、curl"
        exit 1
    fi
}

case "$(uname -s)" in
    Darwin) install_macos ;;
    Linux)  install_linux ;;
    *)
        err "仅支持 macOS / Linux"
        exit 1
        ;;
esac

echo
info "版本检查："
if has_java17; then
    java -version 2>&1 | head -n1
else
    warn "java 不可用或版本低于 17（请按提示配置 JAVA_HOME/PATH）"
fi
if has_adb; then
    adb version | head -n1
else
    warn "adb 不在 PATH 中"
fi
has_curl && curl --version | head -n1

echo
info "安装完成。后续步骤："
echo "  1) 连接电视无线调试: adb connect <TV_IP>:5555"
echo "  2) 启动后端:        cd \"$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)\" && ./homebell.sh start"
echo "  3) 查看状态:        ./homebell.sh status"
