#!/bin/sh
# Antigravity Ubuntu PRoot launcher — prefers native Rust proot-rs (`libproot_rs.so` + `libproot_rs_loader.so`)
# for fast seccomp ptrace syscalls and W^X compliance on targetSdk 36+, with legacy C-PRoot fallback.

force_color_prompt=yes

if [ -z "${PROOT_TMP_DIR:-}" ]; then
    export PROOT_TMP_DIR="$LOCAL/proot-tmp"
fi
mkdir -p "$PROOT_TMP_DIR" 2>/dev/null || true

export GLIBC_TUNABLES="${GLIBC_TUNABLES:-glibc.pthread.rseq=0}"

SHM_BACKING="${SHM_DIR:-$LOCAL/shm}"
mkdir -p "$SHM_BACKING" 2>/dev/null || true
chmod 1777 "$SHM_BACKING" 2>/dev/null || true

GUEST_CWD="/home"
if [ -n "${WKDIR:-}" ]; then
    if [ -d "$WKDIR" ] && [ -r "$WKDIR" ]; then
        GUEST_CWD="$WKDIR"
    else
        printf '\033[33m[antigravity] Workspace "%s" is not readable (grant All Files Access or copy to App-Private POSIX) — opening /home.\033[0m\n' "$WKDIR" >&2
    fi
fi

# Resolve /sdcard symlink -> real external primary storage (/storage/emulated/0) so PRoot binds never dangle
PRIMARY_EXT=""
if [ -d /sdcard ]; then
    PRIMARY_EXT="$(realpath /sdcard 2>/dev/null || true)"
fi
if [ -z "$PRIMARY_EXT" ] && [ -d /storage/emulated/0 ]; then
    PRIMARY_EXT="/storage/emulated/0"
fi

