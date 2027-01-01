#pragma once
#include "edge.h"
#include <nlohmann/json.hpp>
#include <arpa/inet.h>
#include <array>
#include <chrono>
#include <csignal>
#include <deque>
#include <fcntl.h>
#include <functional>
#include <map>
#include <poll.h>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>

namespace radio {
using Json = nlohmann::json;
using std::string;
using Bytes = std::vector<uint8_t>;
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;
using Actions = std::vector<std::function<void()>>;

extern volatile sig_atomic_t stopped;
inline void require(bool ok, const string& reason) {
    if (!ok) throw std::runtime_error(reason);
}
inline int checked(int value, const string& what) {
    if (value < 0) throw std::runtime_error(what + ": " + strerror(errno));
    return value;
}
inline string hex(const uint8_t* data, size_t n, bool colon = false) {
    constexpr char digits[] = "0123456789abcdef";
    string s;
    for (size_t i = 0; i < n; ++i) {
        if (colon && i) s += ':';
        s += digits[data[i] >> 4];
        s += digits[data[i] & 15];
    }
    return s;
}
struct Cleanup {
    Actions tasks;
    ~Cleanup() {
        for (auto i = tasks.rbegin(); i != tasks.rend(); ++i) {
            try { (*i)(); } catch (const std::exception& ex) { fprintf(stderr, "%s\n", ex.what()); }
        }
    }
};

struct Channel {
    const string dir;
    const bool ap;
    Fd rx, tx;
    Json cfg, policy;
    string iface;
    bool forward;
    std::deque<Bytes> frames;
    std::deque<Json> actions;

    Channel(const string& path, bool hotspot);
    void send(const uint8_t* data, size_t size);
    void event(const Json& message);
    Json ask(const string& op, Json data = Json::object());
    void readEvents();
private:
    Bytes input;
    int sequence = 0;
    Json reply;
};

string run(const std::vector<string>& args);
struct Hotspot {
    Channel& bus;
    Fd lock, log;
    pid_t pid = -1;
    string partial;
    std::deque<string> messages;
    Cleanup cleanup;
    explicit Hotspot(Channel& channel) : bus(channel) {}
    ~Hotspot();
    void start(const string& gateway);
    void drain();
    string command(const string& request, int timeoutMs = 1000);
    void actions();
    Json status(const string& mac);
    std::vector<Json> report(const std::map<string,string>& leases,
                             const std::map<string,string>& names);
};

struct Gateway {
    Channel& bus;
    string gateway, location, uuid, description;
    Fd http, ssdp, nat;
    struct Client {
        Fd fd;
        string peer, request, response;
        Clock::time_point until;
    };
    std::vector<Client> clients;
    Clock::time_point start = Clock::now();
    Gateway(Channel& channel, const string& ip);
    void process();
    void discover();
    void mapPort();
    void serve(Client& client);
};

void route(Channel& bus);
}
