cmake_minimum_required(VERSION 3.22.1)
project(codecjni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Static libraries produced by scripts/build_native.sh, one folder per ABI.
set(PREBUILT "${CMAKE_SOURCE_DIR}/prebuilt/${ANDROID_ABI}")
if(NOT EXISTS "${PREBUILT}/lib/libavif.a" OR NOT EXISTS "${PREBUILT}/lib/libjxl.a")
    message(FATAL_ERROR
        "Native codec libraries for ${ANDROID_ABI} not found in ${PREBUILT}.\n"
        "Run scripts/build_native.sh first (see README.md).")
endif()

add_library(codecjni SHARED codec_jni.cpp)
target_include_directories(codecjni PRIVATE "${PREBUILT}/include")

# Static archives have order dependencies; a link group lets the linker rescan them.
target_link_libraries(codecjni PRIVATE
    -Wl,--start-group
    "${PREBUILT}/lib/libavif.a"
    "${PREBUILT}/lib/libaom.a"
    "${PREBUILT}/lib/libjxl.a"
    "${PREBUILT}/lib/libjxl_threads.a"
    "${PREBUILT}/lib/libjxl_cms.a"
    "${PREBUILT}/lib/libhwy.a"
    "${PREBUILT}/lib/libbrotlienc.a"
    "${PREBUILT}/lib/libbrotlidec.a"
    "${PREBUILT}/lib/libbrotlicommon.a"
    -Wl,--end-group
    jnigraphics
    log)

# Google Play requires 16 KB page-size compatible native libraries.
target_link_options(codecjni PRIVATE -Wl,-z,max-page-size=16384)
