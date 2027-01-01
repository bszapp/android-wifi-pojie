/* SPDX-License-Identifier: MIT */
#include "wpapsk_sha.h"
#include <string.h>

static inline uint32_t rol32(uint32_t x, unsigned int n)
{
    return (x << n) | (x >> (32 - n));
}

static inline uint32_t load_be32(const unsigned char *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static void wpapsk_sha1_scalar_blocks(uint32_t state[5], const unsigned char *data, size_t blocks)
{
    uint32_t w[80];

    for (size_t block = 0; block < blocks; block++) {
        for (int i = 0; i < 16; i++) w[i] = load_be32(data + i * 4);
        for (int i = 16; i < 80; i++)
            w[i] = rol32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);

        uint32_t a = state[0], b = state[1], c = state[2], d = state[3], e = state[4];
        for (int i = 0; i < 80; i++) {
            uint32_t f, g;
            if (i < 20) { f = (b & c) | (~b & d); g = 0x5a827999u; }
            else if (i < 40) { f = b ^ c ^ d; g = 0x6ed9eba1u; }
            else if (i < 60) { f = (b & c) | (b & d) | (c & d); g = 0x8f1bbcdcu; }
            else { f = b ^ c ^ d; g = 0xca62c1d6u; }
            uint32_t temp = rol32(a, 5) + f + e + g + w[i];
            e = d; d = c; c = rol32(b, 30); b = a; a = temp;
        }
        state[0] += a; state[1] += b; state[2] += c; state[3] += d; state[4] += e;
        data += SHA_CBLOCK;
    }
}

static void wpapsk_sha1_blocks(uint32_t state[5], const unsigned char *data, size_t blocks)
{
    if (wpapsk_sha1_hw_available()) wpapsk_sha1_hw_blocks(state, data, blocks);
    else wpapsk_sha1_scalar_blocks(state, data, blocks);
}

void wpapsk_SHA1_Init(SHA_CTX *ctx)
{
    ctx->h0 = 0x67452301u;
    ctx->h1 = 0xefcdab89u;
    ctx->h2 = 0x98badcfeu;
    ctx->h3 = 0x10325476u;
    ctx->h4 = 0xc3d2e1f0u;
    ctx->total = 0;
    ctx->count = 0;
}

void wpapsk_SHA1_Update(SHA_CTX *ctx, const void *data, size_t len)
{
    const unsigned char *p = data;
    ctx->total += len;
    if (ctx->count != 0) {
        size_t take = SHA_CBLOCK - ctx->count;
        if (take > len) take = len;
        memcpy(ctx->buffer + ctx->count, p, take);
        ctx->count += (unsigned int)take;
        p += take;
        len -= take;
        if (ctx->count == SHA_CBLOCK) {
            uint32_t state[5] = {ctx->h0, ctx->h1, ctx->h2, ctx->h3, ctx->h4};
            wpapsk_sha1_blocks(state, ctx->buffer, 1);
            ctx->h0 = state[0]; ctx->h1 = state[1]; ctx->h2 = state[2];
            ctx->h3 = state[3]; ctx->h4 = state[4];
            ctx->count = 0;
        }
    }
    if (len >= SHA_CBLOCK) {
        size_t blocks = len / SHA_CBLOCK;
        uint32_t state[5] = {ctx->h0, ctx->h1, ctx->h2, ctx->h3, ctx->h4};
        wpapsk_sha1_blocks(state, p, blocks);
        ctx->h0 = state[0]; ctx->h1 = state[1]; ctx->h2 = state[2];
        ctx->h3 = state[3]; ctx->h4 = state[4];
        p += blocks * SHA_CBLOCK;
        len -= blocks * SHA_CBLOCK;
    }
    if (len != 0) {
        memcpy(ctx->buffer, p, len);
        ctx->count = (unsigned int)len;
    }
}

void wpapsk_SHA1_Final(unsigned char digest[SHA_DIGEST_LENGTH], SHA_CTX *ctx)
{
    uint64_t bits = ctx->total << 3;
    unsigned char pad = 0x80;
    wpapsk_SHA1_Update(ctx, &pad, 1);
    unsigned char zero = 0;
    while (ctx->count != 56) wpapsk_SHA1_Update(ctx, &zero, 1);
    unsigned char length[8];
    for (int i = 0; i < 8; i++) length[i] = (unsigned char)(bits >> (56 - i * 8));
    wpapsk_SHA1_Update(ctx, length, 8);
    uint32_t out[5] = {ctx->h0, ctx->h1, ctx->h2, ctx->h3, ctx->h4};
    for (int i = 0; i < 5; i++) {
        digest[i * 4 + 0] = (unsigned char)(out[i] >> 24);
        digest[i * 4 + 1] = (unsigned char)(out[i] >> 16);
        digest[i * 4 + 2] = (unsigned char)(out[i] >> 8);
        digest[i * 4 + 3] = (unsigned char)out[i];
    }
}
