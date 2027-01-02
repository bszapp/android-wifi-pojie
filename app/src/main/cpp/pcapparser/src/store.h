#pragma once

#include "bytes.h"
#include "pcap.h"
#include "quota_vfs.h"

#include <nlohmann/json.hpp>
#include <sqlite3.h>
#include <memory>
#include <string>
#include <unordered_map>

namespace pcap {
using Json = nlohmann::json;
enum class Priority : int { other = 0, dhcp = 1, ssid = 2, handshake = 3 };

class DbError : public std::runtime_error {
public:
    int code;
    DbError(sqlite3 *db, int result, const std::string &operation = "");
};
class Statement {
public:
    struct Cache : std::unordered_map<std::string, sqlite3_stmt *> {
        size_t limit = 64;
    };
    Statement(sqlite3 *db, const std::string &sql, Cache *cache = nullptr);
    ~Statement();
    Statement(const Statement &) = delete;
    Statement &operator=(const Statement &) = delete;
    Statement(Statement &&other) noexcept;
    Statement &bind(int index, int64_t value);
    Statement &bind(int index, const std::string &value);
    Statement &bind(int index, View value);
    Statement &null(int index);
    bool step();
    int64_t integer(int index) const;
    double real(int index) const;
    std::string text(int index) const;
    Bytes blob(int index) const;
    bool is_null(int index) const;
private:
    sqlite3 *db_;
    sqlite3_stmt *statement_;
    Cache *cache_ = nullptr;
    std::string query_;
    void check(int result);
};

class Store {
public:
    // Monotonic topic versions survive coalescing and slow readers.
    int64_t points_version = 0, devices_version = 0, handshakes_version = 0;
    int64_t records_version = 0, disconnections_version = 0;
    Store(const std::string &directory, uint64_t disk_limit, uint64_t memory_limit, QuotaVfs::AvailableSpace available = {});
    ~Store();
    Store(const Store &) = delete;
    Store &operator=(const Store &) = delete;
    Statement sql(const std::string &query) { return Statement(db_, query, &statements_); }
    void exec(const std::string &query);
    int64_t scalar(const std::string &query);
    int changed_rows() const { return sqlite3_changes(db_); }
    int64_t last_id() const { return sqlite3_last_insert_rowid(db_); }
    void begin();
    void commit();
    void rollback();
    int64_t meta(const std::string &key);
    void meta(const std::string &key, int64_t value);
    void add_meta(const std::string &key, int64_t delta);
    int64_t insert(const Packet &packet, Priority priority, const std::string &bssid,
        const std::string &device, const std::string &subtype, bool encrypted, size_t frame_bytes = 0);
    void identify(const std::string &mac, const std::string &name, int priority, int64_t packet);
    void refresh_records(const std::string &bssid, const std::string &mac = "");
    bool record_refresh_pending();
    void refresh_record_batch();
    void use_session_credentials();
    void begin_live() { live_ = true; }
    bool live() const { return live_; }
    void publish_groups(int64_t cutoff);
    void clear_credentials();
    Json state(const std::string &key);
    void state(const std::string &key, const Json &value, int64_t packet = 0);
    int64_t record(int64_t packet, const Json &metadata, Priority priority);
    void update_record(int64_t id, Json metadata);
    Json record(int64_t id, bool published_only = false);
    int64_t udp_record(const std::string &key);
    void touch_udp(const std::string &key, int64_t record, int64_t packet);
    void append(int64_t id, const std::string &channel, View value, int64_t packet);
    struct Content { Bytes bytes; uint64_t cursor = 0, next = 0, total = 0; int64_t packet = 0; };
    Content content(int64_t id, const std::string &channel, uint64_t cursor, size_t limit);
    Json detail(int64_t id, const std::string &channel, uint64_t cursor, size_t limit);
    bool evict(Priority max_priority, int64_t protected_packet = 0);
    bool low_space(uint64_t incoming_bytes = 0);
    void changed(const std::string &entity, const std::string &key, bool removed = false);
    void packet_priority(int64_t packet, Priority priority);
    void resize_memory(bool release_cache = true);
    Json health();
    uint64_t disk_limit() const { return quota_.limit(); }
    uint64_t memory_budget() const { return memory_budget_; }
    uint64_t journal_reserve() const { return journal_reserve_; }
private:
    QuotaVfs quota_;
    sqlite3 *db_ = nullptr;
    Statement::Cache statements_;
    bool session_credentials_ = false;
    bool live_ = false;
    uint64_t page_bytes_ = 4096;
    uint64_t memory_cap_, memory_budget_ = 0, journal_reserve_ = 0, max_pages_ = 0, maintenance_pages_ = 0;
    uint64_t resize_disk();
    void clear_statements();
    void record_identity(Json &metadata);
};
}
