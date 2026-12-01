cmake_minimum_required(VERSION 3.22.1)
project(narratr_audio LANGUAGES C)

add_subdirectory(lame)

add_library(narratr_mp3 SHARED narratr_mp3.c)
target_link_libraries(narratr_mp3 PRIVATE mp3lame)

if(ANDROID)
    enable_language(CXX)
    add_library(narratr_speech SHARED narratr_speech.cpp narratr_noise_fft.cpp deepfilternet/df3.cpp)
    target_link_libraries(narratr_speech PRIVATE android)
    target_compile_features(narratr_speech PRIVATE cxx_std_17)
    target_compile_options(narratr_speech PRIVATE -O3 -fvisibility=hidden)
    # Keep the native FFT's multiply and add rounding identical to the Kotlin FFT.
    set_source_files_properties(narratr_noise_fft.cpp PROPERTIES COMPILE_OPTIONS -ffp-contract=off)
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        target_sources(narratr_speech PRIVATE deepfilternet/dotprod_arm64.cpp)
        set_source_files_properties(deepfilternet/dotprod_arm64.cpp PROPERTIES
            COMPILE_OPTIONS -march=armv8.2-a+dotprod)
    endif()
endif()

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
