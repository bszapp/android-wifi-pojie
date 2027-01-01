/* SPDX-License-Identifier: MIT */
/* Minimal standalone crypto for the JtR wpapsk core: HMAC-SHA1/MD5, SHA256, AES-CMAC. */
#include "wpapsk_crypto.h"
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

static inline void store_be32(unsigned char *p, uint32_t v)
{
    p[0] = (unsigned char)(v >> 24);
    p[1] = (unsigned char)(v >> 16);
    p[2] = (unsigned char)(v >> 8);
    p[3] = (unsigned char)v;
}

void wpapsk_hmac_sha1(const unsigned char *key, size_t key_len,
                      const unsigned char *data, size_t data_len,
                      unsigned char *out, size_t out_len)
{
    unsigned char k[64], ipad[64], opad[64], inner[SHA_DIGEST_LENGTH];
    SHA_CTX ctx;
    memset(k, 0, sizeof(k));
    if (key_len > sizeof(k)) {
        SHA1_Init(&ctx);
        SHA1_Update(&ctx, key, key_len);
        SHA1_Final(k, &ctx);
    } else memcpy(k, key, key_len);
    for (int i = 0; i < 64; i++) {
        ipad[i] = k[i] ^ 0x36u;
        opad[i] = k[i] ^ 0x5cu;
    }
    SHA1_Init(&ctx);
    SHA1_Update(&ctx, ipad, 64);
    SHA1_Update(&ctx, data, data_len);
    SHA1_Final(inner, &ctx);
    SHA1_Init(&ctx);
    SHA1_Update(&ctx, opad, 64);
    SHA1_Update(&ctx, inner, sizeof(inner));
    SHA1_Final(inner, &ctx);
    if (out_len > sizeof(inner)) out_len = sizeof(inner);
    memcpy(out, inner, out_len);
}

/* ── MD5 ────────────────────────────────────────────────────────────────────── */

static const uint32_t md5_k[64] = {
    0xd76aa478u,0xe8c7b756u,0x242070dbu,0xc1bdceeeu,0xf57c0fafu,0x4787c62au,0xa8304613u,0xfd469501u,
    0x698098d8u,0x8b44f7afu,0xffff5bb1u,0x895cd7beu,0x6b901122u,0xfd987193u,0xa679438eu,0x49b40821u,
    0xf61e2562u,0xc040b340u,0x265e5a51u,0xe9b6c7aau,0xd62f105du,0x02441453u,0xd8a1e681u,0xe7d3fbc8u,
    0x21e1cde6u,0xc33707d6u,0xf4d50d87u,0x455a14edu,0xa9e3e905u,0xfcefa3f8u,0x676f02d9u,0x8d2a4c8au,
    0xfffa3942u,0x8771f681u,0x6d9d6122u,0xfde5380cu,0xa4beea44u,0x4bdecfa9u,0xf6bb4b60u,0xbebfbc70u,
    0x289b7ec6u,0xeaa127fau,0xd4ef3085u,0x04881d05u,0xd9d4d039u,0xe6db99e5u,0x1fa27cf8u,0xc4ac5665u,
    0xf4292244u,0x432aff97u,0xab9423a7u,0xfc93a039u,0x655b59c3u,0x8f0ccc92u,0xffeff47du,0x85845dd1u,
    0x6fa87e4fu,0xfe2ce6e0u,0xa3014314u,0x4e0811a1u,0xf7537e82u,0xbd3af235u,0x2ad7d2bbu,0xeb86d391u,
};

static const unsigned char md5_s[64] = {
    7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,
    5,9,14,20,5,9,14,20,5,9,14,20,5,9,14,20,
    4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,
    6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21,
};

typedef struct {
    uint32_t state[4];
    uint8_t buffer[64];
    size_t count;
    uint64_t total;
} md5_ctx_t;

