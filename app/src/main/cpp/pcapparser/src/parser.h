#pragma once

#include "protocols.h"
#include "known_keys.h"
#include "handshake_display.h"
#include "wire.h"
#include "input_queue.h"

#include <deque>
#include <map>
#include <set>
#include <mutex>
#include <atomic>
#include <condition_variable>
#include <thread>

namespace pcap {
class Parser {
public:
    Parser(const std::string &directory, uint64_t disk_limit, uint64_t memory_limit);
    ~Parser();
    InputQueue input;
    void events(const std::function<bool(const std::string &)> &deliver);
    void packet(const Packet &packet);
    void import(const std::string &path, uint64_t source);
    void flush();
    void clear(bool handshakes_only);
    Json query(const Json &request);
    void credential(View ssid, const std::string &password, bool raw_psk, bool lookup_failed = false, std::optional<int64_t> epoch = std::nullopt);
    void invalidate_credentials();
    void export_pcap(int fd, const Json &filter);
private:
    std::mutex mutex_;
    std::condition_variable event_wakeup_, content_ready_;
    bool event_dirty_ = true, events_closed_ = false;
    std::string input_state_ = "current";
    int64_t unread_ = 0;
    bool all_types_ = true;
    void signal_event();
    void publish_counts();
    void seed_counts();
    Json snapshot();
    int64_t publish_due(int64_t now);
    std::atomic<unsigned> waiting_queries_{0};
    std::condition_variable query_wakeup_;
    Store store_;
    Protocols protocols_;
    KnownKeys known_keys_;
    HandshakeDisplay handshake_display_;
    Fragments fragments_;
    uint64_t last_resize_ = 0, dropped_ = 0;
    std::vector<Packet> pending_;
    uint64_t pending_weight_ = 0, batch_started_ = 0;
    bool in_batch_ = false, offline_batch_ = false;
    bool show_probe_only_ = false;
    bool parse_data_ = true;
    bool history_pending_ = false;
    bool history_runnable() const { return history_pending_ && parse_data_; }
    std::string device_filter() const;
    bool content_pending_ = false;
    bool metadata_pending_ = false;
    bool stopping_ = false;
    // Keep offsets only. Disabled subtypes keep their place without waking the worker.
    struct HistoryQueue {
        std::deque<std::pair<int64_t, int64_t>> packets;
        int64_t bytes = 0;
    };
    std::map<std::string, HistoryQueue> history_queues_;
    std::set<std::string> selected_types_;
    bool scoped_ = false;
    bool selected(const std::string &type) const { return !scoped_ || selected_types_.count(type); }
    int64_t history_bytes() const;
    int64_t history_cursor_ = 0;
    std::string history_error_;
    std::string content_error_;
    std::string metadata_error_;
    std::condition_variable history_wakeup_;
    std::thread history_worker_;
    void decode(const Packet &packet, Frame &frame, int64_t id, bool historical = false);
    void history_loop();
    void replay_history_batch();
    void content_batch();
    void metadata_batch();
    void request_metadata();
    void clear_locked(bool handshakes_only);
    void request_history();
    void enqueue(const Packet &packet, bool offline);
    void apply(const Packet &packet);
    void finish_batch();
    void replay_batch(bool retry_together = false);
    void consume(const Packet &packet, Frame &frame, Priority priority);
    void update_entities(const Packet &packet, const Frame &frame, int64_t id);
    Json point(const std::string &bssid);
    Json device(const std::string &bssid, const std::string &mac);
    Json signal(const std::string &bssid, const std::string &mac);
};
}
