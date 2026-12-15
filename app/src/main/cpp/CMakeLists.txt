cmake_minimum_required(VERSION 3.22.1)
project(mp3lame_jni C)

file(GLOB LAME_SRC ${CMAKE_CURRENT_SOURCE_DIR}/lame/*.c)

add_library(mp3lame_jni SHARED lame_jni.c ${LAME_SRC})
target_include_directories(mp3lame_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/lame)
target_compile_definitions(mp3lame_jni PRIVATE HAVE_CONFIG_H)
target_compile_options(mp3lame_jni PRIVATE -O3 -ffast-math -w)
target_link_options(mp3lame_jni PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(mp3lame_jni m log)
