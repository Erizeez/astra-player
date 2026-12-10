cmake_minimum_required(VERSION 3.22.1)
project(astv_xr_player LANGUAGES CXX)

find_package(OpenXR REQUIRED CONFIG)

add_library(astv_xr_player SHARED
    jni_player_bridge.cpp
    astv_xr_session.cpp
    astv_gl_renderer.cpp
)

target_compile_features(astv_xr_player PRIVATE cxx_std_17)

target_link_libraries(astv_xr_player
    PRIVATE
        OpenXR::openxr_loader
        android
        log
        EGL
        GLESv3
)
