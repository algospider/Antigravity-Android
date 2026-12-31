#!/bin/sh
# Botix Universal Module & Script Runner
# Runs single files or project/module directories inside Ubuntu PRoot / Host shell,
# installing lightweight runtimes on demand when running inside Ubuntu PRoot.

set -e
target="${1:-}"
shift || true

if [ -z "$target" ]; then
    echo "Usage: universal_runner <file-or-project-dir> [args...]"
    exit 1
fi

if [ -f "$LOCAL/bin/utils" ]; then
    # shellcheck disable=SC1090
    source "$LOCAL/bin/utils"
fi

apt_install_safe() {
    if ! command -v apt-get >/dev/null 2>&1; then
        echo "Missing runtime and apt-get is unavailable outside Ubuntu PRoot." >&2
        return 1
    fi
    echo "Installing runtime packages: $* ..."
    apt-get update -y && DEBIAN_FRONTEND=noninteractive apt-get install -y "$@"
}

if [ -d "$target" ]; then
    cd "$target"
    if [ -x "./gradlew" ]; then
        ./gradlew "$@"
        exit $?
    elif [ -f "./gradlew" ]; then
        sh ./gradlew "$@"
        exit $?
    elif [ -f "package.json" ]; then
        command -v npm >/dev/null 2>&1 || apt_install_safe nodejs npm curl
        npm "$@"
        exit $?
    elif [ -f "Cargo.toml" ]; then
        command -v cargo >/dev/null 2>&1 || {
            apt_install_safe curl build-essential
            curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y
            . "$HOME/.cargo/env"
        }
        cargo "$@"
        exit $?
    elif [ -f "go.mod" ]; then
        command -v go >/dev/null 2>&1 || apt_install_safe golang-go
        go "$@"
        exit $?
    elif [ -f "pyproject.toml" ] || [ -f "requirements.txt" ]; then
        command -v python3 >/dev/null 2>&1 || apt_install_safe python3 python3-pip python3-venv
        if [ $# -gt 0 ]; then
            python3 "$@"
        elif [ -f "manage.py" ]; then
            python3 manage.py runserver 0.0.0.0:8000
        elif [ -f "app.py" ]; then
            python3 app.py
        elif [ -f "main.py" ]; then
            python3 main.py
        else
            python3 -m pytest
        fi
        exit $?
    elif [ -f "Makefile" ]; then
        command -v make >/dev/null 2>&1 || apt_install_safe build-essential
        make "$@"
        exit $?
    fi
fi

if [ ! -f "$target" ]; then
    echo "Error: Target not found -> $target" >&2
    exit 1
fi

case "$target" in
  *.py)
    command -v python3 >/dev/null 2>&1 || apt_install_safe python3 python3-pip python3-venv
    python3 "$target" "$@"
    ;;
  *.js|*.mjs|*.cjs)
    command -v node >/dev/null 2>&1 || apt_install_safe nodejs npm curl
    node "$target" "$@"
    ;;
  *.ts|*.tsx)
    command -v node >/dev/null 2>&1 || apt_install_safe nodejs npm curl
    if command -v tsx >/dev/null 2>&1; then
        tsx "$target" "$@"
    elif command -v npx >/dev/null 2>&1; then
        npx --yes tsx "$target" "$@"
    else
        npm install -g typescript
        tmp_ts="/tmp/antigravity-ts-$$"
        mkdir -p "$tmp_ts"
        tsc "$target" --outDir "$tmp_ts"
        node "$tmp_ts/$(basename "${target%.*}").js" "$@"
        rm -rf "$tmp_ts"
    fi
    ;;
  *.java)
    command -v java >/dev/null 2>&1 || apt_install_safe default-jdk
    java "$target" "$@"
    ;;
  *.kt|*.kts)
    command -v java >/dev/null 2>&1 || apt_install_safe default-jdk
    if ! command -v kotlinc >/dev/null 2>&1; then
        apt_install_safe unzip curl
        kt_url=$(curl -s https://api.github.com/repos/JetBrains/kotlin/releases/latest \
            | grep "browser_download_url" | grep "kotlin-compiler-.*zip" | grep -v ".sha256" | head -n1 | cut -d '"' -f 4)
        curl -fSL -o /tmp/kotlin.zip "$kt_url"
        mkdir -p /opt && unzip -qo /tmp/kotlin.zip -d /opt
        ln -sf /opt/kotlinc/bin/kotlinc /usr/local/bin/kotlinc
        ln -sf /opt/kotlinc/bin/kotlin /usr/local/bin/kotlin
        rm -f /tmp/kotlin.zip
    fi
    tmp_jar="/tmp/antigravity-kt-$$.jar"
    kotlinc "$target" -include-runtime -d "$tmp_jar" && java -jar "$tmp_jar" "$@"
    rm -f "$tmp_jar"
    ;;
  *.rs)
    if ! command -v rustc >/dev/null 2>&1; then
        apt_install_safe curl build-essential
        curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y
        . "$HOME/.cargo/env"
    fi
    tmp_bin="/tmp/antigravity-rs-$$.out"
    rustc "$target" -o "$tmp_bin" && "$tmp_bin" "$@"
    rm -f "$tmp_bin"
    ;;
  *.go)
    command -v go >/dev/null 2>&1 || apt_install_safe golang-go
    go run "$target" "$@"
    ;;
  *.c)
    command -v gcc >/dev/null 2>&1 || apt_install_safe build-essential
    tmp_bin="/tmp/antigravity-c-$$.out"
    gcc "$target" -O2 -o "$tmp_bin" && "$tmp_bin" "$@"
    rm -f "$tmp_bin"
    ;;
  *.cpp|*.cc|*.cxx)
    command -v g++ >/dev/null 2>&1 || apt_install_safe build-essential
    tmp_bin="/tmp/antigravity-cpp-$$.out"
    g++ "$target" -std=c++20 -O2 -o "$tmp_bin" && "$tmp_bin" "$@"
    rm -f "$tmp_bin"
    ;;
  *.sh|*.bash)
    bash "$target" "$@"
    ;;
  *.rb)
    command -v ruby >/dev/null 2>&1 || apt_install_safe ruby-full
    ruby "$target" "$@"
    ;;
  *.php)
    command -v php >/dev/null 2>&1 || apt_install_safe php-cli
    php "$target" "$@"
    ;;
  *.dart)
    if ! command -v dart >/dev/null 2>&1; then
        apt_install_safe dart || {
            echo "Install Dart SDK in Ubuntu PRoot or run flutter/dart project." >&2
            exit 1
        }
    fi
    dart run "$target" "$@"
    ;;
  *)
    chmod +x "$target" 2>/dev/null || true
    if [ -x "$target" ]; then
        "$target" "$@"
    else
        sh "$target" "$@"
    fi
    ;;
esac
