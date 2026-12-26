cmake_minimum_required(VERSION 3.16)

project(espeak-android)

# Ensure 16 KB page-size alignment for Android 14/15 ARM64 kernels.
# Scoped to Android so host helper targets never inherit it.
if(ANDROID)
  add_link_options("-Wl,-z,max-page-size=16384")
endif()
# Release only: an unconditional -O3 also applied to debug builds, making
# native breakpoints/variable inspection unreliable during development.
add_compile_options("$<$<CONFIG:Release>:-O3>")
# Release only: enable thin LTO for smaller, faster native code
add_compile_options("$<$<CONFIG:Release>:-flto=thin>")
add_link_options("$<$<CONFIG:Release>:-flto=thin>")

# Build libsonic from vendored source (src/sonic) for Android and pre-seed
# the find results so cmake/deps.cmake in the main project detects it (the NDK sysroot has no sonic).
set(SONIC_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../src/sonic")
add_library(sonic OBJECT "${SONIC_DIR}/sonic.c")
# enable PIC in order to embed libsonic in libttsespeak.so
set_property(TARGET sonic PROPERTY POSITION_INDEPENDENT_CODE ON)
target_include_directories(sonic PUBLIC "${SONIC_DIR}")
set(SONIC_LIB sonic)
set(SONIC_INC "${SONIC_DIR}")

# Android-only fork: the NDK build needs just libttsespeak.so. Skip the
# host CLI binary, the intonation/data configure step, and install rules -
# voice data is compiled by the separate host configure in the espeak-data
# target below, which gets its own defaults (this scope only affects the
# NDK configure because option() never overrides an existing variable).
set(BUILD_ESPEAK_NG_EXE OFF)
set(COMPILE_INTONATIONS OFF)

add_subdirectory(../../ espeakng)

add_custom_target(
        espeak-data
        COMMAND ${CMAKE_COMMAND} -B${CMAKE_CURRENT_BINARY_DIR}/../espeak-data ${CMAKE_CURRENT_SOURCE_DIR}/../../
        COMMAND ${CMAKE_COMMAND} --build ${CMAKE_CURRENT_BINARY_DIR}/../espeak-data --target data
        COMMAND ${CMAKE_COMMAND} -E make_directory ${CMAKE_SOURCE_DIR}/../build/generated/espeak-ng-data
        COMMAND ${CMAKE_COMMAND} -E copy_directory
                ${CMAKE_CURRENT_BINARY_DIR}/../espeak-data/espeak-ng-data
                ${CMAKE_SOURCE_DIR}/../build/generated/espeak-ng-data
)

message(STATUS "Data: ${CMAKE_CURRENT_SOURCE_DIR}")

find_library(A_LOG log)
find_library(A_ANDROID android)  # AAssetManager: dictionaries read from the APK

# zstd decoder (vendored single-file build, src/zstd): the dictionaries are
# stored zstd-compressed in the APK (createDictAssets). Decode-only, with the
# smaller single-symbol Huffman decoder and no error strings.
set(ZSTD_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../src/zstd")
add_library(zstddec OBJECT "${ZSTD_DIR}/zstddeclib.c")
set_property(TARGET zstddec PROPERTY POSITION_INDEPENDENT_CODE ON)
target_compile_definitions(zstddec PRIVATE
        HUF_FORCE_DECOMPRESS_X1 ZSTD_STRIP_ERROR_STRINGS ZSTD_DISABLE_ASM)
# Optimized in every build: debug builds otherwise decode dictionaries ~4x
# slower (Russian 225 ms on a Pixel 8), and nobody debugs inside zstd.
target_compile_options(zstddec PRIVATE -O2)

# bzip2 library (vendored, src/bzip2): natural voices imported as .tar.bz2
# (jni/bzip2Stream.c). Only decompression is reached; the linker drops the
# rest. Optimized in every build, like zstd.
set(BZIP2_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../src/bzip2")
add_library(bz2dec OBJECT
        "${BZIP2_DIR}/bzlib.c" "${BZIP2_DIR}/decompress.c" "${BZIP2_DIR}/huffman.c"
        "${BZIP2_DIR}/crctable.c" "${BZIP2_DIR}/randtable.c" "${BZIP2_DIR}/compress.c"
        "${BZIP2_DIR}/blocksort.c")
set_property(TARGET bz2dec PROPERTY POSITION_INDEPENDENT_CODE ON)
target_compile_definitions(bz2dec PRIVATE BZ_NO_STDIO)
# Per-function sections + the link's --gc-sections below: the compressor half
# (compress.c, blocksort.c, HB_CreateEncodeTables in huffman.c) is unreachable
# from decompression, and its AssertH failure path calls abort() - in the TTS
# process. Unreferenced, it must not be linked in at all, not merely hidden.
target_compile_options(bz2dec PRIVATE -O2 -ffunction-sections -fdata-sections)

# Barq (vendored, src/barq): Arabic vowel marks for natural voices, so not in
# the 32-bit Lite build, which has none. Optimized in every build, like zstd.
if(CMAKE_SIZEOF_VOID_P EQUAL 8)
  enable_language(CXX)
  set(BARQ_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../src/barq")
  add_library(barq OBJECT "${BARQ_DIR}/barq.cpp" "${BARQ_DIR}/diacritizer.cpp")
  set_target_properties(barq PROPERTIES POSITION_INDEPENDENT_CODE ON
          CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON CXX_EXTENSIONS OFF)
  target_include_directories(barq PUBLIC "${BARQ_DIR}")
  target_compile_options(barq PRIVATE -O2 -ffunction-sections -fdata-sections)
  set(BARQ_OBJECTS $<TARGET_OBJECTS:barq>)
endif()

add_library(ttsespeak SHARED
        jni/eSpeakService.c
        jni/piperPhonemizer.c
        jni/japanese.c
        jni/hangulPinyin.c
        jni/bzip2Stream.c
        jni/crashNote.c
        $<TARGET_OBJECTS:zstddec>
        $<TARGET_OBJECTS:bz2dec>
        ${BARQ_OBJECTS}
        )
# SONIC_DIR: the Piper path time-stretches its audio with the libsonic that
# is already linked into espeak-ng (see nativeSonicStretch), so only the
# header is needed here.
target_include_directories(ttsespeak PRIVATE
        include
        jni
        "${SONIC_DIR}"
        "${ZSTD_DIR}"
        "${BZIP2_DIR}"
)
if(BARQ_OBJECTS)
  target_compile_definitions(ttsespeak PRIVATE HAVE_BARQ)
  target_include_directories(ttsespeak PRIVATE "${BARQ_DIR}")
endif()
target_link_libraries(ttsespeak PRIVATE
        espeak-ng ${A_LOG} ${A_ANDROID}
)
# Export only the JNI entry points; see ttsespeak.map. --gc-sections drops
# what no JNI entry reaches (the bzip2 compressor above depends on it);
# exported dynamic symbols are GC roots, verified in the built .so.
target_link_options(ttsespeak PRIVATE
        "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/ttsespeak.map"
        "-Wl,--gc-sections"
)
set_property(TARGET ttsespeak APPEND PROPERTY LINK_DEPENDS
        ${CMAKE_CURRENT_SOURCE_DIR}/ttsespeak.map
)
