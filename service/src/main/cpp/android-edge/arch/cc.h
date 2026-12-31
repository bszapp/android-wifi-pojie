#pragma once

#include <arpa/inet.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/types.h>

#define LWIP_RAND() arc4random()
#define LWIP_PLATFORM_DIAG(x) ((void)0)
#define LWIP_PLATFORM_ASSERT(msg) do { fprintf(stderr, "lwIP: %s\n", msg); abort(); } while (0)
