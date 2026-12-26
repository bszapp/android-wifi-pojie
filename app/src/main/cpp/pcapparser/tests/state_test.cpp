#include "parser.h"
#include "hc22000.h"

#include <ctime>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <unistd.h>

using namespace pcap;
namespace {
void expect(bool value, const char *message) { if (!value) throw std::runtime_error(message); }
Packet association() {
    Packet packet{1, 1000000000, 105, 0, unhex("00000000020000000001020000000002020000000001000011000a0000047465737430140100000fac040100000fac040100000fac020000")};
    packet.original_length = uint32_t(packet.bytes.size()); return packet;
}
Json device(Parser &parser) { return parser.query(Json{{"op", "device"}, {"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:02"}}); }
Packet management(uint64_t timestamp, unsigned subtype, const Bytes &body, bool download = false) {
    Packet packet = association(); packet.timestamp_ns = timestamp;
    packet.bytes.resize(24); packet.bytes[0] = uint8_t(subtype << 4);
    if (download) for (size_t i = 0; i < 6; ++i) std::swap(packet.bytes[4 + i], packet.bytes[10 + i]);
    packet.bytes.insert(packet.bytes.end(), body.begin(), body.end()); packet.original_length = uint32_t(packet.bytes.size()); return packet;
}
Packet eapol(uint64_t timestamp, unsigned message) {
    Packet packet = association(); packet.timestamp_ns = timestamp; packet.bytes.resize(24);
    bool download = message == 1 || message == 3;
    packet.bytes[0] = 8; packet.bytes[1] = download ? 2 : 1;
    if (download) for (size_t i = 0; i < 6; ++i) std::swap(packet.bytes[4 + i], packet.bytes[10 + i]);
    Bytes llc = unhex("aaaa03000000888e"); packet.bytes.insert(packet.bytes.end(), llc.begin(), llc.end());
    Bytes frame(99, 0); frame[0] = 2; frame[1] = 3; frame[3] = 95; frame[4] = 2;
    unsigned flags = message == 1 ? 0x8a : message == 2 ? 0x10a : message == 3 ? 0x3ca : 0x30a;
    frame[5] = uint8_t(flags >> 8); frame[6] = uint8_t(flags); frame[16] = message < 3 ? 1 : 2;
    packet.bytes.insert(packet.bytes.end(), frame.begin(), frame.end()); packet.original_length = uint32_t(packet.bytes.size()); return packet;
}
std::string notice(std::time_t when) {
    std::tm local{};
    char prefix[11]{};
    expect(localtime_r(&when, &local) && std::strftime(prefix, sizeof(prefix), "[%H:%M:%S]", &local) == 10, "local time");
    return std::string(prefix) + "该握手记录已经包含密码哈希信息";
}
void test_notice() {
    Hc22000Input input{};
    expect(!generate_hc22000(input), "missing input has no notice");
    input.ssid = Bytes{'a'};
    expect(!generate_hc22000(input), "a network name alone has no notice");
    input.validation.emplace().eapol_frame.resize(96);
    expect(!generate_hc22000(input), "truncated frame has no notice");
    input.validation->eapol_frame.resize(97);
    auto before = std::time(nullptr);
    auto value = generate_hc22000(input);
    expect(value == notice(before) || value == notice(std::time(nullptr)), "notice uses execution time");
    input.ssid.resize(33);
    expect(!generate_hc22000(input), "oversized SSID has no notice");
    input.ssid.clear();
    expect(!generate_hc22000(input), "empty SSID has no notice");
    char pattern[] = "/var/tmp/pcapparser-notice-XXXXXX";
    auto directory = mkdtemp(pattern); if (!directory) throw std::runtime_error("mkdtemp failed");
    Parser parser(directory, 8 << 20, 8 << 20);
    parser.packet(eapol(1000000000, 1)); parser.packet(eapol(1200000000, 2));
    auto list = [&] { return parser.query(Json{{"op", "records"}, {"kind", "wpa_handshake"}}); };
    expect(list()["count"] == 0, "no notice before network identification");
    Bytes body(12, 0); Bytes name = unhex("000474657374"); body.insert(body.end(), name.begin(), name.end());
    before = std::time(nullptr);
    parser.packet(management(1300000000, 5, body, true));
    Json result = list();
    auto saved = result.at("values")[0].at("handshake").at("hc22000");
    expect(result["count"] == 1 && (saved == notice(before) || saved == notice(std::time(nullptr))), "late identification publishes the notice once");
    auto published = [&] { return parser.query(Json{{"op", "handshakes"}, {"publishedOnly", true}})["values"]; };
    expect(published().size() == 1 && published()[0]["status"] == "inProgress", "offline queries keep capture time");
    auto revision = parser.query(Json{{"op", "health"}}).at("revision");
    auto live = parser.query(Json{{"op", "health"}, {"nowUnixMillis", 11000}});
    expect(live["revision"] > revision && published()[0]["status"] == "unknown" && published()[0]["hc22000"] == saved, "idle recorder expires without changing notice");
    parser.clear(true);
    expect(list()["count"] == 0 && parser.query(Json{{"op", "handshakes"}})["values"][0]["hc22000"] == saved, "timeline keeps notice while list stays empty");
}
void test_display() {
    char pattern[] = "/var/tmp/pcapparser-display-XXXXXX"; const char *directory = mkdtemp(pattern); if (!directory) throw std::runtime_error("mkdtemp failed");
    auto parser = std::make_unique<Parser>(directory, 8 * 1024 * 1024, 8 * 1024 * 1024);
    auto records = [&] { return parser->query(Json{{"op", "handshakes"}})["values"]; };
    parser->packet(management(1000000000, 11, unhex("000001000000")));
    parser->packet(association());
    parser->packet(eapol(1100000000, 1)); parser->packet(eapol(1200000000, 2)); parser->packet(eapol(1300000000, 2));
    parser->packet(management(1400000000, 12, Bytes{1, 0}, true));
    Json first = records()[0];
    expect(first["status"] == "failed" && first["failureReason"] == "m2RetryLimitExceeded" && first["failedAtStep"] == "eapol2" && first["m2AttemptCount"] == 2, "partial retries preserve their display failure reason");
    expect(first["capturedSteps"] == Json::array({"authentication", "association", "eapol1", "eapol2", "disconnection"}), "display stages retain protocol order");
    Bytes body(12, 0); Bytes name = unhex("00086c6174656e616d65"); body.insert(body.end(), name.begin(), name.end());
    parser->packet(management(1500000000, 5, body, true));
    first = records()[0]; expect(first["ssid"] == "latename" && first["lastUnixMillis"] == 1400, "late SSID updates old display records without extending captured duration");
    Packet unrelated = management(1600000000, 4, unhex("00086c6174656e616d6530140100000fac040100000fac040100000fac020000"));
    std::fill(unrelated.bytes.begin() + 4, unrelated.bytes.begin() + 10, 0xff); std::fill(unrelated.bytes.begin() + 16, unrelated.bytes.begin() + 22, 0xff);
    parser->packet(unrelated);
    first = records()[0]; expect(first["securityContext"]["protocol"] == "wpa2Psk", "SSID index backfills security context even when the source frame has no unicast BSSID");
    parser->packet(management(2000000000, 0, unhex("11000a0000086c6174656e616d65")));
    parser->packet(management(2100000000, 1, Bytes{0x11, 0, 1, 0, 0, 0}, true));
    expect(records()[1]["failureReason"] == "routerRejectedConnection", "association rejection has a display failure reason");
    parser->packet(eapol(3000000000, 1));
    parser->packet(management(14000000000ULL, 5, body, true));
    Json timed = records()[2]; expect(timed["status"] == "unknown" && timed["captureQuality"] == "partiallyMissing" && timed["lastUnixMillis"] == 3000, "capture-time timeout does not invent additional packets");
    parser->packet(eapol(15000000000ULL, 4));
    expect(records().back()["status"] == "success" && records().back()["captureQuality"] == "dataIncomplete", "an isolated last step is incomplete");
    expect(device(*parser)["successfulHandshakeCount"] == 0 && device(*parser)["handshakeCount"] == 1, "counts follow published complete exchanges");
    expect(parser->query(Json{{"op", "handshakes"}, {"publishedOnly", true}})["values"].size() == 1, "unpublished observations stay out of the app");
    Json page = parser->query(Json{{"op", "handshakes"}, {"bssid", "02:00:00:00:00:01"}, {"limit", 1}});
    expect(page["values"].size() == 1 && page["nextAfter"].is_string(), "display query is keyset paged");
    expect(records()[0]["hc22000"] == first.at("hc22000") && records()[0]["canValidate"] == true, "display and action use the same notice");
    expect(!records()[1].contains("hc22000") && records()[1]["canValidate"] == false, "rejected association has no notice");
    std::string serialized = records().dump();
    for (const char *field : {"mic", "nonce", "eapolFrame", "exportPacketCount"}) expect(serialized.find(std::string("\"") + field + "\"") == std::string::npos, "display metadata contains no verifier or packet export material");
    parser->flush(); parser.reset();
    parser = std::make_unique<Parser>(directory, 8 * 1024 * 1024, 8 * 1024 * 1024);
    expect(records()[0]["hc22000"] == first.at("hc22000"), "reopening preserves original execution time");
    expect(records().size() == 4 && records()[0]["failureReason"] == "m2RetryLimitExceeded", "display records survive reopening");
    Json list = parser->query(Json{{"op", "records"}, {"kind", "wpa_handshake"}});
    expect(list["count"] == 1 && list["values"][0]["handshake"] == records()[0], "only observed exchanges have communication summaries");
    expect(device(*parser)["communicationCount"] == 1 && device(*parser)["parsedCommunicationCount"] == 0, "summary is distinct from parsed content");
    auto disconnect = parser->query(Json{{"op", "disconnections"}})["values"][0];
    expect(parser->query(Json{{"op", "disconnection"}, {"id", disconnect["id"]}}) == disconnect, "individual disconnection is retrievable from a change");
    expect(parser->query(Json{{"op", "handshake"}, {"id", first["id"]}}) == records()[0], "individual handshake is retrievable from a change");
    parser->clear(true);
    parser.reset();
    parser = std::make_unique<Parser>(directory, 8 * 1024 * 1024, 8 * 1024 * 1024);
    expect(records().size() == 4 && parser->query(Json{{"op", "records"}})["count"] == 0, "clear keeps the timeline and hides previous communication summaries");
    body.back() = 'b'; parser->packet(management(16000000000ULL, 5, body, true));
    expect(parser->query(Json{{"op", "records"}})["count"] == 0, "a late context update does not republish a hidden summary");
    parser->packet(eapol(17000000000ULL, 1)); parser->packet(eapol(17100000000ULL, 2));
    expect(parser->query(Json{{"op", "records"}})["count"] == 1, "a new exchange is visible");
    expect(parser->query(Json{{"op", "integrity"}})["foreignKeyViolations"] == 0, "display lifecycle preserves foreign keys");
}
void test_credentials() {
    char pattern[] = "/var/tmp/pcapparser-state-XXXXXX";
    const char *directory = mkdtemp(pattern); if (!directory) throw std::runtime_error("mkdtemp failed");
    auto parser = std::make_unique<Parser>(directory, 8 * 1024 * 1024, 8 * 1024 * 1024);
    parser->packet(association()); parser->flush();
    Json initial = device(*parser);
    expect(initial["protocol"] == "unknown" && initial["decryptionStatus"] == "loading", "association does not prematurely negotiate an AKM");
    expect(!initial.contains("activeContext"), "internal context identifier is not public metadata");
    Json request = parser->query(Json{{"op", "credentialRequests"}, {"limit", 1}});
    expect(request["values"].size() == 1 && request["values"][0]["ssidBase64"] == "dGVzdA==" && request["values"][0]["credentialEpoch"] == 0, "missing known-network credential is requested by SSID and epoch");
    expect(parser->query(Json{{"op", "credentialRequests"}})["values"].empty(), "pending credential requests are rate limited");
    const std::string ssid = "test";
    parser->credential(View(ssid.data(), ssid.size()), "", false, true, 0);
    expect(device(*parser)["decryptionStatus"] == "loading", "lookup failure is loading, not an absent password");
    parser->credential(View(ssid.data(), ssid.size()), "", false, false, 0);
    expect(device(*parser)["decryptionStatus"] == "noPassword", "explicit empty result is noPassword");
    parser->credential(View(ssid.data(), ssid.size()), "known-fixture-password", false, false, 0);
    expect(device(*parser)["decryptionStatus"] == "incompleteHandshake", "known password does not establish a missing exchange");
    parser->invalidate_credentials();
    expect(parser->query(Json{{"op", "health"}})["credentialEpoch"] == 1, "invalidation advances credential epoch");
    parser->credential(View(ssid.data(), ssid.size()), "", false, false, 0);
    expect(device(*parser)["decryptionStatus"] == "loading", "stale credential reply cannot replace a new epoch");
    request = parser->query(Json{{"op", "credentialRequests"}});
    expect(request["values"].size() == 1 && request["values"][0]["credentialEpoch"] == 1, "invalidated credentials are requested again under the new epoch");
    parser->flush(); parser.reset();
    parser = std::make_unique<Parser>(directory, 8 * 1024 * 1024, 8 * 1024 * 1024);
    request = parser->query(Json{{"op", "credentialRequests"}});
    expect(request["values"].size() == 1 && request["values"][0]["credentialEpoch"] == 1, "pending requests survive reopen without waiting on an old monotonic deadline");
    parser->credential(View(ssid.data(), ssid.size()), "", false, false, 1);
    expect(device(*parser)["decryptionStatus"] == "noPassword" && parser->query(Json{{"op", "credentialRequests"}})["values"].empty(), "current-epoch reply resolves the request");
    expect(parser->query(Json{{"op", "integrity"}})["foreignKeyViolations"] == 0, "credential lifecycle preserves foreign keys");
}
}
int main() {
    try { test_notice(); test_credentials(); test_display(); std::cout << "credential, protocol and display states passed\n"; return 0; }
    catch (const std::exception &error) { std::cerr << error.what() << '\n'; return 1; }
}
