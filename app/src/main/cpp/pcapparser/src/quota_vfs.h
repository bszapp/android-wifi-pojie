#pragma once

#include <cstdint>
#include <functional>
#include <memory>
#include <string>

namespace pcap {
class QuotaVfs {
public:
    struct Impl;
    using AvailableSpace = std::function<bool(const std::string &, uint64_t &)>;
    QuotaVfs(const std::string &directory, uint64_t limit, AvailableSpace available = {});
    ~QuotaVfs();
    QuotaVfs(const QuotaVfs &) = delete;
    QuotaVfs &operator=(const QuotaVfs &) = delete;
    const char *name() const;
    const std::string &directory() const;
    uint64_t used() const;
    uint64_t limit() const;
    bool dynamic() const;
    std::string last_full() const;
private:
    std::unique_ptr<Impl> impl_;
};
}
