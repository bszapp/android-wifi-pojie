#include "fragments.h"

#include <tins/tcp_ip/data_tracker.h>
#include <algorithm>

namespace pcap {
namespace {
Bytes binary(const Json &value) { return value.is_binary() ? Bytes(value.get_binary().begin(), value.get_binary().end()) : Bytes(); }
Json restored(Store &store, const std::string &key, int64_t timestamp, int64_t timeout) {
    Json state = store.state(key);
    if (state.empty() || timestamp - state.value("timestamp", timestamp) > timeout) state = Json{{"parts", Json::object()}};
    state["timestamp"] = timestamp;
    return state;
}
}
void Fragments::remove(const std::string &key) { store_.sql("DELETE FROM state WHERE key=?").bind(1, key).step(); }
bool Fragments::bounded(const Json &state, size_t maximum) const {
    const Json &parts = state.at("parts");
    if (parts.size() > maximum) return false;
    size_t size = 0;
    for (const auto &value : parts) { if (!value.is_binary()) return false; size += value.get_binary().size(); }
    return size <= std::min<uint64_t>(65535, std::min(store_.memory_budget() / 4, store_.disk_limit() / 16));
}
std::optional<Bytes> Fragments::wifi(const Frame &frame, View bytes, int64_t timestamp, int64_t packet,
        std::vector<int64_t> &packet_ids) {
    if (frame.dot.size < 24) return std::nullopt;
    unsigned sequence = le16(frame.dot, 22), fragment = sequence & 15;
    std::string key = "wifiFragment:" + frame.bssid + "/" + frame.device + "/" + frame.a2 + "/" + std::to_string(frame.priority) + "/" + std::to_string(sequence >> 4) + "/" + std::to_string(frame.encrypted);
    Json state = restored(store_, key, timestamp, 2000);
    state["parts"][std::to_string(fragment)] = Json::binary(bytes.copy());
    state["packets"][std::to_string(fragment)] = packet;
    if (!(frame.flags & 0x400)) state["last"] = fragment;
    if (!bounded(state, 16)) { remove(key); store_.add_meta("malformedPayloads", 1); return std::nullopt; }
    if (state.contains("last")) {
        unsigned end = state.at("last"); bool complete = true;
        for (unsigned i = 0; i <= end; ++i) if (!state["parts"].contains(std::to_string(i))) { complete = false; break; }
        if (complete) {
            Bytes result;
            for (unsigned i = 0; i <= end; ++i) {
                const auto key_part = std::to_string(i);
                Bytes part = binary(state["parts"][key_part]);
                result.insert(result.end(), part.begin(), part.end());
                packet_ids.push_back(state["packets"][key_part].get<int64_t>());
            }
            remove(key);
            if (result.size() <= 65535) return result;
            store_.add_meta("malformedPayloads", 1); return std::nullopt;
        }
    }
    store_.state(key, state, packet); return std::nullopt;
}
std::optional<Bytes> Fragments::ipv4(const std::string &source, View bytes, int64_t timestamp, int64_t packet,
        std::vector<int64_t> &packet_ids) {
    if (bytes.size < 20) return std::nullopt;
    size_t header = size_t(bytes[0] & 15) * 4, total = be16(bytes, 2), start = size_t(be16(bytes, 6) & 0x1fff) * 8;
    bool more = be16(bytes, 6) & 0x2000;
    if (header < 20 || total < header || total > bytes.size || start + total - header > 65535 || (more && (total - header) % 8)) { store_.add_meta("malformedPayloads", 1); return std::nullopt; }
    std::string key = "ipFragment:" + source + "/" + hex(bytes.sub(12, 8)) + "/" + std::to_string(be16(bytes, 4)) + "/" + std::to_string(bytes[9]);
    Json state = restored(store_, key, timestamp, 30000);
    state["parts"][std::to_string(start)] = Json::binary(bytes.sub(header, total - header).copy());
    // An IP fragment can itself span multiple 802.11 frames. Replacements reuse the same offset.
    if (packet_ids.empty()) packet_ids.push_back(packet);
    state["packets"][std::to_string(start)] = packet_ids;
    if (!start) state["header"] = Json::binary(bytes.sub(0, header).copy());
    if (!more) state["end"] = start + total - header;
    if (!bounded(state, 256)) { remove(key); store_.add_meta("malformedPayloads", 1); return std::nullopt; }
    if (state.contains("header") && state.contains("end")) {
        Tins::TCPIP::DataTracker tracker(0);
        for (auto it = state["parts"].begin(); it != state["parts"].end(); ++it) tracker.process_payload(uint32_t(std::stoul(it.key())), binary(it.value()));
        uint32_t end = state.at("end");
        if (tracker.sequence_number() == end) {
            packet_ids.clear();
            for (const auto &part : state.at("packets")) {
                for (const auto &id : part) packet_ids.push_back(id.get<int64_t>());
            }
            Bytes result = binary(state["header"]); const auto &payload = tracker.payload();
            result.insert(result.end(), payload.begin(), payload.end()); remove(key);
            if (result.size() > 65535) { store_.add_meta("malformedPayloads", 1); return std::nullopt; }
            result[2] = uint8_t(result.size() >> 8); result[3] = uint8_t(result.size());
            result[6] = result[7] = result[10] = result[11] = 0;
            return result;
        }
    }
    store_.state(key, state, packet); return std::nullopt;
}
}
