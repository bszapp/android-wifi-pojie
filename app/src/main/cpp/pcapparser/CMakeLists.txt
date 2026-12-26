cmake_minimum_required(VERSION 3.22.1)
project(pcapparser LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(ANDROID)
    # Apply size options only to the parser and its private dependencies.
    add_compile_options($<$<COMPILE_LANGUAGE:C,CXX>:-Oz>
        $<$<NOT:$<CONFIG:Debug>>:-g0>
        $<$<AND:$<COMPILE_LANGUAGE:C,CXX>,$<NOT:$<CONFIG:Debug>>>:-flto>
        -ffunction-sections -fdata-sections -fvisibility=hidden
        $<$<COMPILE_LANGUAGE:CXX>:-fvisibility-inlines-hidden>)
    list(PREPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_SOURCE_DIR}/cmake/android")
endif()
find_package(OpenSSL 3.0 MODULE REQUIRED COMPONENTS Crypto)
find_package(Threads REQUIRED)
find_package(ZLIB REQUIRED)
add_subdirectory(third_party)

# Generate immutable HTTP charset tables on the build host. Android 24 has no public iconv.
find_program(PCAP_HOST_PYTHON NAMES python3 REQUIRED NO_CMAKE_FIND_ROOT_PATH)
set(PCAP_HTTP_TABLES "${CMAKE_CURRENT_BINARY_DIR}/http_charsets.inc")
add_custom_command(OUTPUT "${PCAP_HTTP_TABLES}"
    COMMAND "${PCAP_HOST_PYTHON}" -B "${CMAKE_CURRENT_SOURCE_DIR}/cmake/charset_tables.py" "${PCAP_HTTP_TABLES}"
    DEPENDS cmake/charset_tables.py VERBATIM)
add_library(pcapparser_core STATIC
    "${PCAP_HTTP_TABLES}"
    src/bytes.cpp src/pcap.cpp src/hc22000.cpp src/quota_vfs.cpp src/store.cpp src/conversation.cpp src/communication_query.cpp
    src/wire.cpp src/wifi_payload.cpp src/known_wpa.cpp src/known_keys.cpp src/handshake_display.cpp src/fragments.cpp src/http.cpp src/quic_initial.cpp src/protocols.cpp src/parser.cpp)
target_include_directories(pcapparser_core PUBLIC include PRIVATE src "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_options(pcapparser_core PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(pcapparser_core PUBLIC pcap_sqlite pcap_http pcap_json pcap_tins OpenSSL::Crypto Threads::Threads ZLIB::ZLIB)

add_library(pcapparser SHARED src/api.cpp src/command_line.cpp)
target_include_directories(pcapparser PUBLIC include PRIVATE src)
target_link_libraries(pcapparser PRIVATE pcapparser_core)
set_target_properties(pcapparser PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN YES)
target_link_options(pcapparser PRIVATE -Wl,--exclude-libs,ALL)

add_executable(pcapparser_cli src/main.cpp)
target_include_directories(pcapparser_cli PRIVATE src)
target_link_libraries(pcapparser_cli PRIVATE pcapparser pcap_json)

if(ANDROID)
    target_sources(pcapparser PRIVATE src/jni.cpp src/android_start.cpp src/android_start.S)
    target_link_options(pcapparser PRIVATE
        -Wl,-e,pcapparser_android_start -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
        -Wl,--gc-sections,--icf=safe,--pack-dyn-relocs=android
        $<$<NOT:$<CONFIG:Debug>>:-flto>
        $<$<NOT:$<CONFIG:Debug>>:-Wl,--strip-all>)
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
