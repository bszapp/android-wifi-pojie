#pragma once

#include "store.h"

namespace pcap {
struct ProtocolContext;

// Transport segments are independent of stream reassembly and of the list projection.
struct Segment {
    View bytes;
    size_t payload_offset = 0;
    int flags = -1;
    uint32_t sequence = 0, acknowledgement = 0;
    int64_t position = 0;
    bool was_upper = false;
};
void create_conversation_schema(Store &store);
int64_t observe_message(Store &store, const ProtocolContext &context, int64_t owner, const Json &message,
                     const Segment &segment, const std::string &source, const std::string &destination);
// Positions are in the reassembled direction, including bytes buffered by earlier segments.
void claim_stream_bytes(Store &store, int64_t owner, int direction, int64_t start, int64_t count);
void repair_conversations(Store &store);
Json communication_record(Store &store, int64_t id, bool detail = false);
Json conversation_page(Store &store, int64_t session, int64_t id, const std::string &channel,
                       uint64_t cursor, size_t limit);
}
