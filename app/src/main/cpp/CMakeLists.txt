cmake_minimum_required(VERSION 3.22.1)
project(narratr_audio LANGUAGES C)

add_subdirectory(lame)

add_library(narratr_mp3 SHARED narratr_mp3.c)
target_link_libraries(narratr_mp3 PRIVATE mp3lame)

if(NOT ANDROID)
    find_package(JNI REQUIRED)
    target_include_directories(narratr_mp3 PRIVATE ${JNI_INCLUDE_DIRS})
endif()

add_subdirectory(rnnoise)
