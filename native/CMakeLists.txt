cmake_minimum_required(VERSION 3.22)
project(liepod_native C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(QEMU_IPOD_SO "${CMAKE_CURRENT_SOURCE_DIR}/build/out/${ANDROID_ABI}/libqemu-ipod.so"
    CACHE FILEPATH "Path to prebuilt libqemu-ipod.so for ${ANDROID_ABI}")

if(NOT EXISTS "${QEMU_IPOD_SO}")
    message(FATAL_ERROR "Missing prebuilt libqemu-ipod.so at: ${QEMU_IPOD_SO}")
endif()

add_library(qemu_ipod SHARED IMPORTED)
set_target_properties(qemu_ipod PROPERTIES
    IMPORTED_LOCATION "${QEMU_IPOD_SO}"
    IMPORTED_SONAME "libqemu-ipod.so"
)

add_library(ipod_jni SHARED
    backend-qemu/spsc_ring.c
    backend-qemu/fat_patch.c
    backend-qemu/qemu_display.c
    backend-qemu/qemu_audio_aaudio.c
    backend-qemu/qemu_hle_audio_bridge.c
    backend-qemu/qemu_input.c
    backend-qemu/qemu_log.c
    backend-qemu/qemu_overlay.c
    backend-qemu/qemu_backend.c
    jni/ipod_jni.c
)

target_include_directories(ipod_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/backend-qemu"
)

target_compile_options(ipod_jni PRIVATE
    -Wall
    -Wextra
    -Werror
    -fvisibility=hidden
)

target_link_options(ipod_jni PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,--no-undefined
)

target_link_libraries(ipod_jni PRIVATE
    qemu_ipod
    aaudio
    android
    log
)
