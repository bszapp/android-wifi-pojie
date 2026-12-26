#pragma once

#include "bytes.h"

#include <optional>

namespace pcap {
Bytes known_ptk(View pmk, const std::string &bssid, const std::string &device,
    View anonce, View snonce, bool sha256);
bool authenticate_eapol(View frame, View ptk);
std::optional<Bytes> known_group_data(View frame, View ptk);
}
