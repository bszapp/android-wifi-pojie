#pragma once

#include "store.h"
#include <memory>

namespace pcap {
struct ProtocolContext;
class Http {
public:
    explicit Http(Store &store);
    ~Http();
    void consume(Json &connection, Json &stream, Json &container,
        const ProtocolContext &context, View bytes, bool fin, bool reset);
    bool prepare(int64_t record, const std::string &channel);
    bool needs_work() const { return work_pending_; }
    bool pump();
    void reset() noexcept;
private:
    Store &store_;
    struct Cache;
    std::unique_ptr<Cache> cache_;
    bool work_pending_ = false;
    void finish(Json &message, bool complete, int64_t packet);
    void body(Json &message, View bytes, int64_t packet);
};
}
