#!/usr/bin/env bash
# Build the pinned Spark fork, including contact tolerance and rotary ABI 2.
set -euo pipefail
export LC_ALL=C
here="$(cd "$(dirname "$0")" && pwd)"
spark="$(cd "$here/../.." && pwd)"
upstream="${LBJ_ROOT:-$spark/../Libbulletjme}"
revision="$(tr -d '\r\n' < "$here/libbulletjme.commit")"
[[ "$revision" =~ ^[0-9a-f]{40}$ ]] || { echo "Invalid Libbulletjme revision" >&2; exit 2; }
git -C "$upstream" cat-file -e "$revision^{commit}" ||
    { echo "Fetch spark/23.2.0 from Sweetzonzi/Libbulletjme or set LBJ_ROOT" >&2; exit 2; }
jobs="${JOBS:-6}"
target="${1:-linux}"
install="${2:-}"
[[ $# -le 2 && ( -z "$install" || "$install" == --install ) ]] || { echo "Unexpected argument" >&2; exit 2; }
case "$target" in
    linux|linux-x86_64|linux-arm64|android|all) ;;
    *) echo "Usage: bash $0 [linux|linux-x86_64|linux-arm64|android|all] [--install]" >&2; exit 2 ;;
esac
mkdir -p "${OUT_DIR:-$spark/build/bullet-dp}"
out="$(cd "${OUT_DIR:-$spark/build/bullet-dp}" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
git -C "$upstream" archive "$revision" src/main/native Android.mk Application.mk LICENSE | tar -xf - -C "$work"
cd "$work"
src="$work/src/main/native"
cp LICENSE "$out/Libbulletjme-LICENSE.txt"
artifacts=()

stage_library() {
    local platform="$1" arch="$2" so="$3" digest dir
    # The 1064 stock JNI symbols plus the 4 RotaryGraph ABI 2 functions.
    digest=$(readelf -W --dyn-syms "$so" | awk '$7!="UND" && $8~/^Java_/{print $8}' | sort -u | sha256sum)
    [[ "${digest%% *}" == 861519e5a6772323ba2cad533364c21bf2395f3f77f143c4e1cd98effbcc741a ]] ||
        { echo "Unexpected JNI exports in $platform/$arch" >&2; exit 1; }
    dir="$out/natives/bullet_dp/$platform/$arch"
    mkdir -p "$dir"
    cp "$so" "$dir/libbulletjme.so"
    artifacts+=("natives/bullet_dp/$platform/$arch/libbulletjme.so")
    sha256sum "$dir/libbulletjme.so"
}

