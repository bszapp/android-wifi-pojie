#include "edge.h"

#include <arpa/inet.h>
#include <cerrno>
#include <charconv>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <net/if.h>
#include <linux/if_tun.h>
#include <linux/rtnetlink.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>

namespace {
bool validInterfaceName(const char* device) {
    if (!device) return false;
    const size_t len = strlen(device);
    if (len == 0 || len >= IFNAMSIZ) return false;
    if (!strcmp(device, ".") || !strcmp(device, "..")) return false;
    for (size_t i = 0; i < len; ++i) {
        const unsigned char c = static_cast<unsigned char>(device[i]);
        const bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                        (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
        if (!ok) return false;
    }
    return true;
}

template<class Body> struct Request {
    nlmsghdr header{};
    Body body{};
    unsigned char attributes[128]{};

    explicit Request(unsigned short type) {
        header.nlmsg_type = type;
        header.nlmsg_len = NLMSG_LENGTH(sizeof(Body));
        header.nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    }

    void add(unsigned short type, const void* data, size_t size) {
        const size_t start = NLMSG_ALIGN(header.nlmsg_len);
        auto* attr = reinterpret_cast<rtattr*>(reinterpret_cast<unsigned char*>(this) + start);
        attr->rta_type = type;
        attr->rta_len = RTA_LENGTH(size);
        memcpy(RTA_DATA(attr), data, size);
        header.nlmsg_len = start + RTA_SPACE(size);
    }

    bool transact(int fd, unsigned seq) {
        header.nlmsg_seq = seq;
        sockaddr_nl kernel{};
        kernel.nl_family = AF_NETLINK;
        if (sendto(fd, this, header.nlmsg_len, 0, reinterpret_cast<sockaddr*>(&kernel),
                   sizeof(kernel)) < 0) return false;
        for (;;) {
            alignas(nlmsghdr) unsigned char buf[4096];
            ssize_t n = recv(fd, buf, sizeof(buf), 0);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return false;
            for (auto* h = reinterpret_cast<nlmsghdr*>(buf); NLMSG_OK(h, n); h = NLMSG_NEXT(h, n)) {
                if (h->nlmsg_seq != seq || h->nlmsg_type != NLMSG_ERROR ||
                    h->nlmsg_len < NLMSG_LENGTH(sizeof(nlmsgerr))) continue;
                errno = -static_cast<nlmsgerr*>(NLMSG_DATA(h))->error;
                return errno == 0;
            }
        }
    }
};

bool addAddress(int fd, unsigned index, int family, const char* cidr) {
    const char* slash = strchr(cidr, '/');
    char address[INET6_ADDRSTRLEN]{};
    unsigned char bytes[16]{};
    unsigned prefix = 0;
    const bool v6 = family == AF_INET6;
    const size_t size = v6 ? 16 : 4;
    errno = EINVAL;
    if (!slash || size_t(slash - cidr) >= sizeof(address)) return false;
    memcpy(address, cidr, slash - cidr);
    const char* end = cidr + strlen(cidr);
    auto parsed = std::from_chars(slash + 1, end, prefix);
    if (parsed.ec != std::errc{} || parsed.ptr != end || prefix > size * 8 ||
        inet_pton(family, address, bytes) != 1) return false;

    Request<ifaddrmsg> req(RTM_NEWADDR);
    req.header.nlmsg_flags |= NLM_F_CREATE | NLM_F_EXCL;
    req.body.ifa_family = family;
    req.body.ifa_index = index;
    req.body.ifa_prefixlen = prefix;
    const unsigned flags = IFA_F_NOPREFIXROUTE | (v6 ? IFA_F_NODAD : 0);
    req.body.ifa_flags = flags & 0xff;
    req.add(IFA_LOCAL, bytes, size);
    req.add(IFA_ADDRESS, bytes, size);
    req.add(IFA_FLAGS, &flags, sizeof(flags));
    return req.transact(fd, v6 ? 3 : 2);
}

bool configure(const char* device, const char* ipv4, const char* ipv6) {
    const unsigned index = if_nametoindex(device);
    Fd route(socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE));
    if (!index || route.get() < 0) return false;
    Request<ifinfomsg> req(RTM_NEWLINK);
    req.body.ifi_index = index;
    req.body.ifi_flags = req.body.ifi_change = IFF_UP | IFF_MULTICAST;
    const unsigned mtu = 1500;
    req.add(IFLA_MTU, &mtu, sizeof(mtu));
    return req.transact(route.get(), 1) &&
           addAddress(route.get(), index, AF_INET, ipv4) &&
           addAddress(route.get(), index, AF_INET6, ipv6);
}

bool handOff(int tun, const char* name) {
    Fd channel(socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0));
    if (channel.get() < 0) return false;
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    size_t size = strlen(name);
    if (!size || size >= sizeof(addr.sun_path)) { errno = EINVAL; return false; }
    memcpy(addr.sun_path + 1, name, size);
    if (connect(channel.get(), reinterpret_cast<sockaddr*>(&addr),
                offsetof(sockaddr_un, sun_path) + 1 + size)) return false;
    ucred peer{};
    socklen_t length = sizeof(peer);
    if (getsockopt(channel.get(), SOL_SOCKET, SO_PEERCRED, &peer, &length)) return false;
    if (length != sizeof(peer) || peer.uid != 0 || peer.pid != getppid()) {
        errno = EPERM;
        return false;
    }
    char ready = 1;
    iovec data{&ready, 1};
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(tun))]{};
    msghdr msg{};
    msg.msg_iov = &data;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);
    auto* c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(tun));
    memcpy(CMSG_DATA(c), &tun, sizeof(tun));
    return sendmsg(channel.get(), &msg, MSG_NOSIGNAL) == 1;
}
}

int createTun(const char* device, const char* ipv4, const char* ipv6, const char* recipient) {
    if (!validInterfaceName(device)) {
        fputs("接口名无效\n", stderr);
        return 1;
    }
    if (if_nametoindex(device) != 0) {
        fprintf(stderr, "接口名已存在：%s\n", device);
        return 1;
    }
    Fd tun(open("/dev/tun", O_RDWR | O_CLOEXEC));
    ifreq req{};
    memcpy(req.ifr_name, device, strlen(device) + 1);
    req.ifr_flags = static_cast<short>(IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL);
    if (tun.get() < 0 || ioctl(tun.get(), TUNSETIFF, &req)) {
        if (errno == EEXIST) {
            fprintf(stderr, "接口名已存在：%s\n", device);
        } else {
            perror("create TUN");
        }
        return 1;
    }
    if (!configure(device, ipv4, ipv6)) {
        perror("configure TUN");
        return 1;
    }
    if (!handOff(tun.get(), recipient)) {
        perror("transfer TUN");
        return 1;
    }
    return 0;
}
