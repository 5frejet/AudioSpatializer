cmake_minimum_required(VERSION 3.22.1)

project("audio_engine")

# Oboe
find_package(oboe REQUIRED CONFIG)

# TensorFlow Lite
find_package(TensorFlowLite REQUIRED CONFIG)

add_library(${CMAKE_PROJECT_NAME} SHARED
    # List C++ source files here
    jni_bridge.cpp
    AudioEngine.cpp
    UpmixDsp.cpp
)

target_link_libraries(${CMAKE_PROJECT_NAME}
    # List libraries to link against
    android
    log
    oboe::oboe
    tensorflow-lite
)
