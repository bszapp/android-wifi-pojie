if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "pcapparser must use a project-supported Android ABI")
endif()

include(ExternalProject)
find_package(Perl REQUIRED)
find_program(PCAP_MAKE NAMES gmake make REQUIRED NO_CMAKE_FIND_ROOT_PATH)
FetchContent_Declare(pcap_openssl
    URL https://www.openssl.org/source/openssl-3.5.10.tar.gz
    URL_HASH SHA256=809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03)
FetchContent_GetProperties(pcap_openssl)
if(NOT pcap_openssl_POPULATED)
    FetchContent_Populate(pcap_openssl)
endif()

set(PCAP_CRYPTO_BINARY "${CMAKE_CURRENT_BINARY_DIR}/openssl")
set(PCAP_CRYPTO_INCLUDE "${PCAP_CRYPTO_BINARY}/include;${pcap_openssl_SOURCE_DIR}/include")
set(PCAP_CRYPTO_ARCHIVE "${PCAP_CRYPTO_BINARY}/libcrypto.a")
get_filename_component(_pcap_toolchain "${CMAKE_C_COMPILER}" DIRECTORY)
set(_pcap_crypto_env "ANDROID_NDK_ROOT=${CMAKE_ANDROID_NDK}" "PATH=${_pcap_toolchain}:$ENV{PATH}")
file(MAKE_DIRECTORY "${PCAP_CRYPTO_BINARY}/include")
ExternalProject_Add(pcap_android_crypto_build
    SOURCE_DIR "${pcap_openssl_SOURCE_DIR}"
    BINARY_DIR "${PCAP_CRYPTO_BINARY}"
    CONFIGURE_COMMAND "${CMAKE_COMMAND}" -E env ${_pcap_crypto_env}
        "${PERL_EXECUTABLE}" "${pcap_openssl_SOURCE_DIR}/Configure" android-arm64
        -D__ANDROID_API__=24 no-shared no-tests no-apps no-docs no-module no-pinshared
        -fPIC
    BUILD_COMMAND "${CMAKE_COMMAND}" -E env ${_pcap_crypto_env}
        "${PCAP_MAKE}" -j4 build_libs
    LOG_CONFIGURE TRUE
    LOG_BUILD TRUE
    LOG_OUTPUT_ON_FAILURE TRUE
    BUILD_BYPRODUCTS "${PCAP_CRYPTO_ARCHIVE}" "${PCAP_CRYPTO_BINARY}/libssl.a"
    INSTALL_COMMAND "")
add_library(pcap_android_crypto STATIC IMPORTED)
set_target_properties(pcap_android_crypto PROPERTIES
    IMPORTED_LOCATION "${PCAP_CRYPTO_ARCHIVE}"
    INTERFACE_INCLUDE_DIRECTORIES "${PCAP_CRYPTO_INCLUDE}"
    INTERFACE_LINK_LIBRARIES "${CMAKE_DL_LIBS}")
add_dependencies(pcap_android_crypto pcap_android_crypto_build)
