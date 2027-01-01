/* SPDX-License-Identifier: MIT */
#ifndef WPAPSK_CRYPTO_H
#define WPAPSK_CRYPTO_H

#include <stddef.h>
#include <stdint.h>

void wpapsk_hmac_sha1(const unsigned char *key, size_t key_len,
                      const unsigned char *data, size_t data_len,
                      unsigned char *out, size_t out_len);

void wpapsk_hmac_md5(const unsigned char *key, size_t key_len,
                     const unsigned char *data, size_t data_len,
                     unsigned char out[16]);

void wpapsk_sha256(const unsigned char *data, size_t len, unsigned char out[32]);

void wpapsk_sha256_prf_bits(const unsigned char *key, size_t key_len, const char *label,
                            const unsigned char *data, size_t data_len,
                            unsigned char *buf, size_t buf_len_bits);

void wpapsk_aes_cmac(const unsigned char key[16], const unsigned char *data,
                     size_t len, unsigned char out[16]);

#endif
