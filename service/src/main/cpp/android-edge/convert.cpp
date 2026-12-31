#include "edge.h"

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <map>
#include <memory>
#include <poll.h>
#include <vector>

#include "lwip/init.h"
#include "lwip/inet_chksum.h"
#include "lwip/ip.h"
#include "lwip/priv/tcp_priv.h"
#include "lwip/tcp.h"
#include "lwip/timeouts.h"
#include "lwip/udp.h"

using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;

extern "C" u32_t sys_now() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        Clock::now().time_since_epoch()).count();
}

namespace {
using Bytes = std::vector<uint8_t>;
struct FreePacket {
    void operator()(pbuf* p) const { pbuf_free(p); }
};
using Packet = std::unique_ptr<pbuf, FreePacket>;
netif linkDevice{};
tcp_pcb* listener;
udp_pcb* datagram;
uint8_t streamSlot;
std::deque<Bytes> output;
size_t written;
constexpr size_t maxPackets = 512;

bool retry() { return errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK; }

err_t emit(pbuf* p) {
    if (output.size() >= maxPackets) return ERR_MEM;
    auto& frame = output.emplace_back(p->tot_len + 2);
    frame[0] = p->tot_len >> 8;
    frame[1] = p->tot_len & 255;
    pbuf_copy_partial(p, frame.data() + 2, p->tot_len, 0);
    return ERR_OK;
}

bool flushOutput() {
    while (!output.empty()) {
        const auto& frame = output.front();
        auto n = write(STDOUT_FILENO, frame.data() + written, frame.size() - written);
        if (n < 0) return retry();
        if (n == 0) return false;
        written += n;
        if (written < frame.size()) break;
        written = 0;
        output.pop_front();
    }
    return true;
}

struct Endpoint {
    ip_addr_t ip;
    uint16_t port;

    bool operator<(const Endpoint& other) const {
        if (port != other.port) return port < other.port;
        if (IP_GET_TYPE(&ip) != IP_GET_TYPE(&other.ip))
            return IP_GET_TYPE(&ip) < IP_GET_TYPE(&other.ip);
        return memcmp(&ip.u_addr, &other.ip.u_addr, IP_IS_V6(&ip) ? 16 : 4) < 0;
    }

    // Global unicast includes private and ULA addresses.
    bool allowed() const {
        if (!port || ip_addr_isany(&ip) || ip_addr_isloopback(&ip) ||
            ip_addr_ismulticast(&ip) || ip_addr_islinklocal(&ip)) return false;
        if (IP_IS_V4(&ip)) return ip4_addr_get_u32(ip_2_ip4(&ip)) != 0xffffffffu;
        if (ip6_addr_isipv4mappedipv6(ip_2_ip6(&ip))) {
            Endpoint mapped{};
            mapped.port = port;
            ip_addr_set_ip4_u32(&mapped.ip, ip_2_ip6(&ip)->addr[3]);
            return mapped.allowed();
        }
        return true;
    }

    int dial(int type) const {
        if (!allowed()) return -1;
        const bool v6 = IP_IS_V6(&ip);
        const int family = v6 ? AF_INET6 : AF_INET;
        int fd = socket(family, type | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        if (fd < 0) return -1;
        int rc;
        if (v6) {
            sockaddr_in6 addr{};
            addr.sin6_family = AF_INET6;
            addr.sin6_port = htons(port);
            memcpy(&addr.sin6_addr, ip_2_ip6(&ip)->addr, 16);
            rc = connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
        } else {
            sockaddr_in addr{};
            addr.sin_family = AF_INET;
            addr.sin_port = htons(port);
            addr.sin_addr.s_addr = ip4_addr_get_u32(ip_2_ip4(&ip));
            rc = connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
        }
        if (!rc || errno == EINPROGRESS) return fd;
        close(fd);
        return -1;
    }
};
using Flow = std::pair<Endpoint, Endpoint>;

struct Datagram {
    Fd fd;
    Clock::time_point expires = Clock::now() + 120s;
    explicit Datagram(int socket) : fd(socket) {}

