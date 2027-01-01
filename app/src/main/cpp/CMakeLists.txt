cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_jni C)

set(TINYASR_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/third_party/tinyasr")
set(TINYASR_LIB "${TINYASR_ROOT}/lib/${ANDROID_ABI}/libtinyasr.a")
set(TINYASR_INC "${TINYASR_ROOT}/include")

if(NOT EXISTS "${TINYASR_LIB}")
    message(FATAL_ERROR
        "Missing ${TINYASR_LIB}.\n"
        "Run ./build-android.sh first to clone dkaraush/tinyasr and build libtinyasr.a for ${ANDROID_ABI}."
    )
endif()

if(NOT EXISTS "${TINYASR_INC}/tinyasr.h")
    message(FATAL_ERROR
        "Missing ${TINYASR_INC}/tinyasr.h.\n"
        "Run ./build-android.sh first to copy upstream headers."
    )
endif()

add_library(tinyasr_static STATIC IMPORTED)
set_target_properties(tinyasr_static PROPERTIES
    IMPORTED_LOCATION "${TINYASR_LIB}"
)

add_library(tinyasr_jni SHARED tinyasr_jni.c)

target_include_directories(tinyasr_jni PRIVATE "${TINYASR_INC}")

# Android 15+ 16 KB page-size alignment for 64-bit ARM
if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_link_options(tinyasr_jni PRIVATE "-Wl,-z,max-page-size=16384")
endif()

target_link_libraries(tinyasr_jni
    tinyasr_static
    log
    m
    dl
)
