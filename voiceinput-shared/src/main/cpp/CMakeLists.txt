# Live dictation engine for the voice panel.
#
# Builds one self-contained library, liblive_dictation.so, holding transcribe.cpp
# (the speech engine) and its own copy of ggml, linked statically. It is kept
# separate from the keyboard's main native library on purpose: that library
# carries its own, older ggml for the built-in Whisper models, and the two
# copies must never see each other's symbols. Hidden visibility plus
# --exclude-libs keeps everything but the JNI entry points private.
cmake_minimum_required(VERSION 3.22)

# Always optimised, even inside a debug build of the app: unoptimised, the
# models run many times slower than real time and dictation is unusable.
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)

project(live_dictation C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# The fork ships arm64 only (see abiFilters in build.gradle). Every arm64 phone
# since about 2018 has these CPU features, and the speech models are roughly
# twice as fast with them, so they are compiled in rather than detected at run
# time. Running on an older chip would crash at the first dictation.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_compile_options(-march=armv8.2-a+dotprod+fp16)
endif()

set(TRANSCRIBE_BUILD_SHARED   OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_INSTALL        OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE               OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP               OFF CACHE BOOL "" FORCE)

# The engine is downloaded at configure time, pinned to an exact commit
# (release v0.6.0), rather than copied into this repository. To move to a newer
# engine, change the commit here; nothing else refers to its version.
include(FetchContent)
FetchContent_Declare(transcribe_cpp
    GIT_REPOSITORY https://github.com/handy-computer/transcribe.cpp.git
    GIT_TAG        fcdf11ce393741db1bf7a84c9d3b6d74c6684866)
FetchContent_GetProperties(transcribe_cpp)
if(NOT transcribe_cpp_POPULATED)
    FetchContent_Populate(transcribe_cpp)
endif()
add_subdirectory(${transcribe_cpp_SOURCE_DIR} ${transcribe_cpp_BINARY_DIR} EXCLUDE_FROM_ALL)
# transcribe.cpp locates its public headers relative to the top-level project,
# which is only right when it is built on its own. Point it at them here
# instead of patching the upstream tree.
target_include_directories(transcribe PUBLIC ${transcribe_cpp_SOURCE_DIR}/include)

add_library(live_dictation SHARED live_dictation_jni.cpp)
target_link_libraries(live_dictation PRIVATE transcribe log)
target_link_options(live_dictation PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
