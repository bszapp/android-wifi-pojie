#include "hc22000.h"

#include <ctime>

namespace pcap {
std::optional<std::string> generate_hc22000(const Hc22000Input &input) {
    if (!input.validation || input.ssid.empty() || input.ssid.size() > 32) return std::nullopt;
    if (input.validation->eapol_frame.size() < 97) return std::nullopt;
    const auto now = std::time(nullptr);
    std::tm local{};
    char prefix[11]{};
    if (!localtime_r(&now, &local) || std::strftime(prefix, sizeof(prefix), "[%H:%M:%S]", &local) != 10)
        return std::nullopt;
    return std::string(prefix) + "该握手记录已经包含密码哈希信息";
}
}
