#!/usr/bin/env bash
# Cross-compiles libaom, libavif and libjxl (plus highway/brotli) as static libraries for
# Android and installs them where app/src/main/cpp/CMakeLists.txt expects them:
#   app/src/main/cpp/prebuilt/<abi>/{include,lib}
#
# Requirements: git, cmake >= 3.22, ninja, perl, and the Android NDK (r28 or newer recommended).
#   export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/<version>
#   ./scripts/build_native.sh            # arm64-v8a
#   ABI=x86_64 ./scripts/build_native.sh # e.g. for an emulator (also add it to abiFilters)
#
# NOTE: this script was written without access to an NDK and has NOT been run. Version pins
# below are the tags I expect to exist; if one fails to clone, pick a nearby release.
set -euo pipefail

: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to your NDK directory}"
ABI="${ABI:-arm64-v8a}"
API="${API:-29}"
AOM_TAG="${AOM_TAG:-v3.12.1}"
AVIF_TAG="${AVIF_TAG:-v1.3.0}"
JXL_TAG="${JXL_TAG:-v0.11.1}"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$ROOT/.native-build/$ABI"
OUT="$ROOT/app/src/main/cpp/prebuilt/$ABI"
TOOLCHAIN="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake"
JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu)"

mkdir -p "$WORK" "$OUT/include" "$OUT/lib"

COMMON=(
  -G Ninja
  -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN"
  -DANDROID_ABI="$ABI"
  -DANDROID_PLATFORM="android-$API"
  -DANDROID_STL=c++_static
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DBUILD_SHARED_LIBS=OFF
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
  -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
)

clone() { # url tag dir [--recursive]
  [ -d "$3/.git" ] || git clone --depth 1 --branch "$2" ${4:-} "$1" "$3"
}

# ---- libaom (AV1 encoder used by libavif) ------------------------------------------------
clone https://aomedia.googlesource.com/aom "$AOM_TAG" "$WORK/aom"
cmake -S "$WORK/aom" -B "$WORK/aom-build" "${COMMON[@]}" \
  -DCMAKE_INSTALL_PREFIX="$WORK/aom-install" \
  -DENABLE_DOCS=OFF -DENABLE_EXAMPLES=OFF -DENABLE_TESTS=OFF -DENABLE_TOOLS=OFF \
  -DCONFIG_AV1_DECODER=0
cmake --build "$WORK/aom-build" -j"$JOBS"
cmake --install "$WORK/aom-build"

# ---- libavif -----------------------------------------------------------------------------
clone https://github.com/AOMediaCodec/libavif.git "$AVIF_TAG" "$WORK/libavif"
cmake -S "$WORK/libavif" -B "$WORK/avif-build" "${COMMON[@]}" \
  -DCMAKE_INSTALL_PREFIX="$WORK/avif-install" \
  -DCMAKE_FIND_ROOT_PATH="$WORK/aom-install" \
  -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH \
  -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH \
  -DCMAKE_PREFIX_PATH="$WORK/aom-install" \
  -DAOM_LIBRARY="$WORK/aom-install/lib/libaom.a" \
  -DAOM_INCLUDE_DIR="$WORK/aom-install/include" \
  -DAVIF_CODEC_AOM=SYSTEM -DAVIF_CODEC_AOM_ENCODE=ON -DAVIF_CODEC_AOM_DECODE=OFF \
  -DAVIF_CODEC_DAV1D=OFF -DAVIF_CODEC_LIBGAV1=OFF \
  -DAVIF_CODEC_RAV1E=OFF -DAVIF_CODEC_SVT=OFF \
  -DAVIF_LIBYUV=OFF -DAVIF_LIBSHARPYUV=OFF -DAVIF_JPEG=OFF -DAVIF_ZLIBPNG=OFF \
  -DAVIF_BUILD_APPS=OFF -DAVIF_BUILD_TESTS=OFF -DAVIF_BUILD_EXAMPLES=OFF
cmake --build "$WORK/avif-build" -j"$JOBS"
cmake --install "$WORK/avif-build"

# ---- libjxl (bundles highway, brotli, skcms/lcms via its own third_party) ------------------
clone https://github.com/libjxl/libjxl.git "$JXL_TAG" "$WORK/libjxl" --recursive
cmake -S "$WORK/libjxl" -B "$WORK/jxl-build" "${COMMON[@]}" \
  -DCMAKE_INSTALL_PREFIX="$WORK/jxl-install" \
  -DJPEGXL_STATIC=ON -DJPEGXL_ENABLE_TRANSCODE_JPEG=ON -DJPEGXL_ENABLE_BOXES=ON \
  -DJPEGXL_ENABLE_TOOLS=OFF -DJPEGXL_ENABLE_JPEGLI=OFF -DJPEGXL_ENABLE_DEVTOOLS=OFF \
  -DJPEGXL_ENABLE_BENCHMARK=OFF -DJPEGXL_ENABLE_EXAMPLES=OFF -DJPEGXL_ENABLE_MANPAGES=OFF \
  -DJPEGXL_ENABLE_FUZZERS=OFF -DJPEGXL_ENABLE_JNI=OFF -DJPEGXL_ENABLE_SJPEG=OFF \
  -DJPEGXL_ENABLE_OPENEXR=OFF -DJPEGXL_ENABLE_PLUGINS=OFF -DJPEGXL_ENABLE_VIEWERS=OFF \
  -DJPEGXL_ENABLE_DOXYGEN=OFF -DBUILD_TESTING=OFF
cmake --build "$WORK/jxl-build" -j"$JOBS"
cmake --install "$WORK/jxl-build"

# ---- collect everything into prebuilt/<abi> ------------------------------------------------
cp -R "$WORK/avif-install/include/." "$OUT/include/"
cp -R "$WORK/aom-install/include/."  "$OUT/include/"
cp -R "$WORK/jxl-install/include/."  "$OUT/include/"

cp "$WORK/aom-install/lib/libaom.a"   "$OUT/lib/"
cp "$WORK/avif-install/lib/libavif.a" "$OUT/lib/"

for lib in libjxl.a libjxl_threads.a libjxl_cms.a; do
  f="$(find "$WORK/jxl-install" "$WORK/jxl-build" -name "$lib" | head -n1)"
  [ -n "$f" ] || { echo "missing $lib" >&2; exit 1; }
  cp "$f" "$OUT/lib/$lib"
done

# highway and brotli are built inside libjxl's build tree; their static names vary by version.
copy_variant() { # output-name find-pattern
  f="$(find "$WORK/jxl-install" "$WORK/jxl-build" -name "$2" | head -n1)"
  [ -n "$f" ] || { echo "missing $2" >&2; exit 1; }
  cp "$f" "$OUT/lib/$1"
}
copy_variant libhwy.a            'libhwy.a'
copy_variant libbrotlicommon.a   'libbrotlicommon*.a'
copy_variant libbrotlidec.a      'libbrotlidec*.a'
copy_variant libbrotlienc.a      'libbrotlienc*.a'

echo "Done. Native libraries installed to $OUT"
