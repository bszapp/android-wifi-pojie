include("${CMAKE_CURRENT_LIST_DIR}/../android_crypto.cmake")
add_library(OpenSSL::Crypto ALIAS pcap_android_crypto)
set(OPENSSL_VERSION "3.5.10")
set(OpenSSL_Crypto_FOUND TRUE)
include(FindPackageHandleStandardArgs)
find_package_handle_standard_args(OpenSSL REQUIRED_VARS OPENSSL_VERSION
    VERSION_VAR OPENSSL_VERSION HANDLE_COMPONENTS)
