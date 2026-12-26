#include "quic_initial.h"

#include <openssl/evp.h>
#include <openssl/kdf.h>
#include <algorithm>
#include <array>
#include <memory>

namespace pcap {
namespace {
struct InvalidInitial {};
void check(bool valid) { if (!valid) throw InvalidInitial{}; }
struct Reader {
    View input;
    size_t pos = 0;
    View take(uint64_t length) {
        check(length <= input.size - pos);
        View part = input.sub(pos, size_t(length));
        pos += size_t(length);
        return part;
    }
    uint64_t number() {
        uint8_t first = take(1)[0];
        unsigned size = 1u << (first >> 6);
        uint64_t value = first & 63;
        for (unsigned index = 1; index < size; ++index) value = (value << 8) | take(1)[0];
        return value;
    }
};
// RFC 9001 section 5.2 and RFC 9369 section 3.3. All inputs are public packet fields.
Bytes derive(View input, View salt, const std::string &label, size_t length) {
    std::unique_ptr<EVP_PKEY_CTX, decltype(&EVP_PKEY_CTX_free)> context(
        EVP_PKEY_CTX_new_id(EVP_PKEY_HKDF, nullptr), EVP_PKEY_CTX_free);
    auto *ctx = context.get();
    check(ctx && EVP_PKEY_derive_init(ctx) > 0 && EVP_PKEY_CTX_set_hkdf_md(ctx, EVP_sha256()) > 0);
    check(EVP_PKEY_CTX_set_hkdf_mode(ctx, salt.empty() ? EVP_PKEY_HKDEF_MODE_EXPAND_ONLY : EVP_PKEY_HKDEF_MODE_EXTRACT_AND_EXPAND) > 0);
    if (!salt.empty()) check(EVP_PKEY_CTX_set1_hkdf_salt(ctx, salt.data, int(salt.size)) > 0);
    check(EVP_PKEY_CTX_set1_hkdf_key(ctx, input.data, int(input.size)) > 0);
    std::string full = "tls13 " + label;
    Bytes info{0, uint8_t(length), uint8_t(full.size())};
    info.insert(info.end(), full.begin(), full.end()); info.push_back(0);
    check(EVP_PKEY_CTX_add1_hkdf_info(ctx, info.data(), int(info.size())) > 0);
    Bytes result(length);
    check(EVP_PKEY_derive(ctx, result.data(), &length) > 0 && length == result.size());
    return result;
}
Bytes read_initial(View message, size_t offset, View dcid, bool v2, uint64_t expected, uint64_t &number) {
    static const Bytes v1_salt = unhex("38762cf7f55934b34d179ae6a4c80cadccbb7f0a");
    static const Bytes v2_salt = unhex("0dede3def700a6db819381be6e269dcbf9bd2ed9");
    const std::string prefix = v2 ? "quicv2 " : "quic ";
    Bytes client = derive(dcid, View(v2 ? v2_salt : v1_salt), "client in", 32);
    Bytes hp = derive(View(client), {}, prefix + "hp", 16);
    std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)> cipher(EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
    auto *ctx = cipher.get();
    check(ctx && EVP_EncryptInit_ex(ctx, EVP_aes_128_ecb(), nullptr, hp.data(), nullptr) == 1);
    std::array<uint8_t, 32> mask{};
    int produced = 0;
    check(EVP_EncryptUpdate(ctx, mask.data(), &produced, message.data + offset + 4, 16) == 1 && produced == 16);
    uint8_t first = message[0] ^ (mask[0] & 15);
    unsigned width = (first & 3) + 1;
    Bytes header = message.sub(0, offset + width).copy(); header[0] = first;
    uint64_t truncated = 0;
    for (unsigned i = 0; i < width; ++i) {
        header[offset + i] ^= mask[i + 1];
        truncated = (truncated << 8) | header[offset + i];
    }
    uint64_t window = uint64_t(1) << (8 * width);
    number = (expected & ~(window - 1)) | truncated;
    if (number + window / 2 <= expected) number += window;
    else if (number > expected + window / 2 && number >= window) number -= window;
    check(number < (uint64_t(1) << 62));
    Bytes iv = derive(View(client), {}, prefix + "iv", 12);
    for (unsigned i = 0; i < 8; ++i) iv[11 - i] ^= uint8_t(number >> (8 * i));
    Bytes key = derive(View(client), {}, prefix + "key", 16);
    View sealed = message.sub(header.size());
    check(sealed.size >= 16 && sealed.size <= 65535);
    Bytes result(sealed.size);
    check(EVP_DecryptInit_ex(ctx, EVP_aes_128_gcm(), nullptr, key.data(), iv.data()) == 1);
    check(EVP_DecryptUpdate(ctx, nullptr, &produced, header.data(), int(header.size())) == 1);
    check(EVP_DecryptUpdate(ctx, result.data(), &produced, sealed.data, int(sealed.size - 16)) == 1);
    auto tag = sealed.sub(sealed.size - 16).copy();
    check(EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_TAG, 16, tag.data()) == 1);
    int final = 0;
    check(EVP_DecryptFinal_ex(ctx, result.data() + produced, &final) == 1);
    result.resize(size_t(produced + final));
    return result;
}
void collect_hello(View data, Json &state, InitialInfo &info) {
    Reader frames{data};
    Bytes hello, seen;
    if (state.contains("hello")) {
        const auto &body = state.at("hello").get_binary(), &mask = state.at("seen").get_binary();
        hello.assign(body.begin(), body.end()); seen.assign(mask.begin(), mask.end());
    }
    while (frames.pos < data.size) {
        uint64_t type = frames.number();
        if (type <= 1) continue;
        if (type == 2 || type == 3) {
            frames.number(); frames.number(); uint64_t ranges = frames.number(); frames.number();
            check(ranges <= data.size / 2);
            for (uint64_t i = 0; i < ranges * 2 + (type == 3 ? 3 : 0); ++i) frames.number();
            continue;
        }
        if (type != 6) break;
        uint64_t offset = frames.number(), size = frames.number();
        check(offset <= 65536 && size <= 65536 - offset);
        View part = frames.take(size);
        if (part.empty()) continue;
        size_t end = size_t(offset + size);
        if (end > hello.size()) { hello.resize(end); seen.resize((end + 7) / 8); }
        for (size_t i = 0; i < part.size; ++i) {
            size_t at = size_t(offset) + i;
            uint8_t flag = uint8_t(1 << (at % 8));
            if (seen[at / 8] & flag) check(hello[at] == part[i]);
            hello[at] = part[i]; seen[at / 8] |= flag;
        }
    }
    size_t prefix = 0;
    while (prefix < hello.size() && (seen[prefix / 8] & (1u << (prefix % 8)))) ++prefix;
    if (prefix >= 4) {
        const size_t size = be32(View(hello)) & 0xffffff;
        check(hello[0] == 1 && size <= 65532);
        if (size + 4 <= prefix) {
            info.client_hello = View(hello).sub(4, size).copy();
            state = Json{{"done", true}};
            return;
        }
    }
    if (!hello.empty()) {
        state["hello"] = Json::binary(std::move(hello));
        state["seen"] = Json::binary(std::move(seen));
    }
}
}
InitialInfo inspect_initial(Store &store, int64_t record, int64_t packet, View datagram) {
    InitialInfo info;
    try {
        while (datagram.size >= 7 && (datagram[0] & 0xc0) == 0xc0) {
            uint32_t version = be32(datagram, 1);
            bool v2 = version == 0x6b3343cf;
            if ((!v2 && version != 1) || ((datagram[0] >> 4) & 3) != unsigned(v2)) break;
            Reader header{datagram, 5};
            View dcid = header.take(header.take(1)[0]);
            View scid = header.take(header.take(1)[0]);
            check(dcid.size <= 20 && scid.size <= 20);
            header.take(header.number());
            uint64_t length = header.number();
            check(length >= 20 && length <= datagram.size - header.pos);
            size_t end = header.pos + size_t(length);
            const std::string key = "quic:" + std::to_string(record) + "/" + std::to_string(version) + "/" + hex(dcid);
            Json state = store.state(key);
            if (!state.value("done", false)) {
                uint64_t number = 0, expected = state.value("next", uint64_t(0));
                Bytes bytes = read_initial(datagram.sub(0, end), header.pos, dcid, v2, expected, number);
                info.recognized = true;
                state["next"] = std::max(expected, number + 1);
                collect_hello(View(bytes), state, info);
                store.state(key, state, packet);
                if (!info.client_hello.empty()) break;
            }
            datagram = datagram.sub(end);
        }
    } catch (const InvalidInitial &) { /* An unrelated or incomplete UDP datagram remains available as raw bytes. */ }
    return info;
}
}
