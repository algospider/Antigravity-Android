# shellcheck disable=SC2034
force_color_prompt=yes
shopt -s checkwinsize histappend globstar autocd 2>/dev/null || shopt -s checkwinsize

if [ "${PROOT_RS_SECCOMP:-true}" = "true" ] && [ -n "${PROOT_RS_BIN:-}" ]; then
    unset PROOT_NO_SECCOMP
    export UV_THREADPOOL_SIZE="${UV_THREADPOOL_SIZE:-4}"
else
    export PROOT_NO_SECCOMP=1
    export UV_THREADPOOL_SIZE="${UV_THREADPOOL_SIZE:-1}"
fi
export PROOT_ASSUME_NEW_SECCOMP=1
export PROOT_F2FS_WORKAROUND=1
export PROOT_L2S_DIR="${LOCAL:-/data/local/tmp}/sandbox/.l2s"
export GLIBC_TUNABLES="${GLIBC_TUNABLES:-glibc.pthread.rseq=0}"
mkdir -p "$PROOT_L2S_DIR" 2>/dev/null || true

# Desktop-class multi-core CPU, GPU passthrough, & interactive shell defaults
_CPU_CORES=$(nproc 2>/dev/null || echo 4)
export MAKEFLAGS="${MAKEFLAGS:--j$_CPU_CORES}"
export CMAKE_BUILD_PARALLEL_LEVEL="${CMAKE_BUILD_PARALLEL_LEVEL:-$_CPU_CORES}"
export CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-$_CPU_CORES}"
export GOMAXPROCS="${GOMAXPROCS:-$_CPU_CORES}"
export OMP_NUM_THREADS="${OMP_NUM_THREADS:-$_CPU_CORES}"
export OPENBLAS_NUM_THREADS="${OPENBLAS_NUM_THREADS:-$_CPU_CORES}"
export RAYON_NUM_THREADS="${RAYON_NUM_THREADS:-$_CPU_CORES}"
export TOKIO_WORKER_THREADS="${TOKIO_WORKER_THREADS:-$_CPU_CORES}"
export UV_THREADPOOL_SIZE="${UV_THREADPOOL_SIZE:-$_CPU_CORES}"
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-4}"
export CCACHE_DIR="${CCACHE_DIR:-/home/.ccache}"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp}"
export NINJA_STATUS="${NINJA_STATUS:-[%f/%t] }"
export HISTSIZE=10000
export HISTFILESIZE=20000
export HISTCONTROL=ignoreboth:erasedups
mkdir -p "$CCACHE_DIR" 2>/dev/null || true
if [ "${ANTIGRAVITY_GPU_ENABLED:-false}" = "true" ]; then
    export MESA_LOADER_DRIVER_OVERRIDE="${MESA_LOADER_DRIVER_OVERRIDE:-zink}"
    export GALLIUM_DRIVER="${GALLIUM_DRIVER:-zink}"
    export TU_DEBUG="${TU_DEBUG:-noconform}"
fi
unset _CPU_CORES

# Full Linux, Python, Node, Go, Rust, and TLS defaults inside PRoot Ubuntu
export DEBIAN_FRONTEND=noninteractive
export APT_LISTCHANGES_FRONTEND=none
export PIP_BREAK_SYSTEM_PACKAGES=1
export PIP_PREFER_BINARY=1
export PIP_ROOT_USER_ACTION=ignore
export PIP_DISABLE_PIP_VERSION_CHECK=1
export PYTHONUNBUFFERED=1
export PYTHONIOENCODING=UTF-8
export NPM_CONFIG_PREFIX="${NPM_CONFIG_PREFIX:-/home/.npm-global}"
export CARGO_HOME="${CARGO_HOME:-/home/.cargo}"
export RUSTUP_HOME="${RUSTUP_HOME:-/home/.rustup}"
export GOPATH="${GOPATH:-/home/go}"
export TMPDIR="${TMPDIR:-/tmp}"
export SSL_CERT_DIR="/etc/ssl/certs:/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
if [ -f /etc/ssl/certs/ca-certificates.crt ]; then
    export SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt
    export REQUESTS_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt
    export CURL_CA_BUNDLE=/etc/ssl/certs/ca-certificates.crt
    export NODE_EXTRA_CA_CERTS=/etc/ssl/certs/ca-certificates.crt
fi
export PKG_CONFIG_PATH="/usr/local/lib/pkgconfig:/usr/lib/aarch64-linux-gnu/pkgconfig:/usr/lib/pkgconfig"
mkdir -p /home/.local/bin /home/.npm-global/bin /home/.cargo/bin /home/go/bin 2>/dev/null || true

# --- PATH: guest-first, Debian-standard order + user ecosystem bins ----------
# /usr/local/bin precedes /usr/bin so the dpkg/apt fixup wrappers and python/pip
# shims installed below take effect everywhere. Host Android directories are dropped.
export SHELL="bash"
_LOCAL_BIN="${LOCAL:-/data/local/tmp}/bin"
export PATH="/usr/lib/ccache:/usr/local/sbin:/usr/local/bin:/home/.local/bin:/home/.npm-global/bin:/home/.cargo/bin:/home/go/bin:/usr/local/go/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:/usr/local/games:$_LOCAL_BIN"
unset _LOCAL_BIN
export PS1="\[\e[1;32m\]\u@\h\[\e[0m\]:\[\e[1;34m\]\w\[\e[0m\] \\$ "

source "$LOCAL/bin/utils"

