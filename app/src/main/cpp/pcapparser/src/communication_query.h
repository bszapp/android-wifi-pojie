#pragma once

#include "store.h"
#include <optional>

namespace pcap {
Json communication_range(Store &store);
std::optional<Json> communication_query(Store &store, const Json &request);
}
