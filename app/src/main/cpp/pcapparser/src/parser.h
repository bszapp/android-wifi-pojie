#pragma once

#include "protocols.h"
#include "known_keys.h"
#include "handshake_display.h"
#include "wire.h"

#include <mutex>
#include <atomic>
#include <condition_variable>
#include <thread>

namespace pcap {
class Parser {
public:
    Parser(const std::string &directory, uint64_t disk_limit, uint64_t memory_limit);
    ~Parser();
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
    bool history_pending_ = false;
    bool content_pending_ = false;
    bool metadata_pending_ = false;
    bool stopping_ = false;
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
