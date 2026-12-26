#include "wifi_payload.h"

#include <openssl/evp.h>
#include <openssl/crypto.h>
#include <tins/crypto.h>
#include <tins/dot11/dot11_data.h>
#include <tins/exceptions.h>
#include <tins/rawpdu.h>
#include <tins/snap.h>
#include <array>
#include <memory>

namespace pcap {
namespace {
Bytes additional_data(const Frame &frame) {
    Bytes aad{uint8_t(frame.dot[0] & 0x8f), uint8_t(frame.dot[1] & 0xc7)};
    aad.insert(aad.end(), frame.dot.data + 4, frame.dot.data + 22);
    aad.push_back(frame.dot[22] & 15); aad.push_back(0);
    if (frame.ds == 3) aad.insert(aad.end(), frame.dot.data + 24, frame.dot.data + 30);
    if (frame.subtype & 8) { aad.push_back(uint8_t(frame.priority)); aad.push_back(0); }
    return aad;
}
Bytes michael(View key, const Frame &frame, View payload) {
    View destination = frame.ds == 1 || frame.ds == 3 ? frame.dot.sub(16, 6) : frame.dot.sub(4, 6);
    View source = frame.ds == 3 ? frame.dot.sub(24, 6) : frame.ds == 2 ? frame.dot.sub(16, 6) : frame.dot.sub(10, 6);
    Bytes data = destination.copy(); data.insert(data.end(), source.data, source.data + source.size);
    data.push_back(uint8_t(frame.priority)); data.insert(data.end(), 3, 0);
    data.insert(data.end(), payload.data, payload.data + payload.size);
    data.push_back(0x5a); while (data.size() % 4) data.push_back(0); data.insert(data.end(), 4, 0);
    uint32_t left = le32(key), right = le32(key, 4);
    for (size_t offset = 0; offset < data.size(); offset += 4) {
        left ^= le32(View(data), offset);
        right ^= (left << 17) | (left >> 15); left += right;
        right ^= ((left & 0xff00ff00u) >> 8) | ((left & 0x00ff00ffu) << 8); left += right;
        right ^= (left << 3) | (left >> 29); left += right;
        right ^= (left >> 2) | (left << 30); left += right;
    }
    Bytes result; append_le(result, left, 4); append_le(result, right, 4); return result;
}
}
std::optional<Bytes> tkip_payload(const Frame &frame, View key, View mic_key) {
    if (key.size != 16 || mic_key.size != 8 || frame.dot.size < (frame.ds == 3 ? 30u : 24u) || frame.body.size <= 20 ||
        frame.body.size > 65555 || (frame.flags & 0x400) || (le16(frame.dot, 22) & 15) || !(frame.body[3] & 32)) return std::nullopt;
    try {
        Bytes ptk(80, 0); std::copy_n(key.data, key.size, ptk.begin() + 32);
        std::unique_ptr<Tins::Dot11> packet(Tins::Dot11::from_bytes(frame.dot.data, uint32_t(frame.dot.size)));
        auto *dot = packet->find_pdu<Tins::Dot11Data>(); auto *raw = packet->find_pdu<Tins::RawPDU>();
        if (!dot || !raw) return std::nullopt;
        std::unique_ptr<Tins::SNAP> verified(Tins::Crypto::WPA2::SessionKeys(ptk, false).decrypt_unicast(*dot, *raw));
        if (!verified || raw->payload().size() < 20) return std::nullopt;
        size_t length = raw->payload().size() - 20;
        View clear(raw->payload().data(), length);
        Bytes signature = michael(mic_key, frame, clear);
        if (CRYPTO_memcmp(signature.data(), raw->payload().data() + length, 8)) return std::nullopt;
        return clear.copy();
    } catch (const Tins::exception_base &) { return std::nullopt; }
}
std::optional<Bytes> ccmp_payload(const Frame &frame, View key) {
    if (key.size != 16 || frame.dot.size < (frame.ds == 3 ? 30u : 24u) || frame.body.size < 16 ||
        frame.body.size - 16 > 65535 || !(frame.body[3] & 32)) return std::nullopt;
    Bytes aad = additional_data(frame);
    std::array<uint8_t, 13> nonce{};
    nonce[0] = uint8_t(frame.priority);
    std::copy_n(frame.dot.data + 10, 6, nonce.data() + 1);
    for (size_t i = 0; i < 6; ++i) nonce[7 + i] = frame.body[i < 4 ? 7 - i : 5 - i];
    const size_t size = frame.body.size - 16;
    Bytes clear(size ? size : 1);
    std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)> context(EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
    if (!context) throw std::bad_alloc();
    int output = 0;
    if (EVP_DecryptInit_ex(context.get(), EVP_aes_128_ccm(), nullptr, nullptr, nullptr) != 1 ||
        EVP_CIPHER_CTX_ctrl(context.get(), EVP_CTRL_AEAD_SET_IVLEN, int(nonce.size()), nullptr) != 1 ||
        EVP_CIPHER_CTX_ctrl(context.get(), EVP_CTRL_AEAD_SET_TAG, 8, const_cast<uint8_t *>(frame.body.data + frame.body.size - 8)) != 1 ||
        EVP_DecryptInit_ex(context.get(), nullptr, nullptr, key.data, nonce.data()) != 1 ||
        EVP_DecryptUpdate(context.get(), nullptr, &output, nullptr, int(size)) != 1 ||
        EVP_DecryptUpdate(context.get(), nullptr, &output, aad.data(), int(aad.size())) != 1 ||
        EVP_DecryptUpdate(context.get(), clear.data(), &output, frame.body.data + 8, int(size)) != 1) return std::nullopt;
    clear.resize(size_t(output));
    return clear;
}
std::optional<Bytes> gcmp_payload(const Frame &frame, View key) {
    if (key.size != 16 || frame.dot.size < (frame.ds == 3 ? 30u : 24u) || frame.body.size < 24 ||
        frame.body.size - 24 > 65535 || !(frame.body[3] & 32)) return std::nullopt;
    Bytes aad = additional_data(frame);
    std::array<uint8_t, 12> nonce{};
    std::copy_n(frame.dot.data + 10, 6, nonce.data());
    for (size_t i = 0; i < 6; ++i) nonce[6 + i] = frame.body[i < 4 ? 7 - i : 5 - i];
    size_t size = frame.body.size - 24;
    Bytes clear(size + 16);
    std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)> context(EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
    if (!context) throw std::bad_alloc();
    int output = 0, tail = 0;
    if (EVP_DecryptInit_ex(context.get(), EVP_aes_128_gcm(), nullptr, key.data, nonce.data()) != 1 ||
        EVP_DecryptUpdate(context.get(), nullptr, &output, aad.data(), int(aad.size())) != 1 ||
        EVP_DecryptUpdate(context.get(), clear.data(), &output, frame.body.data + 8, int(size)) != 1 ||
        EVP_CIPHER_CTX_ctrl(context.get(), EVP_CTRL_AEAD_SET_TAG, 16, const_cast<uint8_t *>(frame.body.data + frame.body.size - 16)) != 1 ||
        EVP_DecryptFinal_ex(context.get(), clear.data() + output, &tail) != 1) return std::nullopt;
    clear.resize(size_t(output + tail)); return clear;
}
}
