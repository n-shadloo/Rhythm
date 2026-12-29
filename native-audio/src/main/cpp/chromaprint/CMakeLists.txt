# Chromaprint 1.6.2 with bundled KissFFT and avresample. See assets/licenses/chromaprint.
add_library(rhythm_fingerprint SHARED
    ../fingerprint_jni.cpp
    chromaprint.cpp
    audio_processor.cpp
    avresample/resample2.c
    chroma.cpp
    chroma_filter.cpp
    fft.cpp
    fft_lib_kissfft.cpp
    3rdparty/kissfft/kiss_fft.c
    3rdparty/kissfft/kiss_fftr.c
    fingerprinter.cpp
    fingerprinter_configuration.cpp
    fingerprint_calculator.cpp
    fingerprint_compressor.cpp
    fingerprint_decompressor.cpp
    fingerprint_matcher.cpp
    silence_remover.cpp
    simhash.cpp
    utils/base64.cpp
)
target_include_directories(rhythm_fingerprint PRIVATE . 3rdparty/kissfft)
target_compile_definitions(rhythm_fingerprint PRIVATE
    USE_KISSFFT=1 USE_INTERNAL_AVRESAMPLE=1 HAVE_ROUND=1 HAVE_LRINTF=1 NDEBUG)
set_target_properties(rhythm_fingerprint PROPERTIES
    C_VISIBILITY_PRESET hidden CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
