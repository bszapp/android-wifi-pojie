#pragma once

#include "bytes.h"

#include <functional>
#include <string>

namespace pcap {
constexpr uint32_t max_packet_size = 16 * 1024 * 1024;
struct Packet {
    uint64_t source = 0;
    uint64_t timestamp_ns = 0;
    uint32_t link_type = 127;
    uint32_t original_length = 0;
    Bytes bytes;
    bool queued = false; // input already captured the per-device frame statistics
};
void read_pcap(const std::string &path, uint64_t source, const std::function<void(Packet)> &consumer);
Bytes pcap_header(uint32_t link_type);
Bytes packet_header(const Packet &packet);
}
