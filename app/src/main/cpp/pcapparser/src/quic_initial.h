#pragma once

#include "store.h"

namespace pcap {
// Only the public client Initial can contribute a ClientHello. Later packet spaces are ignored.
struct InitialInfo {
    bool recognized = false;
    Bytes client_hello;
};
InitialInfo inspect_initial(Store &store, int64_t record, int64_t packet, View datagram);
}
