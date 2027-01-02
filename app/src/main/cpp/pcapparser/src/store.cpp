#include "store.h"
#include "conversation.h"

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <limits>
#include <map>
#include <mutex>

namespace pcap {
namespace {
std::atomic<uint64_t> sessions{0};
std::mutex budget_mutex;
std::map<const Store *, uint64_t> budgets;
uint64_t memory_allowance(uint64_t cap) {
    uint64_t fair = std::min<uint64_t>(64 * 1024 * 1024, available_memory() / (8 * std::max<uint64_t>(1, sessions.load())));
    if (cap) fair = std::min(fair, cap);
    return std::max<uint64_t>(1024 * 1024, fair);
}
std::string search_document(const Json &metadata) {
    std::string result;
    for (const char *key : {"kind", "bssid", "deviceMac", "ssid", "deviceName", "sourceAddress", "destinationAddress", "summary", "domain", "url", "method", "protocol", "contentType", "statusCode"}) {
        auto value = metadata.find(key);
        if (value != metadata.end()) { result += value->is_string() ? value->get<std::string>() : value->dump(); result.push_back('\n'); }
    }
    return result;
}
void budget(const Store *store, uint64_t bytes) {
    std::lock_guard<std::mutex> lock(budget_mutex);
    if (bytes) budgets[store] = bytes;
    else budgets.erase(store);
    uint64_t total = 0;
    for (const auto &entry : budgets) total += entry.second;
    sqlite3_hard_heap_limit64(sqlite3_int64(total ? total : 16 * 1024 * 1024));
}
}
DbError::DbError(sqlite3 *db, int result, const std::string &operation)
    : std::runtime_error(operation.empty() ? sqlite3_errmsg(db) : operation + ": " + sqlite3_errmsg(db)), code(result) {}
Statement::Statement(sqlite3 *db, const std::string &query, Cache *cache) : db_(db), statement_(nullptr), cache_(cache), query_(query) {
    if (cache_) {
        auto found = cache_->find(query);
        if (found != cache_->end()) { statement_ = found->second; cache_->erase(found); return; }
    }
    check(sqlite3_prepare_v3(db, query.c_str(), int(query.size()), SQLITE_PREPARE_PERSISTENT, &statement_, nullptr));
}
Statement::~Statement() {
    if (!statement_) return;
    sqlite3_reset(statement_); sqlite3_clear_bindings(statement_);
    try { if (cache_ && cache_->size() < cache_->limit && cache_->emplace(query_, statement_).second) return; } catch (...) { }
    sqlite3_finalize(statement_);
}
Statement::Statement(Statement &&other) noexcept : db_(other.db_), statement_(other.statement_), cache_(other.cache_), query_(std::move(other.query_)) { other.statement_ = nullptr; }
void Statement::check(int result) { if (result != SQLITE_OK) throw DbError(db_, result); }
Statement &Statement::bind(int index, int64_t value) { check(sqlite3_bind_int64(statement_, index, value)); return *this; }
Statement &Statement::bind(int index, const std::string &value) { check(sqlite3_bind_text(statement_, index, value.data(), int(value.size()), SQLITE_TRANSIENT)); return *this; }
Statement &Statement::bind(int index, View value) {
    static const uint8_t empty = 0;
    check(sqlite3_bind_blob64(statement_, index, value.data ? value.data : &empty, value.size, SQLITE_TRANSIENT)); return *this;
}
Statement &Statement::null(int index) { check(sqlite3_bind_null(statement_, index)); return *this; }
bool Statement::step() { int result = sqlite3_step(statement_); if (result == SQLITE_ROW) return true; if (result != SQLITE_DONE) throw DbError(db_, result, sqlite3_sql(statement_)); return false; }
int64_t Statement::integer(int index) const { return sqlite3_column_int64(statement_, index); }
double Statement::real(int index) const { return sqlite3_column_double(statement_, index); }
std::string Statement::text(int index) const { const auto *p = sqlite3_column_text(statement_, index); return p ? std::string(reinterpret_cast<const char *>(p), size_t(sqlite3_column_bytes(statement_, index))) : std::string(); }
Bytes Statement::blob(int index) const { return View(sqlite3_column_blob(statement_, index), size_t(sqlite3_column_bytes(statement_, index))).copy(); }
bool Statement::is_null(int index) const { return sqlite3_column_type(statement_, index) == SQLITE_NULL; }

Store::Store(const std::string &directory, uint64_t disk, uint64_t memory, QuotaVfs::AvailableSpace available)
    : quota_(directory, disk, std::move(available)), memory_cap_(memory) {
    int result = sqlite3_open_v2((quota_.directory() + "/capture.sqlite").c_str(), &db_, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_NOMUTEX, quota_.name());
    if (result != SQLITE_OK) { std::string message = db_ ? sqlite3_errmsg(db_) : "cannot open SQLite"; sqlite3_close(db_); db_ = nullptr; throw std::runtime_error(message); }
    ++sessions;
    try {
        sqlite3_extended_result_codes(db_, 1);
        sqlite3_limit(db_, SQLITE_LIMIT_LENGTH, int(quota_.dynamic() ? max_packet_size + 65536 : std::min<uint64_t>(max_packet_size + 65536, disk / 8)));
        // The session directory already has a single owner. Retain the journal handle across commits.
        if (quota_.dynamic()) exec("PRAGMA locking_mode=EXCLUSIVE");
        // Larger leaves reduce page writes and keep typical detail blocks on-page.
        // Set this before auto_vacuum creates the first page. Existing files keep their size.
        const bool large = quota_.dynamic() && memory_allowance(memory_cap_) >= 16 * 1024 * 1024 && quota_.limit() >= 128 * 1024 * 1024;
        exec(large ? "PRAGMA page_size=16384" : "PRAGMA page_size=4096");
        exec(std::string("PRAGMA journal_mode=") + (quota_.dynamic() ? "PERSIST" : "TRUNCATE") + "; PRAGMA auto_vacuum=INCREMENTAL; PRAGMA synchronous=NORMAL; PRAGMA temp_store=MEMORY; PRAGMA mmap_size=0; PRAGMA foreign_keys=ON;");
        resize_memory();
        page_bytes_ = uint64_t(scalar("PRAGMA page_size"));
        // Create the schema atomically, without syncing the journal after every table and index.
        begin();
        exec(R"SQL(
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY,value INTEGER NOT NULL) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS packets(id INTEGER PRIMARY KEY AUTOINCREMENT,source INTEGER NOT NULL,ts INTEGER NOT NULL,link INTEGER NOT NULL,original INTEGER NOT NULL,priority INTEGER NOT NULL,bssid TEXT NOT NULL,mac TEXT NOT NULL,subtype TEXT NOT NULL,encrypted INTEGER NOT NULL,decoded INTEGER NOT NULL DEFAULT 0,frame_bytes INTEGER NOT NULL,payload BLOB NOT NULL,
 clearable INTEGER AS (priority=0 AND subtype!='management.4' AND subtype!='management.5' AND subtype!='management.8') VIRTUAL);
CREATE INDEX IF NOT EXISTS packet_retention ON packets(priority,id);
CREATE INDEX IF NOT EXISTS packet_device ON packets(bssid,mac,id);
CREATE INDEX IF NOT EXISTS packet_pending ON packets(decoded,encrypted,id,bssid,mac);
CREATE TABLE IF NOT EXISTS state(key TEXT PRIMARY KEY,packet INTEGER NOT NULL,value BLOB NOT NULL) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS state_packet ON state(packet);
CREATE TABLE IF NOT EXISTS aps(bssid TEXT PRIMARY KEY,ssid BLOB NOT NULL DEFAULT X'',metadata TEXT NOT NULL DEFAULT '{}') WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS devices(bssid TEXT NOT NULL,mac TEXT NOT NULL,metadata TEXT NOT NULL DEFAULT '{}',PRIMARY KEY(bssid,mac)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS device_mac ON devices(mac,bssid);
CREATE VIEW IF NOT EXISTS clearable_packets AS
 SELECT id,length(payload) AS bytes FROM packets WHERE clearable;
CREATE TABLE IF NOT EXISTS identities(mac TEXT PRIMARY KEY,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,name TEXT NOT NULL,priority INTEGER NOT NULL) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS ap_ssid ON aps(ssid,bssid);
CREATE TABLE IF NOT EXISTS credential_requests(id INTEGER PRIMARY KEY AUTOINCREMENT,ssid BLOB NOT NULL UNIQUE,epoch INTEGER NOT NULL,next_request INTEGER NOT NULL DEFAULT 0);
CREATE TRIGGER IF NOT EXISTS request_credential_change AFTER INSERT ON credential_requests BEGIN
 INSERT INTO changes(entity,key,removed) VALUES('credentialRequest',CAST(NEW.id AS TEXT),0);
END;
CREATE TRIGGER IF NOT EXISTS remove_credential_request AFTER DELETE ON credential_requests BEGIN
 INSERT INTO changes(entity,key,removed) VALUES('credentialRequest',CAST(OLD.id AS TEXT),1);
END;
CREATE TABLE IF NOT EXISTS known_contexts(id INTEGER PRIMARY KEY,bssid TEXT NOT NULL,mac TEXT NOT NULL,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,state BLOB NOT NULL);
CREATE INDEX IF NOT EXISTS known_context_device ON known_contexts(bssid,mac,id);
CREATE INDEX IF NOT EXISTS known_context_ap ON known_contexts(bssid,id);
CREATE TABLE IF NOT EXISTS key_jobs(context INTEGER PRIMARY KEY REFERENCES known_contexts(id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS known_keys(bssid TEXT NOT NULL,mac TEXT NOT NULL,context INTEGER NOT NULL REFERENCES known_contexts(id) ON DELETE CASCADE,revision INTEGER NOT NULL,ccmp INTEGER NOT NULL,ptk BLOB NOT NULL,PRIMARY KEY(bssid,mac,context)) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS group_frames(packet INTEGER PRIMARY KEY REFERENCES packets(id) ON DELETE CASCADE,bssid TEXT NOT NULL,mac TEXT NOT NULL,frame BLOB NOT NULL,pending INTEGER NOT NULL DEFAULT 1);
CREATE INDEX IF NOT EXISTS group_frame_pending ON group_frames(pending,packet);
CREATE INDEX IF NOT EXISTS group_frame_device ON group_frames(bssid,mac,packet);
CREATE TABLE IF NOT EXISTS group_keys(bssid TEXT NOT NULL,key_index INTEGER NOT NULL,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,context INTEGER NOT NULL REFERENCES known_contexts(id) ON DELETE CASCADE,cipher TEXT NOT NULL,key BLOB NOT NULL,PRIMARY KEY(bssid,key_index,packet)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS group_key_packet ON group_keys(packet);
CREATE INDEX IF NOT EXISTS group_key_context ON group_keys(context);
CREATE TABLE IF NOT EXISTS counters(bssid TEXT NOT NULL,mac TEXT NOT NULL,subtype TEXT NOT NULL,packets INTEGER NOT NULL,bytes INTEGER NOT NULL,PRIMARY KEY(bssid,mac,subtype)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS empty_counters ON counters(packets) WHERE packets<=0;
CREATE TABLE IF NOT EXISTS samples(id INTEGER PRIMARY KEY,ts INTEGER NOT NULL,bssid TEXT NOT NULL,mac TEXT NOT NULL,direction INTEGER NOT NULL,signal INTEGER,ap_signal INTEGER,bytes INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS sample_time ON samples(ts);
CREATE INDEX IF NOT EXISTS sample_device ON samples(bssid,mac,ts);
CREATE INDEX IF NOT EXISTS sample_ap ON samples(bssid,ts);
CREATE TABLE IF NOT EXISTS changes(sequence INTEGER PRIMARY KEY AUTOINCREMENT,entity TEXT NOT NULL,key TEXT NOT NULL,removed INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS handshakes(id INTEGER PRIMARY KEY,bssid TEXT NOT NULL,mac TEXT NOT NULL,metadata TEXT NOT NULL,state BLOB NOT NULL);
CREATE INDEX IF NOT EXISTS handshake_device ON handshakes(bssid,mac,id);
CREATE TABLE IF NOT EXISTS handshake_activity(handshake INTEGER PRIMARY KEY REFERENCES handshakes(id) ON DELETE CASCADE,deadline INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS handshake_deadline ON handshake_activity(deadline,handshake);
CREATE TRIGGER IF NOT EXISTS remove_handshake_change AFTER DELETE ON handshakes BEGIN
 INSERT INTO changes(entity,key,removed) VALUES('handshake',CAST(OLD.id AS TEXT),1);
END;
CREATE TABLE IF NOT EXISTS handshake_packets(handshake INTEGER NOT NULL REFERENCES handshakes(id) ON DELETE CASCADE,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,PRIMARY KEY(handshake,packet)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS handshake_packet_source ON handshake_packets(packet,handshake);
CREATE TABLE IF NOT EXISTS disconnections(id INTEGER PRIMARY KEY,packet INTEGER REFERENCES packets(id) ON DELETE CASCADE,metadata TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS records(id INTEGER PRIMARY KEY AUTOINCREMENT,packet INTEGER REFERENCES packets(id) ON DELETE SET NULL,bssid TEXT NOT NULL,mac TEXT NOT NULL,kind TEXT NOT NULL,ts INTEGER NOT NULL,revision INTEGER NOT NULL,metadata TEXT NOT NULL,priority INTEGER NOT NULL,
 pending_since INTEGER,
 visible INTEGER AS (pending_since IS NULL AND NOT (COALESCE(json_extract(metadata,'$.streamContainer'),0) OR COALESCE(json_extract(metadata,'$.grouped'),0))) STORED);
CREATE INDEX IF NOT EXISTS pending_transport ON records(pending_since) WHERE pending_since IS NOT NULL;
CREATE INDEX IF NOT EXISTS visible_by_time ON records(ts DESC,id DESC) WHERE visible=1;
CREATE INDEX IF NOT EXISTS record_packet ON records(packet);
CREATE INDEX IF NOT EXISTS record_device ON records(bssid,mac,id);
CREATE INDEX IF NOT EXISTS dhcp_exchange ON records(bssid,mac,json_extract(metadata,'$.transactionId'),id) WHERE kind='dhcp';
CREATE UNIQUE INDEX IF NOT EXISTS record_handshake_id ON records(json_extract(metadata,'$.handshake.id')) WHERE kind='wpa_handshake';
CREATE INDEX IF NOT EXISTS record_ap ON records(bssid,id);
CREATE INDEX IF NOT EXISTS record_kind ON records(kind,id);
CREATE INDEX IF NOT EXISTS record_ap_kind ON records(bssid,kind,id);
CREATE INDEX IF NOT EXISTS record_device_kind ON records(bssid,mac,kind,id);
-- Processing order can differ from packet IDs and timestamps. Only the active mapping expires.
CREATE TABLE IF NOT EXISTS udp_flows(touch INTEGER PRIMARY KEY,key TEXT NOT NULL UNIQUE,
 record INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE);
CREATE INDEX IF NOT EXISTS udp_flow_record ON udp_flows(record);
CREATE INDEX IF NOT EXISTS udp_flow_packet ON udp_flows(packet);
CREATE TRIGGER IF NOT EXISTS limit_udp_flows AFTER INSERT ON udp_flows WHEN (SELECT count(*) FROM udp_flows)>4096 BEGIN
 DELETE FROM udp_flows WHERE touch=(SELECT min(touch) FROM udp_flows);
END;
CREATE TABLE IF NOT EXISTS record_refresh_jobs(bssid TEXT NOT NULL REFERENCES aps(bssid) ON DELETE CASCADE,mac TEXT NOT NULL,after_id INTEGER NOT NULL,through_id INTEGER NOT NULL,PRIMARY KEY(bssid,mac)) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS record_refresh_pending(record INTEGER PRIMARY KEY REFERENCES records(id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS channel_totals(record INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,channel TEXT NOT NULL,bytes INTEGER NOT NULL,lines INTEGER NOT NULL,trimmed INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(record,channel)) WITHOUT ROWID;
-- Store the BLOB in a table leaf. A WITHOUT ROWID index spills even typical 1 KiB chunks to overflow pages.
CREATE TABLE IF NOT EXISTS chunks(record INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,channel TEXT NOT NULL,start INTEGER NOT NULL,line INTEGER NOT NULL,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,data BLOB NOT NULL,PRIMARY KEY(record,channel,start));
CREATE INDEX IF NOT EXISTS chunk_packet ON chunks(packet);
-- On eviction, anchor a surviving record at its oldest remaining packet without scanning its body.
CREATE INDEX IF NOT EXISTS chunk_record_packet ON chunks(record,packet);
CREATE TRIGGER IF NOT EXISTS refresh_dhcp_exchange AFTER DELETE ON records WHEN OLD.kind='dhcp' BEGIN
 INSERT OR IGNORE INTO record_refresh_pending SELECT id FROM records WHERE kind='dhcp' AND bssid=OLD.bssid AND mac=OLD.mac
  AND json_extract(metadata,'$.transactionId')=json_extract(OLD.metadata,'$.transactionId');
END;
CREATE TRIGGER IF NOT EXISTS refresh_removed_content AFTER DELETE ON chunks BEGIN
 INSERT OR IGNORE INTO record_refresh_pending SELECT id FROM records WHERE id=OLD.record;
 UPDATE channel_totals SET trimmed=1 WHERE record=OLD.record AND channel=OLD.channel AND trimmed=0;
END;
CREATE TABLE IF NOT EXISTS text_parts(id INTEGER PRIMARY KEY,record INTEGER NOT NULL,channel TEXT NOT NULL,start INTEGER NOT NULL,content TEXT NOT NULL,FOREIGN KEY(record,channel,start) REFERENCES chunks(record,channel,start) ON DELETE CASCADE);
CREATE INDEX IF NOT EXISTS text_record ON text_parts(record);
CREATE INDEX IF NOT EXISTS text_chunk ON text_parts(record,channel,start);
CREATE VIRTUAL TABLE IF NOT EXISTS body_search USING fts5(content,content='text_parts',content_rowid='id',tokenize='unicode61');
-- Queue IDs only. One top-level statement feeds FTS5 for the whole input batch,
-- avoiding a flush of pending terms at every following statement savepoint.
CREATE TABLE IF NOT EXISTS pending_text(id INTEGER PRIMARY KEY);
CREATE TRIGGER IF NOT EXISTS index_text_part AFTER INSERT ON text_parts BEGIN
 INSERT INTO pending_text VALUES(NEW.id);
END;
CREATE TRIGGER IF NOT EXISTS publish_text_part AFTER DELETE ON pending_text BEGIN
 INSERT INTO body_search(rowid,content) SELECT id,content FROM text_parts WHERE id=OLD.id;
END;
CREATE TRIGGER IF NOT EXISTS unindex_text_part AFTER DELETE ON text_parts BEGIN
 INSERT INTO body_search(body_search,rowid,content) SELECT 'delete',OLD.id,OLD.content
  WHERE NOT EXISTS(SELECT 1 FROM pending_text WHERE id=OLD.id);
 DELETE FROM pending_text WHERE id=OLD.id;
END;
CREATE TABLE IF NOT EXISTS http_bodies(record INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,channel TEXT NOT NULL,encoding TEXT NOT NULL,charset TEXT NOT NULL,closed INTEGER NOT NULL DEFAULT 0,requested INTEGER NOT NULL DEFAULT 0,produced INTEGER NOT NULL DEFAULT 0,touched INTEGER NOT NULL DEFAULT 0,carry BLOB NOT NULL DEFAULT X'',error TEXT NOT NULL DEFAULT '',done INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(record,channel)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS http_body_pending ON http_bodies(requested,done,touched);
CREATE VIRTUAL TABLE IF NOT EXISTS search USING fts5(record UNINDEXED,content,tokenize='unicode61');
CREATE TRIGGER IF NOT EXISTS remove_record_search AFTER DELETE ON records BEGIN
 DELETE FROM search WHERE rowid=OLD.id;
 INSERT INTO changes(entity,key,removed) VALUES('record',CAST(OLD.id AS TEXT),1);
END;
CREATE TRIGGER IF NOT EXISTS delete_packet_content BEFORE DELETE ON packets BEGIN
 DELETE FROM chunks WHERE packet=OLD.id;
 DELETE FROM conversation_events WHERE packet=OLD.id;
 DELETE FROM records WHERE packet=OLD.id AND NOT EXISTS(SELECT 1 FROM chunks WHERE record=records.id)
     AND NOT EXISTS(SELECT 1 FROM conversation_events WHERE owner=records.id);
 UPDATE records SET packet=COALESCE((SELECT min(packet) FROM chunks WHERE record=records.id),
     (SELECT packet FROM conversation_events WHERE owner=records.id ORDER BY ts LIMIT 1)),revision=revision+1 WHERE packet=OLD.id;
 DELETE FROM state WHERE packet=OLD.id;
END;
-- Keep the UI byte counters in the same transaction as admission, promotion and removal.
-- Each retained frame contributes a PCAP record header. The global header is counted by the caller.
CREATE TRIGGER IF NOT EXISTS count_packet_insert AFTER INSERT ON packets BEGIN
 INSERT INTO meta VALUES('retainedPackets',1),('retainedCaptureBytes',16+length(NEW.payload)),
  ('nonHandshakeBytes',NEW.clearable*(16+length(NEW.payload)))
  ON CONFLICT(key) DO UPDATE SET value=value+excluded.value;
END;
CREATE TRIGGER IF NOT EXISTS count_packet_delete AFTER DELETE ON packets BEGIN
 UPDATE meta SET value=value-1 WHERE key='retainedPackets';
 UPDATE meta SET value=value-(16+length(OLD.payload)) WHERE key='retainedCaptureBytes';
 UPDATE meta SET value=value-(16+length(OLD.payload)) WHERE OLD.clearable AND key='nonHandshakeBytes';
END;
CREATE TRIGGER IF NOT EXISTS count_packet_reclassification AFTER UPDATE OF priority,subtype ON packets
 WHEN NEW.clearable!=OLD.clearable BEGIN
 UPDATE meta SET value=value+(NEW.clearable-OLD.clearable)*(16+length(NEW.payload)) WHERE key='nonHandshakeBytes';
END;
CREATE TRIGGER IF NOT EXISTS count_record_insert AFTER INSERT ON records WHEN NEW.kind!='group' BEGIN
 INSERT INTO meta VALUES('recordCount',1) ON CONFLICT(key) DO UPDATE SET value=value+1;
END;
CREATE TRIGGER IF NOT EXISTS count_record_delete AFTER DELETE ON records WHEN OLD.kind!='group' BEGIN
 UPDATE meta SET value=value-1 WHERE key='recordCount';
END;
CREATE TRIGGER IF NOT EXISTS visible_record_insert AFTER INSERT ON records WHEN NEW.visible BEGIN
 INSERT INTO meta VALUES('visibleRecordCount',1) ON CONFLICT(key) DO UPDATE SET value=value+1;
END;
CREATE TRIGGER IF NOT EXISTS visible_record_delete AFTER DELETE ON records WHEN OLD.visible BEGIN
 UPDATE meta SET value=value-1 WHERE key='visibleRecordCount';
END;
CREATE TRIGGER IF NOT EXISTS visible_record_update AFTER UPDATE OF metadata,pending_since ON records WHEN NEW.visible!=OLD.visible BEGIN
 UPDATE meta SET value=value+NEW.visible-OLD.visible WHERE key='visibleRecordCount';
END;
CREATE TRIGGER IF NOT EXISTS count_ap_insert AFTER INSERT ON aps BEGIN
 INSERT INTO meta VALUES('accessPointCount',1) ON CONFLICT(key) DO UPDATE SET value=value+1;
END;
CREATE TRIGGER IF NOT EXISTS count_ap_delete AFTER DELETE ON aps BEGIN
 UPDATE meta SET value=value-1 WHERE key='accessPointCount';
END;
)SQL");
        create_conversation_schema(*this);
        // Deletion triggers also emit changes. Bound all producers together, and
        // leave room for packet data when the caller selects a very small quota.
        const auto history = std::clamp<uint64_t>(quota_.limit()/1024,128,4096);
        exec("CREATE TEMP TRIGGER trim_capture_changes AFTER INSERT ON main.changes WHEN NEW.sequence%128=0 BEGIN "
             "DELETE FROM changes WHERE sequence<NEW.sequence-"+std::to_string(history)+"; END;");
        exec("UPDATE credential_requests SET next_request=0");
        if (!meta("session")) { int64_t generation; sqlite3_randomness(sizeof(generation), &generation); meta("session", generation & INT64_MAX); }
        commit();
    } catch (...) { clear_statements(); sqlite3_close(db_); db_ = nullptr; budget(this, 0); --sessions; throw; }
}
void Store::clear_statements() { for (const auto &statement : statements_) sqlite3_finalize(statement.second); statements_.clear(); }
Store::~Store() { clear_statements(); if (db_) sqlite3_close(db_); budget(this, 0); --sessions; }
void Store::exec(const std::string &query) { int result = sqlite3_exec(db_, query.c_str(), nullptr, nullptr, nullptr); if (result != SQLITE_OK) throw DbError(db_, result, query + ((result & 255) == SQLITE_FULL ? " [" + quota_.last_full() + "]" : "")); }
int64_t Store::scalar(const std::string &query) { auto s = sql(query); return s.step() ? s.integer(0) : 0; }
void Store::begin() { resize_disk(); exec("BEGIN IMMEDIATE"); }
void Store::commit() {
    sql("DELETE FROM pending_text").step();
    exec("COMMIT");
}
void Store::rollback() { if (!sqlite3_get_autocommit(db_)) exec("ROLLBACK"); }
int64_t Store::meta(const std::string &key) { auto s = sql("SELECT value FROM meta WHERE key=?"); s.bind(1, key); return s.step() ? s.integer(0) : 0; }
void Store::meta(const std::string &key, int64_t value) { sql("INSERT INTO meta VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value").bind(1, key).bind(2, value).step(); }
void Store::add_meta(const std::string &key, int64_t delta) { sql("INSERT INTO meta VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=value+excluded.value").bind(1, key).bind(2, delta).step(); }
int64_t Store::insert(const Packet &p, Priority priority, const std::string &bssid, const std::string &device, const std::string &subtype, bool encrypted, size_t frame_bytes) {
    sql("INSERT INTO packets(source,ts,link,original,priority,bssid,mac,subtype,encrypted,frame_bytes,payload) VALUES(?,?,?,?,?,?,?,?,?,?,?)")
        .bind(1, int64_t(p.source)).bind(2, int64_t(p.timestamp_ns)).bind(3, p.link_type).bind(4, p.original_length)
        .bind(5, int(priority)).bind(6, bssid).bind(7, device).bind(8, subtype).bind(9, encrypted ? 1 : 0).bind(10, int64_t(frame_bytes ? frame_bytes : p.bytes.size())).bind(11, View(p.bytes)).step();
    return sqlite3_last_insert_rowid(db_);
}
void Store::identify(const std::string &mac, const std::string &name, int priority, int64_t packet) {
    if (!unicast(mac) || name.empty() || priority <= 0) return;
    sql("INSERT INTO identities VALUES(?,?,?,?) ON CONFLICT(mac) DO UPDATE SET packet=excluded.packet,name=excluded.name,priority=excluded.priority WHERE excluded.priority>priority")
        .bind(1, mac).bind(2, packet).bind(3, name).bind(4, priority).step();
    std::string best_name;
    { auto best = sql("SELECT name,priority FROM identities WHERE mac=?"); best.bind(1, mac); best.step(); best_name = best.text(0); priority = int(best.integer(1)); }
    auto devices = sql("SELECT bssid,metadata FROM devices WHERE mac=?"); devices.bind(1, mac);
    while (devices.step()) {
        Json metadata = Json::parse(devices.text(1));
        if (priority <= metadata.value("namePriority", 0)) continue;
        metadata["name"] = best_name; metadata["namePriority"] = priority;
        sql("UPDATE devices SET metadata=? WHERE bssid=? AND mac=?").bind(1, metadata.dump()).bind(2, devices.text(0)).bind(3, mac).step();
        changed("device", devices.text(0) + "/" + mac);
        refresh_records(devices.text(0), mac);
    }
}
void Store::refresh_records(const std::string &bssid, const std::string &mac) {
    const std::string filter = mac.empty() ? "" : " AND mac=?";
    auto s = sql("INSERT INTO record_refresh_jobs SELECT ?,?,0,max(id) FROM records WHERE bssid=?" + filter +
        " HAVING max(id) IS NOT NULL ON CONFLICT(bssid,mac) DO UPDATE SET after_id=0,through_id=max(through_id,excluded.through_id)");
    s.bind(1, bssid).bind(2, mac).bind(3, bssid); if (!mac.empty()) s.bind(4, mac); s.step();
}
bool Store::record_refresh_pending() {
    return scalar("SELECT EXISTS(SELECT 1 FROM record_refresh_jobs) OR EXISTS(SELECT 1 FROM record_refresh_pending)") != 0;
}
void Store::refresh_record_batch() {
    constexpr size_t limit = 100;
    if (!scalar("SELECT EXISTS(SELECT 1 FROM record_refresh_pending)")) {
        std::string bssid, mac; int64_t after = 0, through = 0;
        {
            auto job = sql("SELECT bssid,mac,after_id,through_id FROM record_refresh_jobs ORDER BY bssid,mac LIMIT 1");
            if (!job.step()) return;
            bssid = job.text(0); mac = job.text(1); after = job.integer(2); through = job.integer(3);
        }
        size_t count = 0;
        {
            auto rows = sql("SELECT id FROM records WHERE bssid=? AND id>? AND id<=?" + std::string(mac.empty() ? "" : " AND mac=?") + " ORDER BY id LIMIT 100");
            rows.bind(1, bssid).bind(2, after).bind(3, through); if (!mac.empty()) rows.bind(4, mac);
            while (rows.step()) {
                after = rows.integer(0); ++count;
                sql("INSERT OR IGNORE INTO record_refresh_pending VALUES(?)").bind(1, after).step();
            }
        }
        if (count < limit || after == through) sql("DELETE FROM record_refresh_jobs WHERE bssid=? AND mac=?").bind(1, bssid).bind(2, mac).step();
        else sql("UPDATE record_refresh_jobs SET after_id=? WHERE bssid=? AND mac=?").bind(1, after).bind(2, bssid).bind(3, mac).step();
    }
    std::vector<int64_t> ids;
    { auto rows = sql("SELECT record FROM record_refresh_pending ORDER BY record LIMIT 100"); while (rows.step()) ids.push_back(rows.integer(0)); }
    const uint64_t started = monotonic_millis();
    for (int64_t id : ids) {
        Json value = record(id);
        if (!value.empty()) update_record(id, std::move(value));
        sql("DELETE FROM record_refresh_pending WHERE record=?").bind(1, id).step();
        if (monotonic_millis() - started >= 12) break;
    }
    if (!ids.empty()) add_meta("revision", 1);
}
void Store::use_session_credentials() {
    if (session_credentials_) return;
    if (scalar("SELECT EXISTS(SELECT 1 FROM state WHERE key LIKE 'credential:%')"))
        throw std::logic_error("session credentials require a fresh store");
    // temp_store=MEMORY keeps the manual input off disk and participates in rollback.
    exec("CREATE TEMP TABLE session_credentials(key TEXT PRIMARY KEY,value BLOB NOT NULL) WITHOUT ROWID");
    session_credentials_ = true;
}
void Store::clear_credentials() {
    exec(session_credentials_ ? "DELETE FROM temp.session_credentials" : "DELETE FROM state WHERE key LIKE 'credential:%'");
}
Json Store::state(const std::string &key) {
    auto s = sql(session_credentials_ && key.rfind("credential:", 0) == 0
        ? "SELECT value FROM temp.session_credentials WHERE key=?" : "SELECT value FROM state WHERE key=?");
    s.bind(1, key);
    return s.step() ? Json::from_cbor(s.blob(0)) : Json::object();
}
void Store::state(const std::string &key, const Json &value, int64_t packet) {
    Bytes data = Json::to_cbor(value);
    if (session_credentials_ && key.rfind("credential:", 0) == 0) {
        sql("INSERT OR REPLACE INTO temp.session_credentials VALUES(?,?)").bind(1, key).bind(2, View(data)).step();
        return;
    }
    sql("INSERT INTO state VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET packet=excluded.packet,value=excluded.value").bind(1, key).bind(2, packet).bind(3, View(data)).step();
}
int64_t Store::record(int64_t packet, const Json &metadata, Priority priority) {
    auto value = metadata;
    record_identity(value);
    value["revision"] = 1;
    sql("INSERT INTO records(packet,bssid,mac,kind,ts,revision,metadata,priority) VALUES(NULLIF(?,0),?,?,?,?,1,'{}',?)")
        .bind(1, packet).bind(2, value.value("bssid", "")).bind(3, value.value("deviceMac", ""))
        .bind(4, value.value("kind", "other")).bind(5, value.value("timestampUnixMillis", int64_t(0))).bind(6, int(priority)).step();
    int64_t id = sqlite3_last_insert_rowid(db_);
    value["id"] = std::to_string(id);
    sql("UPDATE records SET metadata=? WHERE id=?").bind(1, value.dump()).bind(2, id).step();
    sql("INSERT INTO search(rowid,record,content) VALUES(?,?,?)").bind(1, id).bind(2, id).bind(3, search_document(value)).step();
    changed("record", std::to_string(id));
    return id;
}
void Store::update_record(int64_t id, Json metadata) {
    auto s = sql("SELECT revision,metadata FROM records WHERE id=?"); s.bind(1, id); if (!s.step()) return;
    int64_t revision = s.integer(0) + 1;
    record_identity(metadata);
    bool update_search = search_document(Json::parse(s.text(1))) != search_document(metadata);
    metadata["revision"] = revision; metadata["id"] = std::to_string(id);
    sql("UPDATE records SET metadata=?,revision=?,kind=?,ts=CASE WHEN kind='group' THEN ts ELSE ? END WHERE id=?")
        .bind(1, metadata.dump()).bind(2, revision).bind(3, metadata.value("kind", "other"))
        .bind(4, metadata.value("timestampUnixMillis",int64_t(0))).bind(5, id).step();
    if (update_search) {
        sql("DELETE FROM search WHERE rowid=?").bind(1, id).step();
        sql("INSERT INTO search(rowid,record,content) VALUES(?,?,?)").bind(1, id).bind(2, id).bind(3, search_document(metadata)).step();
    }
    changed("record", std::to_string(id));
}
void Store::record_identity(Json &metadata) {
    auto s = sql("SELECT a.ssid,json_extract(d.metadata,'$.name') FROM aps a LEFT JOIN devices d ON d.bssid=a.bssid AND d.mac=? WHERE a.bssid=?");
    s.bind(1, metadata.value("deviceMac", "")).bind(2, metadata.value("bssid", ""));
    if (!s.step()) return;
    Bytes ssid = s.blob(0); if (!ssid.empty()) metadata["ssid"] = utf8(View(ssid));
    if (!s.is_null(1)) metadata["deviceName"] = s.text(1);
}
Json Store::record(int64_t id, bool published_only) {
    auto s = sql("SELECT r.metadata,r.revision,a.ssid,json_extract(d.metadata,'$.name'),r.pending_since FROM records r LEFT JOIN aps a ON a.bssid=r.bssid LEFT JOIN devices d ON d.bssid=r.bssid AND d.mac=r.mac WHERE r.id=?"); s.bind(1, id);
    // Visibility belongs to the live window. Identity refresh writes metadata back to disk.
    if (!s.step() || (published_only && !s.is_null(4))) return Json::object();
    Json result = Json::parse(s.text(0)); result["revision"] = s.integer(1);
    if (!s.is_null(2)) { Bytes ssid = s.blob(2); if (!ssid.empty()) result["ssid"] = utf8(View(ssid)); }
    if (!s.is_null(3)) result["deviceName"] = s.text(3);
    if (result.value("kind", "") == "dhcp" && result.contains("messageType")) {
        static constexpr const char *stages[] = {"地址配置消息", "寻找地址服务器", "服务器提供地址", "设备请求地址",
            "设备拒绝地址", "服务器确认配置", "服务器拒绝请求", "设备释放地址", "设备请求网络配置"};
        const unsigned type = result.at("messageType").get<unsigned>();
        std::string label = stages[type < std::size(stages) ? type : 0];
        for (const auto *field : {"assignedAddress", "requestedAddress", "clientAddress"}) {
            auto address = result.value(field, "");
            if (!address.empty() && address != "0.0.0.0") { label += address; break; }
        }
        char transaction[9];
        std::snprintf(transaction, sizeof(transaction), "%08x", result.value("transactionId", 0u));
        result["displaySummary"] = label + "，事务0x" + transaction;
    }
    return result;
}
int64_t Store::udp_record(const std::string &key) {
    auto s = sql("SELECT record FROM udp_flows WHERE key=?");
    s.bind(1, key);
    return s.step() ? s.integer(0) : 0;
}
void Store::touch_udp(const std::string &key, int64_t record, int64_t packet) {
    sql("INSERT INTO udp_flows(key,record,packet) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET "
        "touch=excluded.touch,record=excluded.record,packet=excluded.packet")
        .bind(1, key).bind(2, record).bind(3, packet).step();
}
void Store::append(int64_t id, const std::string &channel, View value, int64_t packet) {
    if (!value.size) return;
    sql("INSERT OR IGNORE INTO channel_totals(record,channel,bytes,lines) VALUES(?,?,0,0)").bind(1, id).bind(2, channel).step();
    int64_t offset = 0, line = 1;
    { auto s = sql("SELECT bytes,lines FROM channel_totals WHERE record=? AND channel=?"); s.bind(1, id).bind(2, channel); if (s.step()) { offset = s.integer(0); line += s.integer(1); } }
    int64_t start = offset, initial_line = line;
    bool searchable = channel == "detail" || channel == "request" || channel == "response" || channel == "requestHeaders" || channel == "responseHeaders" || channel == "requestBody" || channel == "responseBody";
    if (!searchable && (channel == "rawUpload" || channel == "rawDownload")) {
        auto s = sql("SELECT kind FROM records WHERE id=?"); s.bind(1, id); searchable = s.step() && s.text(0) == "tcp";
    }
    while (value.size) {
        View part = value.sub(0, 8192);
        sql("INSERT INTO chunks VALUES(?,?,?,?,?,?)").bind(1, id).bind(2, channel).bind(3, offset).bind(4, line).bind(5, packet).bind(6, part).step();
        if (searchable) {
            uint64_t previous = uint64_t(std::min<int64_t>(offset, 1024));
            Content overlap = content(id, channel, uint64_t(offset) - previous, size_t(previous));
            Bytes document;
            if (overlap.next == uint64_t(offset)) document = std::move(overlap.bytes);
            document.insert(document.end(), part.data, part.data + part.size);
            sql("INSERT INTO text_parts(record,channel,start,content) VALUES(?,?,?,?)").bind(1, id).bind(2, channel).bind(3, offset).bind(4, utf8(View(document))).step();
        }
        line += std::count(part.data, part.data + part.size, '\n');
        offset += int64_t(part.size); value = value.sub(part.size);
    }
    sql("UPDATE channel_totals SET bytes=?,lines=lines+? WHERE record=? AND channel=?").bind(1, offset).bind(2, line - initial_line).bind(3, id).bind(4, channel).step();
    if (searchable && sqlite3_get_autocommit(db_)) sql("DELETE FROM pending_text").step();
    if (offset < start) throw std::overflow_error("channel length overflow");
}
Json Store::detail(int64_t id, const std::string &channel, uint64_t cursor, size_t limit) {
    limit = std::clamp<size_t>(limit, 1, 65536);
    // Keep a read transaction across the metadata, bounds, content and previous-page queries.
    auto generation = sql("SELECT value FROM meta WHERE key='session'");
    const int64_t session = generation.step() ? generation.integer(0) : 0;
    Json metadata = record(id);
    if (metadata.empty()) throw std::invalid_argument("record is no longer retained");
    if (metadata.value("kind", "") == "group" || channel == "packets" || channel == "packetBytes")
        return conversation_page(*this, session, id, channel, cursor, limit);
    if (channel == "detail" && metadata.value("kind", "") == "dhcp" && metadata.contains("transactionId")) {
        // Count only messages still present in this device's public list. Retries share a stage.
        Json detail = metadata;
        detail["exchange"] = Json::array();
        auto stages = sql("SELECT json_extract(metadata,'$.messageType'),min(id),count(*) FROM records "
                          "WHERE kind='dhcp' AND bssid=? AND mac=? AND json_extract(metadata,'$.transactionId')=? "
                          "GROUP BY 1 ORDER BY min(id)");
        stages.bind(1, metadata.at("bssid").get<std::string>()).bind(2, metadata.at("deviceMac").get<std::string>())
            .bind(3, metadata.at("transactionId").get<int64_t>());
        while (stages.step()) detail["exchange"].push_back(Json{{"type", stages.integer(0)}, {"firstId", stages.integer(1)}, {"count", stages.integer(2)}});
        std::string text = detail.dump(2) + "\n";
        cursor = std::min<uint64_t>(cursor, text.size());
        View page = View(text.data(), text.size()).sub(size_t(cursor), limit);
        return Json{{"sessionGeneration", session}, {"recordId", std::to_string(id)}, {"cursor", cursor},
            {"previousCursor", cursor > limit ? cursor - limit : 0}, {"nextCursor", cursor + page.size}, {"dataBase64", base64(page)},
            {"totalBytes", text.size()}, {"oldestCursor", 0}, {"complete", cursor + page.size == text.size()}, {"channel", channel},
            {"record", metadata}, {"startLine", 1 + std::count(text.begin(), text.begin() + ptrdiff_t(cursor), '\n')}};
    }
    if (metadata.value("kind","")=="https" || metadata.value("kind","")=="http") metadata = communication_record(*this,id);
    int64_t total = 0, oldest = 0;
    bool trimmed = false;
    { auto s = sql("SELECT bytes,trimmed FROM channel_totals WHERE record=? AND channel=?"); s.bind(1, id).bind(2, channel);
      if (s.step()) { total = s.integer(0); trimmed = s.integer(1)!=0; } }
    { auto s = sql("SELECT min(start) FROM chunks WHERE record=? AND channel=?"); s.bind(1, id).bind(2, channel); if (s.step() && !s.is_null(0)) oldest = s.integer(0); else oldest = total; }
    cursor = std::clamp<uint64_t>(cursor, uint64_t(oldest), uint64_t(total));
    Bytes data;
    int64_t start_line = 1;
    uint64_t next = cursor;
    auto s = sql("SELECT start,line,data FROM chunks WHERE record=? AND channel=? AND start>=COALESCE((SELECT max(start) FROM chunks WHERE record=? AND channel=? AND start<=?),?) ORDER BY start");
    s.bind(1, id).bind(2, channel).bind(3, id).bind(4, channel).bind(5, int64_t(cursor)).bind(6, int64_t(cursor));
    bool more = false;
    while (s.step()) {
        Bytes part = s.blob(2);
        uint64_t start = uint64_t(s.integer(0));
        if (start + part.size() <= next) continue;
        next = std::max(next, start);
        size_t offset = size_t(next - start);
        if (data.empty()) {
            cursor = next;
            start_line = s.integer(1) + std::count(part.begin(), part.begin() + ptrdiff_t(offset), '\n');
        }
        size_t count = std::min(part.size() - offset, limit - data.size());
        data.insert(data.end(), part.begin() + ptrdiff_t(offset), part.begin() + ptrdiff_t(offset + count));
        next += count;
        if (data.size() == limit) {
            // Chunks never overlap. The rest of this chunk or the next retained row is the entire lookahead.
            more = offset + count < part.size() || (next < uint64_t(total) && s.step());
            break;
        }
    }
    if (!more) next = uint64_t(total);  // The last chunk may have rolled out before its neighbours.
    uint64_t previous = 0;
    if (cursor > uint64_t(oldest)) {
        size_t remaining = limit;
        auto before = sql("SELECT start,length(data) FROM chunks WHERE record=? AND channel=? AND start<? ORDER BY start DESC");
        before.bind(1, id).bind(2, channel).bind(3, int64_t(cursor));
        while (remaining && before.step()) {
            uint64_t start = uint64_t(before.integer(0));
            size_t available = size_t(std::min<uint64_t>(uint64_t(before.integer(1)), cursor - start));
            size_t count = std::min(available, remaining);
            previous = start + available - count;
            remaining -= count;
        }
    }
    return Json{{"sessionGeneration", session}, {"recordId", std::to_string(id)}, {"cursor", cursor},
        {"previousCursor", previous}, {"nextCursor", next}, {"dataBase64", base64(View(data))},
            {"totalBytes", total}, {"oldestCursor", oldest}, {"trimmed",trimmed}, {"complete", next >= uint64_t(total)}, {"channel", channel}, {"record", metadata}, {"startLine", start_line}};
}
Store::Content Store::content(int64_t id, const std::string &channel, uint64_t cursor, size_t limit) {
    Content result; result.cursor = cursor; result.next = cursor;
    { auto s = sql("SELECT bytes FROM channel_totals WHERE record=? AND channel=?"); s.bind(1, id).bind(2, channel); if (s.step()) result.total = uint64_t(s.integer(0)); }
    auto s = sql("SELECT start,packet,data FROM chunks WHERE record=? AND channel=? AND start>=COALESCE((SELECT max(start) FROM chunks WHERE record=? AND channel=? AND start<=?),?) ORDER BY start");
    s.bind(1, id).bind(2, channel).bind(3, id).bind(4, channel).bind(5, int64_t(cursor)).bind(6, int64_t(cursor));
    limit = std::min<size_t>(limit, 65536);
    while (result.bytes.size() < limit && s.step()) {
        Bytes part = s.blob(2); uint64_t start = uint64_t(s.integer(0));
        if (start + part.size() <= result.next) continue;
        if (start > result.next) { if (result.bytes.empty()) result.cursor = result.next = start; else break; }
        size_t offset = size_t(result.next - start), count = std::min(limit - result.bytes.size(), part.size() - offset);
        result.bytes.insert(result.bytes.end(), part.begin() + ptrdiff_t(offset), part.begin() + ptrdiff_t(offset + count));
        result.next += count; result.packet = s.integer(1);
    }
    return result;
}
bool Store::evict(Priority maximum, int64_t protected_packet) {
    int64_t id, bytes;
    std::string bssid, device, subtype;
    { auto s = sql("SELECT id,frame_bytes,bssid,mac,subtype FROM packets WHERE priority<=? AND id!=? AND (?=0 OR priority<? OR id<?) ORDER BY priority,id LIMIT 1"); s.bind(1, int(maximum)).bind(2, protected_packet).bind(3, protected_packet).bind(4, int(maximum)).bind(5, protected_packet); if (!s.step()) return false; id = s.integer(0); bytes = s.integer(1); bssid = s.text(2); device = s.text(3); subtype = s.text(4); }
    bool own_transaction = sqlite3_get_autocommit(db_) != 0;
    if (own_transaction) begin();
    try {
        sql("DELETE FROM packets WHERE id=?").bind(1, id).step();
        repair_conversations(*this);
        sql("DELETE FROM samples WHERE id=?").bind(1, id).step();
        sql("UPDATE counters SET packets=packets-1,bytes=bytes-? WHERE bssid=? AND mac=? AND subtype=?").bind(1, bytes).bind(2, bssid).bind(3, device).bind(4, subtype).step();
        sql("DELETE FROM counters WHERE packets<=0").step();
        sql("DELETE FROM devices WHERE bssid=? AND mac=? AND NOT EXISTS(SELECT 1 FROM packets WHERE bssid=? AND mac=?)")
            .bind(1, bssid).bind(2, device).bind(3, bssid).bind(4, device).step();
        bool device_removed = changed_rows() != 0;
        if (device_removed) sql("DELETE FROM record_refresh_jobs WHERE bssid=? AND mac=?").bind(1, bssid).bind(2, device).step();
        sql("DELETE FROM aps WHERE bssid=? AND NOT EXISTS(SELECT 1 FROM packets WHERE bssid=?)").bind(1, bssid).bind(2, bssid).step();
        bool ap_removed = changed_rows() != 0;
        exec("DELETE FROM credential_requests WHERE NOT EXISTS(SELECT 1 FROM aps WHERE aps.ssid=credential_requests.ssid)");
        exec("DELETE FROM handshakes WHERE NOT EXISTS(SELECT 1 FROM handshake_packets WHERE handshake=handshakes.id)");
        if (!bssid.empty()) changed("accessPoint", bssid, ap_removed);
        if (!device.empty()) changed("device", bssid + "/" + device, device_removed);
        add_meta("evictedPackets", 1); add_meta("revision", 1);
        if (own_transaction) commit();
    } catch (...) { if (own_transaction) rollback(); throw; }
    return true;
}
bool Store::low_space(uint64_t incoming) {
    // begin() samples the filesystem. The VFS still checks every file growth.
    // Recheck near the reserve so an external release can stop eviction immediately.
    const int64_t used = scalar("PRAGMA page_count") - scalar("PRAGMA freelist_count");
    const int64_t pages = int64_t(incoming / page_bytes_ + (incoming % page_bytes_ != 0));
    if (quota_.dynamic() && (sqlite3_get_autocommit(db_) ||
        int64_t(max_pages_) - used < pages + int64_t(maintenance_pages_ + journal_reserve_ / page_bytes_))) resize_disk();
    return int64_t(max_pages_) - used < int64_t(maintenance_pages_) + pages;
}
uint64_t Store::resize_disk() {
    uint64_t limit = quota_.limit();
    uint64_t reserve = std::min<uint64_t>(32 * 1024 * 1024, limit / 4);
    uint64_t pages = std::clamp<uint64_t>((limit - reserve) / page_bytes_, 1, 4294967294ULL);
    if (pages != max_pages_) exec("PRAGMA max_page_count=" + std::to_string(pages));
    journal_reserve_ = reserve;
    max_pages_ = pages;
    maintenance_pages_ = std::min<uint64_t>(16 * 1024 * 1024 / page_bytes_, pages / 4);
    return limit;
}
void Store::changed(const std::string &entity, const std::string &key, bool removed) {
    if (entity == "accessPoint") ++points_version;
    else if (entity == "device") ++devices_version;
    else if (entity == "handshake") ++handshakes_version;
    else if (entity == "record") ++records_version;
    else if (entity == "disconnection") ++disconnections_version;
    sql("INSERT INTO changes(entity,key,removed) VALUES(?,?,?)").bind(1, entity).bind(2, key).bind(3, removed ? 1 : 0).step();
}
void Store::packet_priority(int64_t packet, Priority priority) {
    sql("UPDATE packets SET priority=max(priority,?) WHERE id=?").bind(1, int(priority)).bind(2, packet).step();
}
void Store::resize_memory(bool release_cache) {
    const uint64_t next_budget = memory_allowance(memory_cap_);
    // Periodic memory checks should not flush a working set that still fits the same budget.
    if (!release_cache && next_budget == memory_budget_) return;
    memory_budget_ = next_budget;
    // The combined packet, protocol and UI working set exceeds 64 prepared statements.
    statements_.limit = memory_budget_ >= 16 * 1024 * 1024 ? 192 : 64;
    if (statements_.size() > statements_.limit) clear_statements();
    budget(this, memory_budget_ / 2);
    exec("PRAGMA cache_size=-" + std::to_string(std::max<uint64_t>(128, memory_budget_ / (4 * 1024))));
    exec("PRAGMA cache_spill=ON");
    sqlite3_db_release_memory(db_);
}
void Store::publish_groups(int64_t cutoff) {
    // Materialize ids before changing the index being scanned. Keep each poll bounded.
    std::vector<int64_t> ids;
    auto rows = sql("SELECT id FROM records WHERE pending_since<=? ORDER BY pending_since LIMIT 512");
    rows.bind(1,cutoff);
    while (rows.step()) ids.push_back(rows.integer(0));
    for (auto id : ids) {
        sql("UPDATE records SET pending_since=NULL,revision=revision+1 WHERE id=?").bind(1,id).step();
        changed("record",std::to_string(id));
    }
    if (!ids.empty()) add_meta("revision",1);
}
Json Store::health() {
    const uint64_t limit = quota_.dynamic() ? resize_disk() : quota_.limit();
    int current = 0, high = 0;
    sqlite3_db_status(db_, SQLITE_DBSTATUS_CACHE_USED, &current, &high, 0);
    // Read the public counters in one SQLite snapshot, including a fresh store with missing zeroes.
    Json result{{"sessionGeneration", 0}, {"revision", 0}, {"credentialEpoch", 0}, {"packets", 0}, {"capturedBytes", 0},
        {"retainedPackets", 0}, {"evictedPackets", 0}, {"droppedPackets", 0}, {"analysisCapacitySkips", 0},
        {"recordCount", 0}, {"visibleRecordCount", 0}, {"accessPointCount", 0}, {"disconnectionCount", 0}, {"retainedCaptureBytes", 0}, {"nonHandshakeBytes", 0}};
    result["latestCommunicationId"] = 0;
    auto counters = sql("SELECT key,value FROM meta UNION ALL SELECT 'disconnectionCount',count(*) FROM disconnections "
                        "UNION ALL SELECT 'latestCommunicationId',seq FROM sqlite_sequence WHERE name='records'");
    while (counters.step()) {
        std::string key = counters.text(0);
        auto entry = result.find(key == "session" ? "sessionGeneration" : key);
        if (entry != result.end()) *entry = counters.integer(1);
    }
    result["diskBytes"] = quota_.used(); result["diskLimitBytes"] = limit; result["diskLimitDynamic"] = quota_.dynamic();
    result["journalReserveBytes"] = journal_reserve_; result["maintenanceReserveBytes"] = maintenance_pages_ * page_bytes_;
    result["memoryBudgetBytes"] = memory_budget_; result["sqliteCacheBytes"] = current;
    return result;
}
}
