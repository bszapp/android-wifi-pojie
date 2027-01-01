#include "handshake_display.h"
#include "hc22000.h"

#include <algorithm>

namespace pcap {
namespace {
void add(Json &values, const std::string &value) {
    if (std::find(values.begin(), values.end(), value) == values.end()) values.push_back(value);
}
bool contains(const Json &values, const std::string &value) { return std::find(values.begin(), values.end(), value) != values.end(); }
void attach(Store &store, int64_t handshake, int64_t packet) {
    if (!packet) return;
    // SELECT from packets keeps the foreign key valid when a retained context frame was evicted.
    store.sql("INSERT OR IGNORE INTO handshake_packets(handshake,packet) SELECT ?,id FROM packets WHERE id=?")
        .bind(1, handshake).bind(2, packet).step();
}
Bytes binary(const Json &value) {
    return value.is_binary() ? Bytes(value.get_binary().begin(), value.get_binary().end()) : Bytes();
}
void quality(Json &metadata, const Json &state) {
    if (!metadata.at("canValidate").get<bool>() && (metadata.at("status") == "success" ||
        metadata.at("failureReason") == "m2RetryLimitExceeded" || metadata.at("failureReason") == "disconnectedAfterM2")) {
        metadata["captureQuality"] = "dataIncomplete";
        return;
    }
    const auto &steps = metadata["capturedSteps"];
    bool gap = false;
    for (unsigned message = 2; message <= 4; ++message) if (contains(steps, "eapol" + std::to_string(message))) {
        for (unsigned previous = 1; previous < message; ++previous) if (!contains(steps, "eapol" + std::to_string(previous))) gap = true;
    }
    metadata["captureQuality"] = state.value("timedOut", false) || gap ? "partiallyMissing" : "complete";
}
}
void HandshakeDisplay::save(int64_t id, Json metadata, const Json &state, int64_t packet) {
    // Rebuild HC22000 from persisted EAPOL state so late SSID backfill, PMKID and M2 all combine.
    if (!metadata.at("ssid").is_null()
        && (state.contains("m1Pmkid")
            || (state.contains("m2Frame") && state.contains("m2Mic")
                && (state.contains("m1Nonce") || state.contains("m3Nonce"))))) {
        Bytes ssid;
        auto ap = store_.sql("SELECT ssid FROM aps WHERE bssid=?");
        ap.bind(1, metadata.at("bssid").get<std::string>());
        if (ap.step()) ssid = ap.blob(0);
        if (!ssid.empty()) {
            Hc22000Input input{
                metadata.at("bssid").get<std::string>(),
                metadata.at("deviceMac").get<std::string>(),
                std::move(ssid),
                state.contains("m1Pmkid") ? binary(state.at("m1Pmkid")) : Bytes(),
                std::nullopt,
            };
            if (state.contains("m2Frame") && state.contains("m2Mic")
                && (state.contains("m1Nonce") || state.contains("m3Nonce"))) {
                HandshakeValidation validation;
                validation.eapol_frame = binary(state.at("m2Frame"));
                validation.message_integrity_code = binary(state.at("m2Mic"));
                validation.supplicant_nonce = state.contains("m2Nonce") ? binary(state.at("m2Nonce")) : Bytes();
                validation.descriptor_version = uint8_t(state.value("m2Version", 0));
                const uint64_t m2_replay = state.value("m2Replay", uint64_t(0));
                if (state.contains("m1Nonce")) {
                    validation.authenticator_nonce = binary(state.at("m1Nonce"));
                    validation.message_pair = state.contains("m1Replay") && state.at("m1Replay").get<uint64_t>() == m2_replay
                        ? uint8_t(0x00) : uint8_t(0x80);
                } else {
                    validation.authenticator_nonce = binary(state.at("m3Nonce"));
                    validation.message_pair = state.contains("m3Replay") && state.at("m3Replay").get<uint64_t>() == m2_replay + 1
                        ? uint8_t(0x02) : uint8_t(0x82);
                }
                input.validation = std::move(validation);
            }
            if (auto value = generate_hc22000(input)) metadata["hc22000"] = *value;
            else metadata.erase("hc22000");
        } else metadata.erase("hc22000");
    } else metadata.erase("hc22000");
    metadata["canValidate"] = metadata.contains("hc22000");
    quality(metadata, state);
    Bytes value = Json::to_cbor(state);
    store_.sql("INSERT INTO handshakes VALUES(?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET metadata=excluded.metadata,state=excluded.state")
        .bind(1, id).bind(2, metadata.at("bssid").get<std::string>()).bind(3, metadata.at("deviceMac").get<std::string>()).bind(4, metadata.dump()).bind(5, View(value)).step();
    store_.sql("UPDATE handshake_activity SET deadline=? WHERE handshake=?").bind(1, metadata.at("startUnixMillis").get<int64_t>() + 10000).bind(2, id).step();
    attach(store_, id, packet);
    if (metadata.contains("hc22000") && id > store_.meta("hiddenThroughPacket")) {
        // The list only needs the display summary. Keep protocol state out of the communication index.
        Json item{{"bssid", metadata.at("bssid")}, {"deviceMac", metadata.at("deviceMac")},
            {"kind", "wpa_handshake"}, {"timestampUnixMillis", metadata.at("startUnixMillis")},
            {"sourceAddress", metadata.at("deviceMac")}, {"destinationAddress", metadata.at("bssid")},
            {"summary", "WPA/WPA2 握手"}, {"protocol", "WPA/WPA2握手"},
            {"complete", metadata.at("status") != "inProgress"}, {"handshake", metadata}};
        int64_t record = 0;
        { auto s = store_.sql("SELECT id FROM records WHERE kind='wpa_handshake' AND json_extract(metadata,'$.handshake.id')=?");
          s.bind(1, std::to_string(id)); if (s.step()) record = s.integer(0); }
        if (record) {
            if (packet) store_.sql("UPDATE records SET packet=? WHERE id=?").bind(1, packet).bind(2, record).step();
            store_.update_record(record, std::move(item));
        } else {
            int64_t origin = packet;
            if (!origin) {
                auto p = store_.sql("SELECT packet FROM handshake_packets WHERE handshake=? ORDER BY packet LIMIT 1");
                p.bind(1, id); if (p.step()) origin = p.integer(0);
            }
            if (origin) store_.record(origin, item, Priority::handshake);
        }
    }
    store_.changed("handshake", std::to_string(id));
    store_.changed("device", metadata.at("bssid").get<std::string>() + "/" + metadata.at("deviceMac").get<std::string>());
    store_.changed("accessPoint", metadata.at("bssid").get<std::string>());
}
void HandshakeDisplay::finish(int64_t id, Json metadata, Json state, const std::string &status, const std::string &reason, const std::string &step, bool timeout) {
    metadata["status"] = status; metadata["failureReason"] = reason.empty() ? Json(nullptr) : Json(reason);
    metadata["failedAtStep"] = step.empty() ? Json(nullptr) : Json(step); state["timedOut"] = timeout;
    save(id, std::move(metadata), state, 0);
    store_.sql("DELETE FROM handshake_activity WHERE handshake=?").bind(1, id).step();
}
void HandshakeDisplay::expire(int64_t timestamp) {
    for (;;) {
        int64_t id; Json metadata, state;
        { auto s = store_.sql("SELECT h.id,h.metadata,h.state FROM handshake_activity a JOIN handshakes h ON h.id=a.handshake WHERE a.deadline<=? ORDER BY a.deadline LIMIT 1");
          s.bind(1, timestamp); if (!s.step()) return;
          id = s.integer(0); metadata = Json::parse(s.text(1)); state = Json::from_cbor(s.blob(2)); }
        finish(id, metadata, state, "unknown", "", "", true);
    }
}
void HandshakeDisplay::context(const Frame &frame, int64_t id) {
    bool named = frame.ssid_element && !frame.ssid.empty() && std::any_of(frame.ssid.begin(), frame.ssid.end(), [](uint8_t value) { return value != 0; });
    bool security = frame.security_element;
    if (!named && !security) return;
    Json value{{"ssidContext", named}, {"securityContext", security}, {"securityProtocols", frame.security}};
    if (security) value["advertisedSecurity"] = selected_security(frame.elements);
    auto update = [&](const std::string &bssid) {
        Json current = store_.state("displayContext:" + bssid);
        Json previous_context = current;
        if (named) { current["ssidContext"] = true; current["ssid"] = utf8(View(frame.ssid)); }
        if (security) { current["securityContext"] = true; current["advertisedSecurity"] = value["advertisedSecurity"]; }
        if (!frame.security.empty()) current["securityProtocols"] = frame.security;
        store_.state("displayContext:" + bssid, current, id);
        if (current == previous_context) return;
        auto s = store_.sql("SELECT id,metadata,state FROM handshakes WHERE bssid=? ORDER BY id"); s.bind(1, bssid);
        while (s.step()) {
            int64_t handshake = s.integer(0);
            Json metadata = Json::parse(s.text(1)), state = Json::from_cbor(s.blob(2));
            Json previous = metadata;
            if (named) { metadata["ssid"] = utf8(View(frame.ssid)); add(metadata["capturedPacketTypes"], "SSID_CONTEXT"); }
            if (security) metadata["securityContext"] = value["advertisedSecurity"];
            if (!frame.security.empty()) metadata["securityProtocols"] = frame.security;
            if (metadata != previous) {
                save(handshake, std::move(metadata), state, 0);
                attach(store_, handshake, id);
            }
        }
    };
    if (!frame.bssid.empty()) update(frame.bssid);
    if (named) {
        auto s = store_.sql("SELECT bssid FROM aps WHERE ssid=? AND bssid!=? ORDER BY bssid"); s.bind(1, View(frame.ssid)).bind(2, frame.bssid);
        while (s.step()) update(s.text(0));
    }
}
void HandshakeDisplay::observe(const Packet &packet, const Frame &frame, int64_t packet_id) {
    if (frame.bssid.empty() || frame.device.empty()) return;
    bool management = frame.type == 0 && (frame.subtype == 0 || frame.subtype == 1 || frame.subtype == 2 || frame.subtype == 3 || frame.subtype == 10 || frame.subtype == 11 || frame.subtype == 12);
    bool disconnect = management && (frame.subtype == 10 || frame.subtype == 12);
    int64_t id = 0; Json metadata, state;
    { auto s = store_.sql("SELECT h.id,h.metadata,h.state FROM handshake_activity a JOIN handshakes h ON h.id=a.handshake WHERE h.bssid=? AND h.mac=? LIMIT 1");
      s.bind(1, frame.bssid).bind(2, frame.device); if (s.step()) { id = s.integer(0); metadata = Json::parse(s.text(1)); state = Json::from_cbor(s.blob(2)); } }
    if (!management && !frame.eapol) {
        if (id && frame.type == 2 && frame.encrypted && frame.a2 == frame.device && state.contains("m3Replay")) {
            metadata["lastUnixMillis"] = std::max(metadata["lastUnixMillis"].get<int64_t>(), int64_t(packet.timestamp_ns / 1000000));
            finish(id, metadata, state, "success");
        }
        return;
    }
    int64_t now = int64_t(packet.timestamp_ns / 1000000);
    int64_t connection = store_.state("knownSession:" + frame.bssid + "/" + frame.device).value("context", int64_t(0));
    bool starts_auth = management && frame.subtype == 11 && frame.a2 == frame.device && (frame.body.size < 4 || le16(frame.body, 2) == 1);
    bool starts_association = management && (frame.subtype == 0 || frame.subtype == 2) && frame.a2 == frame.device;
    bool eapol_started = id && std::any_of(metadata["capturedSteps"].begin(), metadata["capturedSteps"].end(), [](const Json &value) { return value.get<std::string>().find("eapol") == 0; });
    if (id && ((starts_auth && state.value("lastStep", "") != "authentication") || (starts_association && eapol_started) ||
        (frame.eapol && frame.eapol->message == 1 && connection != state.value("connection", connection) && metadata.value("m2AttemptCount", 0) > 0))) {
        finish(id, metadata, state, "failed", "replacedByNewAttempt", state.value("lastStep", "")); id = 0;
    }
    if (!id) {
        if (disconnect) return;
        id = packet_id;
        metadata = Json{{"id", std::to_string(id)}, {"bssid", frame.bssid}, {"deviceMac", frame.device}, {"startUnixMillis", now}, {"lastUnixMillis", now},
            {"status", "inProgress"}, {"capturedSteps", Json::array()}, {"capturedPacketTypes", Json::array()}, {"failedAtStep", nullptr}, {"failureReason", nullptr}, {"m2AttemptCount", 0}, {"ssid", nullptr}};
        state = Json{{"lastStep", ""}, {"connection", connection}, {"timedOut", false}};
        Json context = store_.state("displayContext:" + frame.bssid);
        if (context.value("ssidContext", false)) add(metadata["capturedPacketTypes"], "SSID_CONTEXT");
        if (context.contains("advertisedSecurity")) metadata["securityContext"] = context["advertisedSecurity"];
        metadata["securityProtocols"] = context.value("securityProtocols", Json::array());
        auto ap = store_.sql("SELECT ssid FROM aps WHERE bssid=?"); ap.bind(1, frame.bssid); if (ap.step()) { Bytes ssid = ap.blob(0); if (!ssid.empty()) metadata["ssid"] = utf8(View(ssid)); }
        save(id, metadata, state, packet_id);
        auto context_packet = store_.sql("SELECT packet FROM state WHERE key=?");
        context_packet.bind(1, "displayContext:" + frame.bssid);
        if (context_packet.step()) attach(store_, id, context_packet.integer(0));
        store_.sql("INSERT INTO handshake_activity VALUES(?,?)").bind(1, id).bind(2, now + 10000).step();
    }
    metadata["lastUnixMillis"] = std::max(metadata["lastUnixMillis"].get<int64_t>(), now);
    std::string step;
    if (frame.eapol) {
        step = "eapol" + std::to_string(frame.eapol->message);
        add(metadata["capturedPacketTypes"], "EAPOL" + std::to_string(frame.eapol->message));
        if (frame.eapol->message == 1) {
            state["m1Nonce"] = Json::binary(frame.eapol->nonce);
            state["m1Replay"] = frame.eapol->replay;
            if (!frame.eapol->pmkid.empty()) state["m1Pmkid"] = Json::binary(frame.eapol->pmkid);
        }
        if (frame.eapol->message == 2) {
            metadata["m2AttemptCount"] = metadata.value("m2AttemptCount", 0) + 1;
            state["m2Frame"] = Json::binary(frame.eapol->frame);
            state["m2Mic"] = Json::binary(frame.eapol->mic);
            state["m2Nonce"] = Json::binary(frame.eapol->nonce);
            state["m2Replay"] = frame.eapol->replay;
            state["m2Version"] = frame.eapol->version;
        }
        if (frame.eapol->message == 3) {
            state["m3Nonce"] = Json::binary(frame.eapol->nonce);
            state["m3Replay"] = frame.eapol->replay;
        }
        state["connection"] = connection;
    } else {
        const char *type = frame.subtype == 0 ? "ASSOCIATION_REQUEST" : frame.subtype == 1 ? "ASSOCIATION_RESPONSE" : frame.subtype == 2 ? "REASSOCIATION_REQUEST" :
            frame.subtype == 3 ? "REASSOCIATION_RESPONSE" : frame.subtype == 10 ? "DISASSOCIATION" : frame.subtype == 12 ? "DEAUTHENTICATION" : frame.a2 == frame.device ? "AUTHENTICATION_REQUEST" : "AUTHENTICATION_RESPONSE";
        add(metadata["capturedPacketTypes"], type);
        step = frame.subtype == 11 ? "authentication" : disconnect ? "disconnection" : "association";
    }
    std::string previous_step = state.value("lastStep", ""); state["lastStep"] = step;
    add(metadata["capturedSteps"], step);
    static const std::vector<std::string> order{"authentication", "association", "eapol1", "eapol2", "eapol3", "eapol4", "disconnection"};
    std::sort(metadata["capturedSteps"].begin(), metadata["capturedSteps"].end(), [](const Json &a, const Json &b) { return std::find(order.begin(), order.end(), a.get<std::string>()) < std::find(order.begin(), order.end(), b.get<std::string>()); });
    std::sort(metadata["capturedPacketTypes"].begin(), metadata["capturedPacketTypes"].end());
    save(id, metadata, state, disconnect && eapol_started ? 0 : packet_id);
    if (disconnect) {
        int attempts = metadata.value("m2AttemptCount", 0);
        finish(id, metadata, state, "failed", attempts > 1 ? "m2RetryLimitExceeded" : attempts == 1 ? "disconnectedAfterM2" : "disconnectedDuringHandshake", attempts ? "eapol2" : previous_step);
    } else if (management && ((frame.subtype == 11 && frame.body.size >= 6 && le16(frame.body, 4)) || ((frame.subtype == 1 || frame.subtype == 3) && frame.body.size >= 4 && le16(frame.body, 2)))) {
        finish(id, metadata, state, "failed", "routerRejectedConnection", step);
    } else if (frame.eapol && frame.eapol->message == 4 && (!state.contains("m3Replay") || state["m3Replay"] == frame.eapol->replay)) finish(id, metadata, state, "success");
}
}
