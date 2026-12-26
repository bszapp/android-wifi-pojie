#include "parser.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <iostream>
#include <set>
#include <stdexcept>
#include <thread>
#include <vector>
#include <unistd.h>

using namespace pcap;
namespace {
void expect(bool value, const char *message) { if (!value) throw std::runtime_error(message); }
constexpr uint64_t disk = 128 * 1024 * 1024, memory = 32 * 1024 * 1024;
const std::array<const char *, 3> kinds{"dns", "http", "udp"};
const std::string keyword = "needle\"quoted";
std::string point(unsigned i) { return "02:00:00:00:00:0" + std::to_string(i % 4 + 1); }
std::string client(unsigned i) { return "02:00:00:00:01:0" + std::to_string(i % 8 + 1); }
Json metadata(unsigned i) {
    return Json{{"bssid", point(i)}, {"deviceMac", client(i / 4)}, {"kind", kinds[i % kinds.size()]},
        {"timestampUnixMillis", i}, {"summary", i % 13 == 0 ? keyword : "ordinary fixture"}};
}
bool matches(const Json &value, const Json &filter) {
    for (const auto &field : {std::pair{"bssid", "bssid"}, std::pair{"mac", "deviceMac"}, std::pair{"kind", "kind"}}) {
        std::string expected = filter.value(field.first, "");
        if (!expected.empty() && value.at(field.second) != expected) return false;
    }
    return !filter.contains("keyword") || value.value("summary", "") == keyword || value.value("bodyMatch", false);
}
std::vector<std::string> read(Parser &parser, Json request, bool count, size_t expected) {
    request["op"] = "records"; request["limit"] = 23; request["includeCount"] = count;
    std::vector<std::string> ids;
    for (;;) {
        Json page = parser.query(request);
        expect(page["values"].size() <= 23, "record page exceeds item limit");
        expect(page.dump(-1, ' ', true).size() <= 192 * 1024, "record page exceeds byte limit");
        expect(page.contains("count") == count, "page-only query includes an unrequested count");
        if (count) expect(page["count"] == expected, "filtered count differs from the fixture");
        for (const auto &value : page["values"]) {
            std::string id = value.at("id");
            expect(ids.empty() || std::stoll(id) > std::stoll(ids.back()), "record cursor repeats or goes backwards");
            expect(matches(value, request), "record escapes its requested filter");
            ids.push_back(std::move(id));
        }
        if (page["nextAfter"].is_null()) return ids;
        expect(!page["values"].empty(), "record page makes no progress");
        request["after"] = page["nextAfter"];
    }
}
double measure(Parser &parser, Json request) {
    request["op"] = "records"; request["limit"] = 1;
    std::vector<double> samples;
    for (unsigned i = 0; i < 40; ++i) {
        const auto started = std::chrono::steady_clock::now();
        Json result = parser.query(request);
        expect(result["values"].size() == 1, "latency fixture unexpectedly empty");
        samples.push_back(std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count());
    }
    std::sort(samples.begin(), samples.end()); return samples[samples.size() * 95 / 100];
}
void bridge(Parser &parser, const std::vector<Json> &expected) {
    Json range = parser.query(Json{{"op", "communicationRange"}});
    expect(range["oldestAvailableId"] == 1 && range["latestId"] == expected.size(), "communication range includes retained IDs");
    const int64_t session = range.at("sessionGeneration");
    Json ids = Json::array({1, 18, 2, 18, expected.size() + 1});
    Json rows = parser.query(Json{{"op", "communicationRecords"}, {"ids", ids}, {"keyword", "needle quoted"}, {"sessionGeneration", session}});
    expect(rows["processedIds"] == Json::array({1, 18, 2, expected.size() + 1}), "ID query preserves first-request order and accounts for absent IDs");
    expect(rows["records"].size() == 3 && rows["records"][0]["id"] == "1" && rows["records"][1]["id"] == "18" && rows["records"][2]["id"] == "2", "ID query returns sparse requested records only");
    expect(rows["records"][0]["matchesSearch"] == true && rows["records"][1]["matchesSearch"] == true && rows["records"][2]["matchesSearch"] == false, "identity substrings and body terms have AND semantics");
    Json stale = parser.query(Json{{"op", "communicationRecords"}, {"ids", ids}, {"sessionGeneration", session ^ 1}});
    expect(stale["reset"] == true && stale["processedIds"].empty() && stale["records"].empty(), "stale session cannot read another session's records");
    Json first = parser.query(Json{{"op", "recordUpdates"}, {"after", -1}});
    expect(first["reset"] == true && first["ids"].empty(), "initial update request establishes a new cursor");
    Json unchanged = parser.query(Json{{"op", "recordUpdates"}, {"after", first["cursor"]}});
    expect(unchanged["reset"] == false && unchanged["ids"].empty() && unchanged["cursor"] == first["cursor"], "unchanged update cursor makes no duplicates");
    expect(parser.query(Json{{"op", "recordUpdates"}, {"after", 0}})["reset"] == true, "lost update window requests a mirror reset");
    std::vector<int64_t> wanted, received;
    for (const auto &value : expected) if (matches(value, Json{{"keyword", keyword}})) wanted.push_back(std::stoll(value.at("id").get<std::string>()));
    int64_t after = 0, through = int64_t(expected.size());
    for (;;) {
        Json page = parser.query(Json{{"op", "communicationSearch"}, {"keyword", "needle quoted"}, {"after", after}, {"through", through}, {"sessionGeneration", session}});
        expect(page["hits"].size() <= 100 && page.dump(-1, ' ', true).size() <= 192 * 1024, "search response remains bounded");
        for (const auto &hit : page["hits"]) received.push_back(hit.at("id"));
        int64_t next = page.at("nextId");
        expect(next > after && next <= through, "search cursor advances within the frozen ID range");
        after = next;
        if (after == through) break;
    }
    expect(received == wanted, "sparse search pages agree with the full fixture");
    for (Json invalid : {Json{{"op", "communicationRecords"}, {"ids", Json::array()}},
        Json{{"op", "communicationRecords"}, {"ids", Json::array({0})}},
        Json{{"op", "communicationRecords"}, {"ids", Json::array({1.5})}},
        Json{{"op", "communicationSearch"}, {"keyword", "x"}, {"after", 2}, {"through", 1}},
        Json{{"op", "recordUpdates"}, {"after", -2}}}) {
        bool rejected = false;
        try { parser.query(invalid); } catch (const std::invalid_argument &) { rejected = true; }
        expect(rejected, "invalid bridge request was accepted");
    }
}
void search_window(Parser &parser) {
    // Starting the scan late must still find the final cached bit and the first uncached hit.
    const auto page = parser.query(Json{{"op", "communicationSearch"}, {"after", 8190}, {"through", 8195},
                                        {"keyword", "BOUNDARYWORD"}});
    expect(page["nextId"] == 8195 && page["hits"].size() == 2 && page["hits"][0]["id"] == 8192 &&
           page["hits"][1]["id"] == 8193, "full-text hits at the cache edge and beyond must both survive");
    const Json ids = Json::array({8193, 8194, 1, 8192, 8193, 8191});
    for (const char *words : {"boundaryword", "one two three four five six seven eight boundaryword"}) {
        auto rows = parser.query(Json{{"op", "communicationRecords"}, {"ids", ids}, {"keyword", words}});
        expect(rows["processedIds"] == Json::array({8193, 8194, 1, 8192, 8191}) && rows["records"].size() == 5,
               "search keeps first-request order when IDs repeat");
        for (const auto &row : rows["records"]) {
            const auto &id = row.at("id");
            auto single = parser.query(Json{{"op", "communicationRecords"}, {"ids", Json::array({id})}, {"keyword", words}});
            expect(row == single["records"][0] && row["matchesSearch"] == (id == "1" || id == "8192" || id == "8193"),
                   "batched and single-ID search disagree across the hit or term limit");
        }
    }
    auto split = parser.query(Json{{"op", "communicationSearch"}, {"after", 8191}, {"through", 8195},
                                    {"keyword", "ordinary crossblock"}});
    expect(split["hits"].size() == 1 && split["hits"][0]["id"] == 8194, "identity and split body word must both match");
}
void tombstones() {
    char pattern[] = "/var/tmp/pcapparser-tombstone-XXXXXX";
    const char *path = mkdtemp(pattern); expect(path != nullptr, "cannot create rolling query fixture");
    int64_t cursor = 0;
    {
        Store store(path, disk, memory);
        for (unsigned i = 0; i < 3; ++i) {
            Packet packet{1, 1000000000 + i, 105, 32, Bytes(32)};
            const int64_t anchor = store.insert(packet, Priority::other, "", "", "", false);
            store.record(anchor, metadata(i), Priority::other);
        }
        cursor = store.scalar("SELECT max(sequence) FROM changes");
        store.sql("DELETE FROM packets WHERE id=2").step();
    }
    {
        Parser parser(path, disk, memory);
        Json result = parser.query(Json{{"op", "communicationRecords"}, {"ids", Json::array({1, 2, 3})}});
        expect(result["processedIds"].size() == 3 && result["records"].size() == 2 && result["records"][1]["id"] == "3", "interior rolling holes return an explicit processed tombstone");
        Json update = parser.query(Json{{"op", "recordUpdates"}, {"after", cursor}});
        expect(update["reset"] == false && update["ids"] == Json::array({2}) && update["cursor"].get<int64_t>() > cursor, "record removal remains in the ordinary update feed");
    }
    {
        Store store(path, disk, memory); store.exec("DELETE FROM packets");
    }
    Parser empty(path, disk, memory);
    Json range = empty.query(Json{{"op", "communicationRange"}});
    expect(range["oldestAvailableId"] == 4 && range["latestId"] == 3, "empty retained range preserves the monotonic high-water mark");
}
void detail_pages() {
    char pattern[] = "/var/tmp/pcapparser-detail-pages-XXXXXX";
    const char *path = mkdtemp(pattern); expect(path != nullptr, "cannot create detail page fixture");
    Store store(path, disk, memory); store.begin();
    const Packet packet{1, 1000000000, 105, 32, Bytes(32)};
    auto insert = [&] { return store.insert(packet, Priority::other, "", "", "", false); };
    const int64_t anchor = insert(), hole = insert(), tail = insert();
    const int64_t record = store.record(anchor, metadata(2), Priority::other);
    store.append(record, "rawUpload", View("a\nbc", 4), anchor);
    store.append(record, "rawUpload", View("DE", 2), hole);
    store.append(record, "rawUpload", View("f\0gh", 4), anchor);
    store.append(record, "rawUpload", View("ij", 2), tail);
    auto check = [&](uint64_t from, size_t size, uint64_t cursor, uint64_t next, uint64_t previous,
                     const std::string &bytes, int line) {
        auto value = store.detail(record, "rawUpload", from, size);
        expect(value["cursor"] == cursor && value["nextCursor"] == next && value["previousCursor"] == previous,
               "detail cursor mismatch");
        expect(value["totalBytes"] == 12 && value["complete"] == (next == 12) && value["startLine"] == line,
               "detail tail or line mismatch");
        expect(value["dataBase64"] == base64(View(bytes.data(), bytes.size())), "detail bytes changed");
    };
    check(0, 4, 0, 4, 0, "a\nbc", 1);
    check(2, 5, 2, 7, 0, "bcDEf", 2);
    check(8, 3, 8, 11, 5, "ghi", 2);
    check(10, 2, 10, 12, 8, "ij", 2);
    check(12, 2, 12, 12, 10, "", 1);
    store.sql("DELETE FROM packets WHERE id=?").bind(1, hole).step();
    check(0, 4, 0, 4, 0, "a\nbc", 1);
    check(4, 3, 6, 9, 1, std::string("f\0g", 3), 2);
    check(3, 4, 3, 9, 0, std::string("cf\0g", 4), 2);
    store.sql("DELETE FROM packets WHERE id=?").bind(1, tail).step();
    check(6, 4, 6, 12, 0, std::string("f\0gh", 4), 2);
    check(9, 3, 9, 12, 6, "h", 2);
    check(11, 1, 11, 12, 9, "", 1);
    store.commit();
}
void identity_updates() {
    char pattern[] = "/var/tmp/pcapparser-identity-refresh-XXXXXX";
    const char *path = mkdtemp(pattern); expect(path != nullptr, "cannot create identity refresh fixture");
    const std::string bssid = point(0), mac = client(0), learned_ssid = "late-network", learned_name = "late-device";
    int64_t cursor = 0, last = 0;
    {
        Store store(path, disk, memory); store.begin();
        store.sql("INSERT INTO aps(bssid) VALUES(?)").bind(1, bssid).step();
        store.sql("INSERT INTO devices VALUES(?,?,'{}')").bind(1, bssid).bind(2, mac).step();
        Packet packet{1, 1000000000, 105, 32, Bytes(32)};
        const int64_t anchor = store.insert(packet, Priority::ssid, bssid, mac, "", false);
        for (unsigned i = 0; i < 450; ++i)
            last = store.record(anchor, Json{{"bssid", bssid}, {"deviceMac", mac}, {"kind", "dns"}, {"summary", "before identity"}}, Priority::other);
        cursor = store.scalar("SELECT max(sequence) FROM changes");
        store.identify(mac, learned_name, 40, anchor);
        store.sql("UPDATE aps SET ssid=? WHERE bssid=?").bind(1, View(learned_ssid.data(), learned_ssid.size())).bind(2, bssid).step();
        store.refresh_records(bssid);
        expect(store.record_refresh_pending(), "late identity creates a durable bounded refresh job");
        Json value = store.record(last);
        expect(value["deviceName"] == learned_name && value["ssid"] == learned_ssid, "direct record reads project current identity before refresh finishes");
        store.refresh_record_batch();
        int64_t refreshed = store.scalar("SELECT count(*) FROM records WHERE revision>1");
        expect(refreshed > 0 && refreshed <= 100 && store.record_refresh_pending(), "one identity refresh batch remains bounded");
        store.commit();
    }
    Parser parser(path, disk, memory);
    const uint64_t deadline = monotonic_millis() + 10000;
    for (;;) {
        Json health = parser.query(Json{{"op", "health"}});
        expect(health["metadataError"] == "", "reopened metadata refresh succeeds");
        if (!health["metadataPending"].get<bool>()) break;
        expect(monotonic_millis() < deadline, "reopened metadata refresh finishes");
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    std::set<int64_t> notified;
    for (;;) {
        Json page = parser.query(Json{{"op", "recordUpdates"}, {"after", cursor}});
        expect(page["reset"] == false, "identity updates stay within the change window");
        for (const auto &id : page["ids"]) notified.insert(id.get<int64_t>());
        int64_t next = page.at("cursor"); if (next == cursor) break; cursor = next;
    }
    expect(notified.size() == size_t(last), "every retained ordinary record receives an identity update notification");
    Json first = parser.query(Json{{"op", "communicationRecords"}, {"ids", Json::array({1})}})["records"][0];
    expect(first["deviceName"] == learned_name && first["ssid"] == learned_ssid && first["revision"].get<int64_t>() > 1, "typed record query carries the refreshed identity version");
    Json search = parser.query(Json{{"op", "records"}, {"keyword", learned_ssid}});
    expect(search["count"] == last, "identity refresh updates the existing full-text index");
    Json detail = parser.query(Json{{"op", "detail"}, {"id", std::to_string(last)}});
    expect(detail["record"]["deviceName"] == learned_name && detail["record"]["ssid"] == learned_ssid, "detail metadata uses the same current identity");
    expect(parser.query(Json{{"op", "integrity"}})["foreignKeyViolations"] == 0, "identity refresh preserves foreign keys");
}
void update_batching() {
    char pattern[] = "/var/tmp/pcapparser-update-batching-XXXXXX";
    const char *path = mkdtemp(pattern); expect(path != nullptr, "cannot create update batching fixture");
    int64_t cursor = 0;
    {
        Store store(path, disk, memory); store.begin();
        Packet packet{1, 1000000000, 105, 32, Bytes(32)};
        const int64_t anchor = store.insert(packet, Priority::other, "", "", "", false);
        for (unsigned i = 0; i < 150; ++i) store.record(anchor, metadata(i), Priority::other);
        cursor = store.scalar("SELECT max(sequence) FROM changes");
        for (unsigned i = 0; i < 450; ++i) store.changed("device", std::to_string(i));
        for (unsigned i = 0; i < 120; ++i) store.update_record(1, store.record(1));
        store.update_record(2, store.record(2));
        for (unsigned i = 0; i < 450; ++i) store.changed("accessPoint", std::to_string(i));
        store.commit();
    }
    {
        Parser parser(path, disk, memory);
        Json page = parser.query(Json{{"op", "recordUpdates"}, {"after", cursor}});
        expect(page["reset"] == false && page["ids"] == Json::array({1, 2}), "unrelated entity events and repeated records cannot hide ordinary updates behind empty pages");
        cursor = page.at("cursor");
        Json idle = parser.query(Json{{"op", "recordUpdates"}, {"after", cursor}});
        expect(idle["ids"].empty() && idle["cursor"] == cursor, "last record page consumes the unrelated event tail");
    }
    {
        Store store(path, disk, memory); store.begin();
        for (int64_t id = 1; id <= 120; ++id) store.update_record(id, store.record(id));
        for (unsigned i = 0; i < 450; ++i) store.changed("device", std::to_string(i));
        store.commit();
    }
    Parser parser(path, disk, memory);
    std::set<int64_t> ids;
    for (unsigned page_number = 0; page_number < 2; ++page_number) {
        Json page = parser.query(Json{{"op", "recordUpdates"}, {"after", cursor}});
        expect(page["reset"] == false && page["ids"].size() == (page_number ? 20 : 100), "ordinary update pages contain at most 100 distinct IDs");
        expect(page["cursor"].get<int64_t>() > cursor, "ordinary update cursor advances across dense entity traffic");
        cursor = page.at("cursor");
        for (const auto &id : page["ids"]) expect(ids.insert(id.get<int64_t>()).second, "ordinary update pages do not repeat an already consumed ID");
    }
    expect(ids.size() == 120 && parser.query(Json{{"op", "recordUpdates"}, {"after", cursor}})["ids"].empty(), "bounded ordinary update pages consume the complete retained batch");
}
}
int main() {
    try {
        char pattern[] = "/var/tmp/pcapparser-query-XXXXXX";
        const char *path = mkdtemp(pattern); expect(path != nullptr, "cannot create query fixture directory");
        constexpr unsigned total = 20000;
        std::vector<Json> expected;
        {
            Store store(path, disk, memory);
            store.begin();
            Packet packet{1, 1000000000, 105, 32, Bytes(32)};
            const int64_t anchor = store.insert(packet, Priority::other, "", "", "", false);
            for (unsigned i = 0; i < total; ++i) {
                Json value = metadata(i);
                if (i % 17 == 0) value["bodyMatch"] = true;
                const int64_t id = store.record(anchor, value, Priority::other);
                value["id"] = std::to_string(id); expected.push_back(value);
                if (i % 17 == 0) store.append(id, "detail", View(keyword.data(), keyword.size()), anchor);
            }
            const std::string hit = "one two three four five six seven eight boundaryword";
            for (int64_t id = 1; id <= 8193; ++id) {
                const bool match = id == 1 || id >= 8192;
                store.append(id, "request", match ? View(hit.data(), hit.size()) : View("filler", 6), anchor);
            }
            store.append(8194, "request", View("cross", 5), anchor);
            store.append(8194, "request", View("block", 5), anchor);
            store.commit();
        }
        Parser parser(path, disk, memory);
        const std::vector<Json> filters{
            Json::object(), Json{{"bssid", point(0)}}, Json{{"mac", client(0)}}, Json{{"kind", "http"}},
            Json{{"bssid", point(0)}, {"mac", client(0)}}, Json{{"bssid", point(0)}, {"kind", "http"}},
            Json{{"bssid", point(0)}, {"mac", client(0)}, {"kind", "http"}},
            Json{{"keyword", keyword}}, Json{{"bssid", point(0)}, {"keyword", keyword}},
            Json{{"bssid", point(0)}, {"mac", client(0)}, {"kind", "http"}, {"keyword", keyword}},
            Json{{"kind", "missing"}}, Json{{"bssid", ""}, {"mac", ""}, {"kind", ""}}
        };
        for (const auto &filter : filters) {
            std::vector<std::string> wanted;
            for (const auto &value : expected) if (matches(value, filter)) wanted.push_back(value.at("id"));
            expect(read(parser, filter, false, wanted.size()) == wanted, "page-only query differs from the fixture");
            expect(read(parser, filter, true, wanted.size()) == wanted, "counted query differs from the fixture");
        }
        Json after{{"op", "records"}, {"bssid", point(0)}, {"mac", client(0)}, {"kind", "http"}, {"after", "10000"}, {"includeCount", false}};
        Json tail = parser.query(after);
        expect(!tail["values"].empty() && std::stoll(tail["values"][0]["id"].get<std::string>()) > 10000, "filtered cursor ignores its lower bound");
        Json default_count = parser.query(Json{{"op", "records"}, {"limit", 1}});
        expect(default_count["count"] == total, "default record total differs from its committed counter");
        bridge(parser, expected);
        search_window(parser);
        tombstones();
        detail_pages();
        identity_updates();
        update_batching();
        Json integrity = parser.query(Json{{"op", "integrity"}});
        expect(integrity["integrity"] == "ok" && integrity["foreignKeyViolations"] == 0, "query fixture integrity failed");
        Json measured = Json::array();
        for (Json filter : {Json::object(), Json{{"kind", "http"}}, Json{{"bssid", point(0)}, {"mac", client(0)}, {"kind", "http"}}, Json{{"keyword", keyword}}}) {
            Json row{{"filter", filter}};
            filter["includeCount"] = false; row["pageOnlyP95Millis"] = measure(parser, filter);
            filter["includeCount"] = true; row["withCountP95Millis"] = measure(parser, filter);
            measured.push_back(std::move(row));
        }
        std::cout << Json{{"status", "passed"}, {"records", total}, {"filterCases", filters.size()}, {"session", path}, {"latency", measured}}.dump() << '\n';
        return 0;
    } catch (const std::exception &error) { std::cerr << error.what() << '\n'; return 1; }
}
