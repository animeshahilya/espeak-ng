cmake_minimum_required(VERSION 3.18...3.30)

# Builds this fork's libespeak-ng as one self-contained Windows DLL for the
# NVDA add-on: libsonic (rate boost) linked in, static C runtime, no
# command-line tool and no data step (buildEngine.py compiles the data once).
project(espeak-nvda C CXX)

set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded")
set(BUILD_SHARED_LIBS ON)

set(SONIC_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../src/sonic")
add_library(sonic OBJECT "${SONIC_DIR}/sonic.c")
target_include_directories(sonic PUBLIC "${SONIC_DIR}")
set(SONIC_LIB sonic)
set(SONIC_INC "${SONIC_DIR}")

set(BUILD_ESPEAK_NG_EXE OFF)
set(COMPILE_INTONATIONS OFF)
set(ENABLE_TESTS OFF)

add_subdirectory(../.. espeakng)

# Tells the driver when the sound device changed (outputDevice.c)
target_sources(espeak-ng PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/outputDevice.c")
target_link_libraries(espeak-ng PRIVATE ole32 synchronization)

# Natural voices (natural.c): ONNX Runtime binding, the Piper phonemizer the
# Android app uses, and libsonic, exported from the same DLL. ONNX Runtime is
# loaded at run time; only its C API header is needed here (buildEngine.py
# fetches it from the pinned NuGet package into ORT_INCLUDE).
if (ORT_INCLUDE)
  set(BARQ_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../src/barq")
  target_sources(espeak-ng PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/natural.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/../../android/jni/jni/piperPhonemizer.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/../../android/jni/jni/japanese.c"
    "${CMAKE_CURRENT_SOURCE_DIR}/../../android/jni/jni/hangulPinyin.c"
    "${BARQ_DIR}/barq.cpp"
    "${BARQ_DIR}/diacritizer.cpp")
  # Barq: Arabic vowel marks. No /arch:AVX2: older PCs run its plain code.
  set_source_files_properties("${BARQ_DIR}/barq.cpp" "${BARQ_DIR}/diacritizer.cpp"
    TARGET_DIRECTORY espeak-ng PROPERTIES COMPILE_OPTIONS "/utf-8;/EHsc;/std:c++17;/DBARQ_DLL")
  # Hangul in the source
  set_source_files_properties("${CMAKE_CURRENT_SOURCE_DIR}/../../android/jni/jni/hangulPinyin.c"
    TARGET_DIRECTORY espeak-ng PROPERTIES COMPILE_OPTIONS "/utf-8")
  target_include_directories(espeak-ng PRIVATE "${BARQ_DIR}")
  target_include_directories(espeak-ng PRIVATE "${ORT_INCLUDE}" "${SONIC_DIR}"
    "${CMAKE_CURRENT_SOURCE_DIR}/../../android/jni/jni")
endif()
