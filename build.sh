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

build_jar() {
    echo "[java] 编译 (release $JAVA_RELEASE)"
    require "$LIB_DIR" "MC 依赖库目录"
    require "$MC_JAR" "Minecraft 26.2 jar"
    local cp
    cp="$(find "$LIB_DIR" -name '*.jar' | tr '\n' ':')$MC_JAR:$(ls libs/ffapi/*.jar 2>/dev/null | tr '\n' ':')/root/workspace/lod/libs/annotations-24.1.0.jar"
    rm -rf /tmp/vkbuild && mkdir -p /tmp/vkbuild
    javac -nowarn --release "$JAVA_RELEASE" -cp "$cp" -d /tmp/vkbuild \
        $(find src/main/java -name "*.java" | tr '\n' ' ')
    echo "[java] 打包"
    rm -f "$OUT_JAR"
    ( cd /tmp/vkbuild && zip -q "$OUT_JAR" $(find net -name "*.class") )
    ( cd "$P/src/main/resources" && zip -q -r "$OUT_JAR" \
        assets linux META-INF vulkanmod.mixins.json vklibrary-sodium.mixins.json vulkanmod.accesswidener )
}

verify() {
    echo "[verify] 产物一致性"
    unzip -t "$OUT_JAR" | tail -1
    for entry in META-INF/neoforge.mods.toml vulkanmod.mixins.json vklibrary-sodium.mixins.json linux/arm64/libvulkanmod_native.so; do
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
    --jar-only)    build_jar; verify ;;
    all|"")        build_native; build_jar; verify ;;
    *) echo "未知模式: $MODE" >&2; exit 1 ;;
esac
