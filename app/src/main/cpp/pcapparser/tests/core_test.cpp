#include "parser.h"

#include <tins/dhcp.h>
#include <tins/dns.h>
#include <tins/ip.h>
#include <tins/rawpdu.h>
#include <tins/tcp.h>
#include <tins/udp.h>
#include <filesystem>
#include <iostream>
#include <stdexcept>
#include <unistd.h>
#include <zlib.h>
#include <thread>

using namespace pcap;
namespace {
void expect(bool value, const char *message) { if (!value) throw std::runtime_error(message); }
struct Directory {
    std::string path;
    Directory() { char pattern[] = "/var/tmp/pcapparser-test-XXXXXX"; const char *value = mkdtemp(pattern); if (!value) throw std::runtime_error("mkdtemp failed"); path = value; }
};
Packet frame(uint64_t timestamp, const Bytes &payload = {}, uint16_t type = 0x0800) {
    Packet p; p.source = 7; p.timestamp_ns = timestamp; p.link_type = 105;
    p.bytes = unhex("080100000200000000010200000000020200000000030000aaaa03000000");
    p.bytes.push_back(uint8_t(type >> 8)); p.bytes.push_back(uint8_t(type)); p.bytes.insert(p.bytes.end(), payload.begin(), payload.end());
    p.original_length = uint32_t(p.bytes.size()); return p;
}
Packet management(uint64_t timestamp, unsigned subtype, const Bytes &body, bool broadcast = false) {
    Packet packet; packet.source = 7; packet.timestamp_ns = timestamp; packet.link_type = 105;
    packet.bytes = unhex(broadcast ? "40000000ffffffffffff020000000002ffffffffffff0000" : "000000000200000000010200000000020200000000010000");
    packet.bytes[0] = uint8_t(subtype << 4); packet.bytes.insert(packet.bytes.end(), body.begin(), body.end());
    packet.original_length = uint32_t(packet.bytes.size()); return packet;
}
Packet radiotap(Packet packet, int signal) {
    Bytes bytes = unhex("0000090020000000"); bytes.push_back(uint8_t(signal));
    bytes.insert(bytes.end(), packet.bytes.begin(), packet.bytes.end()); packet.bytes = std::move(bytes);
    packet.link_type = 127; packet.original_length = uint32_t(packet.bytes.size()); return packet;
}
void test_wire() {
    Packet p = frame(1000000000);
    Frame f = parse_frame(p);
    expect(f.type == 2 && f.direction == 1 && f.bssid == "02:00:00:00:00:01" && f.device == "02:00:00:00:00:02", "data frame addresses");
    p.bytes.resize(12); p.original_length = 12; expect(parse_frame(p).type == -1, "truncated frame rejected");
    Bytes beacon(12, 0), rsn = unhex("30140100000fac040100000fac040100000fac020000");
    beacon.insert(beacon.end(), rsn.begin(), rsn.end());
    expect(parse_frame(management(1, 8, beacon)).security == Json::array({"WPA2"}), "PSK beacon advertises legacy WPA2 capability");
    beacon[beacon.size() - 3] = 8;
    expect(parse_frame(management(1, 8, beacon)).security.empty(), "SAE-only beacon is not labelled as a PSK network");
    Bytes association(4, 0); association.insert(association.end(), rsn.begin(), rsn.end());
    expect(parse_frame(management(1, 0, association)).security.empty(), "a station association does not populate access-point broadcast capabilities");
}
void test_store() {
    Directory directory;
    Store store(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
    Packet p = frame(1000000000);
    store.begin(); int64_t packet = store.insert(p, Priority::other, "ap", "dev", "data.0", false);
    Bytes context = Json::to_cbor(Json::object()), key(80, 0);
    store.sql("INSERT INTO known_contexts VALUES(?,?,?,?,?)").bind(1, packet).bind(2, "ap").bind(3, "dev").bind(4, packet).bind(5, View(context)).step();
    store.sql("INSERT INTO key_jobs VALUES(?)").bind(1, packet).step();
    store.sql("INSERT INTO known_keys VALUES(?,?,?,?,?,?)").bind(1, "ap").bind(2, "dev").bind(3, packet).bind(4, 1).bind(5, 1).bind(6, View(key)).step();
    store.identify("02:00:00:00:00:02", "cached device", 40, packet);
    int64_t record = store.record(packet, Json{{"kind", "tcp"}, {"bssid", "ap"}, {"deviceMac", "dev"}}, Priority::other);
    std::string expected;
    for (int i = 0; i < 200; ++i) { std::string part = std::to_string(i) + "\n"; expected += part; store.append(record, "detail", View(part.data(), part.size()), packet); }
    store.commit();
    Json detail = store.detail(record, "detail", 0, 65536);
    expect(detail["nextCursor"] == expected.size() && detail["complete"] == true, "small chunks do not truncate detail");
    Json meta = store.record(record); meta["summary"] = "needle"; store.update_record(record, meta);
    expect(store.scalar("SELECT count(*) FROM search WHERE search MATCH 'needle'") == 1, "updated metadata searchable");
    expect(store.evict(Priority::other), "record packet evicted");
    expect(store.scalar("SELECT count(*) FROM records") == 0 && store.scalar("SELECT count(*) FROM search") == 0, "record and search removed together");
    expect(store.scalar("SELECT count(*) FROM text_parts") == 0 && store.scalar("SELECT count(*) FROM body_search") == 0, "body index follows content deletion");
    expect(store.scalar("SELECT count(*) FROM known_contexts") == 0 && store.scalar("SELECT count(*) FROM key_jobs") == 0 && store.scalar("SELECT count(*) FROM known_keys") == 0, "rolling removes orphaned key contexts, jobs and cached material");
    expect(store.scalar("SELECT count(*) FROM identities") == 0, "rolling removes passive name cache with its source packet");
    expect(store.scalar("SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys consistent");
}
void test_device_metadata() {
    Directory directory;
    Parser parser(directory.path, 16 * 1024 * 1024, 16 * 1024 * 1024);
    uint64_t timestamp = 1000000000;
    auto device = [&](const std::string &bssid = "02:00:00:00:00:01") { return parser.query(Json{{"op", "device"}, {"bssid", bssid}, {"mac", "02:00:00:00:00:02"}}); };
    auto mdns = [&](const std::string &name, bool download = false) {
        Tins::DNS dns; dns.type(Tins::DNS::RESPONSE);
        dns.add_answer(Tins::DNS::resource(name + ".local", "192.0.2.2", Tins::DNS::A, Tins::DNS::IN, 120));
        Tins::IP ip = Tins::IP("224.0.0.251", "192.0.2.2") / Tins::UDP(5353, 5353) / dns;
        Packet packet = frame(timestamp++, ip.serialize());
        if (download) { packet.bytes[1] = 2; for (size_t i = 0; i < 6; ++i) std::swap(packet.bytes[4 + i], packet.bytes[10 + i]); }
        parser.packet(packet);
    };
    auto passive = [&](bool named, const std::string &name) {
        Bytes data = unhex("0050f204");
        auto attribute = [&](uint16_t kind, const std::string &value) {
            data.push_back(uint8_t(kind >> 8)); data.push_back(uint8_t(kind));
            data.push_back(uint8_t(value.size() >> 8)); data.push_back(uint8_t(value.size()));
            data.insert(data.end(), value.begin(), value.end());
        };
        if (named) attribute(0x1011, name);
        else { attribute(0x1021, "Fixture"); attribute(0x1023, name); attribute(0x1024, "7"); }
        Bytes body{221, uint8_t(data.size())}; body.insert(body.end(), data.begin(), data.end());
        parser.packet(management(timestamp++, 4, body, true));
    };
    auto dhcp = [&](const std::string &name) {
        Tins::DHCP packet; packet.htype(1); packet.hlen(6); packet.chaddr(Tins::HWAddress<6>("02:00:00:00:00:02"));
        packet.type(Tins::DHCP::DISCOVER); packet.hostname(name);
        Tins::IP ip = Tins::IP("255.255.255.255", "0.0.0.0") / Tins::UDP(67, 68) / packet;
        parser.packet(frame(timestamp++, ip.serialize()));
    };
    mdns("remote", true);
    expect(device()["name"].is_null(), "downloaded mDNS does not name the receiving device");
    mdns("phone");
    expect(device()["name"] == "phone" && device()["decryptionStatus"] == "plaintext" && device()["protocol"] == "unknown", "usable plaintext confirms status and upload mDNS names the sender");
    passive(false, "Model"); expect(device()["name"] == "Fixture Model 7", "model identity outranks mDNS");
    dhcp("dhcp-host"); expect(device()["name"] == "dhcp-host", "DHCP identity outranks model fallback");
    passive(true, "Owner device"); expect(device()["name"] == "Owner device", "explicit passive device name outranks DHCP");
    dhcp("replacement"); mdns("replacement"); passive(false, "replacement");
    expect(device()["name"] == "Owner device", "lower priority names do not replace an explicit name");
    Packet second = frame(timestamp++, {}, 0x88b5); second.bytes[9] = 9;
    parser.packet(second); expect(device("02:00:00:00:00:09")["name"] == "Owner device", "passive identity follows a device to another access point");
    Packet association = management(timestamp++, 0, unhex("01000a00000474657374"));
    parser.packet(association); expect(device()["protocol"] == "open" && device()["decryptionStatus"] == "plaintext", "complete open association establishes plaintext protocol");
    association.bytes[15] = 3; association.bytes.push_back(48); association.original_length = uint32_t(association.bytes.size());
    parser.packet(association);
    Json malformed = parser.query(Json{{"op", "device"}, {"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:03"}});
    expect(malformed["protocol"] == "unknown", "truncated association elements do not establish open protocol");
    expect(malformed["decryptionStatus"] == "loading", "unresolved credentials remain visibly loading");
    const std::string ssid = "test";
    int64_t previous_revision = parser.query(Json{{"op", "health"}})["revision"];
    Json previous_changes = parser.query(Json{{"op", "changes"}, {"limit", 100}});
    parser.credential(View(ssid.data(), ssid.size()), "", false);
    expect(parser.query(Json{{"op", "health"}})["revision"].get<int64_t>() > previous_revision, "credential changes advance the public revision without requiring packet replay");
    bool notified = false;
    Json changes = parser.query(Json{{"op", "changes"}, {"limit", 100}, {"after", previous_changes["nextAfter"]}});
    for (const auto &change : changes["values"]) {
        if (change["entity"] == "device" && change["key"] == "02:00:00:00:00:01/02:00:00:00:00:03") notified = true;
    }
    expect(notified, "credential change feeds include devices without retained parsing contexts");
    malformed = parser.query(Json{{"op", "device"}, {"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:03"}});
    expect(malformed["decryptionStatus"] == "noPassword", "an explicitly absent credential updates the projected device state");
    parser.credential(View(ssid.data(), ssid.size()), "fixture-password", false);
    malformed = parser.query(Json{{"op", "device"}, {"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:03"}});
    expect(malformed["decryptionStatus"] == "incompleteHandshake", "a known credential without sufficient connection evidence remains incomplete");
    Json groups = device()["frameGroups"];
    expect(groups.size() == 4 && groups[0]["id"] == "management" && groups[1]["id"] == "control" && groups[2]["id"] == "data" && groups[3]["id"] == "other", "frame groups retain legacy order including empty groups");
    expect(groups[0]["displayName"] == "\u7ba1\u7406\u5e27" && groups[0]["subtypes"][0]["displayName"] == "\u5173\u8054\u8bf7\u6c42 (Association Request)", "frame groups and subtypes have legacy display names");
    parser.flush();
    Json old = parser.query(Json{{"op", "communicationRange"}});
    auto before = parser.query(Json{{"op", "health"}});
    expect(before["nonHandshakeBytes"].get<int64_t>() > 0, "ordinary data is removable");
    parser.clear(true);
    auto after = parser.query(Json{{"op", "health"}});
    expect(after["nonHandshakeBytes"] == 0 && after["retainedCaptureBytes"].get<int64_t>() ==
        before["retainedCaptureBytes"].get<int64_t>() - before["nonHandshakeBytes"].get<int64_t>(), "clear removes exactly the reported bytes");
    expect(after["recordCount"] == 0 && device()["communicationCount"] == 0, "retained DHCP does not reappear in communications");
    expect(device()["frameGroups"][2]["packetCount"] == 2 && device()["name"] == "Owner device", "retained DHCP and device metadata survive");
    expect(parser.query(Json{{"op", "communicationSearch"}, {"after", 0}, {"through", old["latestId"]}, {"keyword", "DHCP"}})["hits"].empty(), "retained DHCP not searchable");
    dhcp("new-host");
    expect(parser.query(Json{{"op", "records"}, {"kind", "dhcp"}})["count"] == 1, "new DHCP becomes visible after clear");
    parser.clear(true);
    expect(device()["frameGroups"][2]["packetCount"] == 3 && device()["communicationCount"] == 0, "repeated clear is independent of old communication rows");
    parser.clear(false);
    expect(parser.query(Json{{"op", "health"}})["retainedPackets"] == 0, "full clear drops all packets");
}
void test_signal_metadata() {
    Directory directory;
    auto parser = std::make_unique<Parser>(directory.path, 16 * 1024 * 1024, 16 * 1024 * 1024);
    auto device = [&] { return parser->query(Json{{"op", "device"}, {"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:02"}}); };
    Packet first = frame(1000000000, Bytes{1, 2}, 0x88b5), second = first, download = first;
    second.timestamp_ns += 100000000; download.timestamp_ns += 200000000;
    download.bytes[1] = 2; for (size_t i = 0; i < 6; ++i) std::swap(download.bytes[4 + i], download.bytes[10 + i]);
    parser->packet(radiotap(first, -51)); parser->packet(radiotap(second, -50)); parser->packet(radiotap(download, -20));
    Packet eapol = frame(1300000000, Bytes{2, 3, 0, 1, 0}, 0x888e); parser->packet(eapol);
    Json value = device(), signal = value["realtime"]["signal"];
    expect(signal["latestDbm"] == -50 && signal["averageDbm"] == -50.5 && signal["sampleCount"] == 2, "device signal excludes access-point transmission and preserves a fractional average");
    Json point = parser->query(Json{{"op", "accessPoint"}, {"bssid", "02:00:00:00:00:01"}});
    expect(point["signal"]["latestDbm"] == -20 && point["signal"]["sampleCount"] == 1, "access-point signal includes its unicast transmissions");
    expect(value["realtime"]["uploadBytesPerSecond"] == first.bytes.size() * 2 / 5 && value["realtime"]["downloadBytesPerSecond"] == download.bytes.size() / 5, "rates exclude Radiotap and EAPOL bytes");
    expect(value["frameGroups"][2]["byteCount"] == first.bytes.size() * 3 + eapol.bytes.size(), "frame counters use 802.11 lengths while retaining EAPOL separately");
    expect(device()["realtime"]["signal"] == signal, "queries without input cannot change signal measurements");
    Packet later = frame(8000000000, {}, 0x88b5); later.bytes[9] = 9;
    for (unsigned i = 0; i < 124; ++i) { later.timestamp_ns++; parser->packet(later); }
    signal = device()["realtime"]["signal"];
    expect(signal["latestDbm"] == -50 && signal["averageDbm"] == -50.0 && signal["sampleCount"] == 1 && signal["lastSeenUnixMillis"] == 1100, "idle devices retain their last signal after sample pruning");
    parser->flush(); parser.reset();
    parser = std::make_unique<Parser>(directory.path, 16 * 1024 * 1024, 16 * 1024 * 1024);
    expect(device()["realtime"]["signal"] == signal, "last signal survives reopening");
}
void test_frame_byte_eviction() {
    Directory directory;
    Store store(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
    Packet packet = radiotap(frame(1000000000), -45);
    store.insert(packet, Priority::other, "ap", "device", "data.0", false, 32);
    store.insert(packet, Priority::other, "ap", "device", "data.0", false, 32);
    store.sql("INSERT INTO counters VALUES('ap','device','data.0',2,64)").step();
    expect(store.evict(Priority::other) && store.scalar("SELECT bytes FROM counters") == 32, "eviction subtracts frame bytes using the same counter basis as input");
    store.sql("INSERT INTO aps(bssid) VALUES('ap')").step();
    store.sql("INSERT INTO devices VALUES('ap','device','{}')").step();
    expect(store.evict(Priority::other), "last retained frame can roll out");
    expect(store.scalar("SELECT count(*) FROM changes WHERE removed=1 AND entity IN('accessPoint','device')") == 2, "entity removals are explicit in the change feed");
}
void test_credential_transaction() {
    Directory directory;
    {
        Parser parser(directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        Bytes body(12, 0), ssid{0, 4, 't', 'e', 's', 't'}; body.insert(body.end(), ssid.begin(), ssid.end());
        parser.packet(management(1000000000, 5, body)); parser.flush();
    }
    {
        Store store(directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        store.exec("CREATE TRIGGER fixture_credential_failure AFTER INSERT ON meta WHEN NEW.key='credentialRevision' BEGIN SELECT RAISE(ABORT,'credential fixture failure'); END");
    }
    {
        Parser parser(directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        Json before = parser.query(Json{{"op", "health"}});
        const std::string ssid = "test";
        bool failed = false;
        try { parser.credential(View(ssid.data(), ssid.size()), "fixture-password", false); }
        catch (const DbError &) { failed = true; }
        expect(failed, "credential transaction failure was injected after the credential row was written");
        Json after = parser.query(Json{{"op", "health"}});
        expect(after["revision"] == before["revision"] && after["historyPending"] == before["historyPending"] && after["historyCursor"] == before["historyCursor"], "failed credential transaction preserves revision and worker state");
        Json value = parser.query(Json{{"op", "device"}, {"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:02"}});
        expect(value["decryptionStatus"] == "loading", "failed credential transaction leaves no partially committed credential");
        expect(parser.query(Json{{"op", "integrity"}})["integrity"] == "ok", "failed credential transaction preserves database integrity");
    }
    {
        Store store(directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        expect(store.scalar("SELECT count(*) FROM state WHERE key LIKE 'credential:%'") == 0 && store.meta("credentialRevision") == 0, "credential rollback remains complete after reopening");
    }
}
void test_priority() {
    Directory directory;
    Store store(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
    Packet p = frame(1000000000);
    store.insert(p, Priority::handshake, "", "", "", false);
    int64_t first = store.insert(p, Priority::other, "", "", "", false);
    int64_t second = store.insert(p, Priority::other, "", "", "", false);
    store.insert(p, Priority::ssid, "", "", "", false);
    expect(!store.evict(Priority::other, first), "historical analysis cannot displace newer data at the same priority");
    expect(store.evict(Priority::other, second), "lower priority available while current analysis packet is protected");
    expect(store.scalar("SELECT count(*) FROM packets WHERE id=" + std::to_string(first)) == 0, "oldest same priority evicted first");
    expect(store.scalar("SELECT count(*) FROM packets WHERE id=" + std::to_string(second)) == 1, "newer same priority retained");
    expect(!store.evict(Priority::other, second), "current analysis packet cannot evict itself");
    expect(store.evict(Priority::other) && !store.evict(Priority::other), "low priority does not evict protected classes");
    expect(!store.evict(Priority::dhcp), "DHCP cannot displace SSID or handshake");
    expect(store.evict(Priority::ssid) && !store.evict(Priority::ssid), "SSID cannot displace handshake");
    expect(store.evict(Priority::handshake), "handshake rolls when every lower class is gone");
}
void test_trimmed_content() {
    Directory directory;
    Store store(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
    Packet p = frame(1000000000);
    int64_t first = store.insert(p, Priority::other, "", "", "", false);
    int64_t second = store.insert(p, Priority::other, "", "", "", false);
    int64_t record = store.record(first, Json{{"kind", "tcp"}}, Priority::other);
    std::string one = "old\n", two = "new\n";
    store.append(record, "detail", View(one.data(), one.size()), first);
    store.append(record, "detail", View(two.data(), two.size()), second);
    expect(store.evict(Priority::other), "first content packet evicted");
    Json page = store.detail(record, "detail", 0, 100);
    expect(page["cursor"] == one.size() && page["nextCursor"] == one.size() + two.size() && page["complete"] == true, "trimmed content starts at oldest retained byte");
    expect(page["dataBase64"] == base64(View(two.data(), two.size())), "new content survives old packet eviction");
    expect(store.evict(Priority::other) && store.record(record).empty(), "record removed with final packet");
}
void test_content_hole() {
    Directory directory;
    Store store(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
    Packet p = frame(1000000000);
    int64_t first = store.insert(p, Priority::ssid, "", "", "", false);
    int64_t middle = store.insert(p, Priority::other, "", "", "", false);
    int64_t last = store.insert(p, Priority::ssid, "", "", "", false);
    int64_t record = store.record(first, Json{{"kind", "tcp"}}, Priority::other);
    std::string a = "aaa", b = "bbb", c = "ccc";
    store.append(record, "detail", View(a.data(), a.size()), first);
    store.append(record, "detail", View(b.data(), b.size()), middle);
    store.append(record, "detail", View(c.data(), c.size()), last);
    expect(store.evict(Priority::other), "middle packet removed by retention priority");
    expect(store.record_refresh_pending(), "rolling content holes enqueue a record revision and notification update");
    const int64_t revision = store.record(record).at("revision");
    store.refresh_record_batch();
    expect(store.record(record)["revision"].get<int64_t>() > revision && !store.record_refresh_pending(), "content removal refreshes retained records without new input");
    Json page = store.detail(record, "detail", 0, 100);
    const std::string retained = a + c;
    expect(page["dataBase64"] == base64(View(retained.data(), retained.size())) && page["nextCursor"] == 9 && page["complete"] == true, "retained body parts are concatenated in original order across missing packets");
    expect(!page.contains("truncated"), "detail does not publish special missing-content presentation state");
    page = store.detail(record, "detail", 0, 4);
    const std::string first_page = "aaac";
    expect(page["dataBase64"] == base64(View(first_page.data(), first_page.size())) && page["cursor"] == 0 && page["nextCursor"] == 7 && page["complete"] == false, "page byte limit counts retained bytes while cursors keep original positions");
    page = store.detail(record, "detail", 7, 4);
    const std::string last_page = "cc";
    expect(page["dataBase64"] == base64(View(last_page.data(), last_page.size())) && page["previousCursor"] == 0 && page["complete"] == true, "backward cursor counts retained bytes across an interior hole");
    page = store.detail(record, "detail", 3, 3);
    expect(page["dataBase64"] == base64(View(c.data(), c.size())) && page["cursor"] == 6 && page["nextCursor"] == 9 && page["previousCursor"] == 0, "a cursor inside removed content advances to the next retained part");
    store.sql("DELETE FROM chunks WHERE record=? AND start=6").bind(1, record).step();
    page = store.detail(record, "detail", 0, 3);
    expect(page["dataBase64"] == base64(View(a.data(), a.size())) && page["nextCursor"] == 9 && page["complete"] == true, "an evicted body tail cannot produce an empty extra page");
    expect(store.health()["retainedPackets"] == 2 && store.health()["recordCount"] == 1, "maintained health counters follow eviction");
}
void test_rolling() {
    Directory directory;
    constexpr uint64_t quota = 1024 * 1024;
    Parser parser(directory.path, quota, 8 * 1024 * 1024);
    Bytes raw(1024, 42);
    for (uint64_t i = 1; i <= 1000; ++i) {
        parser.packet(frame(i * 1000000000, raw, 0x88b5));
        uint64_t disk = 0;
        for (const auto &file : std::filesystem::directory_iterator(directory.path)) disk += (file.file_size() + 4095) / 4096 * 4096;
        expect(disk <= quota, "all session files remain within disk quota");
    }
    Json health = parser.query(Json{{"op", "health"}});
    expect(health["evictedPackets"].get<int64_t>() > 0 && health["retainedPackets"].get<int64_t>() > 0, "full storage rolls and continues recording");
    expect(health["droppedPackets"] == 0 && health["packets"] == 1000, "rolling does not silently stop recording");
    expect(parser.query(Json{{"op", "integrity"}})["integrity"] == "ok", "rolled database integrity");
}
void test_parser() {
    Directory directory;
    int64_t generation = 0;
    {
        Parser parser(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
        Tins::DNS dns; dns.id(23); dns.add_query(Tins::DNS::query("example.test", Tins::DNS::A, Tins::DNS::IN));
        Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / Tins::UDP(53, 12000) / dns;
        auto data = ip.serialize(); Packet p = frame(1000000000, data);
        parser.packet(p); parser.packet(p);
        Json health = parser.query(Json{{"op", "health"}}); generation = health["sessionGeneration"];
        expect(health["packets"] == 2 && health["recordCount"] == 2, "duplicate inputs remain distinct");
        Json records = parser.query(Json{{"op", "records"}, {"limit", 1}});
        expect(records["values"].size() == 1 && records["nextAfter"].is_string(), "record page is bounded");
        expect(records["values"][0]["kind"] == "dns" && records["values"][0]["domain"] == "example.test", "DNS decoded");
        Json next = parser.query(Json{{"op", "records"}, {"limit", 1}, {"after", records["nextAfter"]}});
        expect(next["values"].size() == 1 && next["values"][0]["id"] != records["values"][0]["id"], "returned string cursor can be used for the next page");
        bool invalid_cursor = false;
        try { parser.query(Json{{"op", "records"}, {"after", "1junk"}}); } catch (const std::invalid_argument &) { invalid_cursor = true; }
        expect(invalid_cursor, "invalid page cursor rejected");
        Json aps = parser.query(Json{{"op", "accessPoints"}}); expect(aps["values"].size() == 1, "access point query");
        Json devices = parser.query(Json{{"op", "devices"}, {"bssid", "02:00:00:00:00:01"}}); expect(devices["values"].size() == 1, "device query");
        parser.flush();
    }
    Parser reopened(directory.path, 4 * 1024 * 1024, 8 * 1024 * 1024);
    Json health = reopened.query(Json{{"op", "health"}});
    expect(health["sessionGeneration"] == generation && health["recordCount"] == 2, "session survives restart");
}
void test_tcp() {
    Directory directory;
    Parser parser(directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
    uint64_t timestamp = 1000000000;
    auto send = [&](uint32_t sequence, unsigned flags, const std::string &data) {
        Tins::TCP tcp(80, 12000); tcp.seq(sequence); tcp.flags(Tins::small_uint<12>(flags));
        Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / tcp / Tins::RawPDU(data);
        parser.packet(frame(timestamp++, ip.serialize()));
    };
    send(1000, 2, ""); send(1001, 16, "abc"); send(1007, 16, "ghi"); send(1004, 16, "def"); send(1001, 16, "abc");
    Json page = parser.query(Json{{"op", "records"}});
    expect(page["values"].size() == 1, "TCP packets aggregate into one stream");
    Json record = page["values"][0];
    expect(record["uploadBytes"] == 9, "TCP retransmission does not duplicate stream bytes");
    Json data = parser.query(Json{{"op", "detail"}, {"id", record["id"]}, {"channel", "rawUpload"}});
    std::string expected = "abcdefghi";
    expect(data["dataBase64"] == base64(View(expected.data(), expected.size())), "out-of-order segments reassemble in order");
    const std::string binary("\x00\xff\x80\r\n\x00", 6);
    send(1010, 16, binary); send(1010, 16, binary);
    expected += binary;
    data = parser.query(Json{{"op", "detail"}, {"id", record["id"]}, {"channel", "rawUpload"}});
    expect(data["dataBase64"] == base64(View(expected.data(), expected.size())), "TCP raw bytes are independent of text conversion");
    send(1020, 17, ""); send(1020, 4, "");
    expect(parser.query(Json{{"op", "records"}})["values"][0]["complete"] == false, "FIN beyond the final retained sequence is a gap");
    send(5000, 16, "orphan"); send(6000, 2, ""); send(6000, 2, "");
    expect(parser.query(Json{{"op", "records"}})["count"] == 3, "fresh SYN replaces a midstream capture, repeated SYN stays in one connection");
    parser.flush();
}
void test_amsdu() {
    Directory directory;
    Parser parser(directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
    Tins::DNS dns; dns.add_query(Tins::DNS::query("aggregate.test", Tins::DNS::A, Tins::DNS::IN));
    Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / Tins::UDP(53, 12000) / dns;
    Bytes data = unhex("aaaa030000000800"), network = ip.serialize();
    data.insert(data.end(), network.begin(), network.end());
    Packet packet; packet.source = 1; packet.timestamp_ns = 1000000000; packet.link_type = 105;
    packet.bytes = unhex("8801000002000000000102000000000202000000000300008000");
    for (int i = 0; i < 2; ++i) {
        Bytes addresses = unhex("020000000003020000000002");
        packet.bytes.insert(packet.bytes.end(), addresses.begin(), addresses.end());
        packet.bytes.push_back(uint8_t(data.size() >> 8)); packet.bytes.push_back(uint8_t(data.size()));
        packet.bytes.insert(packet.bytes.end(), data.begin(), data.end());
        if (i == 0) while ((packet.bytes.size() - 26) % 4) packet.bytes.push_back(0);
    }
    packet.original_length = uint32_t(packet.bytes.size()); parser.packet(packet);
    Json health = parser.query(Json{{"op", "health"}});
    expect(health["packets"] == 1 && health["recordCount"] == 2, "A-MSDU subframes produce independent communications");
    parser.flush();
}
void test_http() {
    Directory directory;
    auto parser = std::make_unique<Parser>(directory.path, 16 * 1024 * 1024, 16 * 1024 * 1024);
    uint64_t timestamp = 1000000000;
    auto send = [&](bool download, uint32_t sequence, unsigned flags, const std::string &data) {
        Tins::TCP tcp(download ? 12000 : 80, download ? 80 : 12000); tcp.seq(sequence); tcp.flags(Tins::small_uint<12>(flags));
        Tins::IP ip = Tins::IP(download ? "192.0.2.2" : "192.0.2.1", download ? "192.0.2.1" : "192.0.2.2") / tcp / Tins::RawPDU(data);
        Packet packet = frame(timestamp++, ip.serialize());
        if (download) { packet.bytes[1] = 2; for (size_t i = 0; i < 6; ++i) std::swap(packet.bytes[4 + i], packet.bytes[10 + i]); }
        parser->packet(packet);
    };
    send(false, 100, 2, ""); send(true, 500, 18, "");
    const std::string body = "\xe4\xb8\xad\xe6\x96\x87";
    const std::string requests = "GET /one HTTP/1.1\r\nHost: example.test\r\n\r\nPOST /two HTTP/1.1\r\nHost: example.test\r\nTransfer-Encoding: chunked\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n3\r\n" + body.substr(0, 3) + "\r\n3\r\n" + body.substr(3) + "\r\n0\r\nX-End: yes\r\n\r\n";
    for (size_t offset = 0; offset < requests.size(); offset += 7) {
        send(false, uint32_t(101 + offset), 16, requests.substr(offset, 7));
        if (offset == 70) {
            parser->flush(); parser.reset();
            parser = std::make_unique<Parser>(directory.path, 16 * 1024 * 1024, 16 * 1024 * 1024);
        }
    }
    send(false, 101, 16, requests.substr(0, 7));
    const std::string responses = "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabcHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\ndef\r\n0\r\n\r\n";
    for (size_t offset = 0; offset < responses.size(); offset += 5) send(true, uint32_t(501 + offset), 16, responses.substr(offset, 5));
    parser->flush();
    Json records = parser->query(Json{{"op", "records"}, {"kind", "http"}});
    expect(records["values"].size() == 2, "HTTP pipeline creates one record per request");
    expect(records["count"] == 2, "filtered record total excludes TCP container");
    for (const auto &record : records["values"]) expect(record["statusCode"] == 200 && record["complete"] == true && record["domain"] == "example.test", "HTTP responses pair with requests");
    const auto &post = records["values"][1];
    Json content = parser->query(Json{{"op", "detail"}, {"id", post["id"]}, {"channel", "requestBody"}});
    expect(content["dataBase64"] == base64(View(body.data(), body.size())), "HTTP chunking and split UTF-8 preserve request body");
    Json matches = parser->query(Json{{"op", "records"}, {"kind", "http"}, {"keyword", body}});
    expect(matches["values"].size() == 1 && matches["values"][0]["id"] == post["id"], "HTTP body text is searchable across network fragments");
    parser->query(Json{{"op", "records"}, {"keyword", "\" OR \"escaped"}});
    std::string expected = "def";
    content = parser->query(Json{{"op", "detail"}, {"id", post["id"]}, {"channel", "responseBody"}});
    expect(content["dataBase64"] == base64(View(expected.data(), expected.size())), "chunked response body decoded");
}
void test_compressed_http() {
    Directory directory;
    Parser parser(directory.path, 32 * 1024 * 1024, 16 * 1024 * 1024);
    std::string body;
    for (unsigned i = 0; i < 50000; ++i) body += "payload\n";
    z_stream encoder{};
    expect(deflateInit2(&encoder, 6, Z_DEFLATED, 31, 8, Z_DEFAULT_STRATEGY) == Z_OK, "gzip encoder initialized");
    Bytes compressed(compressBound(body.size()) + 64);
    encoder.next_in = reinterpret_cast<Bytef *>(body.data()); encoder.avail_in = uInt(body.size());
    encoder.next_out = compressed.data(); encoder.avail_out = uInt(compressed.size());
    expect(deflate(&encoder, Z_FINISH) == Z_STREAM_END, "gzip sample encoded"); compressed.resize(encoder.total_out); deflateEnd(&encoder);
    uint64_t timestamp = 1000000000;
    auto send = [&](bool download, uint32_t sequence, unsigned flags, const std::string &data) {
        Tins::TCP tcp(download ? 12000 : 80, download ? 80 : 12000); tcp.seq(sequence); tcp.flags(Tins::small_uint<12>(flags));
        Tins::IP ip = Tins::IP(download ? "192.0.2.2" : "192.0.2.1", download ? "192.0.2.1" : "192.0.2.2") / tcp / Tins::RawPDU(data);
        Packet packet = frame(timestamp++, ip.serialize());
        if (download) { packet.bytes[1] = 2; for (size_t i = 0; i < 6; ++i) std::swap(packet.bytes[4 + i], packet.bytes[10 + i]); }
        parser.packet(packet);
    };
    send(false, 100, 2, ""); send(true, 500, 18, "");
    send(false, 101, 16, "GET /compressed HTTP/1.1\r\nHost: example.test\r\n\r\n");
    std::string response = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + std::to_string(compressed.size()) + "\r\n\r\n" + View(compressed).string();
    send(true, 501, 16, response); parser.flush();
    std::string id = parser.query(Json{{"op", "records"}, {"kind", "http"}})["values"][0]["id"];
    Json page = parser.query(Json{{"op", "detail"}, {"id", id}, {"channel", "responseBody"}, {"limit", 128}});
    expect(page["loading"] == true && page["nextCursor"] == 0, "compressed content waits for an explicit detail request");
    uint64_t deadline = monotonic_millis() + 10000;
    for (;;) {
        Json health = parser.query(Json{{"op", "health"}});
        expect(health["contentError"] == "", "background body decoding succeeds");
        if (!health["contentPending"].get<bool>()) break;
        expect(monotonic_millis() < deadline, "body decoder finishes within timeout");
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    page = parser.query(Json{{"op", "detail"}, {"id", id}, {"channel", "responseBody"}, {"limit", 128}});
    expect(page["loading"] == false && page["totalBytes"] == body.size(), "gzip output materialized in bounded chunks");
    expect(page["dataBase64"] == base64(View(body.data(), 128)), "gzip decoded body matches source");
    page = parser.query(Json{{"op", "detail"}, {"id", id}, {"channel", "responseBody"}, {"cursor", body.size() - 17}, {"limit", 128}});
    expect(page["complete"] == true && page["dataBase64"] == base64(View(body.data() + body.size() - 17, 17)), "cached body supports direct tail paging");
}
void test_page_bytes() {
    Directory directory;
    Parser parser(directory.path, 32 * 1024 * 1024, 16 * 1024 * 1024);
    uint32_t sequence = 100;
    uint64_t timestamp = 1000000000;
    auto send = [&](unsigned flags, const std::string &data) {
        Tins::TCP tcp(80, 12000); tcp.seq(sequence); tcp.flags(Tins::small_uint<12>(flags));
        Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / tcp / Tins::RawPDU(data);
        parser.packet(frame(timestamp++, ip.serialize()));
        sequence += uint32_t(data.size()) + ((flags & 2) ? 1 : 0);
    };
    send(2, "");
    std::string first_request;
    for (int i = 0; i < 80; ++i) {
        std::string request = "GET /" + std::string(2000, 'x') + std::to_string(i) + " HTTP/1.1\r\nHost: example.test\r\nContent-Type: " + std::string(700, 'y') + "\r\n\r\n";
        if (!i) first_request = request;
        send(16, request);
    }
    parser.flush();
    Json request{{"op", "records"}, {"kind", "http"}, {"limit", 100}};
    Json page = parser.query(request);
    expect(page["values"].size() < 80 && page["nextAfter"].is_string(), "list pages are bounded by bytes as well as item count");
    std::string first_id = page["values"][0]["id"];
    size_t count = 0;
    std::string previous;
    for (;;) {
        expect(page.dump(-1, ' ', true).size() <= 192 * 1024, "serialized list remains under its byte budget");
        for (const auto &record : page["values"]) {
            std::string id = record["id"];
            expect(previous.empty() || std::stoll(id) > std::stoll(previous), "byte-bounded pages contain no duplicate records");
            expect(record["summary"].get<std::string>().size() <= 512 && record["contentType"].get<std::string>().size() <= 512, "HTTP list fields have bounded lengths");
            previous = std::move(id); ++count;
        }
        if (page["nextAfter"].is_null()) break;
        request["after"] = page["nextAfter"]; page = parser.query(request);
    }
    expect(count == 80, "byte-bounded pagination visits every record");
    Json raw = parser.query(Json{{"op", "detail"}, {"id", first_id}, {"channel", "rawRequest"}});
    expect(raw["dataBase64"] == base64(View(first_request.data(), first_request.size())), "long HTTP fields remain complete in on-demand raw content");
}
void test_fragments() {
    Tins::DNS dns; dns.add_query(Tins::DNS::query("fragment.test", Tins::DNS::A, Tins::DNS::IN));
    Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / Tins::UDP(53, 12000) / dns;
    Bytes full = ip.serialize();
    auto fragment = [&](size_t start, size_t size, bool more) {
        Bytes bytes(full.begin(), full.begin() + 20);
        bytes.insert(bytes.end(), full.begin() + ptrdiff_t(20 + start), full.begin() + ptrdiff_t(20 + start + size));
        bytes[2] = uint8_t(bytes.size() >> 8); bytes[3] = uint8_t(bytes.size());
        unsigned flags = unsigned(start / 8) | (more ? 0x2000u : 0u); bytes[6] = uint8_t(flags >> 8); bytes[7] = uint8_t(flags);
        bytes[10] = bytes[11] = 0; return bytes;
    };
    Directory ip_directory;
    {
        Parser parser(ip_directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        parser.packet(frame(1000000000, fragment(16, full.size() - 36, false))); parser.flush();
        expect(parser.query(Json{{"op", "health"}})["recordCount"] == 0, "out-of-order IPv4 tail waits for first fragment");
    }
    {
        Parser parser(ip_directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        parser.packet(frame(1000000001, fragment(0, 16, true)));
        Json records = parser.query(Json{{"op", "records"}});
        expect(records["values"].size() == 1 && records["values"][0]["domain"] == "fragment.test", "IPv4 fragments survive restart and reassemble before DNS parsing");
    }
    Packet complete = frame(1000000000, full); Bytes body(complete.bytes.begin() + 24, complete.bytes.end());
    auto wifi = [&](bool tail) {
        Packet value = complete; value.bytes.resize(24); value.bytes[1] = tail ? 1 : 5;
        value.bytes[22] = uint8_t(0x70 | (tail ? 1 : 0));
        auto start = body.begin() + (tail ? 14 : 0), end = tail ? body.end() : body.begin() + 14;
        value.bytes.insert(value.bytes.end(), start, end); value.original_length = uint32_t(value.bytes.size()); return value;
    };
    Directory wifi_directory;
    {
        Parser parser(wifi_directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        parser.packet(wifi(true)); parser.flush();
        expect(parser.query(Json{{"op", "health"}})["recordCount"] == 0, "802.11 tail is not parsed in isolation");
    }
    {
        Parser parser(wifi_directory.path, 8 * 1024 * 1024, 8 * 1024 * 1024);
        parser.packet(wifi(false));
        Json records = parser.query(Json{{"op", "records"}});
        expect(records["values"].size() == 1 && records["values"][0]["domain"] == "fragment.test", "802.11 fragments survive restart and reassemble in index order");
    }
}
void test_udp_and_tcp_dns() {
    Directory directory;
    Parser parser(directory.path, 16 * 1024 * 1024, 16 * 1024 * 1024);
    uint64_t timestamp = 1000000000;
    auto udp = [&](bool download, const std::string &data) {
        Tins::IP ip = Tins::IP(download ? "192.0.2.2" : "192.0.2.1", download ? "192.0.2.1" : "192.0.2.2") /
            Tins::UDP(download ? 12000 : 9000, download ? 9000 : 12000) / Tins::RawPDU(data);
        Packet packet = frame(timestamp++, ip.serialize());
        if (download) { packet.bytes[1] = 2; for (size_t i = 0; i < 6; ++i) std::swap(packet.bytes[4 + i], packet.bytes[10 + i]); }
        parser.packet(packet);
    };
    udp(false, "a"); udp(false, "b"); udp(true, "c");
    Json records = parser.query(Json{{"op", "records"}, {"kind", "udp"}});
    expect(records["values"].size() == 1 && records["values"][0]["uploadBytes"] == 2 && records["values"][0]["downloadBytes"] == 1, "UDP datagrams aggregate with directional counters");
    Tins::DNS dns; dns.add_query(Tins::DNS::query("tcp-dns.test", Tins::DNS::A, Tins::DNS::IN)); Bytes raw = dns.serialize();
    Bytes wire{uint8_t(raw.size() >> 8), uint8_t(raw.size())}; wire.insert(wire.end(), raw.begin(), raw.end());
    auto tcp = [&](uint32_t sequence, unsigned flags, View data) {
        Tins::TCP tcp(53, 13000); tcp.seq(sequence); tcp.flags(Tins::small_uint<12>(flags));
        Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / tcp / Tins::RawPDU(data.copy());
        parser.packet(frame(timestamp++, ip.serialize()));
    };
    tcp(10, 2, View()); tcp(11, 16, View(wire).sub(0, 1)); tcp(12, 16, View(wire).sub(1));
    records = parser.query(Json{{"op", "records"}, {"kind", "dns"}});
    expect(records["values"].size() == 1 && records["values"][0]["domain"] == "tcp-dns.test" && records["values"][0]["transport"] == "tcp", "TCP DNS framing survives a split length prefix");
}
}
int main() {
    try {
        test_wire(); std::cout << "wire passed\n";
        test_store(); std::cout << "store passed\n";
        test_device_metadata(); std::cout << "device metadata passed\n";
        test_signal_metadata(); std::cout << "signal metadata passed\n";
        test_frame_byte_eviction(); std::cout << "frame byte eviction passed\n";
        test_credential_transaction(); std::cout << "credential transaction passed\n";
        test_priority(); std::cout << "priority passed\n";
        test_trimmed_content(); std::cout << "trimmed content passed\n";
        test_content_hole(); std::cout << "content holes passed\n";
        test_parser(); std::cout << "parser passed\n";
        test_tcp(); std::cout << "TCP passed\n";
        test_amsdu(); std::cout << "A-MSDU passed\n";
        test_http(); std::cout << "HTTP passed\n";
        test_compressed_http(); std::cout << "compressed HTTP passed\n";
        test_page_bytes(); std::cout << "page byte limits passed\n";
        test_fragments(); std::cout << "fragments passed\n";
        test_udp_and_tcp_dns(); std::cout << "UDP and TCP DNS passed\n";
        test_rolling(); std::cout << "rolling passed\n";
        std::cout << "pcapparser core tests passed\n"; return 0;
    }
    catch (const std::exception &error) { std::cerr << error.what() << '\n'; return 1; }
}
