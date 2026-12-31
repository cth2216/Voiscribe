cmake_minimum_required(VERSION 3.22.1)
project(voiscribe_stt C CXX)

include(FetchContent)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# tinyasr: a Rust static library built by the Gradle task `buildTinyasr`.
add_library(voiscribe_tinyasr SHARED tinyasr_jni.cpp)
target_include_directories(voiscribe_tinyasr PRIVATE "${TINYASR_INCLUDE_DIR}")
target_link_libraries(voiscribe_tinyasr PRIVATE "${TINYASR_LIBRARY}" log m dl)

# whisper.cpp at the commit pinned in shared/schema/local_models.v1.json, linked statically.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod" CACHE STRING "" FORCE)
# The hash belongs to WHISPER_COMMIT: update both together.
FetchContent_Declare(whisper
    URL "https://github.com/ggml-org/whisper.cpp/archive/${WHISPER_COMMIT}.tar.gz"
    URL_HASH SHA256=089b898aa83b24a8321e0fd554eeb0967fb03dd687e27f6374c72d3363b5b429
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
FetchContent_MakeAvailable(whisper)

add_library(voiscribe_whisper SHARED whisper_jni.cpp)
target_link_libraries(voiscribe_whisper PRIVATE whisper log)
