#!/usr/bin/env bash
# Source from a build that owns a temporary directory and runs with set -euo pipefail.
# prepare_linux_target sets sys, triple and the optional runner array used by the smoke test.
native_tools="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cache="${BULLET_DEB_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/spark-core/bullet-debs}"

fetch() {
    local sha="$1" url="$2" tmp
    [[ "$sha" =~ ^[0-9a-f]{64}$ ]] || { echo "Missing SHA-256 for $url" >&2; exit 1; }
    deb="$cache/$sha.deb"
    if [[ -f "$deb" ]] && echo "$sha  $deb" | sha256sum -c --status; then return; fi
    tmp="$(mktemp "$work/download.XXXXXX")"
    echo "Fetching ${url##*/}"
    curl -fsSL --proto '=https' --connect-timeout 40 --max-time 240 --retry 3 "$url" -o "$tmp"
    echo "$sha  $tmp" | sha256sum -c --status || { echo "Checksum mismatch: $url" >&2; exit 1; }
    mv -f -- "$tmp" "$deb"
}

# On stock Ubuntu 24.04, reuse the host's authenticated APT metadata to get missing tools.
# Other distributions can supply clang++, ld.lld, Linux JDK headers and (for ARM) qemu-aarch64.
host_package() {
    local path sha
    if ! grep -qx 'VERSION_CODENAME=noble' /etc/os-release; then
        echo "Install $1 or its equivalent on this build host." >&2; exit 2
    fi
    read -r path sha < <(apt-cache show "$1" | awk '/^Filename:/{f=$2} /^SHA256:/ && f && !seen++{print f,$2}') ||
        { echo "No APT metadata for $1. Refresh the Ubuntu package lists." >&2; exit 2; }
    fetch "$sha" "https://archive.ubuntu.com/ubuntu/$path"
    dpkg-deb -x "$deb" "$work/host"
}

prepare_linux_host() {
    [[ "$(uname -sm)" == "Linux x86_64" ]] || { echo "Use an x86-64 Linux or WSL2 host" >&2; exit 2; }
    work="${1:?temporary directory required}"
    mkdir -p "$cache" "$work/host"
    unset CPATH C_INCLUDE_PATH CPLUS_INCLUDE_PATH LIBRARY_PATH
    if ! command -v clang++ >/dev/null || ! command -v ld.lld >/dev/null; then
        for pkg in clang-18 lld-18 libllvm18 libclang-cpp18 libclang-common-18-dev; do host_package "$pkg"; done
        export PATH="$work/host/usr/lib/llvm-18/bin:$PATH"
        export LD_LIBRARY_PATH="$work/host/usr/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
    fi
    if [[ ! -r "${JAVA_HOME:-}/include/linux/jni_md.h" ]]; then
        if command -v javac >/dev/null; then
            JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
        else
            host_package openjdk-21-jdk-headless
            JAVA_HOME="$work/host/usr/lib/jvm/java-21-openjdk-amd64"
        fi
        export JAVA_HOME
    fi
    export CXX=clang++
    clang++ --version | head -n 1
    ld.lld --version
    test -r "$JAVA_HOME/include/linux/jni_md.h" || { echo "Need a Linux JDK" >&2; exit 2; }
}

prepare_linux_target() {
    local arch="$1" abi path sha target link count=0
    [[ "$arch" == arm64 || "$arch" == x86_64 ]] || return 2
    runner=()
    if [[ "$arch" == arm64 ]]; then
        abi=arm64; triple=aarch64-linux-gnu
        if command -v qemu-aarch64-static >/dev/null; then runner=(qemu-aarch64-static)
        elif command -v qemu-aarch64 >/dev/null; then runner=(qemu-aarch64)
        else host_package qemu-user-static; runner=("$work/host/usr/bin/qemu-aarch64-static"); fi
    else
        abi=amd64; triple=x86_64-linux-gnu
    fi
    sys="$work/sysroot-$arch"
    mkdir -p "$sys"
    # SHA-256 values from Debian 10.13's signed Release and main/binary-{amd64,arm64}/Packages.xz.
    while read -r sha path; do
        [[ "$path" == *"_$abi.deb" ]] || continue
        fetch "$sha" "https://archive.debian.org/debian/$path"
        dpkg-deb -x "$deb" "$sys"
        ((++count))
    done < "$native_tools/linux-buster.sha256"
    [[ $count == 7 ]] || { echo "Incomplete sysroot for $arch" >&2; exit 1; }
    # Redirect Debian's absolute /lib links back into this architecture's extracted filesystem.
    while IFS= read -r -d '' link; do
        target="$sys$(readlink "$link")"
        ln -sfn -- "$(realpath -ms --relative-to="$(dirname "$link")" "$target")" "$link"
    done < <(find "$sys" -type l -lname '/*' -print0)
}
