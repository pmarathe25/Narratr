cmake_minimum_required(VERSION 3.22.1)
project(narratr_audio LANGUAGES C)

add_subdirectory(lame)

add_library(narratr_mp3 SHARED narratr_mp3.c)
target_link_libraries(narratr_mp3 PRIVATE mp3lame)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_library(narratr_dsp SHARED true_peak.c hexagon/waveform_host.c)
    target_link_libraries(narratr_dsp PRIVATE dl)
    # Compare both waveform kernels at the same optimization level in device tests.
    set_source_files_properties(hexagon/waveform_host.c PROPERTIES COMPILE_OPTIONS -O3)
    # Match the Kotlin interpolation's separate multiply and add operations.
    target_compile_options(narratr_dsp PRIVATE -ffp-contract=off)
endif()

if(NOT ANDROID)
    find_package(JNI REQUIRED)
    target_include_directories(narratr_mp3 PRIVATE ${JNI_INCLUDE_DIRS})
endif()
