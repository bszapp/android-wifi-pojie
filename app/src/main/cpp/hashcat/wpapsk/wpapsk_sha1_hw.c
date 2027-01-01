/* SPDX-License-Identifier: MIT */
/* ARMv8 SHA1 extension path, compiled with -march=armv8-a+crypto and dispatched at runtime. */
#include "wpapsk_sha.h"
#include <arm_neon.h>
#include <sys/auxv.h>

#ifndef HWCAP_SHA1
#define HWCAP_SHA1 (1u << 5)
#endif

static inline uint32_t rol32(uint32_t x, unsigned int n)
{
    return (x << n) | (x >> (32 - n));
}

static inline uint32_t load_be32(const unsigned char *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

int wpapsk_sha1_hw_available(void)
{
#ifdef __aarch64__
    return (getauxval(AT_HWCAP) & HWCAP_SHA1) != 0;
#else
    return 0;
#endif
}

void wpapsk_sha1_hw_blocks(uint32_t state[5], const unsigned char *data, size_t blocks)
{
    static const uint32_t k[4] = {0x5a827999u, 0x6ed9eba1u, 0x8f1bbcdcu, 0xca62c1d6u};
    for (size_t block = 0; block < blocks; block++) {
        uint32_t w[80];
        for (int i = 0; i < 16; i++) w[i] = load_be32(data + i * 4);
        for (int i = 16; i < 80; i++)
            w[i] = rol32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);

        uint32x4_t abcd = vld1q_u32(state);
        const uint32x4_t saved = abcd;
        const uint32_t e0 = state[4];
        uint32_t next = e0;
        for (int round = 0; round < 20; round++) {
            uint32_t carry = vsha1h_u32(vgetq_lane_u32(abcd, 0));
            uint32x4_t wk = vaddq_u32(vld1q_u32(w + round * 4), vdupq_n_u32(k[round / 5]));
            uint32_t hash_e = (round == 0) ? e0 : next;
            switch (round / 5) {
                case 0: abcd = vsha1cq_u32(abcd, hash_e, wk); break;
                case 1: abcd = vsha1pq_u32(abcd, hash_e, wk); break;
                case 2: abcd = vsha1mq_u32(abcd, hash_e, wk); break;
                default: abcd = vsha1pq_u32(abcd, hash_e, wk); break;
            }
            next = carry;
        }
        uint32_t out[4];
        vst1q_u32(out, vaddq_u32(abcd, saved));
        state[0] = out[0]; state[1] = out[1]; state[2] = out[2];
        state[3] = out[3]; state[4] = e0 + next;
        data += SHA_CBLOCK;
    }
}
