#include "pcapparser.h"
#include "bytes.h"
#include <nlohmann/json.hpp>
#include <openssl/evp.h>

#include <chrono>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <thread>
#include <sys/resource.h>

namespace {
using Json = nlohmann::json;
void check(int status, char *error) {
    std::unique_ptr<char, decltype(&pcapparser_free)> message(error, pcapparser_free);
    if (status) throw std::runtime_error(error ? error : "parser operation failed");
}
Json query(pcapparser_session *session, const Json &request) {
    char *error = nullptr;
    std::unique_ptr<char, decltype(&pcapparser_free)> text(pcapparser_query(session, request.dump().c_str(), &error), pcapparser_free);
    check(text ? 0 : -1, error); return Json::parse(text.get());
}
bool read_line(std::string &line) {
    line.clear(); bool overflow = false;
    for (;;) {
        int byte = std::cin.get();
        if (byte == EOF && line.empty() && !overflow) return false;
        if (byte == EOF || byte == '\n') break;
        if (line.size() < 262144) line.push_back(char(byte)); else overflow = true;
    }
    if (overflow) throw std::invalid_argument("command exceeds 256 KiB");
    return true;
}
void serve(pcapparser_session *session) {
    for (;;) {
        try {
            std::string line;
            if (!read_line(line)) return;
            Json command = Json::parse(line);
            std::string op = command.value("op", "health");
            char *error = nullptr; int status = 0; Json result = Json::object();
            if (op == "close") return;
            if (op == "import") status = pcapparser_import(session, command.value("source", uint64_t(1)), command.at("path").get<std::string>().c_str(), &error);
            else if (op == "flush") status = pcapparser_flush(session, &error);
            else if (op == "credential") {
                if (command.value("invalidate", false)) status = pcapparser_credentials_invalidate(session, &error);
                else {
                    std::string ssid = command.value("ssid", "");
                    pcap::Bytes bytes = command.contains("ssidHex") ? pcap::unhex(command.at("ssidHex").get<std::string>()) : pcap::View(ssid.data(), ssid.size()).copy();
                    if (command.contains("ssidBase64")) {
                        std::string encoded = command.at("ssidBase64");
                        if (encoded.empty() || encoded.size() > 44 || encoded.size() % 4) throw std::invalid_argument("invalid SSID base64");
                        bytes.resize(encoded.size() / 4 * 3);
                        int size = EVP_DecodeBlock(bytes.data(), reinterpret_cast<const unsigned char *>(encoded.data()), int(encoded.size()));
                        if (size < 0) throw std::invalid_argument("invalid SSID base64");
                        if (encoded.back() == '=') --size;
                        if (encoded[encoded.size() - 2] == '=') --size;
                        if (size < 0) throw std::invalid_argument("invalid SSID base64");
                        bytes.resize(size_t(size));
                        if (pcap::base64(pcap::View(bytes)) != encoded) throw std::invalid_argument("invalid SSID base64");
                    }
                    std::string password = command.contains("password") && !command["password"].is_null() ? command["password"].get<std::string>() : "";
                    if (command.contains("credentialEpoch") || command.contains("error")) status = pcapparser_credential_result(session, bytes.data(), bytes.size(), password.c_str(), command.value("rawPsk", false), command.value("error", false), command.value("credentialEpoch", int64_t(0)), &error);
                    else status = pcapparser_credential(session, bytes.data(), bytes.size(), password.c_str(), command.value("rawPsk", false), &error);
                }
            } else if (op == "packet") {
                pcap::Bytes bytes = pcap::unhex(command.at("dataHex").get<std::string>());
                status = pcapparser_packet(session, command.value("source", uint64_t(1)), command.at("timestampNs").get<uint64_t>(), command.value("linkType", 127u), command.value("originalLength", uint32_t(bytes.size())), bytes.data(), bytes.size(), &error);
            } else if (op == "export") status = pcapparser_export(session, command.at("fd"), command.value("filter", Json::object()).dump().c_str(), &error);
            else result = query(session, command);
            check(status, error);
            std::cout << Json{{"ok", true}, {"result", result}}.dump(-1, ' ', true) << std::endl;
        } catch (const std::exception &error) { std::cout << Json{{"ok", false}, {"error", error.what()}}.dump(-1, ' ', true, Json::error_handler_t::replace) << std::endl; }
    }
}
}
extern "C" int pcapparser_run_cli(int argc, char **argv) {
    try {
        bool stdio = argc == 5 && std::string(argv[1]) == "--stdio";
        if (argc != 5) { std::cerr << "usage: libpcapparser.so SESSION_DIRECTORY DISK_BYTES MEMORY_BYTES PCAP\n       libpcapparser.so --stdio SESSION_DIRECTORY DISK_BYTES MEMORY_BYTES\nDISK_BYTES=0 tracks session usage plus current filesystem available space.\n"; return 2; }
        int offset = stdio ? 1 : 0;
        char *error = nullptr;
        std::unique_ptr<pcapparser_session, decltype(&pcapparser_close)> session(pcapparser_open(argv[1 + offset], std::stoull(argv[2 + offset]), std::stoull(argv[3 + offset]), &error), pcapparser_close);
        check(session ? 0 : -1, error);
        if (stdio) { serve(session.get()); return 0; }
        const auto start = std::chrono::steady_clock::now();
        int status = pcapparser_import(session.get(), 1, argv[4], &error); check(status, error);
        Json result;
        for (;;) {
            result = query(session.get(), Json{{"op", "health"}});
            for (const char *name : {"historyError", "contentError", "metadataError"}) {
                auto error_text = result.at(name).get<std::string>();
                if (!error_text.empty()) throw std::runtime_error(error_text);
            }
            if (!result.at("historyPending").get<bool>() && !result.at("contentPending").get<bool>() &&
                !result.at("metadataPending").get<bool>()) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
        double seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        result["implementation"] = "native"; result["elapsedSeconds"] = seconds;
        result["packetsPerSecond"] = result.value("packets", uint64_t(0)) / seconds;
        rusage usage{}; getrusage(RUSAGE_SELF, &usage); result["peakRssKiB"] = usage.ru_maxrss;
        std::cout << result.dump() << '\n'; return 0;
    } catch (const std::exception &error) { std::cerr << error.what() << '\n'; return 1; }
}
