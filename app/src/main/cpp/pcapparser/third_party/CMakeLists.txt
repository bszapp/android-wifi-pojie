add_library(pcap_sqlite STATIC sqlite/sqlite3.c)
target_include_directories(pcap_sqlite PUBLIC sqlite)
target_compile_definitions(pcap_sqlite PRIVATE
    SQLITE_THREADSAFE=1 SQLITE_DEFAULT_MEMSTATUS=1 SQLITE_ENABLE_FTS5
    SQLITE_OMIT_LOAD_EXTENSION SQLITE_OMIT_SHARED_CACHE SQLITE_OMIT_DEPRECATED
    SQLITE_TEMP_STORE=3 SQLITE_DEFAULT_WAL_SYNCHRONOUS=1)
target_link_libraries(pcap_sqlite PUBLIC ${CMAKE_DL_LIBS} m)

add_library(pcap_http STATIC picohttpparser/picohttpparser.c)
target_include_directories(pcap_http PUBLIC picohttpparser)

add_library(pcap_json INTERFACE)
target_include_directories(pcap_json SYSTEM INTERFACE json)

# Keep the pinned libtins configuration private to this build tree.
set(TINS_VERSION_MAJOR 4)
set(TINS_VERSION_MINOR 5)
set(TINS_VERSION_PATCH 0)
set(TINS_HAVE_CXX11 ON)
set(TINS_HAVE_DOT11 ON)
set(TINS_HAVE_TCPIP ON)
set(TINS_HAVE_GCC_BUILTIN_SWAP ON)
set(TINS_HAVE_WPA2_DECRYPTION ON)
set(TINS_HAVE_WPA2_CALLBACKS ON)
configure_file(libtins/include/tins/config.h.in include/tins/config.h)
add_library(pcap_tins STATIC
    libtins/src/address_range.cpp
    libtins/src/arp.cpp
    libtins/src/bootp.cpp
    libtins/src/crypto.cpp
    libtins/src/detail/address_helpers.cpp
    libtins/src/detail/icmp_extension_helpers.cpp
    libtins/src/detail/pdu_helpers.cpp
    libtins/src/detail/sequence_number_helpers.cpp
    libtins/src/dhcp.cpp
    libtins/src/dns.cpp
    libtins/src/dot11/dot11_assoc.cpp
    libtins/src/dot11/dot11_auth.cpp
    libtins/src/dot11/dot11_base.cpp
    libtins/src/dot11/dot11_beacon.cpp
    libtins/src/dot11/dot11_control.cpp
    libtins/src/dot11/dot11_data.cpp
    libtins/src/dot11/dot11_mgmt.cpp
    libtins/src/dot11/dot11_probe.cpp
    libtins/src/dot1q.cpp
    libtins/src/dot3.cpp
    libtins/src/eapol.cpp
    libtins/src/ethernetII.cpp
    libtins/src/handshake_capturer.cpp
    libtins/src/hw_address.cpp
    libtins/src/icmp.cpp
    libtins/src/icmp_extension.cpp
    libtins/src/icmpv6.cpp
    libtins/src/ip.cpp
    libtins/src/ip_address.cpp
    libtins/src/ipsec.cpp
    libtins/src/ipv6.cpp
    libtins/src/ipv6_address.cpp
    libtins/src/llc.cpp
    libtins/src/memory_helpers.cpp
    libtins/src/mpls.cpp
    libtins/src/network_interface.cpp
    libtins/src/packet_sender.cpp
    libtins/src/pdu.cpp
    libtins/src/pdu_option.cpp
    libtins/src/pppoe.cpp
    libtins/src/radiotap.cpp
    libtins/src/rawpdu.cpp
    libtins/src/rsn_information.cpp
    libtins/src/snap.cpp
    libtins/src/stp.cpp
    libtins/src/tcp.cpp
    libtins/src/tcp_ip/data_tracker.cpp
    libtins/src/udp.cpp
    libtins/src/utils/checksum_utils.cpp
    libtins/src/utils/frequency_utils.cpp
    libtins/src/utils/radiotap_parser.cpp
    libtins/src/utils/radiotap_writer.cpp
    libtins/src/utils/routing_utils.cpp)
target_include_directories(pcap_tins SYSTEM PUBLIC
    "${CMAKE_CURRENT_BINARY_DIR}/include" libtins/include)
target_compile_definitions(pcap_tins PUBLIC TINS_STATIC)
target_compile_options(pcap_tins PRIVATE -Wno-deprecated-declarations)
target_link_libraries(pcap_tins PUBLIC OpenSSL::Crypto Threads::Threads)
