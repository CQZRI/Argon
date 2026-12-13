#!/bin/bash
# 固化打包流程：依赖检查 → so 编译 → 同步 → class 编译 → 打包 → 校验
set -euo pipefail

P="$(cd "$(dirname "$0")" && pwd)"
NDK="${ANDROID_NDK:-/opt/android-ndk-r27d}"
LIB_DIR="${MC_LIBS:-/tmp/fc1/libraries}"
MC_JAR="${MC_JAR:-/tmp/fc1/versions/26.2/26.2.jar}"
NATIVE_DIR="${NATIVE_DIR:-/tmp/vknative}"
OUT_JAR="${OUT_JAR:-/tmp/vulkanmod-new.jar}"
CXX="$NDK/toolchains/llvm/prebuilt/linux-aarch64/bin/aarch64-linux-android24-clang++"

require() {
    if [ ! -e "$1" ]; then
        echo "缺少依赖：$1（$2）" >&2
        exit 1
    fi
}

echo "[0/5] 检查依赖"
require "$CXX" "Android NDK"
require "$MC_JAR" "Minecraft 26.2 jar"
require "$NATIVE_DIR/vkm_native.cpp" "native 源码"
require "$LIB_DIR" "MC 依赖库目录"

echo "[1/5] 编译 native so"
cd "$NATIVE_DIR"
"$CXX" -shared -fPIC -static-libstdc++ -O2 -o libvulkanmod_native.so \
    vkm_native.cpp -landroid -llog -ldl -lEGL

echo "[2/5] 同步 so 到 resources"
mkdir -p "$P/src/main/resources/linux/arm64"
cp "$NATIVE_DIR/libvulkanmod_native.so" "$P/src/main/resources/linux/arm64/libvulkanmod_native.so"

echo "[3/5] 编译 Java"
cd "$P"
CP="$(find "$LIB_DIR" -name '*.jar' | tr '\n' ':')$MC_JAR:$(ls libs/ffapi/*.jar 2>/dev/null | tr '\n' ':')/root/workspace/lod/libs/annotations-24.1.0.jar"
rm -rf /tmp/vkbuild && mkdir -p /tmp/vkbuild
javac -nowarn --release 21 -cp "$CP" -d /tmp/vkbuild $(find src/main/java -name "*.java" | tr '\n' ' ')

echo "[4/5] 打包"
rm -f "$OUT_JAR"
cd /tmp/vkbuild && zip -q "$OUT_JAR" $(find net -name "*.class")
cd "$P/src/main/resources"
zip -q -r "$OUT_JAR" assets linux META-INF vulkanmod.mixins.json vklibrary-sodium.mixins.json vulkanmod.accesswidener
unzip -t "$OUT_JAR" | tail -1

echo "[5/5] 一致性校验"
for entry in META-INF/neoforge.mods.toml vulkanmod.mixins.json vklibrary-sodium.mixins.json linux/arm64/libvulkanmod_native.so; do
    if unzip -l "$OUT_JAR" | grep -q "$entry"; then
        echo "  ok  $entry"
    else
        echo "  缺少 $entry" >&2
        exit 1
    fi
done
echo "DONE: $OUT_JAR ($(ls -lh "$OUT_JAR" | awk '{print $5}'))"
