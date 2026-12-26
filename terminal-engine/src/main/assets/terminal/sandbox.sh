#!/bin/sh
# Antigravity Ubuntu PRoot launcher — prefers native Rust proot-rs (`libproot_rs.so` + `libproot_rs_loader.so`)
# for 15x faster syscalls and W^X compliance on targetSdk 36, with legacy C-PRoot fallback for non-arm64 ABIs.

force_color_prompt=yes

if [ -z "$PROOT_TMP_DIR" ]; then
    export PROOT_TMP_DIR="${TMPDIR:-$LOCAL/tmp}"
fi
mkdir -p "$PROOT_TMP_DIR" 2>/dev/null || true

GUEST_CWD="/home"
if [ -n "${WKDIR:-}" ]; then
    GUEST_CWD="$WKDIR"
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
    if [ "${HAS_STORAGE_ACCESS:-false}" = "true" ]; then
        [ -d /sdcard ] && set -- "$@" "--bind=/sdcard:/android"
        [ -d /sdcard ] && set -- "$@" "--bind=/sdcard:/home/Android"
        [ -d /storage ] && set -- "$@" "--bind=/storage:/storage"
    fi
    if [ -n "${WORKSPACE:-}" ] && [ -d "${WORKSPACE}" ]; then
        set -- "$@" "--bind=${WORKSPACE}:${WORKSPACE}"
    fi
    [ -n "${PRIVATE_DIR:-}" ] && [ -d "${PRIVATE_DIR}" ] && set -- "$@" "--bind=${PRIVATE_DIR}:${PRIVATE_DIR}"
    [ -n "${TMPDIR:-}" ] && [ -d "${TMPDIR}" ] && set -- "$@" "--bind=${TMPDIR}:${TMPDIR}"
    [ -e /proc/self/fd ] && set -- "$@" "--bind=/proc/self/fd:/dev/fd"
    set -- "$@" "--bind=/dev/urandom:/dev/random"
    set -- "$@" "--bind=$EXT_HOME:/home"
    set -- "$@" "--bind=$EXT_HOME:/root"
    mkdir -p "$LOCAL/sandbox/tmp" 2>/dev/null || true
    chmod 1777 "$LOCAL/sandbox/tmp" 2>/dev/null || true
    set -- "$@" "--bind=$LOCAL/sandbox/tmp:/dev/shm"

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
    [ -d "$LOCAL/selinux_empty" ] && set -- "$@" "--bind=$LOCAL/selinux_empty:/sys/fs/selinux"

    set -- "$@" "-w" "$GUEST_CWD"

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
mkdir -p "$PROOT_L2S_DIR" "$LOCAL/sandbox/tmp" 2>/dev/null || true
chmod 1777 "$LOCAL/sandbox/tmp" 2>/dev/null || true

ARGS="--kill-on-exit -w /"
for system_mnt in /apex /odm /product /system /system_ext /vendor \
    /linkerconfig/ld.config.txt /linkerconfig/com.android.art/ld.config.txt \
    /plat_property_contexts /property_contexts; do
    if [ -e "$system_mnt" ]; then
        ARGS="$ARGS -b $(realpath "$system_mnt" 2>/dev/null || printf '%s' "$system_mnt")"
    fi
done
if [ "${HAS_STORAGE_ACCESS:-false}" = "true" ]; then
    ARGS="$ARGS -b /sdcard -b /storage"
fi
[ -d "${WORKSPACE:-}" ] && ARGS="$ARGS -b ${WORKSPACE}"
ARGS="$ARGS -b /dev -b /data -b /dev/urandom:/dev/random -b /proc -b $EXT_HOME:/home -b $EXT_HOME:/root -b $PRIVATE_DIR"
[ -f "$LOCAL/stat" ] && ARGS="$ARGS -b $LOCAL/stat:/proc/stat"
[ -f "$LOCAL/vmstat" ] && ARGS="$ARGS -b $LOCAL/vmstat:/proc/vmstat"
[ -f "$LOCAL/fips_enabled" ] && ARGS="$ARGS -b $LOCAL/fips_enabled:/proc/sys/crypto/fips_enabled"
ARGS="$ARGS -b /sys -b $LOCAL/sandbox/tmp:/dev/shm -r $LOCAL/sandbox -0 --link2symlink --sysvipc -L"
chmod -R +x "$LOCAL/bin" 2>/dev/null || true

if [ -n "${ANTIGRAVITY_CMD:-}" ]; then
    exec $LINKER "$LOCAL/bin/proot" $ARGS /bin/bash -c '. "$LOCAL/bin/init" >/dev/null 2>&1; eval "$ANTIGRAVITY_CMD"'
else
    exec $LINKER "$LOCAL/bin/proot" $ARGS /bin/bash --rcfile "$LOCAL/bin/init" -i
fi
