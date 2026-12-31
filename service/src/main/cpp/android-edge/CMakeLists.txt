cmake_minimum_required(VERSION 3.22.1)
project(android_edge LANGUAGES C CXX)

set(core lwip/src/core)
add_library(edge_lwip STATIC
    ${core}/init.c ${core}/def.c ${core}/inet_chksum.c ${core}/ip.c
    ${core}/mem.c ${core}/memp.c ${core}/netif.c ${core}/pbuf.c
    ${core}/tcp.c ${core}/tcp_in.c ${core}/tcp_out.c ${core}/timeouts.c ${core}/udp.c
    ${core}/ipv4/ip4.c ${core}/ipv4/ip4_addr.c ${core}/ipv4/ip4_frag.c
    ${core}/ipv6/ip6.c ${core}/ipv6/ip6_addr.c ${core}/ipv6/ip6_frag.c
    ${core}/ipv6/icmp6.c ${core}/ipv6/nd6.c)
target_include_directories(edge_lwip PUBLIC . lwip/src/include)
# Dispatch after IP reassembly, before transport demultiplexing. Only the two
# IP translation units see these aliases. lwIP's transport code is unmodified.
set_source_files_properties(${core}/ipv4/ip4.c ${core}/ipv6/ip6.c PROPERTIES
    COMPILE_DEFINITIONS "tcp_input=edge_tcp_input;udp_input=edge_udp_input")

add_executable(android-edge main.cpp access.cpp convert.cpp)
target_compile_features(android-edge PRIVATE cxx_std_17)
target_compile_options(android-edge PRIVATE -Wall -Wextra -Werror)
target_link_libraries(android-edge PRIVATE edge_lwip)
if(ANDROID)
    target_link_options(android-edge PRIVATE -Wl,-z,max-page-size=16384 -Wl,--strip-all)
endif()
install(TARGETS android-edge RUNTIME DESTINATION service)
install(FILES lwip/COPYING DESTINATION service RENAME lwip-LICENSE.txt)
