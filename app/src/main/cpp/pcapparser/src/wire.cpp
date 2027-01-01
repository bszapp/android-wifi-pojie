#include "wire.h"

#include <tins/radiotap.h>
#include <tins/exceptions.h>
#include <tins/utils/radiotap_parser.h>
#include <algorithm>

namespace pcap {
namespace {
std::string identity_text(View bytes) {
    std::string text = utf8(bytes);
    const std::string padding("\0 \t\r\n", 5);
    size_t begin = text.find_first_not_of(padding), end = text.find_last_not_of(padding);
    return begin == std::string::npos ? std::string() : text.substr(begin, end - begin + 1);
}
void passive_identity(Frame &frame, View attributes) {
    std::string device, model, number, manufacturer;
    while (attributes.size >= 4) {
        unsigned type = be16(attributes), size = be16(attributes, 2);
        if (size > attributes.size - 4) break;
        View value = attributes.sub(4, size);
        if (type == 0x1011) device = identity_text(value);
        else if (type == 0x1021) manufacturer = identity_text(value);
        else if (type == 0x1023) model = identity_text(value);
        else if (type == 0x1024) number = identity_text(value);
        attributes = attributes.sub(4 + size);
    }
    if (!device.empty()) { frame.identity = device; frame.identity_priority = 40; }
    else if (!model.empty() && frame.identity_priority < 40) {
        frame.identity.clear();
        for (const auto &part : {manufacturer, model, number}) if (!part.empty()) {
            if (!frame.identity.empty()) frame.identity.push_back(' ');
            frame.identity += part;
        }
        frame.identity_priority = 30;
    }
}
bool advertises_psk(View data, bool wpa) {
    if (data.size < 8) return false;
    size_t offset = 8 + 4 * size_t(le16(data, 6));
    if (offset + 2 > data.size) return false;
    unsigned count = le16(data, offset); offset += 2;
    for (unsigned index = 0; index < count && offset + 4 <= data.size; ++index, offset += 4)
        if (hex(data.sub(offset, 3)) == (wpa ? "0050f2" : "000fac") && data[offset + 3] == 2) return true;
    return false;
}
Bytes rsn_pmkid(View data) {
    if (data.size < 22) return {};
    size_t offset = 8 + 4 * size_t(le16(data, 6));
    if (offset + 2 > data.size) return {};
    offset += 2 + 4 * size_t(le16(data, offset));
    if (offset + 4 > data.size) return {};
    offset += 2;
    unsigned count = le16(data, offset); offset += 2;
    for (unsigned index = 0; index < count && offset + 16 <= data.size; ++index, offset += 16) {
        View pmkid = data.sub(offset, 16);
        if (std::any_of(pmkid.data, pmkid.data + 16, [](uint8_t value) { return value != 0; })) return pmkid.copy();
    }
    return {};
}
Bytes eapol_pmkid(View data, uint16_t flags) {
    if (data.size < 99 || data[4] != 2 || (flags & 0x400)) return {};
    View key_data = data.sub(99, be16(data, 97));
    while (key_data.size >= 2) {
        size_t length = key_data[1];
        if (length > key_data.size - 2) break;
        if (key_data[0] == 48) return rsn_pmkid(key_data.sub(2, length));
        key_data = key_data.sub(2 + length);
    }
    return {};
}
}
Json selected_security(View values) {
    while (values.size >= 2) {
        unsigned id = values[0], n = values[1];
        if (n > values.size - 2) return Json::object();
        View data = values.sub(2, n); values = values.sub(2 + n);
        bool wpa = id == 221 && data.size >= 4 && hex(data.sub(0, 4)) == "0050f201";
        if (id != 48 && !wpa) continue;
        if (wpa) data = data.sub(4);
        if (data.size < 8) continue;
        unsigned pairs = le16(data, 6);
        size_t offset = 8 + 4 * pairs;
        if (offset + 2 > data.size) continue;
        unsigned akms = le16(data, offset); offset += 2;
        if (pairs != 1 || akms != 1 || offset + 4 > data.size) return Json{{"protocol", "unknown"}};
        std::string oui = wpa ? "0050f2" : "000fac";
        auto cipher = [&oui](View suite) {
            if (hex(suite.sub(0, 3)) != oui) return "";
            switch (suite[3]) { case 2: return "tkip"; case 4: return "ccmp"; case 8: return "gcmp"; case 9: return "gcmp256"; case 10: return "ccmp256"; default: return ""; }
        };
        std::string protocol = "other";
        uint8_t akm = hex(data.sub(offset, 3)) == oui ? data[offset + 3] : 0;
        if (akm == 2) protocol = wpa ? "wpaPsk" : "wpa2Psk";
        else if (!wpa && akm == 6) protocol = "wpa2PskSha256";
        else if (!wpa && (akm == 8 || akm == 9 || akm == 24 || akm == 25)) protocol = "sae";
        else if (!wpa && akm == 18) protocol = "owe";
        return Json{{"protocol", protocol}, {"cipher", cipher(data.sub(8, 4))}, {"groupCipher", cipher(data.sub(2, 4))}};
    }
    return Json::object();
}
std::optional<Eapol> parse_eapol(View data) {
    if (data.size < 99 || data[1] != 3) return std::nullopt;
    size_t size = 4 + be16(data, 2);
    if (size < 99 || size > data.size) return std::nullopt;
    if (be16(data, 97) > size - 99) return std::nullopt;
    uint16_t flags = be16(data, 5);
    if (!(flags & 8)) return std::nullopt;
    Eapol e;
    bool ack = flags & 128, mic = flags & 256, secure = flags & 512, install = flags & 64;
    e.message = ack && !mic ? 1 : mic && !ack && !secure && !install ? 2 : ack && mic ? 3 : mic && !ack && secure ? 4 : 0;
    if (!e.message) return std::nullopt;
    e.version = flags & 7; e.replay = be64(data, 9); e.nonce = data.sub(17, 32).copy();
    e.mic = data.sub(81, 16).copy(); e.frame = data.sub(0, size).copy();
    if (e.message == 1 && e.version >= 2) e.pmkid = eapol_pmkid(data, flags);
    return e;
}
Frame parse_frame(const Packet &packet) {
    Frame f;
    View data(packet.bytes);
    bool fcs = false, padded = false;
    if (packet.link_type == 127) {
        if (data.size < 8 || data[0] != 0) return f;
        size_t length = le16(data, 2);
        if (length < 8 || length > data.size) return f;
        Bytes options = data.sub(4, length - 4).copy();
        try {
            Tins::Utils::RadioTapParser parser(options);
            do {
                if (!parser.has_fields()) break;
                auto option = parser.current_option();
                if (parser.current_namespace() != Tins::Utils::RadioTapParser::RADIOTAP_NS) continue;
                if (parser.current_field() == Tins::RadioTap::DBM_SIGNAL && option.data_size()) f.signal = int(int8_t(option.data_ptr()[0]));
                if (parser.current_field() == Tins::RadioTap::FLAGS && option.data_size()) { fcs = option.data_ptr()[0] & 16; padded = option.data_ptr()[0] & 32; }
            } while (parser.advance_field());
        } catch (const Tins::malformed_packet &) { }
        data = data.sub(length);
    } else if (packet.link_type != 105) return f;
    f.frame_length = data.size;
    if (fcs && data.size >= 4) data = data.sub(0, data.size - 4);
    if (data.size < 10) return f;
    f.flags = le16(data); f.type = (f.flags >> 2) & 3; f.subtype = (f.flags >> 4) & 15;
    f.encrypted = f.flags & 0x4000; f.ds = (f.flags >> 8) & 3;
    size_t header = f.type == 1 ? (f.subtype == 12 || f.subtype == 13 ? 10 : 16) : 24;
    if (data.size < header) { f.type = -1; return f; }
    f.dot = data; f.a1 = mac(data.sub(4, 6));
    if (header >= 16) f.a2 = mac(data.sub(10, 6));
    if (header >= 24) f.a3 = mac(data.sub(16, 6));
    f.subtype_id = std::string(f.type == 0 ? "management." : f.type == 1 ? "control." : f.type == 2 ? "data." : "other.") + std::to_string(f.subtype);
    if (f.type == 2) {
        if (f.ds == 3) header += 6;
        if (f.subtype & 8) {
            if (data.size < header + 2) { f.type = -1; return f; }
            f.priority = data[header] & 15; f.amsdu = data[header] & 128; header += 2;
            if (f.flags & 0x8000) header += 4;
        }
        if (f.ds == 1) { f.bssid = f.a1; f.device = f.a2; f.direction = 1; }
        if (f.ds == 2) { f.bssid = f.a2; f.device = f.a1; f.direction = 2; }
        if (f.ds == 0) f.bssid = f.a3;
    } else if (f.type == 0) {
        f.bssid = f.a3;
        if (unicast(f.a2) && f.a2 != f.bssid) f.device = f.a2;
        else if (unicast(f.a1) && f.a1 != f.bssid) f.device = f.a1;
    }
    if (!unicast(f.bssid)) f.bssid.clear();
    if (!unicast(f.device) || f.device == f.bssid) f.device.clear();
    size_t body_start = padded ? (header + 3) & ~size_t(3) : header;
    if (data.size < body_start) { f.type = -1; return f; }
    f.body = data.sub(body_start);
    if (f.type == 0) {
        int fixed = f.subtype == 0 ? 4 : f.subtype == 2 ? 10 : f.subtype == 4 ? 0 : f.subtype == 5 || f.subtype == 8 ? 12 : -1;
        if (fixed >= 0 && f.body.size >= size_t(fixed)) {
            if (f.subtype == 0 || f.subtype == 2) f.capability = le16(f.body);
            f.elements = f.body.sub(size_t(fixed));
            View elements = f.elements;
            while (elements.size >= 2) {
                size_t length = elements[1];
                if (length > elements.size - 2) break;
                View value = elements.sub(2, length);
                if (elements[0] == 0 && length <= 32) { f.ssid_element = true; f.ssid = value.copy(); }
                bool wpa = elements[0] == 221 && value.size >= 4 && hex(value.sub(0, 4)) == "0050f201";
                if (elements[0] == 48 || wpa) {
                    f.security_element = true;
                    if ((f.subtype == 5 || f.subtype == 8) && advertises_psk(wpa ? value.sub(4) : value, wpa)) {
                        const char *name = wpa ? "WPA" : "WPA2";
                        if (std::find(f.security.begin(), f.security.end(), name) == f.security.end()) f.security.push_back(name);
                    }
                }
                if (elements[0] == 221 && value.size >= 4 && hex(value.sub(0, 4)) == "0050f204") passive_identity(f, value.sub(4));
                elements = elements.sub(length + 2);
            }
            f.elements_complete = elements.empty();
            if (f.subtype == 8 && f.ssid_element) f.visibility = !f.ssid.empty() && std::any_of(f.ssid.begin(), f.ssid.end(), [](uint8_t c) { return c != 0; }) ? 1 : 2;
        }
        if (f.ssid_element) f.retention = Priority::ssid;
        if (f.subtype == 0 || f.subtype == 1 || f.subtype == 2 || f.subtype == 3 || f.subtype == 10 || f.subtype == 11 || f.subtype == 12) f.retention = Priority::handshake;
    }
    if (f.type == 2 && !f.encrypted && f.body.size >= 8 && f.body[0] == 0xaa && f.body[1] == 0xaa && be16(f.body, 6) == 0x888e) {
        f.eapol = parse_eapol(f.body.sub(8));
        f.subtype_id = "data.eapol"; f.retention = Priority::handshake;
    }
    return f;
}
std::string frame_group_name(const std::string &group) {
    if (group == "management") return "\u7ba1\u7406\u5e27";
    if (group == "control") return "\u63a7\u5236\u5e27";
    if (group == "data") return "\u6570\u636e\u5e27";
    return "\u5176\u4ed6";
}
std::string frame_subtype_name(const std::string &id) {
    static const char *management[] = {
        "\u5173\u8054\u8bf7\u6c42 (Association Request)", "\u5173\u8054\u54cd\u5e94 (Association Response)",
        "\u91cd\u65b0\u5173\u8054\u8bf7\u6c42 (Reassociation Request)", "\u91cd\u65b0\u5173\u8054\u54cd\u5e94 (Reassociation Response)",
        "\u63a2\u6d4b\u8bf7\u6c42 (Probe Request)", "\u63a2\u6d4b\u54cd\u5e94 (Probe Response)",
        "\u5b9a\u65f6\u516c\u544a (Timing Advertisement)", "\u4fdd\u7559\u5b50\u7c7b\u578b 7", "\u4fe1\u6807 (Beacon)", "ATIM",
        "\u89e3\u9664\u5173\u8054 (Disassociation)", "\u8eab\u4efd\u9a8c\u8bc1 (Authentication)",
        "\u89e3\u9664\u8eab\u4efd\u9a8c\u8bc1 (Deauthentication)", "\u52a8\u4f5c\u5e27 (Action)",
        "\u65e0\u786e\u8ba4\u52a8\u4f5c\u5e27 (Action No Ack)", "\u4fdd\u7559\u5b50\u7c7b\u578b 15"};
    static const char *control[] = {
        "\u4fdd\u7559\u5b50\u7c7b\u578b 0", "\u4fdd\u7559\u5b50\u7c7b\u578b 1", "\u89e6\u53d1\u5e27 (Trigger)", "TACK",
        "\u6ce2\u675f\u6210\u5f62\u62a5\u544a\u8f6e\u8be2 (Beamforming Report Poll)", "VHT NDP \u516c\u544a",
        "\u63a7\u5236\u5e27\u6269\u5c55 (Control Frame Extension)", "\u63a7\u5236\u5305\u88c5\u5e27 (Control Wrapper)",
        "\u5757\u786e\u8ba4\u8bf7\u6c42 (Block Ack Request)", "\u5757\u786e\u8ba4 (Block Ack)", "\u7701\u7535\u8f6e\u8be2 (PS-Poll)",
        "\u8bf7\u6c42\u53d1\u9001 (RTS)", "\u5141\u8bb8\u53d1\u9001 (CTS)", "\u786e\u8ba4 (ACK)", "CF-End", "CF-End + CF-Ack"};
    static const char *data[] = {
        "\u6570\u636e (Data)", "Data + CF-Ack", "Data + CF-Poll", "Data + CF-Ack + CF-Poll", "\u7a7a\u6570\u636e (Null Data)",
        "CF-Ack\uff08\u65e0\u6570\u636e\uff09", "CF-Poll\uff08\u65e0\u6570\u636e\uff09", "CF-Ack + CF-Poll\uff08\u65e0\u6570\u636e\uff09",
        "QoS \u6570\u636e (QoS Data)", "QoS Data + CF-Ack", "QoS Data + CF-Poll", "QoS Data + CF-Ack + CF-Poll",
        "QoS \u7a7a\u6570\u636e (QoS Null)", "\u4fdd\u7559\u5b50\u7c7b\u578b 13", "QoS CF-Poll\uff08\u65e0\u6570\u636e\uff09", "QoS CF-Ack + CF-Poll\uff08\u65e0\u6570\u636e\uff09"};
    if (id == "data.eapol") return "EAPOL \u56db\u6b21\u63e1\u624b";
    size_t dot = id.find('.');
    if (dot == std::string::npos) return id;
    std::string group = id.substr(0, dot), suffix = id.substr(dot + 1);
    if (suffix.empty() || suffix.size() > 2 || !std::all_of(suffix.begin(), suffix.end(), [](char c) { return c >= '0' && c <= '9'; })) return "\u65e0\u6cd5\u5206\u7c7b";
    unsigned subtype = unsigned(std::stoi(suffix));
    if (subtype >= 16) return "\u65e0\u6cd5\u5206\u7c7b";
    if (group == "management") return management[subtype];
    if (group == "control") return control[subtype];
    if (group == "data") return data[subtype];
    return "\u6269\u5c55\u5e27\u5b50\u7c7b\u578b " + suffix;
}
}
