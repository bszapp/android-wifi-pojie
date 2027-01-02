#include "parser.h"
#include "communication_query.h"

#include <tins/exceptions.h>
#include <algorithm>
#include <cerrno>
#include <charconv>
#include <climits>
#include <cstring>
#include <cstdio>
#include <limits>
#include <unistd.h>

namespace pcap {
namespace {
int page_limit(const Json &request) { return std::clamp(request.value("limit", 50), 1, 100); }
int64_t after_id(const Json &request) {
    auto found = request.find("after");
    if (found == request.end() || found->is_null()) return 0;
    if (found->is_number_integer()) {
        if (found->is_number_unsigned() && found->get<uint64_t>() > uint64_t(INT64_MAX)) throw std::invalid_argument("invalid page cursor");
        int64_t value = found->get<int64_t>();
        if (value >= 0) return value;
    } else if (found->is_string()) {
        const auto &text = found->get_ref<const std::string &>();
        int64_t value = 0;
        auto result = std::from_chars(text.data(), text.data() + text.size(), value);
        if (result.ec == std::errc() && result.ptr == text.data() + text.size() && value >= 0) return value;
    }
    throw std::invalid_argument("invalid page cursor");
}
int64_t required_id(const Json &request) {
    auto found = request.find("id");
    if (found == request.end()) throw std::invalid_argument("missing entity id");
    if (found->is_number_unsigned()) {
        uint64_t value = found->get<uint64_t>();
        if (value > uint64_t(INT64_MAX) || value == 0) throw std::invalid_argument("invalid entity id");
        return int64_t(value);
    }
    if (found->is_number_integer()) {
        int64_t value = found->get<int64_t>();
        if (value <= 0) throw std::invalid_argument("invalid entity id");
        return value;
    }
    if (found->is_string()) {
        const auto &text = found->get_ref<const std::string &>();
        int64_t value = 0;
        auto result = std::from_chars(text.data(), text.data() + text.size(), value);
        if (result.ec == std::errc() && result.ptr == text.data() + text.size() && value > 0) return value;
    }
    throw std::invalid_argument("invalid entity id");
}
Json decode_json(const std::string &value) { return Json::parse(value); }
struct WaitingQuery {
    std::atomic<unsigned> &count;
    std::condition_variable &wakeup;
    WaitingQuery(std::atomic<unsigned> &value, std::condition_variable &condition) : count(value), wakeup(condition) { ++count; }
    ~WaitingQuery() { --count; wakeup.notify_all(); }
};
void write_all(int fd, View bytes) {
    while (bytes.size) {
        ssize_t size = ::write(fd, bytes.data, bytes.size);
        if (size < 0 && errno == EINTR) continue;
        if (size <= 0) throw std::runtime_error("cannot write exported PCAP");
        bytes = bytes.sub(size_t(size));
    }
}
}
Parser::Parser(const std::string &directory, uint64_t disk, uint64_t memory) : input(directory,
    [this](const Packet &p){ packet(p); }, [this]{ flush(); },
    [this]{ std::lock_guard<std::mutex> lock(mutex_); signal_event(); }),
    store_(directory, disk, memory), protocols_(store_), known_keys_(store_), handshake_display_(store_), fragments_(store_) {
    seed_counts();
    bool keys_pending = known_keys_.pending();
    history_pending_ = store_.meta("historyPending") != 0 || keys_pending;
    history_cursor_ = keys_pending ? 0 : store_.meta("historyCursor");
    content_pending_ = protocols_.content_pending();
    metadata_pending_ = store_.record_refresh_pending();
    history_worker_ = std::thread([this] { history_loop(); });
}
Parser::~Parser() {
    input.stop();
    {
        std::lock_guard<std::mutex> lock(mutex_);
        try { finish_batch(); } catch (const std::exception &error) { std::fprintf(stderr, "pcapparser close: %s\n", error.what()); }
        stopping_ = true;
    }
    history_wakeup_.notify_all();
    if (history_worker_.joinable()) history_worker_.join();
}
void Parser::packet(const Packet &packet) { enqueue(packet, false); }
void Parser::enqueue(const Packet &packet, bool offline) {
    if (packet.bytes.size() > max_packet_size || packet.original_length < packet.bytes.size() || packet.timestamp_ns > uint64_t(INT64_MAX)) throw std::invalid_argument("invalid packet length or timestamp");
    std::unique_lock<std::mutex> lock(mutex_);
    // Give pending reads a turn without starving live input during continuous polling.
    query_wakeup_.wait_for(lock, std::chrono::milliseconds(1), [this] { return waiting_queries_ == 0; });
    uint64_t now = monotonic_millis();
    const uint64_t weight = packet.bytes.size() * 8 + 16384;
    const uint64_t batch_limit = std::min(store_.memory_budget() / 8, store_.journal_reserve() / 4);
    // The recorder also flushes on a timer. Avoid a second short timer and a separate
    // commit for memory sampling. A standalone producer still has an age limit.
    if (in_batch_ && (pending_weight_ + weight > batch_limit || now - batch_started_ >= 1000 || pending_.size() >= 512)) finish_batch();
    if (!in_batch_ && now - last_resize_ >= 1000) { store_.resize_memory(false); last_resize_ = now; }
    pending_.push_back(packet); pending_weight_ += weight;
    try {
        if (!in_batch_) {
            store_.begin(); in_batch_ = true;
            // A previous COMMIT may have taken most of the next batch's time budget.
            batch_started_ = monotonic_millis();
            offline_batch_ = offline;
        } else if (!offline) offline_batch_ = false;
        apply(packet);
    } catch (const DbError &error) {
        store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); in_batch_ = false;
        if ((error.code & 255) != SQLITE_FULL) { pending_.clear(); pending_weight_ = 0; throw; }
        replay_batch();
    } catch (...) { store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); in_batch_ = false; pending_.clear(); pending_weight_ = 0; throw; }
    request_metadata();
    if (packet.queued) input.accepted();
    signal_event();
}
void Parser::apply(const Packet &packet) {
    Frame frame = parse_frame(packet);
    if (frame.type == 1) {
        for (const auto &address : {frame.a1, frame.a2}) {
            if (!unicast(address)) continue;
            auto s = store_.sql("SELECT 1 FROM aps WHERE bssid=?"); s.bind(1, address);
            if (s.step()) { frame.bssid = address; frame.device = address == frame.a1 ? frame.a2 : frame.a1; if (!unicast(frame.device)) frame.device.clear(); break; }
        }
    }
    Priority priority = frame.retention;
    if (parse_data_ && frame.type == 2 && !frame.encrypted && frame.body.size >= 8 && frame.body[0] == 0xaa && frame.body[1] == 0xaa)
        priority = std::max(priority, protocols_.priority(be16(frame.body, 6), frame.body.sub(8)));
    while (store_.low_space(packet.bytes.size() * 4 + 16384)) {
        if (!store_.evict(priority)) { store_.add_meta("droppedPackets", 1); return; }
    }
    consume(packet, frame, priority);
}
void Parser::finish_batch() {
    if (!in_batch_) return;
    try { store_.commit(); in_batch_ = false; pending_.clear(); pending_weight_ = 0; }
    catch (const DbError &error) {
        store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); in_batch_ = false;
        if ((error.code & 255) != SQLITE_FULL) { pending_.clear(); pending_weight_ = 0; throw; }
        replay_batch();
    }
}
void Parser::replay_batch(bool retry_together) {
    std::vector<Packet> replay = std::move(pending_);
    pending_.clear(); pending_weight_ = 0;
    if (retry_together && replay.size() > 1) {
        // The input fit before the metadata refresh. Retry it once without that extra work.
        try {
            store_.begin();
            for (const Packet &packet : replay) apply(packet);
            store_.commit();
            return;
        } catch (const DbError &error) {
            store_.rollback(); known_keys_.reset_cache(); protocols_.reset();
            if ((error.code & 255) != SQLITE_FULL) throw;
        } catch (...) { store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); throw; }
    }
    for (const Packet &packet : replay) {
        bool done = false;
        while (!done) {
            try { store_.begin(); apply(packet); store_.commit(); done = true; }
            catch (const DbError &error) {
                store_.rollback(); known_keys_.reset_cache(); protocols_.reset();
                if ((error.code & 255) != SQLITE_FULL) throw;
                Frame frame = parse_frame(packet);
                Priority priority = frame.retention;
                if (parse_data_ && frame.type == 2 && !frame.encrypted && frame.body.size >= 8) priority = std::max(priority, protocols_.priority(be16(frame.body, 6), frame.body.sub(8)));
                if (!store_.evict(priority)) { ++dropped_; done = true; }
            } catch (...) { store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); throw; }
        }
    }
}
void Parser::consume(const Packet &packet, Frame &frame, Priority priority) {
    int64_t id = store_.insert(packet, priority, frame.bssid, frame.device, frame.subtype_id, frame.encrypted, frame.frame_length);
    store_.add_meta("packets", 1); store_.add_meta("capturedBytes", int64_t(packet.bytes.size())); store_.add_meta("revision", 1);
    store_.meta("latestTimestamp", std::max(store_.meta("latestTimestamp"), int64_t(packet.timestamp_ns)));
    if (frame.type < 0) { store_.add_meta("unparsedPackets", 1); return; }
    update_entities(packet, frame, id);
    if (known_keys_.observe(frame, id)) request_history();
    handshake_display_.expire(int64_t(packet.timestamp_ns / 1000000));
    handshake_display_.context(frame, id);
    handshake_display_.observe(packet, frame, id);
    if (frame.type == 0 && (frame.subtype == 10 || frame.subtype == 12)) {
        Json metadata{{"id", std::to_string(id)}, {"timestampUnixMillis", packet.timestamp_ns / 1000000}, {"bssid", frame.bssid},
            {"deviceMac", frame.device}, {"type", frame.subtype == 10 ? "DISASSOCIATION" : "DEAUTHENTICATION"}, {"exportPacketCount", 1}};
        metadata["reasonCode"] = frame.body.size >= 2 ? Json(le16(frame.body)) : Json(nullptr);
        store_.sql("INSERT INTO disconnections VALUES(?,?,?)").bind(1, id).bind(2, id).bind(3, metadata.dump()).step();
        store_.changed("disconnection", std::to_string(id));
    }
    if (parse_data_ && (!frame.encrypted || !history_pending_)) decode(packet, frame, id);
    if (protocols_.content_pending()) { content_pending_ = true; history_wakeup_.notify_all(); }
    if (id % 128 == 0) store_.sql("DELETE FROM samples WHERE ts<?").bind(1, store_.meta("latestTimestamp") - 5000000000LL).step();
}
void Parser::decode(const Packet &packet, Frame &frame, int64_t id, bool historical) {
    if (frame.type != 2 || frame.subtype_id == "data.eapol" || (frame.subtype & 4)) return;
    std::optional<Bytes> clear;
    View body = frame.body;
    if (frame.encrypted) { clear = known_keys_.cleartext(frame, id); if (!clear) return; body = View(*clear); }
    ProtocolContext context{id, int64_t(packet.timestamp_ns / 1000000), frame.bssid, frame.device, "", frame.direction, {}};
    std::optional<Bytes> assembled;
    if ((frame.flags & 0x400) || (frame.dot.size >= 24 && (le16(frame.dot, 22) & 15))) {
        assembled = fragments_.wifi(frame, body, context.timestamp, id, context.fragment_packets);
        if (!assembled) { store_.sql("UPDATE packets SET decoded=1 WHERE id=?").bind(1, id).step(); return; }
        body = View(*assembled);
    }
    if (!frame.bssid.empty()) { auto s = store_.sql("SELECT ssid FROM aps WHERE bssid=?"); s.bind(1, frame.bssid); if (s.step()) { Bytes value = s.blob(0); context.ssid = utf8(View(value)); } }
    bool decoded = false;
    auto consume = [&](View payload) {
        if (payload.size < 8 || payload[0] != 0xaa || payload[1] != 0xaa || payload[2] != 3) return;
        if (frame.device.empty() && frame.ds == 2 && protocols_.priority(be16(payload, 6), payload.sub(8)) != Priority::dhcp) return;
        Priority priority = std::max(frame.retention, protocols_.priority(be16(payload, 6), payload.sub(8)));
        if (priority != Priority::other) store_.packet_priority(id, priority);
        if (historical) {
            while (store_.low_space(payload.size * 4 + 16384)) {
                if (!store_.evict(priority, id)) { store_.add_meta("analysisCapacitySkips", 1); return; }
            }
        }
        try {
            protocols_.consume(context, be16(payload, 6), payload.sub(8));
            if (!frame.encrypted && !frame.device.empty()) {
                store_.sql("UPDATE devices SET metadata=json_set(metadata,'$.decryptionStatus','plaintext') WHERE bssid=? AND mac=? AND json_extract(metadata,'$.protocol') IN('unknown','open') AND json_extract(metadata,'$.decryptionStatus')!='plaintext'")
                    .bind(1, frame.bssid).bind(2, frame.device).step();
                if (store_.changed_rows()) store_.changed("device", frame.bssid + "/" + frame.device);
            }
        }
        catch (const Tins::exception_base &) { store_.add_meta("malformedPayloads", 1); }
        decoded = true;
    };
    if (!frame.amsdu) consume(body);
    else for (size_t offset = 0; offset + 14 <= body.size;) {
        size_t length = be16(body, offset + 12);
        if (length > body.size - offset - 14) { store_.add_meta("malformedPayloads", 1); break; }
        consume(body.sub(offset + 14, length));
        offset = (offset + 14 + length + 3) & ~size_t(3);
    }
    if (decoded) store_.sql("UPDATE packets SET decoded=1 WHERE id=?").bind(1, id).step();
}
int64_t Parser::history_bytes() const {
    int64_t bytes = 0;
    for (const auto &entry : history_queues_)
        if (selected(entry.first)) bytes += entry.second.bytes;
    return bytes;
}
void Parser::request_history() {
    signal_event();
    history_queues_.clear();
    history_pending_ = true; history_cursor_ = 0; history_error_.clear();
    store_.meta("historyPending", 1); store_.meta("historyCursor", 0);
    history_wakeup_.notify_all();
}
void Parser::request_metadata() {
    if (!metadata_pending_ && store_.record_refresh_pending()) {
        metadata_pending_ = true; metadata_error_.clear(); history_wakeup_.notify_all();
    }
}
void Parser::history_loop() {
    std::unique_lock<std::mutex> lock(mutex_);
    for (;;) {
        history_wakeup_.wait(lock, [this] { return stopping_ || history_runnable() || content_pending_ || metadata_pending_; });
        // Coalesce rolling notifications without forcing a commit on each deleted chunk.
        // The deadline is measured from the first packet, including time already spent in this batch.
        if (in_batch_ && metadata_pending_ && !history_runnable() && !content_pending_ && !stopping_) {
            const auto started = batch_started_;
            const auto elapsed = monotonic_millis() - started;
            const uint64_t delay = offline_batch_ ? 12 : 100;
            if (elapsed < delay) history_wakeup_.wait_for(lock, std::chrono::milliseconds(delay - elapsed), [this, started] {
                return stopping_ || !in_batch_ || batch_started_ != started || !metadata_pending_ || history_runnable() || content_pending_;
            });
        }
        query_wakeup_.wait_for(lock, std::chrono::milliseconds(1), [this] { return stopping_ || waiting_queries_ == 0; });
        if (stopping_) return;
        try { if (history_runnable()) replay_history_batch(); content_pending_ = content_pending_ || protocols_.content_pending(); }
        catch (const std::exception &error) {
            store_.rollback(); known_keys_.reset_cache(); protocols_.reset();
            history_error_ = std::string(error.what()).substr(0, 1024);
            history_pending_ = false;
        }
        try { if (content_pending_) content_batch(); }
        catch (const std::exception &error) {
            store_.rollback(); protocols_.reset();
            content_error_ = std::string(error.what()).substr(0, 1024); content_pending_ = false;
        }
        try {
            request_metadata();
            if (metadata_pending_) metadata_batch();
        } catch (const std::exception &error) {
            store_.rollback(); metadata_error_ = std::string(error.what()).substr(0, 1024); metadata_pending_ = false;
        }
        signal_event();
        if (!content_pending_) content_ready_.notify_all();
        if (history_runnable() || content_pending_ || metadata_pending_) history_wakeup_.wait_for(lock, std::chrono::milliseconds(1), [this] { return stopping_; });
    }
}
void Parser::replay_history_batch() {
    finish_batch();
    if (!history_pending_) return;
    uint64_t started = monotonic_millis(), weight = 0;
    bool preparing = known_keys_.pending();
    bool indexed = false;
    int64_t latest = 0;
    const uint64_t batch_limit = std::max<uint64_t>(16384, std::min(store_.memory_budget() / 8, store_.journal_reserve() / 4));
    store_.begin();
    try {
      for (unsigned count = 0; count < 128; ++count) {
        if (preparing) {
            if (known_keys_.prepare_pending()) {
                if (monotonic_millis() - started >= 12) break;
                continue;
            }
            preparing = false;
        }
        // Index outstanding rows in short slices. No payload reads during enumeration.
        // New input can extend the tail between batches.
        if (!indexed) {
            indexed = true;
            latest = store_.scalar("SELECT coalesce(max(id),0) FROM packets");
            const auto end = std::min<int64_t>(latest, history_cursor_ + 4096);
            if (end > history_cursor_) {
                auto rows = store_.sql("SELECT p.id,p.subtype,length(p.payload)+16 FROM packets p WHERE p.id>? AND p.id<=? AND p.decoded=0 AND p.encrypted=1 AND (EXISTS(SELECT 1 FROM known_keys k WHERE k.bssid=p.bssid AND k.mac=p.mac) OR (p.mac='' AND EXISTS(SELECT 1 FROM group_keys g WHERE g.bssid=p.bssid))) ORDER BY p.id");
                rows.bind(1, history_cursor_).bind(2, end);
                bool exhausted = true;
                while (rows.step()) {
                    history_cursor_ = rows.integer(0);
                    auto &queue = history_queues_[rows.text(1)];
                    queue.packets.emplace_back(history_cursor_, rows.integer(2));
                    queue.bytes += rows.integer(2);
                    if (monotonic_millis() - started >= 12) { exhausted = false; break; }
                }
                if (exhausted) history_cursor_ = end;
                if (monotonic_millis() - started >= 12) break;
            }
        }
        HistoryQueue *next = nullptr;
        for (auto &entry : history_queues_) {
            auto &items = entry.second.packets;
            if (!items.empty() && selected(entry.first) && (!next || items.front().first < next->packets.front().first))
                next = &entry.second;
        }
        if (!next) {
            if (history_cursor_ >= latest) history_pending_ = false;
            break;
        }
        const auto [id, bytes] = next->packets.front();
        next->packets.pop_front();
        next->bytes -= bytes;
        Packet packet;
        {
            auto s = store_.sql("SELECT source,ts,link,original,payload FROM packets WHERE id=? AND decoded=0");
            s.bind(1, id);
            if (!s.step()) continue;
            packet.source = uint64_t(s.integer(0)); packet.timestamp_ns = uint64_t(s.integer(1)); packet.link_type = uint32_t(s.integer(2)); packet.original_length = uint32_t(s.integer(3)); packet.bytes = s.blob(4);
        }
        Frame frame = parse_frame(packet);
        decode(packet, frame, id, true); store_.add_meta("revision", 1);
        weight += packet.bytes.size() * 8 + 16384;
        if (weight >= batch_limit || monotonic_millis() - started >= 12) break;
      }
      int64_t checkpoint = history_cursor_;
      for (const auto &entry : history_queues_)
          if (!entry.second.packets.empty()) checkpoint = std::min(checkpoint, entry.second.packets.front().first - 1);
      store_.meta("historyPending", history_pending_ || checkpoint < history_cursor_ ? 1 : 0);
      store_.meta("historyCursor", checkpoint);
      store_.commit();
    } catch (const DbError &error) {
        store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); history_queues_.clear();
        history_cursor_ = store_.meta("historyCursor"); history_pending_ = true;
        if ((error.code & 255) == SQLITE_FULL && store_.evict(Priority::other)) return;
        throw;
    } catch (...) {
        store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); history_queues_.clear();
        history_cursor_ = store_.meta("historyCursor"); history_pending_ = true;
        throw;
    }
}
void Parser::content_batch() {
    finish_batch();
    uint64_t started = monotonic_millis();
    store_.begin();
    try {
        for (unsigned count = 0; count < 32 && monotonic_millis() - started < 12; ++count) {
            if (!protocols_.pump_content()) break;
        }
        store_.commit(); content_pending_ = protocols_.content_pending();
    } catch (const DbError &error) {
        store_.rollback(); protocols_.reset();
        if ((error.code & 255) == SQLITE_FULL && store_.evict(Priority::other)) return;
        throw;
    } catch (...) { store_.rollback(); protocols_.reset(); throw; }
}
void Parser::metadata_batch() {
    if (in_batch_) {
        // The worker already owns the session mutex. Commit rolling notifications and the input together.
        try { store_.refresh_record_batch(); }
        catch (...) {
            // A failed refresh can roll back the whole transaction. Restore its packets first,
            // then retry the refresh on its own so the normal error and quota handling still applies.
            store_.rollback(); known_keys_.reset_cache(); protocols_.reset(); in_batch_ = false;
            replay_batch(true);
        }
        if (in_batch_) {
            finish_batch();
            metadata_pending_ = store_.record_refresh_pending();
            return;
        }
    }
    finish_batch();
    store_.begin();
    try {
        store_.refresh_record_batch();
        store_.commit(); metadata_pending_ = store_.record_refresh_pending();
    } catch (const DbError &error) {
        store_.rollback();
        if ((error.code & 255) == SQLITE_FULL && store_.evict(Priority::other)) return;
        throw;
    } catch (...) { store_.rollback(); throw; }
}
void Parser::update_entities(const Packet &packet, const Frame &f, int64_t id) {
    if (!f.identity.empty()) store_.identify(f.a2, f.identity, f.identity_priority, id);
    if (f.bssid.empty()) return;
    store_.sql("INSERT OR IGNORE INTO aps(bssid) VALUES(?)").bind(1, f.bssid).step();
    Json ap;
    { auto s = store_.sql("SELECT metadata FROM aps WHERE bssid=?"); s.bind(1, f.bssid); s.step(); ap = decode_json(s.text(0)); }
    ap["bssid"] = f.bssid;
    if (!ap.contains("ssid")) { ap["ssid"] = nullptr; ap["ssidVisibility"] = "UNKNOWN"; ap["securityProtocols"] = Json::array(); }
    if (f.ssid_element && !f.ssid.empty() && std::any_of(f.ssid.begin(), f.ssid.end(), [](uint8_t byte) { return byte != 0; })) {
        store_.sql("UPDATE aps SET ssid=? WHERE bssid=? AND ssid!=?").bind(1, View(f.ssid)).bind(2, f.bssid).bind(3, View(f.ssid)).step();
        if (store_.changed_rows()) {
            store_.refresh_records(f.bssid);
            if (known_keys_.ssid_changed(f.bssid)) request_history();
            auto devices = store_.sql("SELECT mac FROM devices WHERE bssid=?"); devices.bind(1, f.bssid);
            while (devices.step()) store_.changed("device", f.bssid + "/" + devices.text(0));
        }
        ap["ssid"] = utf8(View(f.ssid));
    }
    if (f.visibility) ap["ssidVisibility"] = f.visibility == 1 ? "VISIBLE" : "HIDDEN";
    if (f.signal && f.a2 == f.bssid &&
        (!ap.contains("lastSignal") || ap["lastSignal"].value("ts", uint64_t(0)) <= packet.timestamp_ns))
        ap["lastSignal"] = Json{{"dbm", *f.signal}, {"ts", packet.timestamp_ns}};
    for (const auto &value : f.security) if (std::find(ap["securityProtocols"].begin(), ap["securityProtocols"].end(), value) == ap["securityProtocols"].end()) ap["securityProtocols"].push_back(value);
    store_.sql("UPDATE aps SET metadata=? WHERE bssid=?").bind(1, ap.dump()).bind(2, f.bssid).step();
    store_.changed("accessPoint", f.bssid);
    if (!f.device.empty()) {
        Json metadata;
        { auto s = store_.sql("SELECT metadata FROM devices WHERE bssid=? AND mac=?"); s.bind(1, f.bssid).bind(2, f.device); if (s.step()) metadata = decode_json(s.text(0)); }
        if (metadata.empty()) {
            metadata = Json{{"mac", f.device}, {"name", nullptr}, {"protocol", "unknown"}, {"decryptionStatus", "protocolUnknown"}};
            auto identity = store_.sql("SELECT name,priority FROM identities WHERE mac=?"); identity.bind(1, f.device);
            if (identity.step()) { metadata["name"] = identity.text(0); metadata["namePriority"] = identity.integer(1); }
        }
        if (f.signal && f.a2 == f.device &&
            (!metadata.contains("lastSignal") || metadata["lastSignal"].value("ts", uint64_t(0)) <= packet.timestamp_ns))
            metadata["lastSignal"] = Json{{"dbm", *f.signal}, {"ts", packet.timestamp_ns}};
        if (f.encrypted && metadata.value("decryptionStatus", "") == "plaintext") {
            metadata["decryptionStatus"] = "protocolUnknown";
            if (metadata.value("protocol", "") == "open") metadata["protocol"] = "unknown";
        }
        store_.sql("INSERT INTO devices VALUES(?,?,?) ON CONFLICT(bssid,mac) DO UPDATE SET metadata=excluded.metadata").bind(1, f.bssid).bind(2, f.device).bind(3, metadata.dump()).step();
        store_.changed("device", f.bssid + "/" + f.device);
    }
    if (!packet.queued) store_.sql("INSERT INTO counters VALUES(?,?,?,1,?) ON CONFLICT(bssid,mac,subtype) DO UPDATE SET packets=packets+1,bytes=bytes+excluded.bytes")
        .bind(1, f.bssid).bind(2, f.device).bind(3, f.subtype_id).bind(4, int64_t(f.frame_length)).step();
    if (f.signal || f.direction) {
        auto s = store_.sql("INSERT INTO samples VALUES(?,?,?,?,?,?,?,?)");
        s.bind(1, id).bind(2, int64_t(packet.timestamp_ns)).bind(3, f.bssid).bind(4, f.device).bind(5, f.subtype_id == "data.eapol" ? 0 : f.direction);
        if (f.signal && f.a2 == f.device) s.bind(6, *f.signal); else s.null(6);
        if (f.signal && f.a2 == f.bssid) s.bind(7, *f.signal); else s.null(7);
        s.bind(8, int64_t(f.frame_length)).step();
    }
}
void Parser::import(const std::string &path, uint64_t source) { read_pcap(path, source, [this](Packet value) { enqueue(value, true); }); flush(); }
void Parser::flush() {
    std::lock_guard<std::mutex> lock(mutex_);
    finish_batch();
    signal_event();
    // The live recorder flushes regularly. Retain pages while the working budget is unchanged.
    store_.resize_memory(false);
    last_resize_ = monotonic_millis();
    request_metadata();
    if (metadata_pending_) history_wakeup_.notify_all();
    if (dropped_) { store_.add_meta("droppedPackets", int64_t(dropped_)); dropped_ = 0; }
}
void Parser::clear(bool handshakes_only) {
    std::lock_guard<std::mutex> gate(input.submission);
    std::lock_guard<std::mutex> lock(mutex_);
    clear_locked(handshakes_only);
    input.reset();
    if (handshakes_only) seed_counts();
    unread_ = 0;
    ++store_.points_version; ++store_.devices_version; ++store_.records_version;
    ++store_.handshakes_version; ++store_.disconnections_version;
    signal_event(); content_ready_.notify_all();
}
void Parser::clear_locked(bool handshakes_only) {
    finish_batch();
    store_.begin();
    try {
        store_.exec("DELETE FROM record_refresh_pending; DELETE FROM record_refresh_jobs; DELETE FROM records; DELETE FROM changes; DELETE FROM channel_totals; DELETE FROM chunks; DELETE FROM text_parts; DELETE FROM http_bodies; DELETE FROM search; DELETE FROM body_search;");
        if (!handshakes_only) store_.exec("DELETE FROM disconnections; DELETE FROM handshakes; DELETE FROM handshake_activity; DELETE FROM handshake_packets;");
        if (handshakes_only) {
            // Retain the device timeline but start the communication list with new packets only.
            store_.meta("hiddenThroughPacket", store_.scalar("SELECT COALESCE(max(id),0) FROM packets"));
            store_.exec("DELETE FROM packets WHERE id IN (SELECT id FROM clearable_packets);");
            store_.exec("DELETE FROM samples WHERE NOT EXISTS(SELECT 1 FROM packets WHERE packets.id=samples.id);");
            store_.exec("DELETE FROM counters;");
            store_.exec("INSERT INTO counters(bssid,mac,subtype,packets,bytes) "
                        "SELECT bssid,mac,subtype,count(*),sum(frame_bytes) FROM packets WHERE bssid!='' GROUP BY bssid,mac,subtype;");
            store_.exec("DELETE FROM handshakes WHERE NOT EXISTS(SELECT 1 FROM handshake_packets WHERE handshake=handshakes.id);");
            store_.exec("DELETE FROM devices WHERE NOT EXISTS(SELECT 1 FROM packets WHERE packets.bssid=devices.bssid AND packets.mac=devices.mac);");
            store_.exec("DELETE FROM aps WHERE NOT EXISTS(SELECT 1 FROM packets WHERE packets.bssid=aps.bssid);");
        } else {
            store_.meta("hiddenThroughPacket", 0);
            store_.exec("DELETE FROM packets; DELETE FROM counters; DELETE FROM samples; DELETE FROM aps; DELETE FROM devices; DELETE FROM identities;");
            store_.exec("DELETE FROM state WHERE key NOT LIKE 'credential:%';");
        }
        store_.exec("DELETE FROM credential_requests; DELETE FROM changes; DELETE FROM conversation_gaps;");
        int64_t session = store_.meta("session") + 1;
        if (session <= 0) session = 1;
        store_.meta("session", session);
        store_.meta("revision", 0);
        store_.meta("packets", store_.scalar("SELECT count(*) FROM packets"));
        store_.meta("capturedBytes", store_.scalar("SELECT COALESCE(sum(length(payload)),0) FROM packets"));
        store_.meta("retainedPackets", store_.scalar("SELECT count(*) FROM packets"));
        store_.meta("recordCount", store_.scalar("SELECT count(*) FROM records"));
        store_.meta("accessPointCount", store_.scalar("SELECT count(*) FROM aps"));
        store_.meta("evictedPackets", 0);
        store_.meta("droppedPackets", 0);
        store_.meta("analysisCapacitySkips", 0);
        store_.meta("latestTimestamp", store_.scalar("SELECT COALESCE(max(ts),0) FROM packets"));
        store_.meta("historyPending", 0);
        store_.meta("historyCursor", 0);
        store_.commit();
    } catch (...) {
        store_.rollback();
        throw;
    }
    pending_.clear();
    pending_weight_ = 0;
    in_batch_ = false;
    dropped_ = 0;
    history_pending_ = false;
    history_cursor_ = 0;
    history_queues_.clear();
    history_error_.clear();
    content_pending_ = false;
    content_error_.clear();
    metadata_pending_ = false;
    metadata_error_.clear();
    known_keys_.reset_cache();
    protocols_.reset();
    history_wakeup_.notify_all();
}
Json Parser::signal(const std::string &bssid, const std::string &mac) {
    Json metadata;
    { auto s = store_.sql(mac.empty() ? "SELECT metadata FROM aps WHERE bssid=?" : "SELECT metadata FROM devices WHERE bssid=? AND mac=?"); s.bind(1, bssid); if (!mac.empty()) s.bind(2, mac); if (!s.step()) return nullptr; metadata = decode_json(s.text(0)); }
    if (!metadata.contains("lastSignal")) return nullptr;
    int64_t last = metadata["lastSignal"]["ts"], latest = metadata["lastSignal"]["dbm"];
    auto a = store_.sql(mac.empty()
        ? "SELECT avg(ap_signal),min(ap_signal),max(ap_signal),count(*) FROM samples WHERE bssid=? AND ap_signal IS NOT NULL AND ts>=?"
        : "SELECT avg(signal),min(signal),max(signal),count(*) FROM samples WHERE bssid=? AND signal IS NOT NULL AND ts>=? AND mac=?");
    a.bind(1, bssid).bind(2, store_.meta("latestTimestamp") - 1000000000); if (!mac.empty()) a.bind(3, mac); a.step();
    bool recent = a.integer(3) > 0;
    return Json{{"latestDbm", latest}, {"averageDbm", recent ? a.real(0) : double(latest)}, {"minimumDbm", recent ? a.integer(1) : latest}, {"maximumDbm", recent ? a.integer(2) : latest}, {"sampleCount", recent ? a.integer(3) : 1}, {"lastSeenUnixMillis", last / 1000000}};
}
std::string Parser::device_filter() const {
    if (show_probe_only_) return {};
    // Filter before LIMIT so a full page of probe responses cannot hide later devices.
    return " AND (NOT EXISTS(SELECT 1 FROM counters c WHERE c.bssid=d.bssid AND c.mac=d.mac AND c.subtype='management.5')"
           " OR EXISTS(SELECT 1 FROM counters c WHERE c.bssid=d.bssid AND c.mac=d.mac AND c.subtype<>'management.5'))";
}
Json Parser::point(const std::string &bssid) {
    auto s = store_.sql("SELECT metadata FROM aps WHERE bssid=?"); s.bind(1, bssid);
    if (!s.step()) return Json::object();
    Json value = decode_json(s.text(0)); value.erase("lastSignal"); value["signal"] = signal(bssid, "");
    auto count = store_.sql("SELECT count(*) FROM devices d WHERE bssid=?" + device_filter()); count.bind(1, bssid); count.step(); value["deviceCount"] = count.integer(0);
    auto handshakes = store_.sql("SELECT count(DISTINCT mac) FROM handshakes WHERE bssid=? AND json_extract(metadata,'$.canValidate')=1 "
                                  "AND json_extract(metadata,'$.status')='success' AND json_extract(metadata,'$.captureQuality')='complete'"); handshakes.bind(1, bssid); handshakes.step(); value["handshakeDeviceCount"] = handshakes.integer(0); return value;
}
Json Parser::device(const std::string &bssid, const std::string &mac) {
    auto s = store_.sql("SELECT metadata FROM devices d WHERE bssid=? AND mac=?" + device_filter()); s.bind(1, bssid).bind(2, mac);
    if (!s.step()) return Json::object();
    Json value = decode_json(s.text(0)); value.erase("lastSignal"); value.erase("namePriority"); value.erase("activeContext"); value["frameGroups"] = Json::array();
    std::string decryption = value.value("decryptionStatus", "protocolUnknown");
    if ((decryption == "protocolUnknown" && !value.value("keyStatusEvaluated", false)) || decryption == "loading" || decryption == "noPassword") {
        Bytes ssid;
        { auto ap = store_.sql("SELECT ssid FROM aps WHERE bssid=?"); ap.bind(1, bssid); if (ap.step()) ssid = ap.blob(0); }
        Json credential = ssid.empty() ? Json::object() : store_.state("credential:" + hex(View(ssid)));
        value["decryptionStatus"] = ssid.empty() ? "incompleteHandshake" : credential.empty() || credential.value("error", false) ? "loading" : credential.value("password", "").empty() ? "noPassword" : "incompleteHandshake";
    }
    value.erase("keyStatusEvaluated");
    Json subtypes = Json::object();
    auto counts = store_.sql("SELECT subtype,packets,bytes FROM counters WHERE bssid=? AND mac=? ORDER BY subtype"); counts.bind(1, bssid).bind(2, mac);
    while (counts.step()) {
        std::string subtype = counts.text(0);
        subtypes[subtype] = Json{{"id", subtype}, {"displayName", frame_subtype_name(subtype)}, {"packetCount", counts.integer(1)}, {"byteCount", counts.integer(2)}};
    }
    for (const char *name : {"management", "control", "data", "other"}) {
        std::string group = name;
        Json g{{"id", group}, {"displayName", frame_group_name(group)}, {"packetCount", 0}, {"byteCount", 0}, {"subtypes", Json::array()}};
        for (unsigned i = 0; i <= 16; ++i) {
            std::string subtype = group + "." + (i < 16 ? std::to_string(i) : group == "data" ? "eapol" : "unclassified");
            if (!subtypes.contains(subtype)) continue;
            const Json &item = subtypes[subtype]; g["subtypes"].push_back(item);
            g["packetCount"] = g["packetCount"].get<int64_t>() + item["packetCount"].get<int64_t>();
            g["byteCount"] = g["byteCount"].get<int64_t>() + item["byteCount"].get<int64_t>();
        }
        value["frameGroups"].push_back(g);
    }
    value["probeOnly"] = subtypes.size() == 1 && subtypes.contains("management.5");
    auto communications = store_.sql("SELECT count(*),COALESCE(sum(kind!='wpa_handshake'),0) FROM records WHERE bssid=? AND mac=? "
        "AND visible=1");
    communications.bind(1, bssid).bind(2, mac); communications.step();
    value["communicationCount"] = communications.integer(0); value["parsedCommunicationCount"] = communications.integer(1); value["communicationRevision"] = store_.meta("revision");
    auto h = store_.sql("SELECT count(*),COALESCE(sum(json_extract(metadata,'$.status')='success' AND json_extract(metadata,'$.captureQuality')='complete'),0) "
                        "FROM handshakes WHERE bssid=? AND mac=? AND json_extract(metadata,'$.canValidate')=1"); h.bind(1, bssid).bind(2, mac); h.step(); value["handshakeCount"] = h.integer(0); value["successfulHandshakeCount"] = h.integer(1);
    auto speed = store_.sql("SELECT COALESCE(sum(CASE WHEN direction=1 THEN bytes ELSE 0 END),0)/5,COALESCE(sum(CASE WHEN direction=2 THEN bytes ELSE 0 END),0)/5 FROM samples WHERE bssid=? AND mac=? AND ts>=?");
    speed.bind(1, bssid).bind(2, mac).bind(3, store_.meta("latestTimestamp") - 5000000000LL); speed.step();
    value["realtime"] = Json{{"signal", signal(bssid, mac)}, {"uploadBytesPerSecond", speed.integer(0)}, {"downloadBytesPerSecond", speed.integer(1)}}; return value;
}
void Parser::seed_counts() {
    auto rows = store_.sql("SELECT subtype,count(*),sum(frame_bytes) FROM packets GROUP BY subtype");
    while (rows.step()) input.seed(rows.text(0), rows.integer(1), rows.integer(2));
}

