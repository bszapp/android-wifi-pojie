#include "parser.h"

#include <tins/ip.h>
#include <tins/rawpdu.h>
#include <tins/udp.h>
#include <iostream>
#include <random>
#include <unistd.h>

using namespace pcap;
namespace {
void text_boundaries() {
    const std::string replacement = "\xef\xbf\xbd";
    if (!utf8(View()).empty()) throw std::runtime_error("empty UTF-8 view");
    for (size_t lead = 0; lead < 64; ++lead) {
        const std::string prefix = std::string(lead, 'x') + std::string("\0", 1);
        const std::string suffix(85 - lead, 'y');
        for (const auto &part : {std::string("\xe4\xb8\xad"), std::string("\xf0\x9f\x8c\x80"), std::string("\xc2\x80")}) {
            std::string sample = prefix + part + suffix;
            for (size_t skip = 0; skip <= lead; ++skip) {
                if (utf8(View(sample.data() + skip, sample.size() - skip)) != sample.substr(skip))
                    throw std::runtime_error("unaligned UTF-8 text changed");
            }
            for (size_t bytes = 1; bytes < part.size(); ++bytes) {
                const auto truncated = prefix + part.substr(0, bytes);
                if (utf8(View(truncated.data(), truncated.size())) != prefix + replacement)
                    throw std::runtime_error("partial UTF-8 tail changed");
            }
        }
        std::string corrupted = prefix + "\xf4\x90\x80\x80\xed\xa0\x80\xe0\x80\xe2\x80" + suffix;
        std::string expected = prefix;
        for (int n = 0; n < 10; ++n) expected += replacement;
        if (utf8(View(corrupted.data(), corrupted.size())) != expected + suffix)
            throw std::runtime_error("malformed UTF-8 replacement changed");
    }
}
Packet wrapped(Bytes payload, uint16_t type) {
    Packet packet;
    packet.source = 1; packet.link_type = 105;
    packet.bytes = unhex("080100000200000000010200000000020200000000030000aaaa03000000");
    packet.bytes.push_back(uint8_t(type >> 8)); packet.bytes.push_back(uint8_t(type));
    packet.bytes.insert(packet.bytes.end(), payload.begin(), payload.end());
    return packet;
}
}
int main() {
    unsigned index = 0;
    try {
        text_boundaries();
        char directory[] = "/var/tmp/pcapparser-malformed-XXXXXX";
        if (!mkdtemp(directory)) throw std::runtime_error("cannot create malformed test directory");
        Parser parser(directory, 128 * 1024 * 1024, 16 * 1024 * 1024);
        std::mt19937 random(0x4d414c46);
        constexpr unsigned packets = 5000;
        for (; index < packets; ++index) {
            Bytes bytes(random() % 1025);
            for (auto &byte : bytes) byte = uint8_t(random());
            Packet packet;
            if (index % 6 < 2) {
                packet.source = 1; packet.link_type = index % 6 ? 105 : 127; packet.bytes = std::move(bytes);
                if (packet.link_type == 127 && packet.bytes.size() >= 8 && index % 4 == 0) packet.bytes[0] = 0;
            } else if (index % 6 == 2 || index % 6 == 3) {
                if (!bytes.empty() && index % 6 == 2) bytes[0] = 0x45;
                packet = wrapped(std::move(bytes), index % 6 == 2 ? 0x0800 : 0x0806);
            } else {
                Tins::IP ip = Tins::IP("192.0.2.1", "192.0.2.2") / Tins::UDP(53, 12000) / Tins::RawPDU(bytes);
                packet = wrapped(ip.serialize(), 0x0800);
                if (index % 6 == 5) {
                    Bytes radiotap = unhex("0000080000000000");
                    radiotap.insert(radiotap.end(), packet.bytes.begin(), packet.bytes.end());
                    packet.bytes = std::move(radiotap); packet.link_type = 127;
                }
            }
            packet.timestamp_ns = 1800300000000000000ULL + index;
            packet.original_length = uint32_t(packet.bytes.size());
            parser.packet(packet);
        }
        parser.flush();
        Json health = parser.query(Json{{"op", "health"}});
        if (health["packets"] != packets || health["droppedPackets"] != 0) throw std::runtime_error("malformed input interrupted capture accounting");
        Json integrity = parser.query(Json{{"op", "integrity"}});
        if (integrity["integrity"] != "ok" || integrity["foreignKeyViolations"] != 0) throw std::runtime_error("malformed input damaged stored state");
        std::cout << Json{{"seed", 0x4d414c46}, {"packets", packets}, {"health", health}, {"status", "passed"}}.dump() << '\n';
        return 0;
    } catch (const std::exception &error) {
        std::cerr << "malformed input " << index << ": " << error.what() << '\n'; return 1;
    }
}
