#pragma once

#include "wire.h"

namespace pcap {
class Fragments {
public:
    explicit Fragments(Store &store) : store_(store) {}
    std::optional<Bytes> wifi(const Frame &frame, View bytes, int64_t timestamp, int64_t packet,
        std::vector<int64_t> &packet_ids);
    std::optional<Bytes> ipv4(const std::string &source, View bytes, int64_t timestamp, int64_t packet,
        std::vector<int64_t> &packet_ids);
private:
    Store &store_;
    void remove(const std::string &key);
    bool bounded(const Json &state, size_t count) const;
};
}