// Only aggregate metadata reaches SQLite. Unselected packet bodies remain in the
// original source. Keep the same counters and entity pages for both entry points.
void Parser::publish_counts() {
    auto batch = input.take_counts();
    if (batch.empty()) return;
    auto address = [](uint64_t raw) {
        if (!raw) return std::string();
        uint8_t data[6];
        for (int i=5; i>=0; --i) { data[i] = uint8_t(raw); raw >>= 8; }
        return mac(View(data,6));
    };
    try {
        finish_batch();
        store_.begin();
        std::set<std::string> points, devices;
        for (const auto &[key, count] : batch) {
            const auto &[first, second, type] = key;
            if (type.compare(0,8,"control.") == 0) continue;
            points.insert(address(first));
        }
        for (const auto &ap : points) {
            store_.sql("INSERT OR IGNORE INTO aps(bssid,metadata) VALUES(?,json_object('bssid',?,'securityProtocols',json('[]')))")
                .bind(1,ap).bind(2,ap).step();
        }
        for (const auto &[key, count] : batch) {
            const auto &[first, second, type] = key;
            auto ap = address(first), device = address(second);
            if (type.compare(0,8,"control.") == 0) {
                auto known = [&](const std::string &candidate) {
                    return !candidate.empty() && (points.count(candidate) ||
                        store_.sql("SELECT 1 FROM aps WHERE bssid=?").bind(1,candidate).step());
                };
                if (!known(ap)) {
                    if (!known(device)) continue;
                    ap.swap(device);
                }
                points.insert(ap);
            }
            if (!device.empty() && devices.insert(ap + "/" + device).second) {
                store_.sql("INSERT OR IGNORE INTO devices(bssid,mac,metadata) VALUES(?,?,json_object('mac',?,'protocol','unknown','decryptionStatus','protocolUnknown'))")
                    .bind(1,ap).bind(2,device).bind(3,device).step();
            }
            store_.sql("INSERT INTO counters VALUES(?,?,?,?,?) ON CONFLICT(bssid,mac,subtype) DO UPDATE SET "
                       "packets=packets+excluded.packets,bytes=bytes+excluded.bytes")
                .bind(1,ap).bind(2,device).bind(3,type).bind(4,count.packets).bind(5,count.bytes).step();
        }
        for (const auto &ap : points) store_.changed("accessPoint",ap);
        for (const auto &device : devices) store_.changed("device",device);
        store_.add_meta("revision",1);
        store_.commit();
    } catch (...) {
        store_.rollback();
        input.restore_counts(batch);
        throw;
    }
}
void Parser::signal_event() {
    if (!event_dirty_) { event_dirty_ = true; event_wakeup_.notify_one(); }
}
Json Parser::snapshot() {
    Json result = store_.health(); result["droppedPackets"] = result["droppedPackets"].get<uint64_t>() + dropped_;
    result["historyBytes"] = history_runnable() ? history_bytes() : 0;
    result["historyPending"] = history_runnable(); result["historyCursor"] = history_cursor_; result["historyError"] = history_error_;
    result["keyPreparationPending"] = known_keys_.pending();
    result["contentPending"] = content_pending_; result["contentError"] = content_error_;
    result["metadataPending"] = metadata_pending_; result["metadataError"] = metadata_error_;
    input.snapshot(result, true);
    result["needsNetworks"] = store_.scalar("SELECT EXISTS(SELECT 1 FROM credential_requests)") != 0;
    result["pointsVersion"] = store_.points_version;
    result["devicesVersion"] = store_.devices_version;
    result["recordsVersion"] = store_.records_version;
    result["handshakesVersion"] = store_.handshakes_version;
    result["disconnectionsVersion"] = store_.disconnections_version;
    result["backlogBytes"] = result["activeBytes"].get<int64_t>() + result["historyBytes"].get<int64_t>() +
        (all_types_ ? unread_ : 0);
    return result;
}
// Absolute wall-clock deadline for the next materialization. Sleeping sessions do no work.
int64_t Parser::publish_due(int64_t now) {
    if (!store_.live()) return INT64_MAX;
    // During catch-up consume() advances time in packet order. Wall time would
    // expire a historical record between two adjacent frames of the same input.
    const bool catching_up = input.replaying() || input_state_ == "backlog";
    const auto next_expiration = [&] { return store_.scalar("SELECT COALESCE(min(deadline),-1) FROM handshake_activity"); };
    const auto next_group = [&] { return store_.scalar("SELECT COALESCE(min(pending_since),-1) FROM records WHERE pending_since IS NOT NULL"); };
    auto expiration = catching_up ? int64_t(-1) : next_expiration();
    auto first = next_group();
    const auto now_ns = now * 1000000LL;
    const auto capture = store_.meta("latestTimestamp");
    const bool current = !catching_up && input_state_ == "current";
    const int64_t cutoff = !catching_up && input_state_ == "finished" ? INT64_MAX :
        (current ? std::max<int64_t>(now_ns,capture) : capture) - 5000000000LL;
    const bool expire = expiration >= 0 && expiration <= now;
    const bool publish = first >= 0 && first <= cutoff;
    if (expire || publish) {
        finish_batch();
        store_.begin();
        try {
            if (expire) { handshake_display_.expire(now); store_.add_meta("revision",1); }
            if (publish) store_.publish_groups(cutoff);
            store_.commit();
        } catch (...) { store_.rollback(); throw; }
        if (expire) expiration = next_expiration();
        if (publish) first = next_group();
    }
    int64_t due = expiration >= 0 ? expiration : INT64_MAX;
    if (first >= 0 && first <= cutoff) return now + 60; // another page is ready
    if (current && first >= 0) due = std::min<int64_t>(due, first/1000000 + 5001);
    return due;
}
void Parser::events(const std::function<bool(const std::string &)> &deliver) {
    using namespace std::chrono;
    std::unique_lock<std::mutex> lock(mutex_);
    int64_t deadline = INT64_MAX;
    auto next = steady_clock::now();
    while (!events_closed_ && !stopping_) {
        if (!event_dirty_) {
            if (deadline == INT64_MAX) event_wakeup_.wait(lock);
            else event_wakeup_.wait_until(lock, system_clock::time_point(milliseconds(deadline)));
            if (events_closed_ || stopping_) break;
        }
        event_wakeup_.wait_until(lock, next, [&]{ return events_closed_ || stopping_; });
        if (events_closed_ || stopping_) break;
        const auto now = duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
        if (!event_dirty_ && now < deadline) continue;
        event_dirty_ = false;
        finish_batch();
        publish_counts();
        deadline = publish_due(now);
        const auto data = snapshot().dump(-1,' ',true,Json::error_handler_t::replace);
        next = steady_clock::now() + milliseconds(60);
        lock.unlock();
        if (!deliver(data)) return;
        lock.lock();
    }
}
Json Parser::query(const Json &request) {
    std::string op = request.value("op", "health");
    if (op == "awaitContent") {
        std::unique_lock<std::mutex> lock(mutex_);
        content_ready_.wait(lock,[&]{ return !content_pending_ || events_closed_; });
        return Json{{"contentError",content_error_}};
    }
    std::unique_lock<std::mutex> gate(input.submission, std::defer_lock);
    if (op == "parserOptions" || op == "clear") gate.lock();
    WaitingQuery waiting(waiting_queries_, query_wakeup_);
    std::lock_guard<std::mutex> lock(mutex_);
    if (op == "parserOptions") {
        const bool parse_data = request.at("parseData").get<bool>();
        const bool probes = request.at("showProbeOnly").get<bool>();
        // Only the query callback filter; never touch the stored cache for this option.
        if (show_probe_only_ != probes) { ++store_.points_version; ++store_.devices_version; }
        show_probe_only_ = probes;
        const auto types = request.at("frameTypes").get<std::set<std::string>>();
        input.configure(types);
        all_types_ = request.value("allTypes", types.size() == 66);
        signal_event();
        if (parse_data != parse_data_ || !scoped_ || types != selected_types_) {
            finish_batch();
            selected_types_ = types;
            scoped_ = true;
            parse_data_ = parse_data;
            if (history_bytes() > 0) history_pending_ = true;
            if (parse_data_) history_wakeup_.notify_all();
            store_.add_meta("revision", 1);
        }
        return Json{{"ok",true}, {"revision",store_.meta("revision")}};
    }
    if (op == "beginLive") {
        store_.begin_live(); signal_event();
        return Json{{"live",true}};
    }
    if (op == "useSessionCredentials") {
        finish_batch();
        store_.use_session_credentials();
        return Json{{"sessionOnly", true}};
    }
    if (op == "health" || op == "accessPoints" || op == "devices" || op == "device" ||
        op == "accessPoint" || op == "changes") publish_counts();
    if (op == "health") return snapshot();
    if (op == "requestEvent") {
        ++store_.points_version; ++store_.devices_version; ++store_.handshakes_version;
        ++store_.records_version; ++store_.disconnections_version;
        signal_event();
        return Json{{"ok",true}};
    }
    if (op == "inputStats") {
        Json result;
        input.snapshot(result);
        return result;
    }
    if (op == "inputState") {
        const auto state = request.value("state", input_state_);
        const auto unread = std::max<int64_t>(0, request.value("unread", unread_));
        if (state != input_state_ || unread != unread_) {
            input_state_ = state; unread_ = unread;
            signal_event();
        }
        return Json{{"ok",true}};
    }
    if (op == "stopEvents") {
        events_closed_ = true;
        event_wakeup_.notify_all(); content_ready_.notify_all();
        return Json{{"ok",true}};
    }
    if (op == "integrity") {
        auto s = store_.sql("PRAGMA integrity_check");
        return Json{{"integrity", s.step() ? s.text(0) : "unknown"}, {"foreignKeyViolations", store_.scalar("SELECT count(*) FROM pragma_foreign_key_check")}};
    }
    if (op == "clear") {
        clear_locked(request.value("handshakesOnly", false));
        input.reset();
        if (request.value("handshakesOnly",false)) seed_counts();
        signal_event(); content_ready_.notify_all();
        return Json{{"sessionGeneration", store_.meta("session")}, {"revision", store_.meta("revision")}};
    }
    // Publish pending body terms before a keyword lookup. Plain list and status
    // reads see the same connection's latest data without splitting input batches.
    if (in_batch_ && (op == "communicationSearch" || op == "communicationRecords" || op == "communicationWindow" || op == "records") &&
        !request.value("keyword", "").empty()) finish_batch();
    if (auto result = communication_query(store_, request)) return std::move(*result);
    if (op == "detail") {
        if (request.contains("sessionGeneration") && request.at("sessionGeneration") != store_.meta("session")) throw std::invalid_argument("parser session changed");
        std::string channel = request.value("channel", "detail");
        static const char *channels[] = {"detail", "request", "response", "requestHeaders", "responseHeaders", "requestBody", "responseBody", "rawRequest", "rawResponse", "rawRequestBody", "rawResponseBody", "rawUpload", "rawDownload", "rawDns", "packets", "packetBytes"};
        if (std::find(std::begin(channels), std::end(channels), channel) == std::end(channels)) throw std::invalid_argument("unknown content channel");
        int64_t id = required_id(request);
        if (request.contains("bssid") || request.contains("mac")) {
            Json record = store_.record(id);
            if (record.empty() || (request.contains("bssid") && record.value("bssid", "") != request.at("bssid")) ||
                (request.contains("mac") && record.value("deviceMac", "") != request.at("mac"))) throw std::invalid_argument("record does not belong to the requested device");
        }
        bool loading = protocols_.prepare_detail(id, channel);
        if (loading) { signal_event(); content_pending_ = true; content_error_.clear(); history_wakeup_.notify_all(); }
        Json result = store_.detail(id, channel, request.value("cursor", uint64_t(0)), std::clamp(request.value("limit", 65536), 1, 65536));
        result["loading"] = loading;
        if (loading) result["complete"] = false;
        return result;
    }
    if (op == "device") return device(request.at("bssid"), request.at("mac"));
    if (op == "accessPoint") return point(request.at("bssid"));
    if (op == "handshake") {
        auto s = store_.sql("SELECT metadata FROM handshakes WHERE id=?"); s.bind(1, required_id(request));
        return s.step() ? decode_json(s.text(0)) : Json::object();
    }
    if (op == "disconnection") {
        auto s = store_.sql("SELECT metadata FROM disconnections WHERE id=?"); s.bind(1, required_id(request));
        return s.step() ? decode_json(s.text(0)) : Json::object();
    }
    const int64_t session = store_.meta("session");
    bool reset = request.contains("sessionGeneration") && request.at("sessionGeneration") != 0 && request.at("sessionGeneration") != session;
    Json result{{"sessionGeneration", session}, {"revision", store_.meta("revision")}, {"reset", reset}, {"values", Json::array()}, {"nextAfter", nullptr}};
    if (reset) return result;
    int limit = page_limit(request);
    size_t page_bytes = 4096;
    auto append = [&](Json value, const char *cursor_key) {
        size_t bytes = value.dump(-1, ' ', true, Json::error_handler_t::replace).size() + 1;
        if (int(result["values"].size()) == limit || page_bytes + bytes > 192 * 1024) {
            if (result["values"].empty()) throw std::runtime_error("list item exceeds response byte limit");
            result["nextAfter"] = result["values"].back().at(cursor_key);
            return false;
        }
        page_bytes += bytes;
        result["values"].push_back(std::move(value));
        return true;
    };
    if (op == "accessPoints") {
        auto s = store_.sql("SELECT bssid FROM aps WHERE bssid>? ORDER BY bssid LIMIT ?"); s.bind(1, request.value("after", "")).bind(2, limit + 1);
        while (s.step()) if (!append(point(s.text(0)), "bssid")) break;
    } else if (op == "devices") {
        std::string bssid = request.at("bssid");
        auto s = store_.sql("SELECT mac FROM devices d WHERE bssid=? AND mac>?" + device_filter() + " ORDER BY mac LIMIT ?"); s.bind(1, bssid).bind(2, request.value("after", "")).bind(3, limit + 1);
        while (s.step()) if (!append(device(bssid, s.text(0)), "mac")) break;
    } else if (op == "records") {
        std::string bssid = request.value("bssid", ""), mac = request.value("mac", ""), kind = request.value("kind", ""), keyword = request.value("keyword", "");
        std::string filter;
        std::vector<std::string> arguments;
        auto condition = [&](const char *expression, const std::string &value) {
            if (!filter.empty()) filter += " AND ";
            filter += expression; arguments.push_back(value);
        };
        if (!bssid.empty()) condition("bssid=?", bssid);
        if (!mac.empty()) condition("mac=?", mac);
        if (!kind.empty()) condition("kind=?", kind);
        if (!keyword.empty()) {
            std::string phrase = "\"";
            for (char value : keyword) { phrase.push_back(value); if (value == '"') phrase.push_back(value); }
            phrase.push_back('"');
            condition("id IN(SELECT record FROM search WHERE search MATCH ? UNION SELECT t.record FROM body_search JOIN text_parts t ON t.id=body_search.rowid WHERE body_search MATCH ?)", phrase);
            arguments.push_back(phrase);
        }
        auto bind_filter = [&](Statement &s, int index) {
            for (const auto &argument : arguments) s.bind(index++, argument);
        };
        auto s = store_.sql("SELECT id FROM records WHERE id>? AND kind!='group'" + (filter.empty() ? "" : " AND " + filter) + " ORDER BY id LIMIT ?");
        s.bind(1, after_id(request)); bind_filter(s, 2); s.bind(int(arguments.size()) + 2, limit + 1);
        while (s.step()) if (!append(store_.record(s.integer(0)), "id")) break;
        if (request.value("includeCount", true)) {
            if (filter.empty()) result["count"] = store_.meta("recordCount");
            else {
                auto count = store_.sql("SELECT count(*) FROM records WHERE kind!='group' AND " + filter); bind_filter(count, 1); count.step(); result["count"] = count.integer(0);
            }
        }
    } else if (op == "credentialRequests") {
        result["credentialEpoch"] = store_.meta("credentialEpoch");
        uint64_t now = monotonic_millis();
        auto s = store_.sql("SELECT id,ssid,epoch FROM credential_requests WHERE id>? AND next_request<=? ORDER BY id LIMIT ?");
        s.bind(1, after_id(request)).bind(2, int64_t(now)).bind(3, limit + 1);
        while (s.step()) {
            Bytes ssid = s.blob(1);
            if (!append(Json{{"id", std::to_string(s.integer(0))}, {"type", "credentialRequest"}, {"ssidBase64", base64(View(ssid))}, {"ssidHex", hex(View(ssid))}, {"credentialEpoch", s.integer(2)}}, "id")) break;
            store_.sql("UPDATE credential_requests SET next_request=? WHERE id=?").bind(1, int64_t(now + 2000)).bind(2, s.integer(0)).step();
        }
    } else if (op == "changes") {
        auto s = store_.sql("SELECT sequence,entity,key,removed FROM changes WHERE sequence>? ORDER BY sequence LIMIT ?"); s.bind(1, after_id(request)).bind(2, limit);
        while (s.step()) { if (!append(Json{{"sequence", s.integer(0)}, {"entity", s.text(1)}, {"key", s.text(2)}, {"removed", s.integer(3) != 0}}, "sequence")) break; result["nextAfter"] = s.integer(0); }
        result["oldestAvailable"] = store_.scalar("SELECT COALESCE(min(sequence),0) FROM changes");
    } else if (op == "handshakes" || op == "disconnections") {
        bool handshake = op == "handshakes";
        std::string bssid = request.value("bssid", ""), mac = request.value("mac", "");
        std::string filters;
        const bool published = request.value("publishedOnly", false);
        if (published) filters += " AND json_extract(metadata,'$.canValidate')=1";
        if (!bssid.empty()) filters += " AND bssid=?";
        if (!mac.empty()) filters += " AND mac=?";
        const bool timeline = handshake && !published;
        std::string sql;
        if (timeline) {
            // A range change can deliver the management prefix after the completed
            // row (or after the prefix timed out). Compare capture order before
            // applying the page cursor. Keep both stored rows and their IDs intact.
            sql = R"SQL(
                WITH timeline AS (
                    SELECT h.id,p.ts,p.subtype,lead(h.id) OVER capture AS successor,
                           lag(h.id) OVER capture AS previous
                    FROM (SELECT id,bssid,mac FROM handshakes WHERE 1)SQL" + filters + R"SQL() h
                    LEFT JOIN packets p ON p.id=h.id
                    WINDOW capture AS (PARTITION BY h.bssid,h.mac,p.source
                        ORDER BY p.ts,p.subtype='data.eapol',h.id)
                )
                SELECT a.id,a.metadata FROM timeline t JOIN handshakes a ON a.id=t.id
                WHERE a.id>? AND NOT (
                    json_extract(a.metadata,'$.status') IN ('unknown','inProgress')
                    AND NOT EXISTS (SELECT 1 FROM json_each(a.metadata,'$.capturedSteps')
                                    WHERE value NOT IN ('authentication','association'))
                    AND EXISTS (
                        SELECT 1 FROM handshakes b JOIN packets p ON p.id=b.id
                        WHERE b.id IN (t.previous,t.successor)
                          AND (
                            (b.id=t.successor AND p.ts<t.ts+10000000000
                             AND json_extract(a.metadata,'$.lastUnixMillis')<=p.ts/1000000
                             AND (p.subtype='data.eapol'
                               OR (t.subtype='management.0' AND p.subtype='management.1')
                               OR (t.subtype='management.2' AND p.subtype='management.3')
                               OR (t.subtype='management.11' AND p.subtype IN ('management.0','management.2'))))
                            OR (b.id=t.previous AND a.id>b.id AND
                                json_extract(a.metadata,'$.lastUnixMillis')<=json_extract(b.metadata,'$.lastUnixMillis'))
                          )
                          AND NOT EXISTS (
                            SELECT 1 FROM json_each(a.metadata,'$.capturedPacketTypes') x
                            JOIN json_each(b.metadata,'$.capturedPacketTypes') y ON x.value=y.value
                            WHERE x.value!='SSID_CONTEXT'
                          )
                          AND json_extract(b.metadata,'$.status')='success'
                          AND json_extract(b.metadata,'$.captureQuality')='complete'
                    )
                ) ORDER BY a.id LIMIT ?
            )SQL";
        } else {
            sql = handshake ? "SELECT id,metadata FROM handshakes WHERE id>?" + filters + " ORDER BY id LIMIT ?"
                            : "SELECT id,metadata FROM disconnections WHERE id>? ORDER BY id LIMIT ?";
        }
        auto s = store_.sql(sql);
        int argument = 1;
        if (!timeline) s.bind(argument++, after_id(request));
        if (handshake && !bssid.empty()) s.bind(argument++, bssid);
        if (handshake && !mac.empty()) s.bind(argument++, mac);
        if (timeline) s.bind(argument++, after_id(request));
        s.bind(argument, limit + 1);
        while (s.step()) if (!append(decode_json(s.text(1)), "id")) break;
    } else throw std::invalid_argument("unknown parser query operation");
    return result;
}
void Parser::credential(View ssid, const std::string &password, bool raw_psk, bool lookup_failed, std::optional<int64_t> epoch) {
    if (!ssid.size || ssid.size > 32 || (!password.empty() && (raw_psk ? password.size() != 64 : password.size() < 8 || password.size() > 63))) throw std::invalid_argument("invalid known network credential");
    if (raw_psk && !password.empty()) (void)unhex(password);
    std::lock_guard<std::mutex> lock(mutex_);
    finish_batch();
    if (epoch && *epoch < 0) throw std::invalid_argument("invalid credential epoch");
    if (epoch && *epoch != store_.meta("credentialEpoch")) return;
    const std::string key = "credential:" + hex(ssid);
    Json value{{"password", password}, {"rawPsk", raw_psk}, {"error", lookup_failed}};
    bool changed = store_.state(key) != value;
    if (!changed) return;
    bool previous_pending = history_pending_;
    int64_t previous_cursor = history_cursor_;
    std::string previous_error = history_error_;
    store_.begin();
    try {
        store_.state(key, value);
        store_.sql("DELETE FROM credential_requests WHERE ssid=?").bind(1, ssid).step();
        store_.add_meta("credentialRevision", 1);
        store_.add_meta("revision", 1);
        known_keys_.credential_changed(ssid);
        auto devices = store_.sql("SELECT d.bssid,d.mac FROM devices d JOIN aps a ON a.bssid=d.bssid WHERE a.ssid=?"); devices.bind(1, ssid);
        while (devices.step()) store_.changed("device", devices.text(0) + "/" + devices.text(1));
        request_history();
        store_.commit();
    } catch (...) {
        store_.rollback(); known_keys_.reset_cache();
        history_pending_ = previous_pending; history_cursor_ = previous_cursor; history_error_ = std::move(previous_error);
        throw;
    }
}
void Parser::invalidate_credentials() {
    std::lock_guard<std::mutex> lock(mutex_);
    finish_batch();
    bool previous_pending = history_pending_;
    int64_t previous_cursor = history_cursor_;
    std::string previous_error = history_error_;
    store_.begin();
    try {
        store_.clear_credentials();
        store_.exec("DELETE FROM credential_requests; DELETE FROM group_keys; DELETE FROM known_keys; UPDATE group_frames SET pending=1; DELETE FROM state WHERE key LIKE 'groupKey:%'");
        store_.add_meta("credentialEpoch", 1);
        store_.add_meta("credentialRevision", 1);
        store_.add_meta("revision", 1);
        store_.exec("INSERT OR IGNORE INTO key_jobs SELECT id FROM known_contexts");
        store_.exec("UPDATE devices SET metadata=json_set(metadata,'$.activeContext',0,'$.keyStatusEvaluated',json('false'),'$.decryptionStatus','protocolUnknown') WHERE json_extract(metadata,'$.decryptionStatus') NOT IN('secure','plaintext')");
        store_.sql("INSERT INTO credential_requests(ssid,epoch) SELECT DISTINCT a.ssid,? FROM aps a JOIN devices d ON d.bssid=a.bssid WHERE length(a.ssid)>0 AND json_extract(d.metadata,'$.decryptionStatus') NOT IN('secure','plaintext')")
            .bind(1, store_.meta("credentialEpoch")).step();
        auto devices = store_.sql("SELECT bssid,mac FROM devices");
        while (devices.step()) store_.changed("device", devices.text(0) + "/" + devices.text(1));
        known_keys_.reset_cache();
        request_history();
        store_.commit();
    } catch (...) {
        store_.rollback(); known_keys_.reset_cache();
        history_pending_ = previous_pending; history_cursor_ = previous_cursor; history_error_ = std::move(previous_error);
        throw;
    }
}
void Parser::export_pcap(int fd, const Json &filter) {
    if (fd < 0) throw std::invalid_argument("invalid PCAP output descriptor");
    std::lock_guard<std::mutex> lock(mutex_);
    std::string sql = "SELECT source,ts,link,original,payload FROM packets WHERE 1=1";
    std::vector<std::string> arguments;
    auto text_filter = [&](const char *column, const std::string &value) {
        if (value.empty()) return;
        sql += " AND " + std::string(column) + "=?";
        arguments.push_back(value);
    };
    // A handshake export is scoped by handshake_packets, which includes AP broadcast SSID context
    // frames whose mac column is empty; bssid/mac equality would drop those frames.
    const std::string handshake = filter.value("handshake", "");
    if (handshake.empty()) {
        text_filter("bssid", filter.value("bssid", ""));
        text_filter("mac", filter.value("mac", ""));
    }
    const auto add_id_filter = [&](const char *table, const char *key, const std::string &value) {
        if (value.empty()) return;
        try { (void)std::stoll(value); } catch (...) { throw std::invalid_argument("invalid PCAP export record id"); }
        sql += " AND id IN(SELECT packet FROM " + std::string(table) + " WHERE " + key + "=?)";
        arguments.push_back(value);
    };
    add_id_filter("handshake_packets", "handshake", handshake);
    if (filter.contains("disconnection") && !filter.at("disconnection").get<std::string>().empty()) {
        const std::string value = filter.at("disconnection").get<std::string>();
        try { (void)std::stoll(value); } catch (...) { throw std::invalid_argument("invalid PCAP export disconnection id"); }
        sql += " AND id IN(SELECT packet FROM disconnections WHERE id=?)";
        arguments.push_back(value);
    }
    if (filter.contains("subtypes")) {
        if (!filter.at("subtypes").is_array() || filter.at("subtypes").size() > 128) throw std::invalid_argument("invalid PCAP export subtype list");
        if (!filter.at("subtypes").empty()) {
            sql += " AND subtype IN(";
            for (size_t index = 0; index < filter.at("subtypes").size(); ++index) {
                if (index) sql += ",";
                sql += "?";
                arguments.push_back(filter.at("subtypes").at(index).get<std::string>());
            }
            sql += ")";
        }
    }
    sql += " ORDER BY ts,id";
    auto s = store_.sql(sql);
    for (size_t index = 0; index < arguments.size(); ++index) s.bind(int(index + 1), arguments[index]);
    uint32_t link = 0; bool header = false;
    while (s.step()) {
        Packet p; p.source = uint64_t(s.integer(0)); p.timestamp_ns = uint64_t(s.integer(1)); p.link_type = uint32_t(s.integer(2)); p.original_length = uint32_t(s.integer(3)); p.bytes = s.blob(4);
        if (!header) { link = p.link_type; write_all(fd, View(pcap_header(link))); header = true; }
        if (p.link_type != link) throw std::runtime_error("PCAP export cannot mix link types");
        write_all(fd, View(packet_header(p))); write_all(fd, View(p.bytes));
    }
    if (!header) write_all(fd, View(pcap_header(127)));
}
}
