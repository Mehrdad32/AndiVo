cmake_minimum_required(VERSION 3.22.1)
project(andivo_native LANGUAGES C CXX)

set(TINYASR_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../native/tinyasr")
set(TINYASR_ARCHIVE "${TINYASR_ROOT}/target/aarch64-linux-android/release/libtinyasr.a")

if(NOT EXISTS "${TINYASR_ARCHIVE}")
    message(FATAL_ERROR "TinyASR static library missing. Run the native-build workflow step first.")
endif()

add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES IMPORTED_LOCATION "${TINYASR_ARCHIVE}")

add_library(andivo_native SHARED native_asr.cpp)
target_include_directories(andivo_native PRIVATE "${TINYASR_ROOT}/include")

find_library(log-lib log)
find_library(android-lib android)
find_library(dl-lib dl)
find_library(m-lib m)
find_library(z-lib z)

target_link_libraries(andivo_native
    tinyasr
    ${log-lib}
    ${android-lib}
    ${dl-lib}
    ${m-lib}
    ${z-lib}
)
