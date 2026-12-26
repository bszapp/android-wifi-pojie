#pragma once

#include "wire.h"

#include <tins/crypto.h>
#include <map>
#include <optional>

namespace pcap {
class KnownKeys {
public:
    explicit KnownKeys(Store &store) : store_(store) {}
    bool observe(const Frame &frame, int64_t packet);
    std::optional<Bytes> cleartext(const Frame &frame, int64_t packet);
    void credential_changed(View ssid);
    bool ssid_changed(const std::string &bssid);
    bool pending();
    bool prepare_pending();
    void reset_cache();
private:
    using Keys = Tins::Crypto::WPA2::SessionKeys;
    struct Cached { uint64_t touched = 0; int64_t revision = 0, begin = 0, end = INT64_MAX; int cipher = 0, previous_cipher = 0; std::optional<Keys> keys, previous; };
    Store &store_;
    std::map<std::string, Cached> cache_;
    uint64_t clock_ = 0;
    std::optional<Keys> prepare(const std::string &bssid, const std::string &mac, int64_t context);
    void group_key(const std::string &bssid, const std::string &mac, View frame, int64_t packet, const Json &security, const Keys &keys);
    bool prepare_group();
    void request_credential(View ssid);
    void status(const std::string &bssid, const std::string &mac, const std::string &value, const std::string &protocol = "", int64_t context = 0);
};
}
