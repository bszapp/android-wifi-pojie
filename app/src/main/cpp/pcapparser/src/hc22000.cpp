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
    if (!input.validation || input.ssid.empty() || input.ssid.size() > 32) return std::nullopt;
    const auto &validation = *input.validation;
    const std::string ap = strip_colons(input.access_point);
    const std::string sta = strip_colons(input.device);
    if (validation.eapol_frame.size() < 97
        || validation.message_integrity_code.size() != 16
        || validation.authenticator_nonce.size() != 32
        || ap.size() != 12
        || sta.size() != 12) {
        return std::nullopt;
    }

    Bytes eapol_frame = validation.eapol_frame;
    for (size_t i = 81; i < 97; ++i) eapol_frame[i] = 0;

    char message_pair[3];
    std::snprintf(message_pair, sizeof(message_pair), "%02x", unsigned(validation.message_pair));

    std::string result;
    result.reserve(
        7
        + validation.message_integrity_code.size() * 2 + 1
        + ap.size() + 1
        + sta.size() + 1
        + input.ssid.size() * 2 + 1
        + validation.authenticator_nonce.size() * 2 + 1
        + eapol_frame.size() * 2 + 1
        + 2);
    result += "WPA*02*";
    result += hex(View(validation.message_integrity_code));
    result += '*';
    result += ap;
    result += '*';
    result += sta;
    result += '*';
    result += hex(View(input.ssid));
    result += '*';
    result += hex(View(validation.authenticator_nonce));
    result += '*';
    result += hex(View(eapol_frame));
    result += '*';
    result += message_pair;
    return result;
}
}
