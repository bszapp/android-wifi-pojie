#include "pcap.h"

#include <fstream>

namespace pcap {
void read_pcap(const std::string &path, uint64_t source, const std::function<void(Packet)> &consumer) {
    std::ifstream file(path, std::ios::binary);
    if (!file) throw std::runtime_error("cannot open PCAP: " + path);
    uint8_t global[24];
    file.read(reinterpret_cast<char *>(global), sizeof(global));
    if (file.gcount() != sizeof(global)) throw std::runtime_error("truncated PCAP header");
    View header(global, sizeof(global));
    uint32_t magic = le32(header);
    bool little = magic == 0xa1b2c3d4 || magic == 0xa1b23c4d;
    bool nano = magic == 0xa1b23c4d || magic == 0x4d3cb2a1;
    if (!little && magic != 0xd4c3b2a1 && magic != 0x4d3cb2a1) throw std::runtime_error("unsupported PCAP magic");
    auto u16 = little ? le16 : be16;
    auto u32 = little ? le32 : be32;
    if (u16(header, 4) != 2 || u16(header, 6) != 4) throw std::runtime_error("unsupported PCAP version");
    uint32_t link = u32(header, 20) & 0xffff;
    for (;;) {
        uint8_t raw[16];
        file.read(reinterpret_cast<char *>(raw), sizeof(raw));
        if (file.gcount() == 0 && file.eof()) return;
        if (file.gcount() != sizeof(raw)) throw std::runtime_error("truncated PCAP packet header");
        View data(raw, sizeof(raw));
        uint32_t length = u32(data, 8), original = u32(data, 12), fraction = u32(data, 4);
        if (length > max_packet_size || original < length || fraction >= (nano ? 1000000000u : 1000000u)) throw std::runtime_error("invalid PCAP packet length or timestamp");
        Packet packet;
        packet.source = source; packet.link_type = link; packet.original_length = original;
        packet.timestamp_ns = uint64_t(u32(data, 0)) * 1000000000 + uint64_t(fraction) * (nano ? 1 : 1000);
        packet.bytes.resize(length);
        file.read(reinterpret_cast<char *>(packet.bytes.data()), length);
        if (file.gcount() != length) throw std::runtime_error("truncated PCAP packet body");
        consumer(std::move(packet));
    }
}
Bytes pcap_header(uint32_t link) {
    Bytes data;
    append_le(data, 0xa1b23c4d, 4); append_le(data, 2, 2); append_le(data, 4, 2);
    append_le(data, 0, 8); append_le(data, max_packet_size, 4); append_le(data, link, 4);
    return data;
}
Bytes packet_header(const Packet &packet) {
    Bytes data;
    append_le(data, packet.timestamp_ns / 1000000000, 4); append_le(data, packet.timestamp_ns % 1000000000, 4);
    append_le(data, packet.bytes.size(), 4); append_le(data, packet.original_length, 4);
    return data;
}
}