if [ -n "${PROOT_RS_BIN:-}" ] && [ -x "${PROOT_RS_BIN}" ] && [ -n "${PROOT_LOADER:-}" ] && [ -f "${PROOT_LOADER}" ]; then
    # ---- Rust proot-rs mode (localdesktop/proot-rs CLI syntax: -r, --bind=, -w) ----
    _HOST_CORES=$(nproc 2>/dev/null || echo 8)
    if [ "${PROOT_RS_SECCOMP:-true}" = "true" ]; then
        unset PROOT_NO_SECCOMP
        export UV_THREADPOOL_SIZE="${UV_THREADPOOL_SIZE:-$_HOST_CORES}"
    else
        export PROOT_NO_SECCOMP=1
        export UV_THREADPOOL_SIZE=1
    fi
    unset _HOST_CORES
    set -- "-r" "$LOCAL/sandbox"
    for system_mnt in /system /vendor /product /system_ext /odm /apex /dev /proc /sys; do
        if [ -e "$system_mnt" ]; then
            set -- "$@" "--bind=$(realpath "$system_mnt" 2>/dev/null || printf '%s' "$system_mnt")"
        fi
    done
    if [ "${ANTIGRAVITY_GPU_ENABLED:-false}" = "true" ] && [ "${PROOT_RS_SECCOMP:-true}" = "true" ] && [ -e /dev/kgsl-3d0 ]; then
        mkdir -p "$LOCAL/sandbox/dev/dri" "$LOCAL/sandbox/sys/dev/char" 2>/dev/null || true
        set -- "$@" "--bind=/dev/kgsl-3d0:/dev/dri/renderD128"
        [ -d /dev/dma_heap ] && set -- "$@" "--bind=/dev/dma_heap"
        if [ -n "${ANTIGRAVITY_GPU_CHIP:-}" ]; then
            export PROOT_GPU_CHIP="$ANTIGRAVITY_GPU_CHIP"
        fi
    fi
    if [ "${HAS_STORAGE_ACCESS:-false}" = "true" ] && [ -n "$PRIMARY_EXT" ] && [ -r "$PRIMARY_EXT" ]; then
        set -- "$@" "--bind=${PRIMARY_EXT}:/sdcard"
        set -- "$@" "--bind=${PRIMARY_EXT}:/mnt/sdcard"
        set -- "$@" "--bind=${PRIMARY_EXT}:${PRIMARY_EXT}"
        if [ "$PRIMARY_EXT" != "/storage/self/primary" ]; then
            set -- "$@" "--bind=${PRIMARY_EXT}:/storage/self/primary"
        fi
        set -- "$@" "--bind=${PRIMARY_EXT}:/android"
        set -- "$@" "--bind=${PRIMARY_EXT}:/home/Android"
        if [ -d /storage ]; then
            for vol in /storage/*; do
                [ -d "$vol" ] || continue
                case "$vol" in
                    /storage/emulated|/storage/self) continue ;;
                esac
                [ -r "$vol" ] && set -- "$@" "--bind=${vol}:${vol}"
            done
        fi
    fi
    if [ -n "${WORKSPACE:-}" ] && [ -d "${WORKSPACE}" ] && [ -r "${WORKSPACE}" ]; then
        set -- "$@" "--bind=${WORKSPACE}:${WORKSPACE}"
    fi
    if [ -n "${PRIVATE_DIR:-}" ]; then
        [ -d "${PRIVATE_DIR}" ] && set -- "$@" "--bind=${PRIVATE_DIR}:${PRIVATE_DIR}"
        case "${PRIVATE_DIR}" in
            /data/user/0/*)
                _ALT_PRIV="/data/data/${PRIVATE_DIR#/data/user/0/}"
                [ -d "${_ALT_PRIV}" ] && set -- "$@" "--bind=${_ALT_PRIV}:${_ALT_PRIV}"
                ;;
            /data/data/*)
                _ALT_PRIV="/data/user/0/${PRIVATE_DIR#/data/data/}"
                [ -d "${_ALT_PRIV}" ] && set -- "$@" "--bind=${_ALT_PRIV}:${_ALT_PRIV}"
                ;;
        esac
        unset _ALT_PRIV
    fi
    [ -n "${PROOT_TMP_DIR:-}" ] && [ -d "${PROOT_TMP_DIR}" ] && set -- "$@" "--bind=${PROOT_TMP_DIR}:${PROOT_TMP_DIR}"
    [ -e /proc/self/fd ] && set -- "$@" "--bind=/proc/self/fd:/dev/fd"
    set -- "$@" "--bind=/dev/urandom:/dev/random"
    set -- "$@" "--bind=$EXT_HOME:/home"
    set -- "$@" "--bind=$EXT_HOME:/root"
    set -- "$@" "--bind=$SHM_BACKING:/dev/shm"

    PROC_DIR="$LOCAL/proc"
    [ -f "$PROC_DIR/cgroup" ] && set -- "$@" "--bind=$PROC_DIR/cgroup:/proc/1/cgroup"
    [ -f "$PROC_DIR/loadavg" ] && set -- "$@" "--bind=$PROC_DIR/loadavg:/proc/loadavg"
    [ -f "$PROC_DIR/stat" ] && set -- "$@" "--bind=$PROC_DIR/stat:/proc/stat"
    [ -f "$PROC_DIR/uptime" ] && set -- "$@" "--bind=$PROC_DIR/uptime:/proc/uptime"
    [ -f "$PROC_DIR/version" ] && set -- "$@" "--bind=$PROC_DIR/version:/proc/version"
    [ -f "$PROC_DIR/vmstat" ] && set -- "$@" "--bind=$PROC_DIR/vmstat:/proc/vmstat"
    [ -f "$PROC_DIR/cap_last_cap" ] && set -- "$@" "--bind=$PROC_DIR/cap_last_cap:/proc/sys/kernel/cap_last_cap"
    [ -f "$PROC_DIR/inotify_max_user_watches" ] && set -- "$@" "--bind=$PROC_DIR/inotify_max_user_watches:/proc/sys/fs/inotify/max_user_watches"
    [ -f "$PROC_DIR/pci_devices" ] && set -- "$@" "--bind=$PROC_DIR/pci_devices:/proc/bus/pci/devices"
    [ -f "$PROC_DIR/fips_enabled" ] && set -- "$@" "--bind=$PROC_DIR/fips_enabled:/proc/sys/crypto/fips_enabled"
    [ -f "$PROC_DIR/overflowuid" ] && set -- "$@" "--bind=$PROC_DIR/overflowuid:/proc/sys/kernel/overflowuid"
    [ -f "$PROC_DIR/overflowgid" ] && set -- "$@" "--bind=$PROC_DIR/overflowgid:/proc/sys/kernel/overflowgid"
    [ -d "$LOCAL/selinux_empty" ] && set -- "$@" "--bind=$LOCAL/selinux_empty:/sys/fs/selinux"

    set -- "$@" "-w" "$GUEST_CWD"

    unset LD_PRELOAD LD_LIBRARY_PATH
    if [ -n "${ANTIGRAVITY_CMD:-}" ]; then
        exec "$PROOT_RS_BIN" "$@" /bin/bash -c '. "$LOCAL/bin/init" >/dev/null 2>&1; eval "$ANTIGRAVITY_CMD"'
    else
        exec "$PROOT_RS_BIN" "$@" /bin/bash --rcfile "$LOCAL/bin/init" -i
    fi
fi

# ---- Legacy C PRoot fallback (non-arm64 emulators) ----
export UV_THREADPOOL_SIZE=1
export PROOT_NO_SECCOMP=1
export PROOT_ASSUME_NEW_SECCOMP=1
export PROOT_F2FS_WORKAROUND=1
export PROOT_L2S_DIR="$LOCAL/sandbox/.l2s"
mkdir -p "$PROOT_L2S_DIR" 2>/dev/null || true

set -- "--kill-on-exit" "-w" "/"
for system_mnt in /apex /odm /product /system /system_ext /vendor \
    /linkerconfig/ld.config.txt /linkerconfig/com.android.art/ld.config.txt \
    /plat_property_contexts /property_contexts; do
    if [ -e "$system_mnt" ]; then
        set -- "$@" "-b" "$(realpath "$system_mnt" 2>/dev/null || printf '%s' "$system_mnt")"
    fi
done
if [ "${HAS_STORAGE_ACCESS:-false}" = "true" ] && [ -n "$PRIMARY_EXT" ] && [ -r "$PRIMARY_EXT" ]; then
    set -- "$@" "-b" "${PRIMARY_EXT}:/sdcard" "-b" "${PRIMARY_EXT}:/mnt/sdcard" \
        "-b" "${PRIMARY_EXT}:${PRIMARY_EXT}" "-b" "${PRIMARY_EXT}:/home/Android"
    if [ -d /storage ]; then
        for vol in /storage/*; do
            [ -d "$vol" ] || continue
            case "$vol" in
                /storage/emulated|/storage/self) continue ;;
            esac
            [ -r "$vol" ] && set -- "$@" "-b" "${vol}:${vol}"
        done
    fi
fi
[ -d "${WORKSPACE:-}" ] && [ -r "${WORKSPACE}" ] && set -- "$@" "-b" "${WORKSPACE}"
set -- "$@" "-b" "/dev" "-b" "/data" "-b" "/dev/urandom:/dev/random" "-b" "/proc" \
    "-b" "$EXT_HOME:/home" "-b" "$EXT_HOME:/root"
if [ -n "${PRIVATE_DIR:-}" ]; then
    [ -d "${PRIVATE_DIR}" ] && set -- "$@" "-b" "${PRIVATE_DIR}"
    case "${PRIVATE_DIR}" in
        /data/user/0/*)
            _ALT_PRIV="/data/data/${PRIVATE_DIR#/data/user/0/}"
            [ -d "${_ALT_PRIV}" ] && set -- "$@" "-b" "${_ALT_PRIV}"
            ;;
        /data/data/*)
            _ALT_PRIV="/data/user/0/${PRIVATE_DIR#/data/data/}"
            [ -d "${_ALT_PRIV}" ] && set -- "$@" "-b" "${_ALT_PRIV}"
            ;;
    esac
    unset _ALT_PRIV
fi
[ -f "$LOCAL/stat" ] && set -- "$@" "-b" "$LOCAL/stat:/proc/stat"
[ -f "$LOCAL/vmstat" ] && set -- "$@" "-b" "$LOCAL/vmstat:/proc/vmstat"
[ -f "$LOCAL/fips_enabled" ] && set -- "$@" "-b" "$LOCAL/fips_enabled:/proc/sys/crypto/fips_enabled"
set -- "$@" "-b" "/sys" "-b" "$SHM_BACKING:/dev/shm" "-r" "$LOCAL/sandbox" "-0" "--link2symlink" "--sysvipc" "-L"
chmod -R +x "$LOCAL/bin" 2>/dev/null || true

if [ -n "${ANTIGRAVITY_CMD:-}" ]; then
    exec "$LINKER" "$LOCAL/bin/proot" "$@" /bin/bash -c '. "$LOCAL/bin/init" >/dev/null 2>&1; eval "$ANTIGRAVITY_CMD"'
else
    exec "$LINKER" "$LOCAL/bin/proot" "$@" /bin/bash --rcfile "$LOCAL/bin/init" -i
fi
