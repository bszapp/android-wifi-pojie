#include "known_keys.h"
#include "known_wpa.h"
#include "wifi_payload.h"

#include <tins/dot11/dot11_data.h>
#include <tins/eapol.h>
#include <tins/exceptions.h>
#include <tins/rawpdu.h>
#include <tins/snap.h>
#include <openssl/evp.h>
#include <algorithm>
#include <memory>

namespace pcap {
namespace {
std::string context_key(const std::string &bssid, const std::string &device) { return "knownSession:" + bssid + "/" + device; }
Bytes binary(const Json &value) { return value.is_binary() ? Bytes(value.get_binary().begin(), value.get_binary().end()) : Bytes(); }
}
void KnownKeys::reset_cache() { cache_.clear(); }
void KnownKeys::request_credential(View ssid) {
    if (!ssid.size) return;
    store_.sql("INSERT OR IGNORE INTO credential_requests(ssid,epoch) VALUES(?,?)").bind(1, ssid).bind(2, store_.meta("credentialEpoch")).step();
}
void KnownKeys::status(const std::string &bssid, const std::string &mac, const std::string &value, const std::string &protocol, int64_t context) {
    Json metadata;
    { auto s = store_.sql("SELECT metadata FROM devices WHERE bssid=? AND mac=?"); s.bind(1, bssid).bind(2, mac); if (!s.step()) return; metadata = Json::parse(s.text(0)); }
    int64_t active = metadata.value("activeContext", int64_t(0));
    bool decisive = value == "ready" || value == "secure" || value == "plaintext";
    if (context && (context < active || (context > active && metadata.value("decryptionStatus", "") == "ready" && !decisive))) return;
    int64_t latest = store_.state(context_key(bssid, mac)).value("context", int64_t(0));
    if (context && context < latest && !decisive) return;
    bool changed = metadata.value("decryptionStatus", "") != value || (!protocol.empty() && metadata.value("protocol", "") != protocol) || (decisive && active != context) || (context && !metadata.value("keyStatusEvaluated", false));
    if (!changed) return;
    metadata["decryptionStatus"] = value;
    if (context) metadata["keyStatusEvaluated"] = true;
    if (!protocol.empty()) metadata["protocol"] = protocol;
    if (decisive) metadata["activeContext"] = context;
    if (context) {
        auto session = store_.sql("SELECT state FROM known_contexts WHERE id=?"); session.bind(1, context);
        if (session.step()) metadata["security"] = Json::from_cbor(session.blob(0)).value("security", Json::object());
    }
    store_.sql("UPDATE devices SET metadata=? WHERE bssid=? AND mac=?").bind(1, metadata.dump()).bind(2, bssid).bind(3, mac).step();
    store_.changed("device", bssid + "/" + mac);
}
std::optional<KnownKeys::Keys> KnownKeys::prepare(const std::string &bssid, const std::string &mac, int64_t context) {
    Json session;
    { auto s = store_.sql("SELECT state FROM known_contexts WHERE id=? AND bssid=? AND mac=?"); s.bind(1, context).bind(2, bssid).bind(3, mac); if (!s.step()) return std::nullopt; session = Json::from_cbor(s.blob(0)); }
    Json security = session.value("security", Json::object());
    std::string protocol = security.value("protocol", "unknown"), cipher = security.value("cipher", "");
    if (protocol == "sae" || protocol == "owe") { status(bssid, mac, "secure", protocol, context); return std::nullopt; }
    if (protocol == "open") { status(bssid, mac, "plaintext", protocol, context); return std::nullopt; }
    if (protocol == "other") { status(bssid, mac, "unsupported", protocol, context); return std::nullopt; }
    if (protocol == "wpa2PskSha256" && cipher == "tkip") { status(bssid, mac, "unsupported", protocol, context); return std::nullopt; }
    Bytes ssid;
    { auto s = store_.sql("SELECT ssid FROM aps WHERE bssid=?"); s.bind(1, bssid); if (s.step()) ssid = s.blob(0); }
    if (ssid.empty()) { status(bssid, mac, "incompleteHandshake", protocol, context); return std::nullopt; }
    Json credential = store_.state("credential:" + hex(View(ssid)));
    if (credential.empty() || credential.value("error", false)) {
        if (credential.empty()) request_credential(View(ssid));
        status(bssid, mac, "loading", protocol, context); return std::nullopt;
    }
    if (credential.value("password", "").empty()) { status(bssid, mac, "noPassword", protocol, context); return std::nullopt; }
    auto found = session.find("messages");
    if (found == session.end() || !found->is_object() || found->size() < 4) { status(bssid, mac, "incompleteHandshake", protocol, context); return std::nullopt; }
    for (int i = 1; i <= 4; ++i) {
        std::string name = std::to_string(i);
        if (!found->contains(name)) { status(bssid, mac, "incompleteHandshake", protocol, context); return std::nullopt; }
        Bytes value = binary(found->at(name));
        auto parsed = parse_eapol(View(value));
        if (!parsed || parsed->message != i) { status(bssid, mac, "incompleteHandshake", protocol, context); return std::nullopt; }
    }
    try {
        Tins::Crypto::WPA2::SessionKeys::pmk_type pmk;
        if (credential.value("rawPsk", false)) pmk = unhex(credential.at("password").get<std::string>());
        else pmk = Tins::Crypto::WPA2::SupplicantData(credential.at("password").get<std::string>(), View(ssid).string()).pmk();
        Bytes m2 = binary(found->at("2")), m3 = binary(found->at("3")), m4 = binary(found->at("4"));
        Bytes ptk = known_ptk(View(pmk), bssid, mac, View(m3).sub(17, 32), View(m2).sub(17, 32), protocol == "wpa2PskSha256");
        bool authenticated = authenticate_eapol(View(m2), View(ptk));
        if (!authenticated && protocol == "unknown" && (be16(View(m2), 5) & 7) == 3) {
            ptk = known_ptk(View(pmk), bssid, mac, View(m3).sub(17, 32), View(m2).sub(17, 32), true);
            authenticated = authenticate_eapol(View(m2), View(ptk));
            if (authenticated) protocol = "wpa2PskSha256";
        }
        if (!authenticated) { status(bssid, mac, protocol == "unknown" ? "protocolUnknown" : "passwordMismatch", protocol, context); return std::nullopt; }
        if (!authenticate_eapol(View(m3), View(ptk)) || !authenticate_eapol(View(m4), View(ptk))) { status(bssid, mac, "incompleteHandshake", protocol, context); return std::nullopt; }
        if (protocol == "unknown") protocol = (be16(View(m2), 5) & 7) == 1 && m2[4] == 254 ? "wpaPsk" : "wpa2Psk";
        if (cipher == "gcmp256" || cipher == "ccmp256" || (protocol == "wpa2PskSha256" && cipher == "tkip")) {
            status(bssid, mac, "unsupported", protocol, context); return std::nullopt;
        }
        int algorithm = cipher == "gcmp" ? 2 : cipher == "ccmp" ? 1 : cipher == "tkip" || (be16(View(m2), 5) & 7) == 1 ? 0 : 3;
        Keys keys(ptk, algorithm != 0);
        store_.sql("INSERT INTO known_keys VALUES(?,?,?,?,?,?) ON CONFLICT(bssid,mac,context) DO UPDATE SET revision=excluded.revision,ccmp=excluded.ccmp,ptk=excluded.ptk")
            .bind(1, bssid).bind(2, mac).bind(3, context).bind(4, store_.meta("credentialRevision")).bind(5, algorithm).bind(6, View(keys.get_ptk())).step();
        cache_.erase(bssid + "/" + mac);
        status(bssid, mac, "ready", protocol, context);
        store_.sql("UPDATE group_frames SET pending=1 WHERE bssid=? AND mac=?").bind(1, bssid).bind(2, mac).step();
        Json group_security = security; group_security["context"] = context;
        int64_t group_packet = session.value("messagePackets", Json::object()).value("3", session.value("packet", int64_t(0)));
        group_key(bssid, mac, View(m3), group_packet, group_security, keys);
        return keys;
    } catch (const Tins::exception_base &) { status(bssid, mac, protocol == "unknown" ? "protocolUnknown" : "passwordMismatch", protocol, context); return std::nullopt; }
}
void KnownKeys::group_key(const std::string &bssid, const std::string &mac, View eapol, int64_t packet, const Json &security, const Keys &keys) {
    (void)mac;
    auto clear = known_group_data(eapol, View(keys.get_ptk()));
    if (!clear) return;
    std::string cipher = security.value("groupCipher", "");
    if (cipher.empty()) cipher = security.value("cipher", "");
    if (cipher.empty()) cipher = keys.uses_ccmp() ? "ccmp" : "tkip";
    int64_t context_id = security.at("context").get<int64_t>();
    {
        auto source = store_.sql("SELECT COALESCE((SELECT id FROM packets WHERE id=?),(SELECT packet FROM known_contexts WHERE id=?))");
        source.bind(1, packet).bind(2, context_id);
        if (!source.step() || source.is_null(0)) return;
        packet = source.integer(0);
    }
    auto save = [&](unsigned index, View key) {
        if ((cipher == "ccmp" || cipher == "gcmp") && key.size != 16) return;
        if (cipher == "tkip" && key.size != 32) return;
        if (cipher != "ccmp" && cipher != "gcmp" && cipher != "tkip") return;
        store_.sql("INSERT OR REPLACE INTO group_keys VALUES(?,?,?,?,?,?)").bind(1, bssid).bind(2, index).bind(3, packet)
            .bind(4, context_id).bind(5, cipher).bind(6, key).step();
    };
    unsigned flags = be16(eapol, 5);
    if (eapol[4] == 254 && !(flags & 8)) {
        size_t length = be16(eapol, 7);
        if ((length == 16 || length == 32) && clear->size() >= length) save((flags >> 4) & 3, View(*clear).sub(0, length));
        return;
    }
    View elements(*clear);
    while (elements.size >= 2) {
        size_t count = elements[1];
        if (count > elements.size - 2) break;
        View data = elements.sub(2, count);
        if (elements[0] == 221 && data.size >= 22 && hex(data.sub(0, 4)) == "000fac01") save(data[4] & 3, data.sub(6));
        elements = elements.sub(2 + count);
    }
}
bool KnownKeys::observe(const Frame &frame, int64_t packet) {
    if (frame.bssid.empty() || frame.device.empty()) return false;
    bool association = frame.type == 0 && (frame.subtype == 0 || frame.subtype == 2);
    if (frame.subtype_id == "data.eapol" && !frame.eapol && frame.a2 == frame.bssid && frame.body.size >= 107) {
        View group = frame.body.sub(8); size_t size = 4u + be16(group, 2);
        unsigned flags = be16(group, 5);
        if (group[1] == 3 && size >= 99 && size <= group.size && !(flags & 8) && (flags & 128) && (flags & 256)) {
            store_.sql("INSERT INTO group_frames(packet,bssid,mac,frame) VALUES(?,?,?,?)").bind(1, packet).bind(2, frame.bssid).bind(3, frame.device).bind(4, group.sub(0, size)).step();
            return true;
        }
    }
    bool restart_request = frame.type == 0 && (association || frame.subtype == 11) && frame.a2 == frame.device;
    std::string key = context_key(frame.bssid, frame.device);
    if (!restart_request && !frame.eapol) {
        Json metadata;
        { auto s = store_.sql("SELECT metadata FROM devices WHERE bssid=? AND mac=?"); s.bind(1, frame.bssid).bind(2, frame.device); if (!s.step()) return false; metadata = Json::parse(s.text(0)); }
        std::string state = metadata.value("decryptionStatus", "protocolUnknown");
        if (state == "ready" || state == "secure" || state == "plaintext") return false;
        Bytes ssid;
        { auto s = store_.sql("SELECT ssid FROM aps WHERE bssid=?"); s.bind(1, frame.bssid); if (s.step()) ssid = s.blob(0); }
        if (!ssid.empty() && store_.state("credential:" + hex(View(ssid))).empty()) request_credential(View(ssid));
        return false;
    }
    int64_t context = store_.state(key).value("context", int64_t(0));
    Json session;
    { auto s = store_.sql("SELECT state FROM known_contexts WHERE id=?"); s.bind(1, context); if (s.step()) session = Json::from_cbor(s.blob(0)); }
    if (restart_request || session.empty()) {
        context = packet;
        session = Json{{"messages", Json::object()}, {"security", Json{{"protocol", "unknown"}}}};
        if (association) {
            Json security = selected_security(frame.elements);
            if (!security.empty()) { security["protocol"] = "unknown"; session["security"] = security; }
            else if (frame.capability && !(*frame.capability & 16) && frame.elements_complete && frame.ssid_element && !frame.security_element) session["security"]["protocol"] = "open";
        }
    }
    Json &messages = session["messages"];
    bool changed = restart_request;
    if (frame.eapol) {
        const Eapol &e = *frame.eapol;
        bool restart = false;
        if (e.message == 1 && messages.contains("1")) {
            Bytes previous = binary(messages["1"]);
            restart = previous.size() < 49 || !std::equal(e.nonce.begin(), e.nonce.end(), previous.begin() + 17);
        }
        if (restart) { context = packet; messages = Json::object(); session["messagePackets"] = Json::object(); session["security"] = Json{{"protocol", "unknown"}}; }
        const std::string message = std::to_string(e.message);
        changed = !messages.contains(message) || binary(messages.at(message)) != e.frame;
        messages[message] = Json::binary(e.frame);
        session["messagePackets"][message] = packet;
        session["replay"] = e.replay;
        if (e.message == 2 && e.frame.size() >= 99 && be16(View(e.frame), 97) <= e.frame.size() - 99) {
            Json security = selected_security(View(e.frame).sub(99, be16(View(e.frame), 97)));
            if (!security.empty()) session["security"] = security;
        }
    }
    session["packet"] = packet;
    Bytes state = Json::to_cbor(session);
    store_.sql("INSERT INTO known_contexts VALUES(?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET packet=excluded.packet,state=excluded.state")
        .bind(1, context).bind(2, frame.bssid).bind(3, frame.device).bind(4, packet).bind(5, View(state)).step();
    store_.state(key, Json{{"context", context}}, packet);
    if (changed) cache_.erase(frame.bssid + "/" + frame.device);
    std::string protocol = session.value("security", Json::object()).value("protocol", "unknown");
    if (protocol == "sae" || protocol == "owe" || protocol == "open" || protocol == "other") {
        status(frame.bssid, frame.device, protocol == "open" ? "plaintext" : protocol == "other" ? "unsupported" : "secure", protocol, context);
        return false;
    }
    if (messages.size() != 4) { (void)prepare(frame.bssid, frame.device, context); return false; }
    if (changed) store_.sql("INSERT OR IGNORE INTO key_jobs VALUES(?)").bind(1, context).step();
    return changed;
}
std::optional<Bytes> KnownKeys::cleartext(const Frame &frame, int64_t packet) {
    if (!frame.encrypted || frame.bssid.empty()) return std::nullopt;
    if (frame.device.empty()) {
        if (frame.ds != 2 || frame.body.size < 8) return std::nullopt;
        unsigned index = frame.body[3] >> 6;
        auto s = store_.sql("SELECT cipher,key FROM group_keys WHERE bssid=? AND key_index=? AND packet<=? ORDER BY packet DESC LIMIT 2");
        s.bind(1, frame.bssid).bind(2, index).bind(3, packet);
        while (s.step()) {
            Bytes key = s.blob(1); std::string cipher = s.text(0);
            auto clear = cipher == "gcmp" ? gcmp_payload(frame, View(key)) : cipher == "ccmp" ? ccmp_payload(frame, View(key)) :
                cipher == "tkip" && key.size() == 32 ? tkip_payload(frame, View(key).sub(0, 16), View(key).sub(16, 8)) : std::nullopt;
            if (clear) return clear;
        }
        return std::nullopt;
    }
    std::string id = frame.bssid + "/" + frame.device;
    auto found = cache_.find(id);
    int64_t revision = store_.meta("credentialRevision");
    if (found == cache_.end() || found->second.revision != revision || packet < found->second.begin || packet >= found->second.end) {
        Cached value; value.revision = revision;
        int64_t context = 0;
        { auto s = store_.sql("SELECT context,ccmp,ptk FROM known_keys WHERE bssid=? AND mac=? AND context<=? ORDER BY context DESC LIMIT 1"); s.bind(1, frame.bssid).bind(2, frame.device).bind(3, packet);
          if (s.step()) { context = s.integer(0); Bytes ptk = s.blob(2); value.cipher = int(s.integer(1)); value.keys = Keys(ptk, value.cipher != 0); value.begin = context; } }
        if (!value.keys) {
            auto s = store_.sql("SELECT context,ccmp,ptk FROM known_keys WHERE bssid=? AND mac=? ORDER BY context LIMIT 1"); s.bind(1, frame.bssid).bind(2, frame.device);
            if (s.step()) { context = s.integer(0); Bytes ptk = s.blob(2); value.cipher = int(s.integer(1)); value.keys = Keys(ptk, value.cipher != 0); }
        }
        if (context) {
            auto s = store_.sql("SELECT min(context) FROM known_keys WHERE bssid=? AND mac=? AND context>?"); s.bind(1, frame.bssid).bind(2, frame.device).bind(3, context);
            if (s.step() && !s.is_null(0)) value.end = s.integer(0);
            auto previous = store_.sql("SELECT ccmp,ptk FROM known_keys WHERE bssid=? AND mac=? AND context<? ORDER BY context DESC LIMIT 1"); previous.bind(1, frame.bssid).bind(2, frame.device).bind(3, context);
            if (previous.step()) { Bytes ptk = previous.blob(1); value.previous_cipher = int(previous.integer(0)); value.previous = Keys(ptk, value.previous_cipher != 0); }
        }
        if (cache_.size() >= 64) {
            auto oldest = std::min_element(cache_.begin(), cache_.end(), [](const auto &a, const auto &b) { return a.second.touched < b.second.touched; });
            cache_.erase(oldest);
        }
        found = cache_.insert_or_assign(id, std::move(value)).first;
    }
    found->second.touched = ++clock_;
    if (!found->second.keys) return std::nullopt;
    auto decrypt = [&](const Keys &keys, int cipher) -> std::optional<Bytes> {
        if (cipher == 1) return ccmp_payload(frame, View(keys.get_ptk()).sub(32, 16));
        if (cipher == 2) return gcmp_payload(frame, View(keys.get_ptk()).sub(32, 16));
        if (cipher == 3) {
            auto clear = ccmp_payload(frame, View(keys.get_ptk()).sub(32, 16));
            return clear ? clear : gcmp_payload(frame, View(keys.get_ptk()).sub(32, 16));
        }
        return tkip_payload(frame, View(keys.get_ptk()).sub(32, 16), View(keys.get_ptk()).sub(frame.direction == 2 ? 48 : 56, 8));
    };
    auto clear = decrypt(*found->second.keys, found->second.cipher);
    if (!clear && found->second.previous) clear = decrypt(*found->second.previous, found->second.previous_cipher);
    return clear;
}
void KnownKeys::credential_changed(View ssid) {
    reset_cache();
    std::string after;
    for (;;) {
        std::string bssid;
        { auto s = store_.sql("SELECT bssid FROM aps WHERE ssid=? AND bssid>? ORDER BY bssid LIMIT 1"); s.bind(1, ssid).bind(2, after); if (!s.step()) break; bssid = s.text(0); }
        after = bssid;
        store_.sql("UPDATE devices SET metadata=json_set(metadata,'$.activeContext',0,'$.keyStatusEvaluated',json('false'),'$.decryptionStatus','protocolUnknown') WHERE bssid=? AND json_extract(metadata,'$.decryptionStatus') NOT IN('secure','plaintext')").bind(1, bssid).step();
        store_.sql("DELETE FROM known_keys WHERE bssid=?").bind(1, bssid).step();
        store_.sql("DELETE FROM group_keys WHERE bssid=?").bind(1, bssid).step();
        store_.sql("UPDATE group_frames SET pending=1 WHERE bssid=?").bind(1, bssid).step();
        store_.sql("DELETE FROM state WHERE key IN(?,?,?,?)").bind(1, "groupKey:" + bssid + "/0").bind(2, "groupKey:" + bssid + "/1")
            .bind(3, "groupKey:" + bssid + "/2").bind(4, "groupKey:" + bssid + "/3").step();
        (void)ssid_changed(bssid);
    }
}
bool KnownKeys::ssid_changed(const std::string &bssid) {
    store_.sql("INSERT OR IGNORE INTO key_jobs SELECT id FROM known_contexts WHERE bssid=?").bind(1, bssid).step();
    return store_.changed_rows() != 0;
}
bool KnownKeys::pending() { return store_.scalar("SELECT EXISTS(SELECT 1 FROM key_jobs) OR EXISTS(SELECT 1 FROM group_frames WHERE pending=1)") != 0; }
bool KnownKeys::prepare_group() {
    int64_t packet; std::string bssid, mac; Bytes frame;
    { auto s = store_.sql("SELECT packet,bssid,mac,frame FROM group_frames WHERE pending=1 ORDER BY packet LIMIT 1");
      if (!s.step()) return false;
      packet = s.integer(0); bssid = s.text(1); mac = s.text(2); frame = s.blob(3); }
    auto contexts = store_.sql("SELECT k.context,k.ccmp,k.ptk,c.state FROM known_keys k JOIN known_contexts c ON c.id=k.context WHERE k.bssid=? AND k.mac=? AND k.context<=? ORDER BY k.context DESC LIMIT 2");
    contexts.bind(1, bssid).bind(2, mac).bind(3, packet);
    while (contexts.step()) {
        Bytes ptk = contexts.blob(2);
        if (!authenticate_eapol(View(frame), View(ptk))) continue;
        Json security = Json::from_cbor(contexts.blob(3)).value("security", Json::object()); security["context"] = contexts.integer(0);
        group_key(bssid, mac, View(frame), packet, security, Keys(ptk, contexts.integer(1) != 0));
        break;
    }
    store_.sql("UPDATE group_frames SET pending=0 WHERE packet=?").bind(1, packet).step();
    return true;
}
bool KnownKeys::prepare_pending() {
    int64_t context; std::string bssid, mac;
    { auto s = store_.sql("SELECT c.id,c.bssid,c.mac FROM key_jobs j JOIN known_contexts c ON c.id=j.context ORDER BY j.context LIMIT 1");
      if (!s.step()) return prepare_group();
      context = s.integer(0); bssid = s.text(1); mac = s.text(2); }
    (void)prepare(bssid, mac, context);
    store_.sql("DELETE FROM key_jobs WHERE context=?").bind(1, context).step();
    store_.add_meta("revision", 1);
    return true;
}
}