# --- proot link2symlink fixup helper -----------------------------------------
l2s_fixup() {
    local db=/var/lib/dpkg f b
    [ -d "$db" ] || return 0
    for f in "$db"/.l2s.*; do
        [ -L "$f" ] && [ ! -e "$f" ] && rm -f "$f" 2>/dev/null
    done
    for f in "$db"/*-old "$db"/*-new; do
        [ -L "$f" ] && [ ! -e "$f" ] && rm -f "$f" 2>/dev/null
    done
    for f in "$db"/.l2s.*.*; do
        [ -f "$f" ] || continue
        b=${f##*/}
        [ -e "$db/${b%.*}" ] || rm -f "$f" 2>/dev/null
    done
    return 0
}

# Container-wide configuration (apt/dpkg hooks, policy-rc.d, CA bundle, sudo) is prepared cleanly by GuestToolchainShims.
if [ ! -e /etc/resolv.conf ] && [ -d /etc ]; then
    printf 'nameserver 8.8.8.8\nnameserver 1.1.1.1\n' > /etc/resolv.conf 2>/dev/null || true
fi
chmod 1777 /tmp /var/tmp 2>/dev/null || true

runpkg() {
    sh -c "$*"
}

# Set timezone
CONTAINER_TIMEZONE="UTC"  # or any timezone like "Asia/Kolkata"

# Symlink /etc/localtime to the desired timezone
ln -snf "/usr/share/zoneinfo/$CONTAINER_TIMEZONE" /etc/localtime

# Write the timezone string to /etc/timezone
echo "$CONTAINER_TIMEZONE" > /etc/timezone

# Reconfigure tzdata once per rootfs — perl under proot is slow, no need to
# pay that cost on every shell start.
if [ ! -f /.cache/.tz_configured ]; then
    mkdir -p /.cache 2>/dev/null || true
    runpkg "env DEBIAN_FRONTEND=noninteractive dpkg-reconfigure -f noninteractive tzdata" >/dev/null 2>&1 || true
    touch /.cache/.tz_configured 2>/dev/null || true
fi


if [[ -f ~/.bashrc ]]; then
    # shellcheck disable=SC1090
    source ~/.bashrc
fi


if [[ $- == *i* ]]; then
    ensure_packages_once() {
        # Never block interactive login with an unexpected 40MB apt update unless triggered manually or marker absent
        local marker_file="/.cache/.packages_ensured"
        [[ -f "$marker_file" ]] && return 0
        mkdir -p /.cache /var/log /var/lock 2>/dev/null || true
        echo 'APT::Install-Recommends "false";' > /etc/apt/apt.conf.d/99norecommends
        echo 'APT::Install-Suggests "false";' >> /etc/apt/apt.conf.d/99norecommends
        echo 'APT::Sandbox::User "root";' > /etc/apt/apt.conf.d/99proot-sandbox 2>/dev/null || true
        cat > /etc/apt/apt.conf.d/99fast-android 2>/dev/null <<'FASTAPT'
Acquire::Queue-Mode "host";
Acquire::Retries "3";
Acquire::Languages "none";
Acquire::http::Pipeline-Depth "5";
DPkg::Options { "--force-unsafe-io"; "--force-confold"; };
FASTAPT
        mkdir -p /etc/dpkg/dpkg.cfg.d 2>/dev/null || true
        cat > /etc/dpkg/dpkg.cfg.d/01-fast-android 2>/dev/null <<'FASTDPKG'
force-unsafe-io
path-exclude=/usr/share/doc/*
path-exclude=/usr/share/man/*
path-exclude=/usr/share/groff/*
path-exclude=/usr/share/info/*
path-exclude=/usr/share/lintian/*
path-exclude=/usr/share/linda/*
path-exclude=/usr/share/locale/*
path-include=/usr/share/locale/en*
FASTDPKG
        l2s_fixup
        # Mark lightweight shell ready immediately; dev packages install fast via "Dev Tools" or `apt install`
        touch "$marker_file" 2>/dev/null || true
        return 0
    }
    ensure_packages_once
    unset -f ensure_packages_once
fi

if [ -x /usr/lib/command-not-found -o -x /usr/share/command-not-found/command-not-found ]; then
	function command_not_found_handle {
	        # check because c-n-f could've been removed in the meantime
                if [ -x /usr/lib/command-not-found ]; then
		   /usr/lib/command-not-found -- "$1"
                   return $?
                elif [ -x /usr/share/command-not-found/command-not-found ]; then
		   /usr/share/command-not-found/command-not-found -- "$1"
                   return $?
		else
		   printf "%s: command not found\n" "$1" >&2
		   return 127
		fi
	}
fi


alias ls='ls --color=auto'
alias grep='grep --color=auto'
alias egrep='egrep --color=auto'
alias fgrep='fgrep --color=auto'
alias pkg='apt'

if [[ -f /initrc ]]; then
    # shellcheck disable=SC1090
    source /initrc
fi

# 'groups' shim — host /system/bin/groups fails under proot on some kernels
groups() {
    /usr/bin/groups "$@" 2>/dev/null || /bin/groups "$@" 2>/dev/null || id -Gn 2>/dev/null || true
}

# shellcheck disable=SC2164
# Land in a valid guest dir silently — host absolute paths can fail under
# proot on some kernels, so fall back through guest homes.
if ! cd "$WKDIR" 2>/dev/null; then
    cd /home 2>/dev/null || cd /root 2>/dev/null || cd / 2>/dev/null || true
fi