    bool receive(const Flow& flow) {
        static uint8_t bytes[65535];
        auto n = recv(fd.get(), bytes, sizeof(bytes), 0);
        if (n < 0) return retry();
        Packet packet(pbuf_alloc(PBUF_TRANSPORT, n, PBUF_RAM));
        if (packet && pbuf_take(packet.get(), bytes, n) == ERR_OK) {
            datagram->local_port = flow.second.port;
            udp_sendto_if_src(datagram, packet.get(), &flow.first.ip, flow.first.port,
                              &linkDevice, &flow.second.ip);
        }
        expires = Clock::now() + 120s;
        return true;
    }
};
std::map<Flow, Datagram> datagrams;

void onDatagram(void*, udp_pcb* pcb, pbuf* p, const ip_addr_t* src, u16_t port) {
    Packet packet(p);
    Flow key{{*src, port}, {*ip_current_dest_addr(), pcb->local_port}};
    auto it = datagrams.find(key);
    if (it == datagrams.end()) {
        int fd = key.second.dial(SOCK_DGRAM);
        if (fd < 0) return;
        it = datagrams.try_emplace(key, fd).first;
    }
    auto& d = it->second;
    static uint8_t bytes[65535];
    pbuf_copy_partial(p, bytes, p->tot_len, 0);
    if (send(d.fd.get(), bytes, p->tot_len, MSG_NOSIGNAL) < 0 && !retry()) {
        datagrams.erase(it);
        return;
    }
    d.expires = Clock::now() + 120s;
}

// The listener sees a SYN only after the app-UID socket connects. Retain
// its pbuf (including the IP header referenced by ip_data) across poll().
struct Stream {
    Fd fd;
    Packet syn;
    ip_globals context;
    tcp_pcb* pcb = nullptr;
    Clock::time_point deadline = Clock::now() + 12s;
    std::deque<Packet> pending;
    uint16_t offset = 0;
    bool clientFin = false;
    bool remoteFin = false;
    bool writeClosed = false;
    bool finished = false;

    Stream(int socket, pbuf* packet) : fd(socket), syn(packet), context(ip_data) {}

    void connected(bool ok) {
        const auto previous = ip_data;
        ip_data = context;
        auto* header = static_cast<tcp_hdr*>(syn->payload);
        // On failure lwIP's closed-port path returns a correctly sequenced RST.
        listener->local_port = ok ? ntohs(header->dest) : 0;
        tcp_input(syn.release(), &linkDevice);
        ip_data = previous;
        finished = !ok;
        deadline = Clock::now() + 75s;
    }

    void attach(tcp_pcb* client) {
        pcb = client;
        deadline = Clock::time_point::max();
        static const tcp_ext_arg_callbacks callbacks{
            [](u8_t, void* arg) {
                if (!arg) return;
                auto* s = static_cast<Stream*>(arg);
                s->pcb = nullptr;
                s->finished = true;
            }, nullptr
        };
        tcp_ext_arg_set_callbacks(pcb, streamSlot, &callbacks);
        tcp_ext_arg_set(pcb, streamSlot, this);
        tcp_arg(pcb, this);
        tcp_recv(pcb, [](void* arg, tcp_pcb*, pbuf* p, err_t) -> err_t {
            auto* s = static_cast<Stream*>(arg);
            if (p) s->pending.emplace_back(p);
            else s->clientFin = true;
            return ERR_OK;
        });
    }

    void release(bool abort) {
        if (!pcb) return;
        tcp_ext_arg_set(pcb, streamSlot, nullptr);
        tcp_arg(pcb, nullptr);
        tcp_recv(pcb, nullptr);
        if (abort || tcp_close(pcb) != ERR_OK) tcp_abort(pcb);
        pcb = nullptr;
        finished = true;
    }

    void sendPending() {
        while (!pending.empty()) {
            auto* p = pending.front().get();
            static uint8_t bytes[16384];
            auto count = pbuf_copy_partial(p, bytes, sizeof(bytes), offset);
            auto n = send(fd.get(), bytes, count, MSG_NOSIGNAL);
            if (n < 0 && retry()) return;
            if (n <= 0) { release(true); return; }
            // Only advertise window space once the real socket consumed it.
            tcp_recved(pcb, n);
            offset += n;
            if (offset == p->tot_len) {
                pending.pop_front();
                offset = 0;
            }
        }
        if (clientFin && !writeClosed) {
            shutdown(fd.get(), SHUT_WR);
            writeClosed = true;
            if (remoteFin) release(false);
        }
    }

    void receive() {
        static uint8_t bytes[16384];
        // Never consume more from the host socket than the lwIP send window.
        const size_t size = std::min<size_t>(sizeof(bytes), tcp_sndbuf(pcb));
        if (!size || tcp_sndqueuelen(pcb) >= TCP_SND_QUEUELEN) return;
        auto n = recv(fd.get(), bytes, size, MSG_PEEK);
        if (n < 0 && retry()) return;
        if (n < 0) { release(true); return; }
        if (n == 0) {
            remoteFin = true;
            deadline = Clock::now() + 30s;
            if (writeClosed) release(false);
            else if (tcp_shutdown(pcb, 0, 1) != ERR_OK) release(true);
            return;
        }
        const auto result = tcp_write(pcb, bytes, n, TCP_WRITE_FLAG_COPY);
        if (result == ERR_MEM) return;
        if (result != ERR_OK || recv(fd.get(), bytes, n, 0) != n) { release(true); return; }
        tcp_output(pcb);
    }

