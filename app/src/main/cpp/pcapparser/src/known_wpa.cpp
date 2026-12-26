#include "known_wpa.h"

#include <tins/hw_address.h>
#include <openssl/core_names.h>
#include <openssl/crypto.h>
#include <openssl/evp.h>
#include <openssl/hmac.h>
#include <openssl/params.h>
#include <openssl/rc4.h>
#include <algorithm>
#include <array>
#include <memory>

namespace pcap {
namespace {
Bytes hmac(const EVP_MD *digest, View key, View input) {
    Bytes output(EVP_MAX_MD_SIZE); unsigned length = 0;
    if (!HMAC(digest, key.data, int(key.size), input.data, input.size, output.data(), &length)) throw std::runtime_error("known-key authentication failed");
    output.resize(length); return output;
}
}
Bytes known_ptk(View pmk, const std::string &bssid, const std::string &device, View anonce, View snonce, bool sha256) {
    if (pmk.size != 32 || anonce.size != 32 || snonce.size != 32) throw std::invalid_argument("invalid known-key connection context");
    std::array<uint8_t, 6> ap{}, station{};
    Tins::HWAddress<6>(bssid).copy(ap.data()); Tins::HWAddress<6>(device).copy(station.data());
    if (station < ap) std::swap(ap, station);
    if (std::lexicographical_compare(snonce.data, snonce.data + snonce.size, anonce.data, anonce.data + anonce.size)) std::swap(anonce, snonce);
    Bytes context(ap.begin(), ap.end());
    context.insert(context.end(), station.begin(), station.end());
    context.insert(context.end(), anonce.data, anonce.data + anonce.size);
    context.insert(context.end(), snonce.data, snonce.data + snonce.size);
    const std::string label = "Pairwise key expansion";
    Bytes output;
    for (unsigned counter = sha256 ? 1 : 0; output.size() < (sha256 ? 48u : 80u); ++counter) {
        Bytes input;
        if (sha256) append_le(input, counter, 2);
        input.insert(input.end(), label.begin(), label.end());
        if (!sha256) input.push_back(0);
        input.insert(input.end(), context.begin(), context.end());
        if (sha256) append_le(input, 384, 2); else input.push_back(uint8_t(counter));
        Bytes part = hmac(sha256 ? EVP_sha256() : EVP_sha1(), pmk, View(input));
        output.insert(output.end(), part.begin(), part.end());
    }
    if (sha256) output.resize(48);
    output.resize(80, 0);
    return output;
}
bool authenticate_eapol(View frame, View ptk) {
    if (frame.size < 99 || ptk.size < 16 || 4u + be16(frame, 2) != frame.size) return false;
    Bytes input = frame.copy(); std::fill(input.begin() + 81, input.begin() + 97, 0);
    unsigned version = be16(frame, 5) & 7;
    Bytes signature;
    if (version == 1 || version == 2) signature = hmac(version == 1 ? EVP_md5() : EVP_sha1(), ptk.sub(0, 16), View(input));
    else if (version == 3) {
        std::unique_ptr<EVP_MAC, decltype(&EVP_MAC_free)> algorithm(EVP_MAC_fetch(nullptr, "CMAC", nullptr), EVP_MAC_free);
        std::unique_ptr<EVP_MAC_CTX, decltype(&EVP_MAC_CTX_free)> context(algorithm ? EVP_MAC_CTX_new(algorithm.get()) : nullptr, EVP_MAC_CTX_free);
        if (!context) throw std::runtime_error("AES-CMAC unavailable");
        char cipher[] = "AES-128-CBC";
        OSSL_PARAM parameters[] = {OSSL_PARAM_construct_utf8_string(OSSL_MAC_PARAM_CIPHER, cipher, 0), OSSL_PARAM_construct_end()};
        signature.resize(16); size_t size = 0;
        if (EVP_MAC_init(context.get(), ptk.data, 16, parameters) != 1 || EVP_MAC_update(context.get(), input.data(), input.size()) != 1 ||
            EVP_MAC_final(context.get(), signature.data(), &size, signature.size()) != 1 || size != 16) throw std::runtime_error("AES-CMAC authentication failed");
    } else return false;
    return signature.size() >= 16 && CRYPTO_memcmp(signature.data(), frame.data + 81, 16) == 0;
}
std::optional<Bytes> known_group_data(View frame, View ptk) {
    if (ptk.size < 32 || !authenticate_eapol(frame, ptk)) return std::nullopt;
    size_t length = be16(frame, 97);
    if (length > frame.size - 99) return std::nullopt;
    View data = frame.sub(99, length);
    uint16_t flags = be16(frame, 5);
    bool wpa_group = frame[4] == 254 && !(flags & 8);
    if (!(flags & 0x1000) && !wpa_group) return data.copy();
    if ((flags & 7) == 1) {
        Bytes key = frame.sub(49, 16).copy(); key.insert(key.end(), ptk.data + 16, ptk.data + 32);
        RC4_KEY cipher; RC4_set_key(&cipher, int(key.size()), key.data());
        std::array<uint8_t, 256> discard{}, zero{}; RC4(&cipher, zero.size(), zero.data(), discard.data());
        Bytes clear(data.size); if (data.size) RC4(&cipher, data.size, data.data, clear.data());
        OPENSSL_cleanse(&cipher, sizeof(cipher)); OPENSSL_cleanse(key.data(), key.size());
        return clear;
    }
    if ((flags & 7) != 2 && (flags & 7) != 3) return std::nullopt;
    if (length < 24 || length % 8) return std::nullopt;
    Bytes clear(length);
    std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)> context(EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
    if (!context) throw std::bad_alloc();
    EVP_CIPHER_CTX_set_flags(context.get(), EVP_CIPHER_CTX_FLAG_WRAP_ALLOW);
    int size = 0, tail = 0;
    if (EVP_DecryptInit_ex(context.get(), EVP_aes_128_wrap(), nullptr, ptk.data + 16, nullptr) != 1 ||
        EVP_DecryptUpdate(context.get(), clear.data(), &size, data.data, int(length)) != 1 ||
        EVP_DecryptFinal_ex(context.get(), clear.data() + size, &tail) != 1) return std::nullopt;
    clear.resize(size_t(size + tail)); return clear;
}
}
