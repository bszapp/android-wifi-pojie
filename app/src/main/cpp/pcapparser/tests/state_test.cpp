#include "parser.h"
#include "hc22000.h"

#include <cstdio>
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
Packet eapol_pmkid(uint64_t timestamp, const Bytes &pmkid) {
    Packet packet = eapol(timestamp, 1);
    Bytes rsn{48, 38, 1, 0, 0xac, 0x0f, 0x00, 0x04, 1, 0, 0xac, 0x0f, 0x00, 0x04,
        1, 0, 0xac, 0x0f, 0x00, 0x02, 0, 0, 1, 0};
    rsn.insert(rsn.end(), pmkid.begin(), pmkid.end());
    size_t frame_start = 32;
    packet.bytes[frame_start + 3] = uint8_t(95 + rsn.size());
    packet.bytes[frame_start + 49] = 0x11;
    packet.bytes[frame_start + 97] = uint8_t(rsn.size() >> 8);
    packet.bytes[frame_start + 98] = uint8_t(rsn.size());
    packet.bytes.insert(packet.bytes.end(), rsn.begin(), rsn.end());
    packet.original_length = uint32_t(packet.bytes.size());
    return packet;
}
void test_hc22000() {
    const Bytes pmkid = unhex("112233445566778899aabbccddeeff00");
    Hc22000Input input{"02:00:00:00:00:01", "02:00:00:00:00:02", {}, {}, std::nullopt};
    expect(!generate_hc22000(input), "missing input has no hc22000");
    input.ssid = Bytes{'a'};
    input.pmkid = Bytes(15, 0);
    expect(!generate_hc22000(input), "short PMKID has no hc22000");
    input.pmkid = pmkid;
    auto pmkid_line = generate_hc22000(input);
    expect(pmkid_line && *pmkid_line == "WPA*01*112233445566778899aabbccddeeff00*020000000001*020000000002*61***", "PMKID produces WPA*01");
    input.validation.emplace().eapol_frame.resize(96);
    expect(generate_hc22000(input) == pmkid_line, "truncated EAPOL still yields WPA*01");
    input.validation->eapol_frame.assign(99, 0);
    input.validation->eapol_frame[81] = 0x77;
    input.validation->message_integrity_code.assign(16, 0x88);
    input.validation->authenticator_nonce.assign(32, 0x99);
    input.validation->message_pair = 0x80;
    auto both = generate_hc22000(input);
    expect(both && both->find("WPA*01*") == 0 && both->find("\nWPA*02*") != std::string::npos, "PMKID and EAPOL produce both lines");
    std::string wpa02 = both->substr(both->find("\nWPA*02*") + 1);
    std::vector<std::string> fields;
    for (size_t start = 0;;) {
        size_t end = wpa02.find('*', start);
        fields.push_back(end == std::string::npos ? wpa02.substr(start) : wpa02.substr(start, end - start));
        if (end == std::string::npos) break;
        start = end + 1;
    }
    expect(fields.size() == 9 && fields[2] == std::string(32, '8'), "WPA*02 uses supplied MIC");
    expect(fields[7].substr(162, 32) == std::string(32, '0'), "EAPOL MIC bytes are zeroed");
    input.validation.reset();
    input.ssid.resize(33);
    expect(!generate_hc22000(input), "oversized SSID has no hc22000");
    input.ssid.clear();
    expect(!generate_hc22000(input), "empty SSID has no hc22000");

    char pattern[] = "/var/tmp/pcapparser-hc22000-XXXXXX";
    auto directory = mkdtemp(pattern); if (!directory) throw std::runtime_error("mkdtemp failed");
    Parser parser(directory, 8 << 20, 8 << 20);
    parser.packet(eapol_pmkid(1000000000, pmkid));
    auto list = [&] { return parser.query(Json{{"op", "records"}, {"kind", "wpa_handshake"}}); };
    expect(list()["count"] == 0, "no handshake before network identification");
    Bytes body(12, 0); Bytes name = unhex("000474657374"); body.insert(body.end(), name.begin(), name.end());
    parser.packet(management(1300000000, 5, body, true));
    Json result = list();
    auto saved = result.at("values")[0].at("handshake").at("hc22000");
    expect(result["count"] == 1 && saved == "WPA*01*112233445566778899aabbccddeeff00*020000000001*020000000002*74657374***",
        "PMKID alone publishes a complete handshake after late identification");
    auto published = [&] { return parser.query(Json{{"op", "handshakes"}, {"publishedOnly", true}})["values"]; };
    expect(published().size() == 1 && published()[0]["canValidate"] == true, "PMKID handshake is validatable");
    parser.packet(eapol(1400000000, 2));
    saved = parser.query(Json{{"op", "handshakes"}})["values"][0].at("hc22000");
    expect(saved.get<std::string>().find("WPA*01*") == 0 && saved.get<std::string>().find("\nWPA*02*") != std::string::npos,
        "M2 combines with M1 PMKID into both formats");
    auto revision = parser.query(Json{{"op", "health"}}).at("revision");
    auto live = parser.query(Json{{"op", "health"}, {"nowUnixMillis", 11000}});
    expect(live["revision"] > revision && published()[0]["status"] == "unknown" && published()[0]["hc22000"] == saved, "idle recorder preserves both formats");
    parser.clear(true);
    expect(list()["count"] == 0 && parser.query(Json{{"op", "handshakes"}})["values"][0]["hc22000"] == saved, "timeline keeps hc22000 while list stays empty");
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
    expect(records()[0]["hc22000"] == first.at("hc22000") && records()[0]["canValidate"] == true, "display and action use the same hc22000");
    expect(!records()[1].contains("hc22000") && records()[1]["canValidate"] == false, "rejected association has no hc22000");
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
Packet beacon(uint64_t timestamp) {
    Packet packet = association(); packet.timestamp_ns = timestamp; packet.bytes.resize(24);
    packet.bytes[0] = uint8_t(8 << 4);
    for (unsigned i = 0; i < 6; ++i) {
        packet.bytes[10 + i] = packet.bytes[16 + i];
        packet.bytes[4 + i] = 0xff;
    }
    Bytes body(12, 0); Bytes ssid = unhex("000474657374");
    body.insert(body.end(), ssid.begin(), ssid.end());
    packet.bytes.insert(packet.bytes.end(), body.begin(), body.end());
    packet.original_length = uint32_t(packet.bytes.size()); return packet;
}
std::vector<Bytes> exported_frames(Parser &parser, const Json &filter) {
    FILE *file = tmpfile(); if (!file) throw std::runtime_error("tmpfile failed");
    int fd = fileno(file);
    parser.export_pcap(fd, filter);
    rewind(file);
    Bytes data;
    for (int ch; (ch = fgetc(file)) != EOF;) data.push_back(uint8_t(ch));
    fclose(file);
    expect(data.size() >= 24, "exported pcap has a global header");
    std::vector<Bytes> frames;
    for (size_t offset = 24; offset + 16 <= data.size();) {
        uint32_t length = uint32_t(data[offset + 8]) | (uint32_t(data[offset + 9]) << 8)
            | (uint32_t(data[offset + 10]) << 16) | (uint32_t(data[offset + 11]) << 24);
        expect(offset + 16 + length <= data.size(), "exported pcap record is complete");
        frames.emplace_back(data.begin() + offset + 16, data.begin() + offset + 16 + length);
        offset += 16 + length;
    }
    return frames;
}
void test_handshake_export() {
    char pattern[] = "/var/tmp/pcapparser-export-XXXXXX";
    const char *directory = mkdtemp(pattern); if (!directory) throw std::runtime_error("mkdtemp failed");
    Parser parser(directory, 8 << 20, 8 << 20);
    Packet context = beacon(900000000);
    Packet auth = management(1000000000, 11, unhex("000001000000"));
    Packet assoc = association(); assoc.timestamp_ns = 1050000000;
    Packet m1 = eapol(1100000000, 1), m2 = eapol(1200000000, 2);
    Packet m3 = eapol(1300000000, 3), m4 = eapol(1400000000, 4);
    Packet deauth = management(1500000000, 12, Bytes{1, 0}, true);
    for (const Packet &packet : {context, auth, assoc, m1, m2, m3, m4, deauth}) parser.packet(packet);
    Json handshakes = parser.query(Json{{"op", "handshakes"}})["values"];
    expect(handshakes.size() == 1, "one handshake is observed");
    Json filter{{"bssid", "02:00:00:00:00:01"}, {"mac", "02:00:00:00:00:02"},
        {"handshake", handshakes[0]["id"]}};
    auto frames = exported_frames(parser, filter);
    expect(frames.size() == 7, "handshake export keeps every observed frame plus SSID context");
    expect(frames.front() == context.bytes && frames.back() == m4.bytes,
        "handshake export starts with AP broadcast SSID context and ends with the final EAPOL frame");
    expect(frames[1] == auth.bytes && frames[2] == assoc.bytes && frames[3] == m1.bytes
        && frames[4] == m2.bytes && frames[5] == m3.bytes,
        "handshake export preserves original packet order");
    auto eapol_only = exported_frames(parser, Json{{"bssid", "02:00:00:00:00:01"},
        {"mac", "02:00:00:00:00:02"}, {"subtypes", Json::array({"data.eapol"})}});
    expect(eapol_only.size() == 4, "non-handshake subtype export still filters by bssid and mac");
}
}
int main() {
    try { test_hc22000(); test_credentials(); test_display(); test_handshake_export(); std::cout << "credential, protocol, display and export states passed\n"; return 0; }
    catch (const std::exception &error) { std::cerr << error.what() << '\n'; return 1; }
}
