if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "pcapparser must use a project-supported Android ABI")
endif()

# Upstream android-arm64 configuration. All inputs are C or assembler source.
set(_crypto_dir "${CMAKE_CURRENT_LIST_DIR}/../third_party/openssl")
include("${_crypto_dir}/sources.cmake")
set(_crypto_asm BSAES_ASM KECCAK1600_ASM MD5_ASM SHA1_ASM SHA256_ASM SHA512_ASM VPAES_ASM)
foreach(_group IN ITEMS common symmetric montgomery)
    list(TRANSFORM _crypto_${_group} PREPEND "${_crypto_dir}/")
endforeach()
add_library(pcap_android_crypto STATIC
    ${_crypto_common} ${_crypto_symmetric} ${_crypto_montgomery})
# Match the per-object assembly defines used by OpenSSL's libcrypto build.
set_property(SOURCE ${_crypto_common} ${_crypto_symmetric} APPEND PROPERTY COMPILE_DEFINITIONS ${_crypto_asm})
set_property(SOURCE ${_crypto_common} ${_crypto_montgomery} APPEND PROPERTY COMPILE_DEFINITIONS OPENSSL_BN_ASM_MONT)
target_include_directories(pcap_android_crypto
    PUBLIC "${_crypto_dir}/include"
    PRIVATE "${_crypto_dir}" "${_crypto_dir}/crypto" "${_crypto_dir}/crypto/modes"
        "${_crypto_dir}/providers/common/include" "${_crypto_dir}/providers/common/include/prov"
        "${_crypto_dir}/providers/implementations/include" "${_crypto_dir}/providers/fips/include")
target_compile_definitions(pcap_android_crypto PRIVATE
    OPENSSL_CPUID_OBJ OPENSSL_USE_NODELETE OPENSSL_PIC OPENSSL_BUILDING_OPENSSL NDEBUG
    OPENSSLDIR="/usr/local/ssl" ENGINESDIR="/usr/local/lib/engines-3" MODULESDIR="/usr/local/lib/ossl-modules")
target_link_libraries(pcap_android_crypto PUBLIC ${CMAKE_DL_LIBS})
