#pragma once

#include "wire.h"

namespace pcap {
class HandshakeDisplay {
public:
    explicit HandshakeDisplay(Store &store) : store_(store) {}
    void observe(const Packet &packet, const Frame &frame, int64_t id);
    void context(const Frame &frame, int64_t id);
    void expire(int64_t timestamp_millis);
private:
    Store &store_;
    void save(int64_t id, Json metadata, const Json &state, int64_t packet);
    void finish(int64_t id, Json metadata, Json state, const std::string &status,
        const std::string &reason = "", const std::string &step = "", bool timeout = false);
};
}
