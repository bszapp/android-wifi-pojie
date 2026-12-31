#pragma once

// All lwIP callbacks, timers and socket events run on the same poll loop.
#define NO_SYS 1
#define SYS_LIGHTWEIGHT_PROT 0
#define LWIP_SOCKET 0
#define LWIP_NETCONN 0
#define LWIP_STATS 0
#define LWIP_SINGLE_NETIF 1
#define LWIP_ARP 0
#define LWIP_ETHERNET 0
#define LWIP_IPV4 1
#define LWIP_IPV6 1
#define IPV6_FRAG_COPYHEADER 1
#define LWIP_IPV6_AUTOCONFIG 0
#define LWIP_IPV6_SEND_ROUTER_SOLICIT 0
#define LWIP_IPV6_MLD 0
#define LWIP_IPV6_DUP_DETECT_ATTEMPTS 0
#define LWIP_IPV6_NUM_ADDRESSES 1
#define LWIP_IPV6_SCOPES 0
#define LWIP_ICMP 0
#define LWIP_TCP 1
#define LWIP_UDP 1
#define MEM_ALIGNMENT 8
#define MEM_LIBC_MALLOC 1
#define MEMP_MEM_MALLOC 1
#define TCP_MSS 1440
#define TCP_WND 65535
#define TCP_SND_BUF 65535
#define TCP_QUEUE_OOSEQ 1
#define TCP_OOSEQ_MAX_BYTES TCP_WND
#define LWIP_TCP_PCB_NUM_EXT_ARGS 1
#define IP_REASS_MAX_PBUFS 128
#define LWIP_HOOK_TCP_ISN(local, lport, remote, rport) LWIP_RAND()
#define LWIP_DONT_PROVIDE_BYTEORDER_FUNCTIONS
