#include "communication_query.h"
#include "conversation.h"

#include <algorithm>
#include <bitset>
#include <charconv>
#include <cctype>
#include <set>
#include <sstream>

namespace pcap {
namespace {
constexpr size_t page_bytes = 192 * 1024;
int64_t integer(const Json &value, bool positive = false) {
    int64_t result = -1;
    if (value.is_number_unsigned()) {
        uint64_t number = value.get<uint64_t>();
        if (number <= uint64_t(INT64_MAX)) result = int64_t(number);
    } else if (value.is_number_integer()) result = value.get<int64_t>();
    else if (value.is_string()) {
        const auto &text = value.get_ref<const std::string &>();
        auto parsed = std::from_chars(text.data(), text.data() + text.size(), result);
        if (parsed.ec != std::errc() || parsed.ptr != text.data() + text.size()) result = -1;
    }
    if (result < (positive ? 1 : 0)) throw std::invalid_argument("invalid communication ID or cursor");
    return result;
}
std::string phrase(const std::string &value) {
    std::string result = "\"";
    for (char c : value) { result.push_back(c); if (c == '"') result.push_back('"'); }
    result.push_back('"'); return result;
}
std::string lower(std::string value) {
    for (char &c : value) c = char(std::tolower(static_cast<unsigned char>(c)));
    return value;
}
// FTS rowids refer to text parts, not records. Cache a bounded interval of hits
// for this response only. Rolling may leave holes in either set of IDs.
struct BodyHits {
    std::bitset<8192> hits;
    int64_t first = 0, last = 0;
    bool complete = false;