    short events() const {
        if (syn) return POLLOUT;
        if (!pcb) return 0;
        short mask = pending.empty() ? 0 : POLLOUT;
        if (!remoteFin && tcp_sndbuf(pcb) && tcp_sndqueuelen(pcb) < TCP_SND_QUEUELEN)
            mask |= POLLIN;
        return mask;
    }

    void update(short ready) {
        if (finished) return;
        if (syn) {
            if (ready || Clock::now() >= deadline) {
                int error = 0;
                socklen_t len = sizeof(error);
                connected(ready && !getsockopt(fd.get(), SOL_SOCKET, SO_ERROR, &error, &len) && !error);
            }
            return;
        }
        if (Clock::now() >= deadline) {
            if (pcb) release(true);
            finished = true;
            return;
        }
        if (!pcb) return;
        if (ready & (POLLERR | POLLNVAL)) { release(true); return; }
        if ((ready & (POLLOUT | POLLHUP)) || (clientFin && pending.empty())) sendPending();
        if (pcb && !remoteFin && (ready & (POLLIN | POLLHUP))) receive();
    }
};
std::map<Flow, Stream> streams;

err_t acceptStream(void*, tcp_pcb* pcb, err_t error) {
    if (!pcb) return ERR_MEM;
    Flow key{{pcb->remote_ip, pcb->remote_port}, {pcb->local_ip, pcb->local_port}};
    auto it = streams.find(key);
    if (error != ERR_OK || it == streams.end() || it->second.syn || it->second.pcb ||
        it->second.finished) {
        tcp_abort(pcb);
        return ERR_ABRT;
    }
    it->second.attach(pcb);
    return ERR_OK;
}
}

// A single wildcard listener per transport follows each packet's destination
// port. Per-connection PCBs retain the full original address and port pair.
extern "C" void edge_udp_input(pbuf* p, netif* input) {
    if (p->len < UDP_HLEN) { pbuf_free(p); return; }
    datagram->local_port = ntohs(static_cast<udp_hdr*>(p->payload)->dest);
    udp_input(p, input);
}

extern "C" void edge_tcp_input(pbuf* p, netif* input) {
    if (p->len < TCP_HLEN) { pbuf_free(p); return; }
    const auto* h = static_cast<const tcp_hdr*>(p->payload);
    listener->local_port = ntohs(h->dest);
    if ((TCPH_FLAGS(h) & (TCP_SYN | TCP_ACK | TCP_RST | TCP_FIN)) == TCP_SYN) {
        Flow key{{*ip_current_src_addr(), ntohs(h->src)}, {*ip_current_dest_addr(), listener->local_port}};
        auto it = streams.find(key);
        if (it == streams.end()) {
            if (TCPH_HDRLEN_BYTES(h) < TCP_HLEN || TCPH_HDRLEN_BYTES(h) > p->tot_len ||
                !listener->local_port || ip_chksum_pseudo(p, IP_PROTO_TCP, p->tot_len,
                    ip_current_src_addr(), ip_current_dest_addr()) ||
                std::count_if(streams.begin(), streams.end(),
                    [](const auto& e) { return e.second.syn != nullptr; }) >= 256) {
                pbuf_free(p);
                return;
            }
            int fd = key.second.dial(SOCK_STREAM);
            if (fd >= 0) {
                streams.try_emplace(key, fd, p);
                return;
            }
            listener->local_port = 0;
        } else if (it->second.syn) {
            pbuf_free(p);
            return;
        }
    }
    tcp_input(p, input);
}

namespace {
bool initStack() {
    lwip_init();
    auto init = [](netif* n) -> err_t {
        n->name[0] = 'e';
        n->name[1] = 'd';
        n->mtu = 1500;
        n->output = [](netif*, pbuf* p, const ip4_addr_t*) { return emit(p); };
        n->output_ip6 = [](netif*, pbuf* p, const ip6_addr_t*) { return emit(p); };
        return ERR_OK;
    };
    if (!netif_add_noaddr(&linkDevice, nullptr, init, ip_input)) return false;
    netif_set_default(&linkDevice);
    netif_set_link_up(&linkDevice);
    netif_set_up(&linkDevice);
    streamSlot = tcp_ext_arg_alloc_id();
    auto* pcb = tcp_new_ip_type(IPADDR_TYPE_ANY);
    if (!pcb || tcp_bind(pcb, IP_ANY_TYPE, 0) != ERR_OK) return false;
    listener = tcp_listen(pcb);
    if (!listener) return false;
    tcp_accept(listener, acceptStream);
    datagram = udp_new_ip_type(IPADDR_TYPE_ANY);
    if (!datagram || udp_bind(datagram, IP_ANY_TYPE, 0) != ERR_OK) return false;
    udp_recv(datagram, onDatagram, nullptr);
    return true;
}

void inject(const uint8_t* bytes, uint16_t size) {
    // A point-to-point IP interface with no ARP/NDP. Only the current frame
    // uses this address. Changing established PCBs via netif_set_addr would
    // tear down unrelated connections.
    if (size >= 20 && bytes[0] >> 4 == 4) {
        if (bytes[9] != IP_PROTO_TCP && bytes[9] != IP_PROTO_UDP) return;
        memcpy(ip_2_ip4(&linkDevice.ip_addr), bytes + 16, 4);
    } else if (size >= 40 && bytes[0] >> 4 == 6) {
        if (bytes[6] == IP6_NEXTH_ICMP6) return;
        auto& local = linkDevice.ip6_addr[0];
        IP_SET_TYPE_VAL(local, IPADDR_TYPE_V6);
        memcpy(ip_2_ip6(&local)->addr, bytes + 24, 16);
        linkDevice.ip6_addr_state[0] = IP6_ADDR_PREFERRED;
    } else return;
    auto* p = pbuf_alloc(PBUF_RAW, size, PBUF_RAM);
    if (!p) return;
    if (pbuf_take(p, bytes, size) != ERR_OK || ip_input(p, &linkDevice) != ERR_OK)
        pbuf_free(p);
}

// The service may split any length or payload across writes. Never block
// timers or other flows while waiting for the rest of a frame.
bool readInput() {
    static std::array<uint8_t, 65537> bytes;
    static size_t have;
    auto n = read(STDIN_FILENO, bytes.data() + have, bytes.size() - have);
    if (n < 0) return retry();
    if (!n) return false;
    have += n;
    size_t pos = 0;
    while (have - pos >= 2) {
        const uint16_t size = (bytes[pos] << 8) | bytes[pos + 1];
        if (!size) return false;
        if (have - pos < size + 2u) break;
        inject(bytes.data() + pos + 2, size);
        pos += size + 2;
    }
    have -= pos;
    if (pos) memmove(bytes.data(), bytes.data() + pos, have);
    return true;
}

bool nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL);
    return flags != -1 && fcntl(fd, F_SETFL, flags | O_NONBLOCK) != -1;
}
}

