# Ship the inference engine, never the weights. Keep the executable portable
# across machines rather than targeting the release runner's CPU.
function(sos_add_whisper)
    set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
    set(BUILD_SHARED_LIBS OFF)
    set(WHISPER_BUILD_TESTS OFF)
    set(WHISPER_BUILD_EXAMPLES OFF)
    set(WHISPER_BUILD_SERVER OFF)
    set(GGML_NATIVE OFF)
    foreach(instruction SSE42 F16C FMA BMI2 AVX AVX2)
        set(GGML_${instruction} OFF)
    endforeach()
    set(GGML_OPENMP OFF)
    set(GGML_METAL_EMBED_LIBRARY ON)
    FetchContent_Declare(whisper
        URL https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.8.4
        URL_HASH SHA256=b26f30e52c095ccb75da40b168437736605eb280de57381887bf9e2b65f31e66
        EXCLUDE_FROM_ALL)
    FetchContent_MakeAvailable(whisper)
endfunction()
sos_add_whisper()
