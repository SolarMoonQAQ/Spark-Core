#!/usr/bin/env bash
# Offline-capable Apple Silicon fallback for Ubuntu 24.04 / WSL2 hosts.
# Prefer the macOS jobs, which can run both JVM probes after linking.
set -euo pipefail
export LC_ALL=C
[[ "$(uname -sm)" == "Linux x86_64" && $# -le 1 && ( $# == 0 || "$1" == --install ) ]] ||
    { echo "Usage on x86-64 Linux: bash $0 [--install]" >&2; exit 2; }
here="$(cd "$(dirname "$0")" && pwd)"
spark="$(cd "$here/../.." && pwd)"
upstream="${LBJ_ROOT:-$spark/../Libbulletjme}"
revision="$(tr -d '\r\n' < "$here/libbulletjme.commit")"
[[ "$revision" =~ ^[0-9a-f]{40}$ ]] || { echo "Invalid Libbulletjme revision" >&2; exit 2; }
mkdir -p "${OUT_DIR:-$spark/build/bullet-dp}"
out="$(cd "${OUT_DIR:-$spark/build/bullet-dp}" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
git -C "$upstream" archive "$revision" src/main/native | tar -xf - -C "$work"
echo "Libbulletjme $revision"

source "$here/linux-sysroot.sh"
zig="$work/zig"
archive="${XDG_CACHE_HOME:-$HOME/.cache}/spark-core/zig-x86_64-linux-0.14.1.tar.xz"
sha=24aeeec8af16c381934a6cd7d95c807a8cb2cf7df9fa40d359aa884195c4716c
mkdir -p "$cache" "$zig" "$work/host" "${archive%/*}"
if ! echo "$sha  $archive" | sha256sum -c --status 2>/dev/null; then
    curl -fsSL --proto '=https' --retry 3 "https://ziglang.org/download/0.14.1/${archive##*/}" -o "$work/zig.tar.xz"
    echo "$sha  $work/zig.tar.xz" | sha256sum -c
    mv "$work/zig.tar.xz" "$archive"
fi
tar -xf "$archive" --strip-components=1 -C "$zig"
host_package openjdk-21-jdk-headless
jdk="$work/host/usr/lib/jvm/java-21-openjdk-amd64"
src="$work/src/main/native"
cd "$work"
mapfile -d '' sources < <(find "$src" -name '*.cpp' -print0 | sort -z)
"$zig/zig" c++ "${sources[@]}" -target aarch64-macos.11.0 -std=c++17 -O2 -g0 -DNDEBUG -DBT_USE_DOUBLE_PRECISION \
    -I"$jdk/include" -I"$jdk/include/linux" -I"$src/bullet3" -I"$src/bullet3/LinearMath" \
    -I"$src/bullet3/BulletDynamics/Featherstone" -I"$src/v-hacd/public" -I"$src/v-hacd/inc" -I"$src/glue" \
    -shared -Wl,-install_name,@rpath/libbulletjme.dylib -o "$work/libbulletjme.dylib"
python3 "$here/check-macos-arm64.py" "$work/libbulletjme.dylib"

relative=natives/bullet_dp/macos/arm64/libbulletjme.dylib
notice=META-INF/licenses/macOS-arm64-NOTICE.txt
mkdir -p "$out/${relative%/*}" "$out/${notice%/*}"
cp "$work/libbulletjme.dylib" "$out/$relative"
for file in LICENSE lib/libcxx/LICENSE.TXT lib/libcxxabi/LICENSE.TXT; do
    if [[ "$file" != LICENSE ]]; then printf '\n'; fi
    printf 'Zig 0.14.1 / %s\n\n' "$file"
    cat "$zig/$file"
done > "$out/$notice"
sha256sum "$out/$relative"
if [[ "${1:-}" == --install ]]; then
    hash=$(sha256sum "$work/libbulletjme.dylib")
    awk -v path="$relative" -v hash="${hash%% *}" '
        $2 == path {print hash "  " path; ++seen; next}
        {print}
        END {if (seen != 1) exit 1}
    ' "$here/bullet-dp.sha256" > "$work/checksums"
    resources="$spark/src/main/resources"
    mkdir -p "$resources/${relative%/*}" "$resources/${notice%/*}"
    cp "$work/libbulletjme.dylib" "$resources/$relative"
    cp "$out/$notice" "$resources/$notice"
    cp "$work/checksums" "$here/bullet-dp.sha256"
fi
