/* SPDX-License-Identifier: MIT */
#ifndef WPAPSK_SHA_H
#define WPAPSK_SHA_H

#include <stddef.h>
#include <stdint.h>

#define SHA_CBLOCK 64
#define SHA_LBLOCK 16
#define SHA_DIGEST_LENGTH 20

typedef struct {
    uint32_t h0, h1, h2, h3, h4;
    uint64_t total;
    unsigned int count;
    unsigned char buffer[SHA_CBLOCK];
} SHA_CTX;

#define SHA_H0 h0
#define SHA_H1 h1
#define SHA_H2 h2
#define SHA_H3 h3
#define SHA_H4 h4

void wpapsk_SHA1_Init(SHA_CTX *ctx);
void wpapsk_SHA1_Update(SHA_CTX *ctx, const void *data, size_t len);
void wpapsk_SHA1_Final(unsigned char digest[SHA_DIGEST_LENGTH], SHA_CTX *ctx);

#define SHA1_Init wpapsk_SHA1_Init
#define SHA1_Update wpapsk_SHA1_Update
#define SHA1_Final wpapsk_SHA1_Final

int wpapsk_sha1_hw_available(void);
void wpapsk_sha1_hw_blocks(uint32_t state[5], const unsigned char *data, size_t blocks);

#endif
