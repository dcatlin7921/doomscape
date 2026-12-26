cmake_minimum_required(VERSION 3.22)
project(doomscape C CXX)
set(CMAKE_CXX_STANDARD 17)
# Keep source locations useful in diagnostics without embedding local paths.
get_filename_component(APP_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${APP_ROOT}=."
                    "-ffile-prefix-map=${CMAKE_ANDROID_NDK}=ndk")
set(ENGINE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../build/engine/vendor/autodoom")
set(SDL2_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../build/engine/vendor/SDL2")
set(SDL_MIXER_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../build/engine/vendor/SDL_mixer")
set(SDL_NET_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../build/engine/vendor/SDL_net")

# All three SDL libraries must agree on shared vs static, otherwise CMake
# rejects the INTERFACE_SDL2_SHARED property mismatch at generate time.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SDL_SHARED OFF CACHE BOOL "" FORCE)
set(SDL_STATIC ON CACHE BOOL "" FORCE)
set(SDL_TEST OFF CACHE BOOL "" FORCE)
# SDL's sources are extracted without their own .git directory. Its fallback
# git describe would otherwise identify the enclosing wallpaper checkout.
set(SDL_PINS "${APP_ROOT}/runtime/sources.json")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${SDL_PINS}")
file(READ "${SDL_PINS}" PINNED_SOURCES)
string(JSON SDL_SOURCE_VERSION GET "${PINNED_SOURCES}" SDL2 1)
add_subdirectory(${SDL2_ROOT} ${CMAKE_BINARY_DIR}/sdl2)
set(SDL2MIXER_SAMPLES OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_VENDORED OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_VORBIS OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_MIDI OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_MP3 OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_OPUS OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_FLAC OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_MOD OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_WAVPACK OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_GME OFF CACHE BOOL "" FORCE)
set(SDL2MIXER_WAVE OFF CACHE BOOL "" FORCE)
add_subdirectory(${SDL_MIXER_ROOT} ${CMAKE_BINARY_DIR}/sdl_mixer)
set(SDL2NET_SAMPLES OFF CACHE BOOL "" FORCE)
add_subdirectory(${SDL_NET_ROOT} ${CMAKE_BINARY_DIR}/sdl_net)

set(SDL2_INCLUDE_DIR ${SDL2_ROOT}/include)
set(SDL2_LIBRARY SDL2)
set(SDL2_MIXER_INCLUDE_DIR ${SDL_MIXER_ROOT}/include)
set(SDL2_MIXER_LIBRARY SDL2_mixer)
set(SDL2_NET_INCLUDE_DIR ${SDL_NET_ROOT})
set(SDL2_NET_LIBRARY SDL2_net)

# Vendored libraries
# CMake 4 dropped pre-3.5 policy compatibility. The pinned ACSVM and
# compression sources still declare older minimum versions.
if(CMAKE_VERSION VERSION_GREATER_EQUAL 4.0 AND NOT DEFINED CMAKE_POLICY_VERSION_MINIMUM)
    set(CMAKE_POLICY_VERSION_MINIMUM 3.5)
endif()
set(ACSVM_NOFLAGS ON CACHE BOOL "" FORCE)
set(ACSVM_SHARED OFF CACHE BOOL "" FORCE)
add_subdirectory(${ENGINE_ROOT}/acsvm ${CMAKE_BINARY_DIR}/acsvm)
# The Android entry point always uses -nosound. Omit optional music
# decoders so their embedded instrument banks never enter the wallpaper.
add_subdirectory(${ENGINE_ROOT}/zlib ${CMAKE_BINARY_DIR}/zlib)
add_subdirectory(${ENGINE_ROOT}/libpng ${CMAKE_BINARY_DIR}/libpng)

# Compile the engine's source files directly into a static library
set(ENGINE_SRC ${ENGINE_ROOT}/source)
file(GLOB ETERNITY_SOURCES ${ENGINE_SRC}/*.cpp)
file(GLOB CONFUSE_SOURCES ${ENGINE_SRC}/Confuse/*.cpp)
file(GLOB TEXTSCREEN_SOURCES ${ENGINE_SRC}/textscreen/*.c)
file(GLOB HAL_SOURCES ${ENGINE_SRC}/hal/*.cpp)
file(GLOB GL_SOURCES ${ENGINE_SRC}/gl/*.cpp)
file(GLOB SDL_SOURCES ${ENGINE_SRC}/sdl/*.cpp)
file(GLOB AUTODOOM_SOURCES ${ENGINE_SRC}/autodoom/*.cpp)
file(GLOB AUTODOOM_GLBSP_SOURCES ${ENGINE_SRC}/autodoom/glbsp/*.c)
file(GLOB LINUX_SOURCES ${ENGINE_SRC}/linux/*.cpp)

add_library(doomengine STATIC
    ${ETERNITY_SOURCES} ${CONFUSE_SOURCES} ${TEXTSCREEN_SOURCES}
    ${HAL_SOURCES} ${GL_SOURCES} ${SDL_SOURCES} ${AUTODOOM_SOURCES}
    ${AUTODOOM_GLBSP_SOURCES} ${LINUX_SOURCES})
target_include_directories(doomengine PRIVATE
    ${ENGINE_SRC} ${ENGINE_SRC}/Confuse ${ENGINE_SRC}/textscreen
    ${ENGINE_SRC}/hal ${ENGINE_SRC}/gl ${ENGINE_SRC}/sdl
    ${ENGINE_SRC}/autodoom ${ENGINE_SRC}/autodoom/glbsp ${ENGINE_SRC}/linux
    ${ENGINE_ROOT}/acsvm ${ENGINE_ROOT}/libpng ${ENGINE_ROOT}/zlib
    ${SDL2_ROOT}/include)
target_compile_definitions(doomengine PRIVATE
    -DR_LINKEDPORTALS -D_SDL_VER -D_CONSOLE -DLINUX)
target_link_libraries(doomengine PUBLIC SDL2-static SDL2_mixer SDL2_net acsvm png_static android log EGL GLESv2)

# JNI shared library for the Android app
add_library(doomscape SHARED
    source/android_jni.cpp
    source/hal/i_androidvideo.cpp)
target_include_directories(doomscape PRIVATE ${ENGINE_SRC} ${ENGINE_SRC}/hal ${ENGINE_SRC}/sdl ${SDL2_ROOT}/include)
target_compile_definitions(doomscape PRIVATE -DLINUX)
target_link_libraries(doomscape doomengine android log EGL GLESv2)
