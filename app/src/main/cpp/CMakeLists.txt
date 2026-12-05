# v172 — Whisper (whisper.cpp) para o reconhecimento de comando do Hey Up.
# O código do whisper.cpp é baixado na compilação (versão fixa), não fica no repositório.
cmake_minimum_required(VERSION 3.22.1)

# O APK de produção é um build "debug" (sem a flag debuggable). Sem isto o whisper sairia com -O0
# e ficaria MUITO lento no carro. Força otimização máxima sempre.
set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)

project(ubydwhisper C CXX)

set(CMAKE_C_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG")
add_compile_options(-O3)

include(FetchContent)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2           OFF CACHE BOOL "" FORCE)
set(WHISPER_CURL           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP            OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE            OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL        OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS      OFF CACHE BOOL "" FORCE)

FetchContent_Declare(whisper
    URL https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v1.9.6.tar.gz
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE)
FetchContent_MakeAvailable(whisper)

add_library(ubydwhisper SHARED whisper_jni.cpp)
target_link_libraries(ubydwhisper whisper log android)