build_linux() {
    local arch="$1" so="$work/obj-$1/libbulletjme.so"
    prepare_linux_target "$arch"
    local flags=("--target=$triple" "--sysroot=$sys" "--gcc-toolchain=$sys/usr")
    mkdir "$work/obj-$arch"
    (
        cd "$work/obj-$arch"
        find "$src" -name '*.cpp' -printf '%f\n' | sort | uniq -d > duplicates
        if [[ -s duplicates ]]; then cat duplicates >&2; exit 1; fi
        find "$src" -name '*.cpp' -print0 | xargs -0 -n 1 -P "$jobs" "$CXX" "${flags[@]}" \
            -std=c++17 -fPIC -O2 -DNDEBUG -DBT_USE_DOUBLE_PRECISION \
            -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I"$src/bullet3" -I"$src/bullet3/LinearMath" \
            -I"$src/bullet3/BulletDynamics/Featherstone" -I"$src/v-hacd/public" -I"$src/v-hacd/inc" -I"$src/glue" -c
        "$CXX" "${flags[@]}" -fuse-ld=lld -shared -Wl,-z,defs -pthread -o "$so" ./*.o
    )
    clang "${flags[@]}" -fuse-ld=lld -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
        "$here/check-linux.c" -ldl -o "$work/check-$arch"
    "${runner[@]}" "$sys/lib/$triple/ld-2.28.so" --inhibit-cache \
        --library-path "$sys/lib/$triple:$sys/usr/lib/$triple" "$work/check-$arch" "$so" |
        tee "$out/linux-$arch-load.log"
    readelf -W --dyn-syms "$so" | awk '/ UND /{print $8}' |
        grep -oE '(GLIBCXX|GLIBC|GCC|CXXABI)_[.0-9]+' | sort -uV > "$out/linux-$arch-versions.txt"
    stage_library linux "$arch" "$so"
}

build_android() {
    local ndk="${ANDROID_NDK_ROOT:-${ANDROID_HOME:-}/ndk/30.0.16248370}"
    local abi so pattern bin args
    if [[ -z "${ANDROID_NDK_ROOT:-}" && ! -x "$ndk/ndk-build" ]]; then
        # The Linux NDK is only required for an explicit android/all build.
        local zip="${XDG_CACHE_HOME:-$HOME/.cache}/spark-core/android-ndk-r30-linux.zip"
        local sha=753611f410d002cfcd3f3dc2ef49aad532089d3180b436c060a90bf0fcb64df2
        local unzip=unzip
        mkdir -p "${zip%/*}" "$cache" "$work/host"
        if ! command -v unzip >/dev/null; then
            host_package unzip
            unzip="$work/host/usr/bin/unzip"
        fi
        if [[ ! -f "$zip" ]] || ! echo "$sha  $zip" | sha256sum -c --status; then
            curl -fsSL --proto '=https' --connect-timeout 45 --retry 3 \
                https://dl.google.com/android/repository/android-ndk-r30-linux.zip -o "$work/ndk.zip"
            echo "$sha  $work/ndk.zip" | sha256sum -c -
            mv -f -- "$work/ndk.zip" "$zip"
        fi
        "$unzip" -q "$zip" -d "$work"
        ndk="$work/android-ndk-r30"
    fi
    if [[ ! -x "$ndk/ndk-build" ]] || ! grep -qx 'Pkg.Revision = 30.0.16248370' "$ndk/source.properties"; then
        echo "Set ANDROID_NDK_ROOT to Linux NDK r30 (30.0.16248370)" >&2; exit 2
    fi
    bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
    local abis=(arm64-v8a armeabi-v7a x86_64)
    # ndk-build adds -g even on release builds. Do not hash random source paths into the ELF build ID.
    "$ndk/ndk-build" -j"$jobs" NDK_PROJECT_PATH="$work" APP_BUILD_SCRIPT="$work/Android.mk" \
        NDK_APPLICATION_MK="$work/Application.mk" APP_ABI="${abis[*]}" APP_PLATFORM=android-24 \
        APP_CPPFLAGS="-DBT_USE_DOUBLE_PRECISION -g0 -ffile-prefix-map=$work=/libbulletjme" APP_OPTIM=release
    for abi in "${abis[@]}"; do
        so="$work/libs/$abi/libbulletjme.so"
        # The precision query in this pinned release returns a compile-time JNI boolean.
        args=(-d --disassemble-symbols=Java_com_jme3_bullet_util_NativeLibrary_isDoublePrecision)
        case "$abi" in
            arm64-v8a) pattern='mov[[:space:]]+w0, #0x1\b' ;;
            armeabi-v7a) args+=(--triple=thumbv7a-linux-androideabi); pattern='movs[[:space:]]+r0, #0x1\b' ;;
            x86_64) pattern='movb[[:space:]]+\$0x1, %al' ;;
        esac
        "$bin/llvm-objdump" "${args[@]}" "$so" > "$out/android-$abi-precision.log"
        grep -Eq "$pattern" "$out/android-$abi-precision.log" ||
            { echo "Cannot confirm double precision on $abi" >&2; exit 1; }
        stage_library android "$abi" "$so"
    done
    cp "$ndk/NOTICE" "$out/Android-NDK-NOTICE.txt"
}

source "$here/linux-sysroot.sh"
if [[ "$target" != android ]]; then
    prepare_linux_host "$work"
    if [[ "$target" != linux-arm64 ]]; then build_linux x86_64; fi
    if [[ "$target" != linux-x86_64 ]]; then build_linux arm64; fi
fi
if [[ "$target" == android || "$target" == all ]]; then build_android; fi

# Install only this invocation's successfully checked outputs, never stale files from the staging directory.
if [[ "$install" == --install ]]; then
    resources="$spark/src/main/resources"
    # A partial rebuild must never approve an unrelated binary already present in the checkout.
    cp "$here/bullet-dp.sha256" "$work/checksums"
    for relative in "${artifacts[@]}"; do
        digest=$(sha256sum "$out/$relative")
        awk -v path="$relative" -v hash="${digest%% *}" '
            $2 == path {print hash "  " path; ++seen; next}
            {print}
            END {if (seen != 1) exit 1}
        ' "$work/checksums" > "$work/checksums.next"
        mv "$work/checksums.next" "$work/checksums"
    done
    mkdir -p "$resources/META-INF/licenses"
    cp "$out/Libbulletjme-LICENSE.txt" "$resources/META-INF/licenses/"
    if [[ "$target" == android || "$target" == all ]]; then
        cp "$out/Android-NDK-NOTICE.txt" "$resources/META-INF/licenses/"
    fi
    for relative in "${artifacts[@]}"; do
        mkdir -p "$resources/${relative%/*}"
        cp "$out/$relative" "$resources/$relative"
    done
    cp "$work/checksums" "$here/bullet-dp.sha256"
fi
