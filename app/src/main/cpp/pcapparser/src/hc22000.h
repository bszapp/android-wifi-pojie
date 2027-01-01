#pragma once

#include "bytes.h"

#include <optional>

namespace pcap {
struct HandshakeValidation {
    Bytes authenticator_nonce;
    Bytes supplicant_nonce;
    Bytes message_integrity_code;
    Bytes eapol_frame;
    uint8_t descriptor_version = 0;
    uint8_t message_pair = 0;
};

struct Hc22000Input {
    std::string access_point;
    std::string device;
    Bytes ssid;
    Bytes pmkid;
    std::optional<HandshakeValidation> validation;
};

// A missing value preserves the existing eligibility condition; text remains opaque to callers.
std::optional<std::string> generate_hc22000(const Hc22000Input &input);
}
