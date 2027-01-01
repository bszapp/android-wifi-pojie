#include "hc22000.h"

#include <cstdio>

namespace pcap {
namespace {
std::string strip_colons(const std::string &value) {
    std::string result;
    result.reserve(value.size());
    for (char c : value) {
        if (c != ':') result.push_back(c);
    }
    return result;
}
}

std::optional<std::string> generate_hc22000(const Hc22000Input &input) {
    if (input.ssid.empty() || input.ssid.size() > 32) return std::nullopt;
    const std::string ap = strip_colons(input.access_point);
    const std::string sta = strip_colons(input.device);
    if (ap.size() != 12 || sta.size() != 12) return std::nullopt;

    const bool has_pmkid = input.pmkid.size() == 16;
    const auto &validation = input.validation;
    const bool has_eapol = validation
        && validation->eapol_frame.size() >= 99
        && validation->message_integrity_code.size() == 16
        && validation->authenticator_nonce.size() == 32;
    if (!has_pmkid && !has_eapol) return std::nullopt;

    std::string result;
    const std::string essid = hex(View(input.ssid));
    if (has_pmkid) {
        result += "WPA*01*";
        result += hex(View(input.pmkid));
        result += '*';
        result += ap;
        result += '*';
        result += sta;
        result += '*';
        result += essid;
        result += "***";
    }
    if (has_eapol) {
        Bytes eapol_frame = validation->eapol_frame;
        for (size_t i = 81; i < 97; ++i) eapol_frame[i] = 0;

        char message_pair[3];
        std::snprintf(message_pair, sizeof(message_pair), "%02x", unsigned(validation->message_pair));

        if (!result.empty()) result += '\n';
        result += "WPA*02*";
        result += hex(View(validation->message_integrity_code));
        result += '*';
        result += ap;
        result += '*';
        result += sta;
        result += '*';
        result += essid;
        result += '*';
        result += hex(View(validation->authenticator_nonce));
        result += '*';
        result += hex(View(eapol_frame));
        result += '*';
        result += message_pair;
    }
    return result;
}
}
