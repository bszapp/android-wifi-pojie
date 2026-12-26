#pragma once

#include "store.h"
#include "http.h"
#include "fragments.h"

namespace Tins { class TCP; }

namespace pcap {
struct ProtocolContext {
    int64_t packet = 0, timestamp = 0;
    std::string bssid, device, ssid;
    int direction = 0;
    std::vector<int64_t> fragment_packets;
};
class Protocols {
public:
    explicit Protocols(Store &store) : store_(store), http_(store), fragments_(store) {}
    Priority priority(uint16_t ether_type, View bytes) const;
    void consume(const ProtocolContext &context, uint16_t ether_type, View bytes);
    bool prepare_detail(int64_t record, const std::string &channel) { return http_.prepare(record, channel); }
    bool content_pending() const { return http_.needs_work(); }
    bool pump_content() { return http_.pump(); }
    void reset() { http_.reset(); }
private:
    Store &store_;
    Http http_;
    Fragments fragments_;
    void tcp(const ProtocolContext &context, const Tins::TCP &tcp,
        const std::string &source, const std::string &destination, View segment);
    void dns(const ProtocolContext &context, View raw, const std::string &source,
        const std::string &destination, const std::string &transport, int64_t stream_id = 0);
};
}