int convert() {
    if (!nonblocking(STDIN_FILENO) || !nonblocking(STDOUT_FILENO) || !initStack()) {
        fputs("Network stack initialization failed\n", stderr);
        return 1;
    }
    output.emplace_back(2, 0);
    std::vector<pollfd> pollSet;
    for (;;) {
        sys_check_timeouts();
        if (!flushOutput()) return 0;
        pollSet.clear();
        pollSet.push_back({STDIN_FILENO, POLLIN, 0});
        pollSet.push_back({output.empty() ? -1 : STDOUT_FILENO, POLLOUT, 0});
        for (const auto& [key, s] : streams) {
            short events = s.events();
            pollSet.push_back({events ? s.fd.get() : -1, events, 0});
        }
        for (const auto& [key, d] : datagrams)
            pollSet.push_back({d.fd.get(), POLLIN, 0});

        int timeout = std::min<u32_t>(250, sys_timeouts_sleeptime());
        if (poll(pollSet.data(), pollSet.size(), timeout) < 0) {
            if (errno == EINTR) continue;
            perror("poll");
            return 1;
        }
        // Process this snapshot first. Only readInput can insert new flows.
        size_t i = 2;
        for (auto it = streams.begin(); it != streams.end();) {
            auto& s = it->second;
            s.update(pollSet[i++].revents);
            if (s.finished) it = streams.erase(it);
            else ++it;
        }
        for (auto it = datagrams.begin(); it != datagrams.end();) {
            const auto flags = pollSet[i++].revents;
            auto& d = it->second;
            if (Clock::now() >= d.expires || (flags & (POLLERR | POLLHUP | POLLNVAL)) ||
                ((flags & POLLIN) && !d.receive(it->first))) it = datagrams.erase(it);
            else ++it;
        }
        if (pollSet[0].revents && !readInput()) return 0;
    }
}
