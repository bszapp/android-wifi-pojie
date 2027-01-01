/*
 * wpapsk CPU core adapted from John the Ripper (openwall/john, bleeding-jumbo):
 *   src/wpapsk.h and src/wpapsk_fmt_plug.c
 * Copyright (c) 2012 Lukas Odzioba <lukas dot odzioba at gmail dot com>
 * Copyright (c) 2012-2019 magnum
 * Code is based on Aircrack-ng source. SSE2 enhancement by Jim Fougeron, 2013.
 * Released to the general public: redistribution and use in source and binary
 * forms, with or without modification, are permitted.
 *
 * hccap format was introduced by oclHashcat-plus (now hashcat):
 * http://hashcat.net/wiki/hccap
 */
#ifndef WPAPSK_H
#define WPAPSK_H

#include <stdint.h>
#include <string.h>
#include "wpapsk_crypto.h"

#define WPAPSK_PLAINTEXT_LENGTH 63
#define WPAPSK_PMK_LENGTH 32
#define WPAPSK_PBKDF2_ROUNDS 4096

typedef struct {
    char essid[36];
    uint8_t mac1[6];
    uint8_t mac2[6];
    uint8_t nonce1[32];
    uint8_t nonce2[32];
    uint8_t eapol[256];
    uint32_t eapol_size;
    uint32_t keyver;
    uint8_t keymic[16];
} hccap_t;

typedef struct {
    uint32_t v[8];
} wpapsk_hash;

typedef struct {
    uint32_t length;
    uint8_t essid[36];
} wpapsk_salt;

static inline void wpapsk_insert_mac(const hccap_t *hccap, uint8_t *data)
{
    if (memcmp(hccap->mac1, hccap->mac2, 6) > 0) {
        memcpy(data, hccap->mac2, 6);
        memcpy(data + 6, hccap->mac1, 6);
    } else {
        memcpy(data, hccap->mac1, 6);
        memcpy(data + 6, hccap->mac2, 6);
    }
}

static inline void wpapsk_insert_nonce(const hccap_t *hccap, uint8_t *data,
                                       const uint8_t *nonce1, const uint8_t *nonce2)
{
    if (memcmp(nonce1, nonce2, 32) > 0) {
        memcpy(data, nonce2, 32);
        memcpy(data + 32, nonce1, 32);
    } else {
        memcpy(data, nonce1, 32);
        memcpy(data + 32, nonce2, 32);
    }
}

static inline void wpapsk_prf_512(const wpapsk_hash *pmk, const uint8_t *data, uint32_t *ret)
{
    static const char text[] = "Pairwise key expansion";
    unsigned char buff[100];
    memcpy(buff, text, 22);
    memcpy(buff + 23, data, 76);
    buff[22] = 0;
    buff[76 + 23] = 0;
    wpapsk_hmac_sha1((const unsigned char *)pmk->v, 32, buff, 100, (unsigned char *)ret, 20);
}

/* Verify a PMK against one hccap target; nonce_swap enables nonce-error corrections. */
static inline int wpapsk_verify_pmk(const hccap_t *hccap, const wpapsk_hash *pmk, int nonce_swap)
{
    uint8_t data[64 + 12], mic[16];

    if (hccap->keyver == 0) {
        uint8_t msg[8 + 6 + 6] = "PMK Name";
        memcpy(msg + 8, hccap->mac1, 6);
        memcpy(msg + 14, hccap->mac2, 6);
        wpapsk_hmac_sha1((const unsigned char *)pmk->v, 32, msg, 20, mic, 16);
        return memcmp(hccap->keymic, mic, 16) == 0;
    }

    wpapsk_insert_mac(hccap, data);
    wpapsk_insert_nonce(hccap, data + 12,
                        nonce_swap ? hccap->nonce2 : hccap->nonce1,
                        nonce_swap ? hccap->nonce1 : hccap->nonce2);

    if (hccap->keyver == 1) {
        uint32_t prf[20 / 4];
        wpapsk_prf_512(pmk, data, prf);
        wpapsk_hmac_md5((const unsigned char *)prf, 16, hccap->eapol, hccap->eapol_size, mic);
    } else if (hccap->keyver == 2) {
        uint32_t prf[20 / 4];
        wpapsk_prf_512(pmk, data, prf);
        wpapsk_hmac_sha1((const unsigned char *)prf, 16, hccap->eapol, hccap->eapol_size, mic, 16);
    } else if (hccap->keyver == 3) {
        unsigned char ptk[48], cmic[16];
        wpapsk_sha256_prf_bits((const unsigned char *)pmk->v, 32,
                               "Pairwise key expansion", data, 76, ptk, 48 * 8);
        wpapsk_aes_cmac(ptk, hccap->eapol, hccap->eapol_size, cmic);
        memcpy(mic, cmic, 16);
    } else {
        return 0;
    }
    return memcmp(hccap->keymic, mic, 16) == 0;
}

#endif
