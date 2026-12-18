cmake_minimum_required(VERSION 3.22.1)
project(celldroidcrypto LANGUAGES C)

set(PKGCRYPTO_SOURCES
    pkg_cpu.c
    pkg_parallel.c
    pkg_sha1.c
    pkg_sha256.c
    pkg_debug_neon.c
    pkg_aes.c
    pkg_crypto_arm64.c
    pkg_han_ecdsa.c
    pkg_ed25519.c
    jni_bridge.c
)

add_library(celldroidcrypto SHARED ${PKGCRYPTO_SOURCES})
set_target_properties(celldroidcrypto PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED YES C_EXTENSIONS NO)
target_compile_options(celldroidcrypto PRIVATE -O3 -Wall -Wextra -pthread -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(celldroidcrypto PRIVATE -pthread -Wl,--gc-sections)

# As instruções ARMv8 Crypto ficam isoladas em uma única unidade de tradução, compilada com
# +crypto somente em arm64. O restante da biblioteca segue em armv8-a base (sem risco de SIGILL);
# o uso em runtime é protegido por getauxval(AT_HWCAP) + autoteste em pkg_cpu.c.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR CMAKE_SYSTEM_PROCESSOR MATCHES "^(aarch64|arm64|ARM64)$")
    set_source_files_properties(pkg_crypto_arm64.c PROPERTIES COMPILE_OPTIONS "-march=armv8-a+crypto")
endif()

if(ANDROID)
    target_compile_options(celldroidcrypto PRIVATE -fno-plt)
    if(ANDROID_ABI STREQUAL "armeabi-v7a")
        set_source_files_properties(
            pkg_aes.c pkg_sha1.c pkg_sha256.c pkg_debug_neon.c pkg_han_ecdsa.c pkg_ed25519.c
            PROPERTIES COMPILE_OPTIONS "-marm"
        )
    endif()
    target_link_options(celldroidcrypto PRIVATE -Wl,-z,max-page-size=16384 -Wl,--icf=safe -Wl,--as-needed)
    target_link_libraries(celldroidcrypto PRIVATE log)
else()
    find_package(JNI REQUIRED)
    target_include_directories(celldroidcrypto PRIVATE ${JNI_INCLUDE_DIRS})
endif()

# Somente esta unidade pode emitir instruções AES-NI.
if(ANDROID_ABI STREQUAL "x86_64" OR (NOT ANDROID AND CMAKE_SYSTEM_PROCESSOR MATCHES "x86_64|AMD64"))
    target_sources(celldroidcrypto PRIVATE pkg_crypto_x86.c)
    set_source_files_properties(pkg_crypto_x86.c PROPERTIES COMPILE_OPTIONS "-maes;-msse4.1")
endif()