static void md5_blocks(md5_ctx_t *ctx, const unsigned char *data, size_t blocks)
{
    for (size_t b = 0; b < blocks; b++) {
        uint32_t m[16];
        for (int i = 0; i < 16; i++) {
            const unsigned char *p = data + i * 4;
            m[i] = (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
                   ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
        }
        uint32_t a = ctx->state[0], b0 = ctx->state[1], c = ctx->state[2], d = ctx->state[3];
        for (int i = 0; i < 64; i++) {
            uint32_t f, g;
            if (i < 16) { f = (b0 & c) | (~b0 & d); g = (uint32_t)i; }
            else if (i < 32) { f = (d & b0) | (~d & c); g = (uint32_t)((5 * i + 1) % 16); }
            else if (i < 48) { f = b0 ^ c ^ d; g = (uint32_t)((3 * i + 5) % 16); }
            else { f = c ^ (b0 | ~d); g = (uint32_t)((7 * i) % 16); }
            uint32_t t = a + f + md5_k[i] + m[g];
            a = d; d = c; c = b0;
            b0 += rol32(t, md5_s[i]);
        }
        ctx->state[0] += a; ctx->state[1] += b0; ctx->state[2] += c; ctx->state[3] += d;
        data += 64;
    }
}

static void md5_init(md5_ctx_t *ctx)
{
    ctx->state[0] = 0x67452301u; ctx->state[1] = 0xefcdab89u;
    ctx->state[2] = 0x98badcfeu; ctx->state[3] = 0x10325476u;
    ctx->count = 0; ctx->total = 0;
}

static void md5_update(md5_ctx_t *ctx, const unsigned char *data, size_t len)
{
    ctx->total += len;
    if (ctx->count != 0) {
        size_t take = 64 - ctx->count;
        if (take > len) take = len;
        memcpy(ctx->buffer + ctx->count, data, take);
        ctx->count += take; data += take; len -= take;
        if (ctx->count == 64) { md5_blocks(ctx, ctx->buffer, 1); ctx->count = 0; }
    }
    if (len >= 64) {
        size_t blocks = len / 64;
        md5_blocks(ctx, data, blocks);
        data += blocks * 64; len -= blocks * 64;
    }
    if (len != 0) { memcpy(ctx->buffer, data, len); ctx->count = len; }
}

static void md5_final(md5_ctx_t *ctx, unsigned char out[16])
{
    uint64_t bits = ctx->total << 3;
    unsigned char pad = 0x80, zero = 0;
    md5_update(ctx, &pad, 1);
    while (ctx->count != 56) md5_update(ctx, &zero, 1);
    unsigned char length[8];
    for (int i = 0; i < 8; i++) length[i] = (unsigned char)(bits >> (i * 8));
    md5_update(ctx, length, 8);
    for (int i = 0; i < 4; i++) {
        out[i * 4 + 0] = (unsigned char)(ctx->state[i]);
        out[i * 4 + 1] = (unsigned char)(ctx->state[i] >> 8);
        out[i * 4 + 2] = (unsigned char)(ctx->state[i] >> 16);
        out[i * 4 + 3] = (unsigned char)(ctx->state[i] >> 24);
    }
}

void wpapsk_hmac_md5(const unsigned char *key, size_t key_len,
                     const unsigned char *data, size_t data_len,
                     unsigned char out[16])
{
    unsigned char k[64], ipad[64], opad[64], inner[16];
    md5_ctx_t ctx;
    memset(k, 0, sizeof(k));
    if (key_len > sizeof(k)) {
        md5_init(&ctx); md5_update(&ctx, key, key_len); md5_final(&ctx, k);
    } else memcpy(k, key, key_len);
    for (int i = 0; i < 64; i++) { ipad[i] = k[i] ^ 0x36u; opad[i] = k[i] ^ 0x5cu; }
    md5_init(&ctx); md5_update(&ctx, ipad, 64); md5_update(&ctx, data, data_len); md5_final(&ctx, inner);
    md5_init(&ctx); md5_update(&ctx, opad, 64); md5_update(&ctx, inner, 16); md5_final(&ctx, out);
}

/* ── SHA256 ─────────────────────────────────────────────────────────────────── */

static const uint32_t sha256_k[64] = {
    0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
    0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
    0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
    0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
    0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
    0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
    0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
    0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u,
};

typedef struct {
    uint32_t state[8];
    uint8_t buffer[64];
    size_t count;
    uint64_t total;
} sha256_ctx_t;

static inline uint32_t ror32(uint32_t x, unsigned int n)
{
    return (x >> n) | (x << (32 - n));
}

static void sha256_blocks(sha256_ctx_t *ctx, const unsigned char *data, size_t blocks)
{
    for (size_t b = 0; b < blocks; b++) {
        uint32_t w[64];
        for (int i = 0; i < 16; i++) w[i] = load_be32(data + i * 4);
        for (int i = 16; i < 64; i++) {
            uint32_t s0 = ror32(w[i-15],7) ^ ror32(w[i-15],18) ^ (w[i-15] >> 3);
            uint32_t s1 = ror32(w[i-2],17) ^ ror32(w[i-2],19) ^ (w[i-2] >> 10);
            w[i] = w[i-16] + s0 + w[i-7] + s1;
        }
        uint32_t a=ctx->state[0],b0=ctx->state[1],c=ctx->state[2],d=ctx->state[3];
        uint32_t e=ctx->state[4],f=ctx->state[5],g=ctx->state[6],h=ctx->state[7];
        for (int i = 0; i < 64; i++) {
            uint32_t s1 = ror32(e,6) ^ ror32(e,11) ^ ror32(e,25);
            uint32_t ch = (e & f) ^ (~e & g);
            uint32_t t1 = h + s1 + ch + sha256_k[i] + w[i];
            uint32_t s0 = ror32(a,2) ^ ror32(a,13) ^ ror32(a,22);
            uint32_t maj = (a & b0) ^ (a & c) ^ (b0 & c);
            uint32_t t2 = s0 + maj;
            h=g; g=f; f=e; e=d+t1; d=c; c=b0; b0=a; a=t1+t2;
        }
        ctx->state[0]+=a; ctx->state[1]+=b0; ctx->state[2]+=c; ctx->state[3]+=d;
        ctx->state[4]+=e; ctx->state[5]+=f; ctx->state[6]+=g; ctx->state[7]+=h;
        data += 64;
    }
}

static void sha256_init(sha256_ctx_t *ctx)
{
    static const uint32_t iv[8] = {
        0x6a09e667u,0xbb67ae85u,0x3c6ef372u,0xa54ff53au,
        0x510e527fu,0x9b05688cu,0x1f83d9abu,0x5be0cd19u,
    };
    memcpy(ctx->state, iv, sizeof(iv));
    ctx->count = 0; ctx->total = 0;
}

static void sha256_update(sha256_ctx_t *ctx, const unsigned char *data, size_t len)
{
    ctx->total += len;
    if (ctx->count != 0) {
        size_t take = 64 - ctx->count;
        if (take > len) take = len;
        memcpy(ctx->buffer + ctx->count, data, take);
        ctx->count += take; data += take; len -= take;
        if (ctx->count == 64) { sha256_blocks(ctx, ctx->buffer, 1); ctx->count = 0; }
    }
    if (len >= 64) {
        size_t blocks = len / 64;
        sha256_blocks(ctx, data, blocks);
        data += blocks * 64; len -= blocks * 64;
    }
    if (len != 0) { memcpy(ctx->buffer, data, len); ctx->count = len; }
}

static void sha256_final(sha256_ctx_t *ctx, unsigned char out[32])
{
    uint64_t bits = ctx->total << 3;
    unsigned char pad = 0x80, zero = 0;
    sha256_update(ctx, &pad, 1);
    while (ctx->count != 56) sha256_update(ctx, &zero, 1);
    unsigned char length[8];
    for (int i = 0; i < 8; i++) length[i] = (unsigned char)(bits >> (56 - i * 8));
    sha256_update(ctx, length, 8);
    for (int i = 0; i < 8; i++) store_be32(out + i * 4, ctx->state[i]);
}

void wpapsk_sha256(const unsigned char *data, size_t len, unsigned char out[32])
{
    sha256_ctx_t ctx;
    sha256_init(&ctx);
    sha256_update(&ctx, data, len);
    sha256_final(&ctx, out);
}

static void hmac_sha256_vector(const unsigned char *key, size_t key_len,
                               const unsigned char *const addr[], const size_t *len,
                               size_t num_elem, unsigned char out[32])
{
    unsigned char k_pad[64], inner[32];
    sha256_ctx_t ctx;
    memset(k_pad, 0, sizeof(k_pad));
    if (key_len > sizeof(k_pad)) wpapsk_sha256(key, key_len, k_pad);
    else memcpy(k_pad, key, key_len);
    sha256_init(&ctx);
    for (int i = 0; i < 64; i++) k_pad[i] ^= 0x36u;
    sha256_update(&ctx, k_pad, 64);
    for (size_t i = 0; i < num_elem; i++) sha256_update(&ctx, addr[i], len[i]);
    sha256_final(&ctx, inner);
    for (int i = 0; i < 64; i++) k_pad[i] ^= 0x36u ^ 0x5cu;
    sha256_init(&ctx);
    sha256_update(&ctx, k_pad, 64);
    sha256_update(&ctx, inner, 32);
    sha256_final(&ctx, out);
}

void wpapsk_sha256_prf_bits(const unsigned char *key, size_t key_len, const char *label,
                            const unsigned char *data, size_t data_len,
                            unsigned char *buf, size_t buf_len_bits)
{
    size_t buf_len = (buf_len_bits + 7) / 8;
    size_t label_len = strlen(label);
    unsigned char counter_le[2], length_le[2];
    const unsigned char *addr[4];
    size_t len[4];
    length_le[1] = (unsigned char)(buf_len_bits >> 8);
    length_le[0] = (unsigned char)buf_len_bits;
    addr[1] = (const unsigned char *)label; len[1] = label_len;
    addr[2] = data; len[2] = data_len;
    addr[3] = length_le; len[3] = sizeof(length_le);
    for (size_t pos = 0, counter = 1; pos < buf_len; counter++) {
        counter_le[1] = (unsigned char)(counter >> 8);
        counter_le[0] = (unsigned char)counter;
        addr[0] = counter_le; len[0] = sizeof(counter_le);
        size_t plen = buf_len - pos;
        if (plen >= 32) {
            hmac_sha256_vector(key, key_len, addr, len, 4, buf + pos);
            pos += 32;
        } else {
            unsigned char hash[32];
            hmac_sha256_vector(key, key_len, addr, len, 4, hash);
            memcpy(buf + pos, hash, plen);
            break;
        }
    }
    if (buf_len_bits % 8) buf[buf_len - 1] &= (unsigned char)(0xffu << (8 - buf_len_bits % 8));
}

/* ── AES-128 + CMAC ─────────────────────────────────────────────────────────── */

static const uint8_t aes_sbox[256] = {
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16,
};

static inline uint8_t aes_xtime(uint8_t x)
{
    return (uint8_t)((x << 1) ^ ((x & 0x80u) ? 0x1bu : 0));
}

static void aes128_encrypt(const uint8_t rk[176], const uint8_t in[16], uint8_t out[16])
{
    uint8_t s[16], t[16], u[16];
    for (int i = 0; i < 16; i++) s[i] = in[i] ^ rk[i];
    for (int round = 1; round <= 10; round++) {
        for (int i = 0; i < 16; i++) t[i] = aes_sbox[s[i]];
        for (int col = 0; col < 4; col++)
            for (int row = 0; row < 4; row++)
                u[4 * col + row] = t[4 * ((col + row) % 4) + row];
        if (round < 10) {
            for (int col = 0; col < 4; col++) {
                uint8_t x0 = u[4 * col + 0], x1 = u[4 * col + 1];
                uint8_t x2 = u[4 * col + 2], x3 = u[4 * col + 3];
                uint8_t m0 = aes_xtime(x0), m1 = aes_xtime(x1);
                uint8_t m2 = aes_xtime(x2), m3 = aes_xtime(x3);
                s[4 * col + 0] = m0 ^ m1 ^ x1 ^ x2 ^ x3;
                s[4 * col + 1] = x0 ^ m1 ^ m2 ^ x2 ^ x3;
                s[4 * col + 2] = x0 ^ x1 ^ m2 ^ m3 ^ x3;
                s[4 * col + 3] = m0 ^ x0 ^ x1 ^ x2 ^ m3;
            }
        } else memcpy(s, u, 16);
        for (int i = 0; i < 16; i++) s[i] ^= rk[round * 16 + i];
    }
    memcpy(out, s, 16);
}

static void aes128_key_expansion(const uint8_t key[16], uint8_t rk[176])
{
    memcpy(rk, key, 16);
    uint8_t rcon = 1;
    for (int i = 4; i < 44; i++) {
        uint8_t t[4];
        memcpy(t, rk + (i - 1) * 4, 4);
        if (i % 4 == 0) {
            uint8_t tmp = t[0];
            t[0] = aes_sbox[t[1]] ^ rcon;
            t[1] = aes_sbox[t[2]];
            t[2] = aes_sbox[t[3]];
            t[3] = aes_sbox[tmp];
            rcon = (uint8_t)((rcon << 1) ^ ((rcon & 0x80) ? 0x1bu : 0));
        }
        for (int j = 0; j < 4; j++) rk[i * 4 + j] = (uint8_t)(rk[(i - 4) * 4 + j] ^ t[j]);
    }
}

static void xor_block(uint8_t out[16], const uint8_t a[16], const uint8_t b[16])
{
    for (int i = 0; i < 16; i++) out[i] = a[i] ^ b[i];
}

static void shift_left_one_bit(uint8_t out[16], const uint8_t in[16])
{
    unsigned int carry = 0;
    for (int i = 15; i >= 0; i--) {
        out[i] = (uint8_t)((in[i] << 1) | carry);
        carry = in[i] >> 7;
    }
    if (carry) out[15] ^= 0x87u;
}

void wpapsk_aes_cmac(const unsigned char key[16], const unsigned char *data,
                     size_t len, unsigned char out[16])
{
    uint8_t rk[176], zero[16] = {0}, l[16], k1[16], k2[16], x[16], last[16], y[16];
    aes128_key_expansion(key, rk);
    aes128_encrypt(rk, zero, l);
    shift_left_one_bit(k1, l);
    shift_left_one_bit(k2, k1);
    memset(x, 0, sizeof(x));
    size_t blocks = (len + 15) / 16;
    if (blocks == 0) blocks = 1;
    for (size_t i = 0; i + 1 < blocks; i++) {
        uint8_t block[16], tmp[16];
        memset(block, 0, sizeof(block));
        size_t take = len - i * 16;
        if (take > 16) take = 16;
        memcpy(block, data + i * 16, take);
        xor_block(tmp, x, block);
        aes128_encrypt(rk, tmp, x);
    }
    size_t rem = len - (blocks - 1) * 16;
    memset(last, 0, sizeof(last));
    memcpy(last, data + (blocks - 1) * 16, rem);
    if (len != 0 && rem == 16) xor_block(last, last, k1);
    else { last[rem] = 0x80; xor_block(last, last, k2); }
    xor_block(y, x, last);
    aes128_encrypt(rk, y, out);
}
