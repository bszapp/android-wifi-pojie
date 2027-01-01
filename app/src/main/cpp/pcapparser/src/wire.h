#pragma once

#include "store.h"

#include <optional>

namespace pcap {
struct Eapol {
    int message = 0, version = 0;
    uint64_t replay = 0;
    Bytes nonce, mic, frame, pmkid;
};
struct Frame {
    View dot, body, elements;
    uint16_t flags = 0;
    int type = -1, subtype = -1, ds = 0, direction = 0, priority = 0;
    bool encrypted = false, amsdu = false, ssid_element = false;
    bool elements_complete = false, security_element = false;
    std::string a1, a2, a3, bssid, device, subtype_id;
    std::string identity;
    int identity_priority = 0;
    size_t frame_length = 0;
    Bytes ssid;
    std::optional<uint16_t> capability;
    std::optional<int> signal;
    std::optional<Eapol> eapol;
    int visibility = 0;
    Json security = Json::array();
    Priority retention = Priority::other;
};
Frame parse_frame(const Packet &packet);
Json selected_security(View elements);
std::string frame_group_name(const std::string &group);
std::string frame_subtype_name(const std::string &subtype);
std::optional<Eapol> parse_eapol(View bytes);
}
