#include "bytes.h"

#include <chrono>
#include <cstdio>
#include <limits>
#include <unistd.h>

#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>
#elif defined(__SSE2__)
#include <emmintrin.h>
#endif

namespace pcap {
uint16_t le16(View d, size_t p) { return uint16_t(d[p]) | uint16_t(d[p + 1]) << 8; }
uint16_t be16(View d, size_t p) { return uint16_t(d[p]) << 8 | d[p + 1]; }
uint32_t le32(View d, size_t p) { return uint32_t(le16(d, p)) | uint32_t(le16(d, p + 2)) << 16; }
uint32_t be32(View d, size_t p) { return uint32_t(be16(d, p)) << 16 | be16(d, p + 2); }
uint64_t be64(View d, size_t p) { return uint64_t(be32(d, p)) << 32 | be32(d, p + 4); }
void append_le(Bytes &d, uint64_t v, size_t n) { while (n--) { d.push_back(uint8_t(v)); v >>= 8; } }

std::string hex(View d) {
    static constexpr char digits[] = "0123456789abcdef";
    std::string result(d.size * 2, '0');
    for (size_t i = 0; i < d.size; ++i) { result[2 * i] = digits[d[i] >> 4]; result[2 * i + 1] = digits[d[i] & 15]; }
    return result;
}
Bytes unhex(std::string_view text) {
    if (text.size() % 2) throw std::invalid_argument("invalid hexadecimal length");
    Bytes result(text.size() / 2);
    auto digit = [](char c) -> int { if (c >= '0' && c <= '9') return c - '0'; if (c >= 'a' && c <= 'f') return c - 'a' + 10; if (c >= 'A' && c <= 'F') return c - 'A' + 10; throw std::invalid_argument("invalid hexadecimal digit"); };
    for (size_t i = 0; i < result.size(); ++i) result[i] = uint8_t(digit(text[2 * i]) * 16 + digit(text[2 * i + 1]));
    return result;
}
std::string mac(View d) {
    if (d.size != 6) return {};
    char buffer[18];
    std::snprintf(buffer, sizeof(buffer), "%02x:%02x:%02x:%02x:%02x:%02x", d[0], d[1], d[2], d[3], d[4], d[5]);
    return buffer;
}
bool unicast(std::string_view value) {
    if (value.size() != 17 || value == "00:00:00:00:00:00") return false;
    char c = value[1];
    return c == '0' || c == '2' || c == '4' || c == '6' || c == '8' || c == 'a' || c == 'c' || c == 'e';
}

std::string utf8(View d) {
    std::string result;
    size_t valid = 0;
    for (size_t i = 0; i < d.size;) {
        if (d.data[i] < 0x80) {
            const size_t begin = i++;
            while (i < d.size && i - begin < 8 && d.data[i] < 0x80) ++i;
            if (i - begin < 8) continue;
            // Only read complete vectors inside the input. Keep malformed-sequence handling scalar.
#if defined(__aarch64__) && defined(__ARM_NEON)
            while (d.size - i >= 16 && vmaxvq_u8(vld1q_u8(d.data + i)) < 128) i += 16;
#elif defined(__SSE2__)
            while (d.size - i >= 16 && !_mm_movemask_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i *>(d.data + i)))) i += 16;
#endif
            while (i < d.size && d.data[i] < 0x80) ++i;
            continue;
        }
        uint8_t c = d.data[i];
        size_t n = c >= 0xc2 && c <= 0xdf ? 2 : c >= 0xe0 && c <= 0xef ? 3 : c >= 0xf0 && c <= 0xf4 ? 4 : 0;
        size_t consumed = 1;
        while (consumed < n && i + consumed < d.size) {
            uint8_t next = d[i + consumed];
            if ((next & 0xc0) != 0x80) break;
            if (consumed == 1 && ((c == 0xe0 && next < 0xa0) || (c == 0xed && next >= 0xa0) || (c == 0xf0 && next < 0x90) || (c == 0xf4 && next >= 0x90))) break;
            ++consumed;
        }
        if (!n || consumed != n) {
            if (result.empty()) result.reserve(d.size);
            if (i > valid) result.append(reinterpret_cast<const char *>(d.data + valid), i - valid);
            result.append("\xef\xbf\xbd");
            valid = i + consumed;
        }
        i += consumed;
    }
    if (!valid) return d.string();
    if (valid < d.size) result.append(reinterpret_cast<const char *>(d.data + valid), d.size - valid);
    return result;
}
std::string base64(View d) {
    static constexpr char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string result;
    result.reserve((d.size + 2) / 3 * 4);
    for (size_t i = 0; i < d.size; i += 3) {
        uint32_t word = uint32_t(d[i]) << 16;
        if (i + 1 < d.size) word |= uint32_t(d[i + 1]) << 8;
        if (i + 2 < d.size) word |= d[i + 2];
        result.push_back(alphabet[word >> 18]); result.push_back(alphabet[word >> 12 & 63]);
        result.push_back(i + 1 < d.size ? alphabet[word >> 6 & 63] : '=');
        result.push_back(i + 2 < d.size ? alphabet[word & 63] : '=');
    }
    return result;
}
uint64_t available_memory() {
    FILE *file = std::fopen("/proc/meminfo", "r");
    if (file) {
        char line[256];
        while (std::fgets(line, sizeof(line), file)) {
            unsigned long long kib;
            if (std::sscanf(line, "MemAvailable: %llu kB", &kib) == 1) { std::fclose(file); return kib * 1024; }
        }
        std::fclose(file);
    }
    long pages = sysconf(_SC_AVPHYS_PAGES), page = sysconf(_SC_PAGESIZE);
    return pages > 0 && page > 0 ? uint64_t(pages) * uint64_t(page) : 32 * 1024 * 1024;
}
uint64_t monotonic_millis() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();
}
}
