#!/bin/bash
# VkLibrary 统一构建脚本
# 用法：
#   ./build.sh                完整构建（native + Java + 打包 + 校验）
#   ./build.sh --native-only  只编译 native
#   ./build.sh --jar-only     只编译 Java 并打包
set -euo pipefail

P="$(cd "$(dirname "$0")" && pwd)"
cd "$P"

MODE="${1:-all}"
JAVA_RELEASE="${JAVA_RELEASE:-25}"
# NDK 自动探测：ANDROID_NDK > ANDROID_NDK_HOME > ANDROID_NDK_ROOT > 常见安装路径
if [ -z "${ANDROID_NDK:-}" ]; then
    for candidate in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_ROOT:-}" /opt/android-ndk-r27d /opt/android-ndk /usr/lib/android-sdk/ndk/*; do
        if [ -n "$candidate" ] && [ -d "$candidate" ]; then
            ANDROID_NDK="$candidate"
            break
        fi
    done
fi
NDK="${ANDROID_NDK:-/opt/android-ndk-r27d}"
LIB_DIR="${MC_LIBS:-/tmp/fc1/libraries}"
MC_JAR="${MC_JAR:-/tmp/fc1/versions/26.2/26.2.jar}"
NATIVE_DIR="${NATIVE_DIR:-$P/native}"
OUT_JAR="${OUT_JAR:-/tmp/vulkanmod-new.jar}"
CXX="$NDK/toolchains/llvm/prebuilt/linux-aarch64/bin/aarch64-linux-android24-clang++"

require() {
    if [ ! -e "$1" ]; then
        echo "缺少依赖：$1（$2）" >&2
        exit 1
    fi
}

build_native() {
    echo "[native] 编译 so"
    require "$CXX" "Android NDK"
    require "$NATIVE_DIR/vkm_native.cpp" "native 源码"
    mkdir -p "$P/src/main/resources/linux/arm64"
    ( cd "$NATIVE_DIR" && "$CXX" -shared -fPIC -static-libstdc++ -O2 \
        -o "$P/src/main/resources/linux/arm64/libvulkanmod_native.so" \
        vkm_native.cpp -landroid -llog -ldl -lEGL )
    echo "[native] ok"
}

RUST_BIN="${RUST_BIN:-/opt/rust195/bin}"
RUST_TARGET_DIR="${CARGO_TARGET_DIR:-/tmp/lodrender-target}"
VR_TARGET_DIR="${VR_CARGO_TARGET_DIR:-/tmp/vr-target}"

build_rust() {
    echo "[rust] cargo build lodrender (aarch64-linux-android)"
    require "$RUST_BIN/cargo" "Rust 1.95 工具链（/opt/rust195）"
    ( cd "$P/rust/lodrender" && PATH="$RUST_BIN:$PATH" CARGO_TARGET_DIR="$RUST_TARGET_DIR" \
        cargo build --release --target aarch64-linux-android )
    mkdir -p "$P/src/main/resources/lod/native/linux-arm64"
    cp "$RUST_TARGET_DIR/aarch64-linux-android/release/liblodrender.so" \
        "$P/src/main/resources/lod/native/linux-arm64/liblodrender.so"
    echo "[rust] ok"
}

build_vr() {
    echo "[vr] cargo build vr (aarch64-linux-android)"
    require "$RUST_BIN/cargo" "Rust 1.95 工具链（/opt/rust195）"
    ( cd "$P/rust/vr" && PATH="$RUST_BIN:$PATH" CARGO_TARGET_DIR="$VR_TARGET_DIR" \
        cargo build --release --target aarch64-linux-android )
    mkdir -p "$P/src/main/resources/lod/native/linux-arm64"
    cp "$VR_TARGET_DIR/aarch64-linux-android/release/libvr.so" \
        "$P/src/main/resources/lod/native/linux-arm64/libvr.so"
    echo "[vr] ok"
}

build_jar() {
    echo "[java] 编译 (release $JAVA_RELEASE)"
    require "$LIB_DIR" "MC 依赖库目录"
    require "$MC_JAR" "Minecraft 26.2 jar"
    local cp
    cp="$(find "$LIB_DIR" -name '*.jar' | tr '\n' ':')$MC_JAR:$(ls libs/ffapi/*.jar 2>/dev/null | tr '\n' ':')libs/annotations-24.1.0.jar:libs/lod-prebuilt:libs/sodium-prebuilt"
    rm -rf /tmp/vkbuild && mkdir -p /tmp/vkbuild
    javac -nowarn --release "$JAVA_RELEASE" -cp "$cp" -d /tmp/vkbuild \
        $(find src/main/java -name "*.java" | tr '\n' ' ')
    echo "[java] 打包"
    rm -f "$OUT_JAR"
    ( cd /tmp/vkbuild && zip -q "$OUT_JAR" $(find net lod -name "*.class") )
    ( cd "$P/libs/lod-prebuilt" && zip -q -r "$OUT_JAR" lod )
    ( cd "$P/libs/sodium-prebuilt" && zip -q -r "$OUT_JAR" \
        net assets META-INF LICENSE.md sodium-icon.png config-icon.png \
        sodium-common.mixins.json sodium-neoforge.mixins.json sodium-frapi.mixins.json )
    # 打包瘦身：只带 arm64 原生库（arm32 的 shaderc/vma 用不上）；旧的 wgpu lodrender 已退役不再打包
    ( cd "$P/src/main/resources" && zip -q -9 -r "$OUT_JAR" \
        assets linux lod META-INF vulkanmod.mixins.json vklibrary-sodium.mixins.json vklibrary-lod.mixins.json vulkanmod.accesswidener \
        -x 'linux/arm32/*' 'lod/native/linux-arm64/liblodrender.so' )
}

verify() {
    echo "[verify] 产物一致性"
    unzip -t "$OUT_JAR" | tail -1
    for entry in META-INF/neoforge.mods.toml vulkanmod.mixins.json vklibrary-sodium.mixins.json linux/arm64/libvulkanmod_native.so sodium-common.mixins.json net/caffeinemc/mods/sodium/neoforge/SodiumForgeMod.class lod/mod/LodProbeMod.class lod/native/linux-arm64/libvr.so META-INF/services/net.caffeinemc.mods.sodium.client.services.PlatformRuntimeInformation; do
        if unzip -l "$OUT_JAR" | grep -q "$entry"; then
            echo "  ok  $entry"
        else
            echo "  缺少 $entry" >&2
            exit 1
        fi
    done
    echo "DONE: $OUT_JAR ($(ls -lh "$OUT_JAR" | awk '{print $5}'))"
}

case "$MODE" in
    --native-only) build_native ;;
    --rust-only)   build_rust ;;
    --vr-only)     build_vr ;;
    --jar-only)    build_jar; verify ;;
    all|"")        build_native; build_rust; build_vr; build_jar; verify ;;
    *) echo "未知模式: $MODE" >&2; exit 1 ;;
esac
