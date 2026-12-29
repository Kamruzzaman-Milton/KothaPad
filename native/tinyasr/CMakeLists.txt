cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "KothaPad TinyASR JNI currently targets arm64-v8a only (got: ${ANDROID_ABI})")
endif()

set(TINYASR_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/tinyasr" CACHE PATH "Path to dkaraush/tinyasr checkout")
set(TINYASR_LIB "${TINYASR_ROOT}/target/aarch64-linux-android/release/libtinyasr.a" CACHE FILEPATH "Path to cross-compiled libtinyasr.a")
set(TINYASR_INCLUDE_DIR "${TINYASR_ROOT}/include" CACHE PATH "Path to tinyasr.h directory")

if(NOT EXISTS "${TINYASR_LIB}")
    message(FATAL_ERROR "Missing ${TINYASR_LIB}. Run build_android_arm64.sh first.")
endif()

add_library(tinyasr_static STATIC IMPORTED)
set_target_properties(tinyasr_static PROPERTIES
    IMPORTED_LOCATION "${TINYASR_LIB}"
)

add_library(tinyasr-jni SHARED
    tinyasr_jni.cpp
)

target_include_directories(tinyasr-jni PRIVATE
    "${TINYASR_INCLUDE_DIR}"
)

target_link_libraries(tinyasr-jni PRIVATE
    tinyasr_static
    log
    m
    dl
)

# Android 15+/16 16 KB ELF page-size alignment + clean symbol hiding
target_link_options(tinyasr-jni PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,--gc-sections"
)

target_compile_options(tinyasr-jni PRIVATE
    "-O3"
    "-fvisibility=hidden"
    "-ffunction-sections"
    "-fdata-sections"
    "-Wall"
    "-Wextra"
)
