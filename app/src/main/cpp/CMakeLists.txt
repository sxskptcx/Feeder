cmake_minimum_required(VERSION 3.22.1)
project(feeder_llama LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_library(feeder_llama SHARED llama_jni.cpp)
    target_include_directories(
        feeder_llama
        PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/llama/include
    )

    # The prebuilt Snapdragon llama.cpp (OpenCL + Hexagon) lives in jniLibs.
    # Linking against it makes the loader resolve the same libllama.so at
    # runtime from the app's native library directory.
    add_library(llama SHARED IMPORTED)
    set_target_properties(
        llama
        PROPERTIES
            IMPORTED_LOCATION
            ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libllama.so
    )

    # Device enumeration lives in libggml, not libllama.
    add_library(ggml SHARED IMPORTED)
    set_target_properties(
        ggml
        PROPERTIES
            IMPORTED_LOCATION
            ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libggml.so
    )

    target_link_libraries(feeder_llama llama ggml android log)
else()
    # The accelerated libs are arm64-only. Other ABIs get an empty stub so the
    # universal APK still builds and NativeLlama reports itself unavailable.
    add_library(feeder_llama SHARED stub.cpp)
endif()
