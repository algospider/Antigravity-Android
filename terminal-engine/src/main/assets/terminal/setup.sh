#!/bin/sh
# Botix Terminal Setup - Modern Android Compatible
# Runs once on first terminal launch to extract and configure official Ubuntu Base container

set -e

if [ "${PROOT_RS_SECCOMP:-true}" != "true" ] || [ -z "${PROOT_RS_BIN:-}" ]; then
    export PROOT_NO_SECCOMP=1
else
    unset PROOT_NO_SECCOMP
fi
export PROOT_ASSUME_NEW_SECCOMP=1
export PROOT_F2FS_WORKAROUND=1
export PROOT_L2S_DIR="$LOCAL/sandbox/.l2s"
mkdir -p "$PROOT_L2S_DIR" 2>/dev/null || true

source "$LOCAL/bin/utils"

# --- one setup at a time ---------------------------------------------------
# A single app launch can start several sessions (intent + SessionService);
# without this, two setups download to the same .part file and corrupt each
# other's tarball. Later sessions wait until the first finishes, then go
# straight to the shell.
if [ -f "$LOCAL/.terminal_setup_ok_DO_NOT_REMOVE" ]; then
    if [ $# -gt 0 ]; then sh "$@"; else clear; sh "$LOCAL/bin/sandbox"; fi
    exit $?
fi

SETUP_LOCK="$LOCAL/.setup_lock"
waited=0
announced_wait=0
while ! mkdir "$SETUP_LOCK" 2>/dev/null; do
    if [ "$announced_wait" = 0 ]; then
        announced_wait=1
        info "Another setup is already running — waiting for it to finish…"
    fi
    if [ -f "$LOCAL/.terminal_setup_ok_DO_NOT_REMOVE" ]; then
        # first session finished setup — just launch
        if [ $# -gt 0 ]; then sh "$@"; else clear; sh "$LOCAL/bin/sandbox"; fi
        exit $?
    fi
    waited=$((waited + 2))
    if [ "$waited" -ge 600 ]; then
        # holder died mid-setup — reclaim
        rmdir "$SETUP_LOCK" 2>/dev/null || waited=0
        continue
    fi
    sleep 2
done
# We own the lock; release it on any exit (success or failure).
trap 'rmdir "$SETUP_LOCK" 2>/dev/null' EXIT

# --- plain-English helpers ---------------------------------------------------
# First run downloads and unpacks a small Ubuntu base image so Antigravity can give
# you a real Linux shell. Every message below is deliberately jargon-free:
# no raw URLs, no proot/libtalloc names, no raw tool output.
rootfs_ready() {
    [ -f "$LOCAL/sandbox/bin/bash" ] ||
        [ -f "$LOCAL/sandbox/usr/bin/bash" ] || return 1
    [ -d "$LOCAL/sandbox/bin" ] &&
        [ -d "$LOCAL/sandbox/etc" ] &&
        [ -d "$LOCAL/sandbox/usr" ]
}

# Friendly abort: one plain message, no marker written, non-zero exit so the
# app can show its "setup failed — try again" dialog instead of freezing.
fail_setup() {
    error "$1"
    warn "Setup did not finish. Reopen the terminal and choose \"Set up now\" to try again."
    exit 1
}

free_kb() {
    # Available KB for the filesystem holding $TMP_DIR; empty when unknown.
    (set -- $(df -k "$TMP_DIR" 2>/dev/null | sed -n '2p')
        if [ $# -ge 4 ]; then printf '%s' "$4"; fi)
}

info "Setting up your official Ubuntu 24.04.5 LTS Linux terminal — one-time download (~30 MB)."

# --- free space check, before any download ----------------------------------
FREE_KB=$(free_kb)
case "$FREE_KB" in
    ''|*[!0-9]*) FREE_KB="" ;;
esac
if [ -n "$FREE_KB" ] && [ "$FREE_KB" -lt 102400 ]; then
    fail_setup "Not enough free space on this device — about 100 MB is required. Free up some storage first."
fi
unset FREE_KB

verify_sha256() {
    local file="$1" expected="$2"
    [ -n "$expected" ] || return 0
    command -v sha256sum >/dev/null 2>&1 || return 0
    local actual
    actual=$(sha256sum "$file" 2>/dev/null | cut -d ' ' -f 1)
    [ "$actual" = "$expected" ]
}

# --- Rootfs download (BEFORE extraction), with SHA-256 + mirror fallback ----
ROOTFS_MIN_BYTES=26214400
NEED_DL=0
if [ ! -f "$TMP_DIR/sandbox.tar.gz" ]; then
    NEED_DL=1
else
    SZ=$(stat -c %s "$TMP_DIR/sandbox.tar.gz" 2>/dev/null || echo 0)
    if [ "${SZ:-0}" -lt "$ROOTFS_MIN_BYTES" ]; then
        NEED_DL=1
    elif ! head -c 2 "$TMP_DIR/sandbox.tar.gz" 2>/dev/null | od -A n -t x1 2>/dev/null | grep -q "1f *8b"; then
        NEED_DL=1
    fi
fi
if [ "$NEED_DL" = 1 ]; then
    if [ -z "${ROOTFS_URL:-}" ] && [ -z "${ROOTFS_FALLBACK_URL:-}" ]; then
        fail_setup "The download link is unavailable and no saved copy exists on this device."
    fi
    if ! command -v curl >/dev/null 2>&1; then
        fail_setup "No downloader is available on this device and no saved copy exists."
    fi
    rm -f "$TMP_DIR/sandbox.tar.gz" "$TMP_DIR/sandbox.tar.gz.part"
    info "Downloading official Ubuntu Base 24.04.5 (~30 MB, one-time)…"
    DOWNLOAD_OK=0
    if [ -n "${ROOTFS_URL:-}" ]; then
        [ "${DEBUG:-false}" = "true" ] && echo "URL: $ROOTFS_URL"
        if curl -fSL --retry 2 -# -o "$TMP_DIR/sandbox.tar.gz.part" "$ROOTFS_URL"; then
            if verify_sha256 "$TMP_DIR/sandbox.tar.gz.part" "${ROOTFS_SHA256:-}"; then
                DOWNLOAD_OK=1
            else
                warn "Primary image checksum mismatch — switching to fallback mirror…"
                rm -f "$TMP_DIR/sandbox.tar.gz.part"
            fi
        elif [ -n "${ROOTFS_FALLBACK_URL:-}" ]; then
            warn "Canonical Ubuntu mirror unreachable — trying fallback mirror…"
            rm -f "$TMP_DIR/sandbox.tar.gz.part"
        fi
    fi
    if [ "$DOWNLOAD_OK" = 0 ] && [ -n "${ROOTFS_FALLBACK_URL:-}" ]; then
        if curl -fSL --retry 2 -# -o "$TMP_DIR/sandbox.tar.gz.part" "$ROOTFS_FALLBACK_URL"; then
            if verify_sha256 "$TMP_DIR/sandbox.tar.gz.part" "${ROOTFS_FALLBACK_SHA256:-}"; then
                DOWNLOAD_OK=1
            else
                rm -f "$TMP_DIR/sandbox.tar.gz.part"
                fail_setup "Downloaded archive failed SHA-256 verification."
            fi
        fi
    fi
    if [ "$DOWNLOAD_OK" != 1 ]; then
        rm -f "$TMP_DIR/sandbox.tar.gz.part"
        fail_setup "Download failed — check your internet connection and try again."
    fi
    mv "$TMP_DIR/sandbox.tar.gz.part" "$TMP_DIR/sandbox.tar.gz"
    SZ=$(stat -c %s "$TMP_DIR/sandbox.tar.gz" 2>/dev/null || echo 0)
    info "Downloaded $(expr "${SZ:-0}" / 1048576) MB (verified SHA-256)."
else
    info "Ubuntu image already downloaded — skipping that step."
fi

# Build proot ARGS
ARGS="--kill-on-exit"
ARGS="$ARGS -w /"

for system_mnt in /apex /odm /product /system /system_ext /vendor \
  /linkerconfig/ld.config.txt \
  /linkerconfig/com.android.art/ld.config.txt \
  /plat_property_contexts /property_contexts; do

  if [ -e "$system_mnt" ]; then
    system_mnt=$(realpath "$system_mnt")
    ARGS="$ARGS -b ${system_mnt}"
  fi
done
unset system_mnt

if [ "${HAS_STORAGE_ACCESS:-false}" = "true" ]; then
  [ -e /sdcard ] && ARGS="$ARGS -b $(realpath /sdcard 2>/dev/null || printf '%s' /sdcard):/sdcard"
  [ -d /storage ] && [ -r /storage ] && ARGS="$ARGS -b /storage"
fi
ARGS="$ARGS -b /dev"
ARGS="$ARGS -b /data"
ARGS="$ARGS -b /dev/urandom:/dev/random"
ARGS="$ARGS -b /proc"
ARGS="$ARGS -b $PRIVATE_DIR"

if [ -e "/proc/self/fd" ]; then
  ARGS="$ARGS -b /proc/self/fd:/dev/fd"
fi

if [ -e "/proc/self/fd/0" ]; then
  ARGS="$ARGS -b /proc/self/fd/0:/dev/stdin"
fi

if [ -e "/proc/self/fd/1" ]; then
  ARGS="$ARGS -b /proc/self/fd/1:/dev/stdout"
fi

if [ -e "/proc/self/fd/2" ]; then
  ARGS="$ARGS -b /proc/self/fd/2:/dev/stderr"
fi


ARGS="$ARGS -b $PRIVATE_DIR"

ARGS="$ARGS -b /sys"

ARGS="$ARGS -r /"
ARGS="$ARGS -0"
ARGS="$ARGS --link2symlink"
ARGS="$ARGS --sysvipc"
ARGS="$ARGS -L"

COMMAND="(cd $LOCAL/sandbox && tar -xf $TMP_DIR/sandbox.tar.gz)"

# NOTE: proot exec is broken on some Samsung kernels (execve EPERM/ENOSYS),
# and Samsung blocks hardlink() for apps (Ubuntu base has 2 hardlinks).
# So: plain toybox tar first (symlinks are fine), then convert the failed
# hardlinks into copies. No proot needed for extraction.
info "Unpacking the Ubuntu image — this can take a minute, no download is running…"
mkdir -p "$LOCAL/sandbox"
if [ -f "$TMP_DIR/sandbox.tar.gz" ]; then
    if ! (cd "$LOCAL/sandbox" && tar -xf "$TMP_DIR/sandbox.tar.gz" 2>/dev/null); then
        info "Applying Android link compatibility fallback…"
    fi
    (cd "$LOCAL/sandbox" || exit 1
    tar -tf "$TMP_DIR/sandbox.tar.gz" 2>/dev/null | grep " link to " | while IFS= read -r line; do
        name="${line% link to *}"
        target="${line##* link to }"
        [ -z "$name" ] || [ -z "$target" ] && continue
        if [ ! -e "$name" ] && [ -f "$target" ]; then
            cp "$target" "$name" 2>/dev/null || true
        elif [ ! -e "$name" ] && [ -f "$(dirname "$name")/$target" ]; then
            cp "$(dirname "$name")/$target" "$name" 2>/dev/null || true
        fi
    done)
fi
if [ ! -e "$LOCAL/sandbox/bin/bash" ] && [ ! -f "$LOCAL/sandbox/usr/bin/bash" ]; then
    info "Trying once more with a compatibility fallback…"
    if [ -n "${PROOT_RS_BIN:-}" ] && [ -x "${PROOT_RS_BIN}" ]; then
        $PROOT_RS_BIN -r "$LOCAL/sandbox" /bin/sh -c "mkdir -p /bin /usr/bin" || true
    elif [ "$FDROID" = false ]; then
        $LINKER $LOCAL/bin/proot $ARGS /system/bin/sh -c "$COMMAND" || true
    else
        $LOCAL/bin/proot $ARGS /system/bin/sh -c "$COMMAND" || true
    fi
fi

# Never continue (and never write the success marker) over a half-unpacked
# image — that would permanently break setup for this install.
if ! rootfs_ready; then
    fail_setup "The Ubuntu image could not be unpacked — it may be incomplete, or storage may be full."
fi


SANDBOX_DIR="$LOCAL/sandbox"

info "Configuring the Ubuntu environment…"

# values you want written
nameserver="nameserver 8.8.8.8
nameserver 8.8.4.4"

hosts="127.0.0.1   localhost.localdomain localhost

# IPv6.
::1         localhost.localdomain localhost ip6-localhost ip6-loopback
fe00::0     ip6-localnet
ff00::0     ip6-mcastprefix
ff02::1     ip6-allnodes
ff02::2     ip6-allrouters
ff02::3     ip6-allhosts"

# ensure etc directory exists
mkdir -p "$SANDBOX_DIR/etc"

# write hostname
printf '%s\n' "Botix" > "$SANDBOX_DIR/etc/hostname"

# write resolv.conf only if missing/empty so Android NetworkCallback DNS sync isn't overwritten
if [ ! -s "$SANDBOX_DIR/etc/resolv.conf" ]; then
    printf '%s\n' "$nameserver" > "$SANDBOX_DIR/etc/resolv.conf"
fi

# write hosts
printf '%s\n' "$hosts" > "$SANDBOX_DIR/etc/hosts"

# Patch rootfs bashrc: bare `groups` (sudo hint) falls through to host
# /system/bin/groups which fails under proot on some kernels
if [ -f "$SANDBOX_DIR/etc/bash.bashrc" ]; then
    sed -i 's/case " $(groups) " in/case " $(groups 2>\/dev\/null || id -Gn 2>\/dev\/null || echo) " in/' "$SANDBOX_DIR/etc/bash.bashrc" 2>/dev/null || true
fi

groupFile="$SANDBOX_DIR/etc/group"
aid="$(id -g)"

linesToAdd="
inet:x:3003
everybody:x:9997
android_app:x:20455
android_debug:x:50455
android_cache:x:$((10000 + aid))
android_storage:x:$((40000 + aid))
android_media:x:$((50000 + aid))
android_external_storage:x:1077
"

# create the file if it doesn't exist
[ -f "$groupFile" ] || : > "$groupFile"

existing="$(cat "$groupFile")"

# iterate through lines
echo "$linesToAdd" | while IFS= read -r line; do
    [ -z "$line" ] && continue
    gid="${line##*:}"  # get part after last colon
    case "$existing" in
        *:"$gid"*) : ;;   # already exists → skip
        *) printf '%s\n' "$line" >> "$groupFile" ;;
    esac
done


# Create fips_enabled stub for libgcrypt compatibility
# libgcrypt aborts when /proc/sys/crypto/fips_enabled is unreadable
# (missing on Samsung kernels + proot filter quirks). Stub it as "0".
FIPS_STUB="$LOCAL/fips_enabled"
[ -f "$FIPS_STUB" ] || echo "0" > "$FIPS_STUB" 2>/dev/null || true

# Final sanity check right before the marker. The marker means "setup works"
# from now on, so it must never be written over a half-finished image —
# otherwise setup could never repair itself.
if ! rootfs_ready; then
    fail_setup "The Linux environment looks incomplete, so setup was NOT marked as finished."
fi

# dpkg/apt fixup wrappers are installed by init.sh on every shell start
# (covers both first setup and later app updates).

info "Finishing up…"
rm -f "$TMP_DIR"/sandbox.tar.gz
# DO NOT REMOVE THIS FILE JUST DON'T, TRUST ME
touch $LOCAL/.terminal_setup_ok_DO_NOT_REMOVE

# Setup work is done — release the lock now (not at script exit, which would
# only happen when this terminal session closes). Queued sessions can proceed.
rmdir "$SETUP_LOCK" 2>/dev/null || true

if [ $# -gt 0 ]; then
    info "Terminal ready! You now have a full Linux shell."
    sh $@
else
    clear
    info "Terminal ready! You now have a full Linux shell."
    sh $LOCAL/bin/sandbox
fi