    bool contains(Store &store, int64_t record, const std::string &term) {
        if (!first && !complete) {
            auto rows = store.sql("SELECT rowid FROM body_search WHERE body_search MATCH ? ORDER BY rowid");
            rows.bind(1, term);
            complete = true;
            while (rows.step()) {
                const int64_t id = rows.integer(0);
                if (!first) first = id;
                if (uint64_t(id - first) >= hits.size()) { complete = false; break; }
                hits.set(size_t(id - first));
                last = id;
            }
        }
        if (!first) return false;
        auto parts = store.sql("SELECT id FROM text_parts WHERE record=? AND id BETWEEN ? AND ?");
        parts.bind(1, record).bind(2, first).bind(3, last);
        while (parts.step()) if (hits.test(size_t(parts.integer(0) - first))) return true;
        if (complete) return false;
        auto tail = store.sql("SELECT 1 FROM text_parts t JOIN body_search ON t.id=body_search.rowid "
                              "WHERE t.record=? AND t.id>? AND body_search MATCH ? LIMIT 1");
        tail.bind(1, record).bind(2, last).bind(3, term);
        return tail.step();
    }
};
struct Term {
    std::string folded, quoted;
    std::unique_ptr<BodyHits> body;
};
std::vector<Term> tokens(const Json &request, bool batch) {
    const std::string keyword = request.value("keyword", "");
    if (keyword.size() > 2048) throw std::invalid_argument("communication keyword exceeds limit");
    std::istringstream input(keyword);
    std::vector<Term> result;
    for (std::string token; input >> token;) {
        result.push_back({lower(token), phrase(token), batch && result.size() < 8 ? std::make_unique<BodyHits>() : nullptr});
    }
    return result;
}
std::string identity(const Json &record) {
    std::string result;
    for (const char *field : {"ssid", "deviceName", "bssid", "deviceMac", "summary", "displaySummary", "sourceAddress", "destinationAddress", "domain", "url", "method", "protocol", "contentType"}) {
        auto value = record.find(field);
        if (value != record.end() && value->is_string()) { result += value->get_ref<const std::string &>(); result.push_back('\n'); }
    }
    return lower(std::move(result));
}
bool matches(Store &store, int64_t id, const Json &record, const std::vector<Term> &words) {
    if (words.empty()) return true;
    const std::string fields = identity(record);
    for (const auto &word : words) {
        if (fields.find(word.folded) != std::string::npos) continue;
        if (record.contains("messageCount")) {
            auto member = store.sql("SELECT 1 FROM conversation_events e WHERE e.grp=? AND "
                "(instr(lower(e.src),?) OR instr(lower(e.dst),?) OR EXISTS(SELECT 1 FROM search WHERE rowid=e.owner AND search MATCH ?) "
                "OR EXISTS(SELECT 1 FROM text_parts t JOIN body_search ON t.id=body_search.rowid WHERE t.record=e.owner "
                "AND t.start IN (SELECT start FROM chunks WHERE record=e.owner AND channel=t.channel AND packet=e.packet) AND body_search MATCH ?)) LIMIT 1");
            member.bind(1,id).bind(2,word.folded).bind(3,word.folded).bind(4,word.quoted).bind(5,word.quoted);
            if (member.step()) continue;
        }
        if (word.body) {
            auto meta = store.sql("SELECT 1 FROM search WHERE rowid=? AND search MATCH ?");
            meta.bind(1, id).bind(2, word.quoted);
            if (!meta.step() && !word.body->contains(store, id, word.quoted)) return false;
        } else {
            auto s = store.sql("SELECT EXISTS(SELECT 1 FROM search WHERE rowid=? AND search MATCH ?) OR EXISTS(SELECT 1 FROM body_search JOIN text_parts t ON t.id=body_search.rowid WHERE t.record=? AND body_search MATCH ?)");
            s.bind(1, id).bind(2, word.quoted).bind(3, id).bind(4, word.quoted); s.step();
            if (!s.integer(0)) return false;
        }
    }
    return true;
}
Statement range_snapshot(Store &store) {
    auto row = store.sql("SELECT (SELECT value FROM meta WHERE key='session'),(SELECT min(id) FROM records),"
                         "COALESCE((SELECT seq FROM sqlite_sequence WHERE name='records'),0)");
    row.step();
    return row;
}
Json range_values(const Statement &row) {
    const int64_t latest = row.integer(2);
    return Json{{"sessionGeneration", row.integer(0)}, {"oldestAvailableId", row.is_null(1) ? latest + 1 : row.integer(1)}, {"latestId", latest}};
}
}
Json communication_range(Store &store) { return range_values(range_snapshot(store)); }
std::optional<Json> communication_query(Store &store, const Json &request) {
    const std::string op = request.value("op", "");
    if (op != "communicationRange" && op != "communicationRecords" && op != "communicationSearch" && op != "recordUpdates") return std::nullopt;
    if (op == "communicationRange") return communication_range(store);
    // Keep this row active while assembling the page. SQLite then shares one read transaction
    // across the record and update lookups, including when no input transaction is open.
    auto snapshot = range_snapshot(store);
    Json range = range_values(snapshot);
    const int64_t session = range.at("sessionGeneration");
    bool reset = request.contains("sessionGeneration") && integer(request.at("sessionGeneration")) != session;
    if (op == "communicationRecords") {
        const auto &ids = request.at("ids");
        if (!ids.is_array() || ids.empty() || ids.size() > 100) throw std::invalid_argument("communication IDs must contain 1 to 100 items");
        std::set<int64_t> seen;
        std::vector<int64_t> requested;
        for (const auto &value : ids) { int64_t id = integer(value, true); if (seen.insert(id).second) requested.push_back(id); }
        const auto words = tokens(request, requested.size() > 1);
        Json result{{"range", range}, {"reset", reset}, {"processedIds", Json::array()}, {"records", Json::array()}, {"keyword", request.value("keyword", "")}};
        if (reset) return result;
        size_t size = result.dump(-1, ' ', true).size() + 4096;
        for (int64_t id : requested) {
            Json value = communication_record(store, id);
            size_t bytes = 24;
            if (!value.empty()) {
                value["matchesSearch"] = matches(store, id, value, words);
                bytes += value.dump(-1, ' ', true, Json::error_handler_t::replace).size() + 1;
            }
            if (size + bytes > page_bytes) {
                if (result["processedIds"].empty()) throw std::runtime_error("communication record exceeds response byte limit");
                break;
            }
            size += bytes; result["processedIds"].push_back(id);
            if (!value.empty()) result["records"].push_back(std::move(value));
        }
        return result;
    }
    if (op == "recordUpdates") {
        int64_t after = request.contains("after") ? (request["after"] == -1 ? -1 : integer(request["after"])) : -1;
        auto window = store.sql("SELECT COALESCE((SELECT seq FROM sqlite_sequence WHERE name='changes'),0),COALESCE(min(sequence),0) FROM changes");
        window.step();
        const int64_t latest = window.integer(0), oldest = window.integer(1);
        reset = reset || after < 0 || after > latest || (oldest && after < oldest - 1);
        Json result{{"range", range}, {"reset", reset}, {"cursor", latest}, {"ids", Json::array()}};
        if (reset || after == latest) return result;
        auto s = store.sql("SELECT key,max(sequence) AS last_sequence FROM changes WHERE sequence>? AND entity='record' GROUP BY key ORDER BY last_sequence LIMIT 101"); s.bind(1, after);
        int64_t cursor = after;
        while (s.step()) {
            if (result["ids"].size() == 100) { result["cursor"] = cursor; break; }
            const std::string key = s.text(0); int64_t id = integer(Json(key), true);
            cursor = s.integer(1); result["ids"].push_back(id);
        }
        return result;
    }
    int64_t after = integer(request.at("after")), through = integer(request.at("through"));
    if (through < after) throw std::invalid_argument("invalid communication search range");
    const auto words = tokens(request, through - after > 1);
    if (request.value("keyword", "").empty()) throw std::invalid_argument("communication search keyword is required");
    Json result{{"sessionGeneration", session}, {"reset", reset}, {"keyword", request.at("keyword")}, {"nextId", through}, {"throughId", through}, {"hits", Json::array()}};
    if (reset) return result;
    auto s = store.sql("SELECT id FROM records WHERE id>? AND id<=? ORDER BY id LIMIT 512"); s.bind(1, after).bind(2, through);
    unsigned scanned = 0;
    while (s.step()) {
        int64_t id = s.integer(0); ++scanned;
        Json value = communication_record(store, id);
        if (!value.empty() && !value.value("streamContainer",false) && matches(store, id, value, words)) result["hits"].push_back(Json{{"id", id}, {"version", value.at("revision")}});
        if (result["hits"].size() == 100 || scanned == 512) { result["nextId"] = id; break; }
    }
    return result;
}
}
