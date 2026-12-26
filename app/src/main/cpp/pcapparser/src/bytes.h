#pragma once

#include <cstddef>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace pcap {
using Bytes = std::vector<uint8_t>;

struct View {
    const uint8_t *data = nullptr;
    size_t size = 0;
    View() = default;
    View(const void *value, size_t length) : data(static_cast<const uint8_t *>(value)), size(length) {}
    explicit View(const Bytes &value) : data(value.data()), size(value.size()) {}
    uint8_t operator[](size_t index) const {
        if (index >= size) throw std::out_of_range("truncated packet");
        return data[index];
    }
    View sub(size_t offset, size_t length = SIZE_MAX) const {
        if (offset > size) throw std::out_of_range("truncated packet");
        return {data ? data + offset : nullptr, length < size - offset ? length : size - offset};
    }
    Bytes copy() const { return size ? Bytes(data, data + size) : Bytes(); }
    std::string string() const { return size ? std::string(reinterpret_cast<const char *>(data), size) : std::string(); }
    bool empty() const { return !size; }
};

uint16_t le16(View data, size_t offset = 0);
uint16_t be16(View data, size_t offset = 0);
uint32_t le32(View data, size_t offset = 0);
uint32_t be32(View data, size_t offset = 0);
uint64_t be64(View data, size_t offset = 0);
void append_le(Bytes &data, uint64_t value, size_t length);
std::string hex(View data);
Bytes unhex(std::string_view text);
std::string mac(View data);
bool unicast(std::string_view value);
std::string utf8(View data);
std::string base64(View data);
uint64_t available_memory();
uint64_t monotonic_millis();
}
