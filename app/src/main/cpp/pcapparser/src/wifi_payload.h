#pragma once

#include "wire.h"

namespace pcap {
std::optional<Bytes> tkip_payload(const Frame &frame, View key, View mic_key);
std::optional<Bytes> gcmp_payload(const Frame &frame, View key);
std::optional<Bytes> ccmp_payload(const Frame &frame, View temporal_key);
}
