cmake_minimum_required(VERSION 3.22.1)
project(pcapparser LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include(FetchContent)
if(ANDROID)
    include(cmake/android_crypto.cmake)
    set(_pcap_module_path "${CMAKE_MODULE_PATH}")
    list(PREPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_SOURCE_DIR}/cmake/android")
endif()
FetchContent_Declare(pcap_sqlite
    URL https://www.sqlite.org/2026/sqlite-amalgamation-3530300.zip
    URL_HASH SHA256=646421e12aac110282ef8cc68f1a62d4bb15fc7b8f09da0b53e29ee690500431)
FetchContent_Declare(pcap_json
    URL https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
    URL_HASH SHA256=42f6e95cad6ec532fd372391373363b62a14af6d771056dbfc86160e6dfff7aa)
FetchContent_Declare(pcap_tins
    URL https://github.com/mfontanini/libtins/archive/refs/tags/v4.5.tar.gz
    URL_HASH SHA256=6ff5fe1ada10daef8538743dccb9c9b3e19d05d028ffdc24838e62ff3fc55841)
FetchContent_Declare(pcap_http
    URL https://codeload.github.com/h2o/picohttpparser/tar.gz/dd573d8fa9264c646a400e96ce9f07dea6f156e4
    URL_HASH SHA256=242e0de712cbaf326a507028101916ab8310b34fd4eef112339c71fcbb02a753)
FetchContent_GetProperties(pcap_http)
if(NOT pcap_http_POPULATED)
    FetchContent_Populate(pcap_http)
endif()
FetchContent_GetProperties(pcap_sqlite)
if(NOT pcap_sqlite_POPULATED)
    FetchContent_Populate(pcap_sqlite)
endif()
set(JSON_BuildTests OFF CACHE BOOL "" FORCE)
set(JSON_Install OFF CACHE BOOL "" FORCE)
FetchContent_MakeAvailable(pcap_json)
set(LIBTINS_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LIBTINS_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LIBTINS_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(LIBTINS_ENABLE_PCAP OFF CACHE BOOL "" FORCE)
set(LIBTINS_ENABLE_WPA2 ON CACHE BOOL "" FORCE)
set(LIBTINS_ENABLE_TCPIP ON CACHE BOOL "" FORCE)
set(LIBTINS_ENABLE_ACK_TRACKER OFF CACHE BOOL "" FORCE)
set(LIBTINS_ENABLE_TCP_STREAM_CUSTOM_DATA OFF CACHE BOOL "" FORCE)
set(_pcap_disable_boost "${CMAKE_DISABLE_FIND_PACKAGE_Boost}")
set(CMAKE_DISABLE_FIND_PACKAGE_Boost TRUE)
FetchContent_MakeAvailable(pcap_tins)
set(CMAKE_DISABLE_FIND_PACKAGE_Boost "${_pcap_disable_boost}")
if(ANDROID)
    set(CMAKE_MODULE_PATH "${_pcap_module_path}")
    add_dependencies(tins pcap_android_crypto_build)
    set(PCAP_CRYPTO_TARGET pcap_android_crypto)
else()
    find_package(OpenSSL REQUIRED COMPONENTS Crypto)
    set(PCAP_CRYPTO_TARGET OpenSSL::Crypto)
endif()
find_package(Threads REQUIRED)
find_package(ZLIB REQUIRED)

add_library(pcap_sqlite STATIC "${pcap_sqlite_SOURCE_DIR}/sqlite3.c")
target_include_directories(pcap_sqlite PUBLIC "${pcap_sqlite_SOURCE_DIR}")
target_compile_definitions(pcap_sqlite PRIVATE
    SQLITE_THREADSAFE=1 SQLITE_DEFAULT_MEMSTATUS=1 SQLITE_ENABLE_FTS5
    SQLITE_OMIT_LOAD_EXTENSION SQLITE_OMIT_SHARED_CACHE SQLITE_OMIT_DEPRECATED
    SQLITE_TEMP_STORE=3 SQLITE_DEFAULT_WAL_SYNCHRONOUS=1)
target_link_libraries(pcap_sqlite PUBLIC ${CMAKE_DL_LIBS} m)

add_library(pcap_http STATIC "${pcap_http_SOURCE_DIR}/picohttpparser.c")
target_include_directories(pcap_http PUBLIC "${pcap_http_SOURCE_DIR}")

# Generate immutable HTTP charset tables on the build host. Android 24 has no public iconv.
find_program(PCAP_HOST_PYTHON NAMES python3 REQUIRED NO_CMAKE_FIND_ROOT_PATH)
set(PCAP_HTTP_TABLES "${CMAKE_CURRENT_BINARY_DIR}/http_charsets.inc")
add_custom_command(OUTPUT "${PCAP_HTTP_TABLES}"
    COMMAND "${PCAP_HOST_PYTHON}" -B "${CMAKE_CURRENT_SOURCE_DIR}/cmake/charset_tables.py" "${PCAP_HTTP_TABLES}"
    DEPENDS cmake/charset_tables.py VERBATIM)
add_library(pcapparser_core STATIC
    "${PCAP_HTTP_TABLES}"
    src/bytes.cpp src/pcap.cpp src/hc22000.cpp src/quota_vfs.cpp src/store.cpp src/communication_query.cpp
    src/wire.cpp src/wifi_payload.cpp src/known_wpa.cpp src/known_keys.cpp src/handshake_display.cpp src/fragments.cpp src/http.cpp src/quic_initial.cpp src/protocols.cpp src/parser.cpp)
target_include_directories(pcapparser_core PUBLIC include PRIVATE src "${CMAKE_CURRENT_BINARY_DIR}")
target_include_directories(pcapparser_core SYSTEM PUBLIC "${pcap_tins_SOURCE_DIR}/include")
target_compile_options(pcapparser_core PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(pcapparser_core PUBLIC pcap_sqlite pcap_http nlohmann_json::nlohmann_json tins ${PCAP_CRYPTO_TARGET} Threads::Threads ZLIB::ZLIB)

add_library(pcapparser SHARED src/api.cpp src/command_line.cpp)
target_include_directories(pcapparser PUBLIC include PRIVATE src)
target_link_libraries(pcapparser PRIVATE pcapparser_core)
set_target_properties(pcapparser PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN YES)
target_link_options(pcapparser PRIVATE -Wl,--exclude-libs,ALL)

add_executable(pcapparser_cli src/main.cpp)
target_include_directories(pcapparser_cli PRIVATE src)
target_link_libraries(pcapparser_cli PRIVATE pcapparser nlohmann_json::nlohmann_json)

if(ANDROID)
    target_sources(pcapparser PRIVATE src/jni.cpp src/android_start.cpp src/android_start.S)
    target_link_options(pcapparser PRIVATE -Wl,-e,pcapparser_android_start -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
    if(DEFINED OUTPUT_ABI_DIR)
        set_target_properties(pcapparser PROPERTIES LIBRARY_OUTPUT_DIRECTORY "${OUTPUT_ABI_DIR}")
    endif()
else()
    include(CTest)
    if(BUILD_TESTING)
        add_executable(pcapparser_tests tests/core_test.cpp)
        target_include_directories(pcapparser_tests PRIVATE src)
        target_link_libraries(pcapparser_tests PRIVATE pcapparser_core)
        add_test(NAME pcapparser_core COMMAND pcapparser_tests)
        add_executable(pcapparser_malformed_tests tests/malformed_test.cpp)
        target_include_directories(pcapparser_malformed_tests PRIVATE src)
        target_link_libraries(pcapparser_malformed_tests PRIVATE pcapparser_core)
        add_test(NAME pcapparser_malformed COMMAND pcapparser_malformed_tests)
        add_executable(pcapparser_query_tests tests/query_test.cpp)
        target_include_directories(pcapparser_query_tests PRIVATE src)
        target_link_libraries(pcapparser_query_tests PRIVATE pcapparser_core)
        add_test(NAME pcapparser_queries COMMAND pcapparser_query_tests)
        add_executable(pcapparser_state_tests tests/state_test.cpp)
        target_include_directories(pcapparser_state_tests PRIVATE src)
        target_link_libraries(pcapparser_state_tests PRIVATE pcapparser_core)
        add_test(NAME pcapparser_states COMMAND pcapparser_state_tests)
        add_executable(pcapparser_quota_tests tests/quota_test.cpp)
        target_include_directories(pcapparser_quota_tests PRIVATE src)
        target_link_libraries(pcapparser_quota_tests PRIVATE pcapparser_core)
        add_test(NAME pcapparser_quota COMMAND pcapparser_quota_tests)
    endif()
endif()
