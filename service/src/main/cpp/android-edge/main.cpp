#include "edge.h"

#include <charconv>
#include <csignal>
#include <cstdio>
#include <cstring>
#include <grp.h>
#include <limits>

static bool assumeAppIdentity(const char* value) {
    uid_t uid = 0;
    const char* end = value + strlen(value);
    auto result = std::from_chars(value, end, uid);
    if (result.ec != std::errc{} || result.ptr != end || uid < 10000 ||
        uid > std::numeric_limits<int>::max()) return false;

    // Do this before starting lwIP or opening any network socket.
    const gid_t inet = 3003;
    if (getuid() == 0 && (setgroups(1, &inet) || setgid(uid) || setuid(uid))) return false;
    return getuid() == uid && geteuid() == uid && getgid() == uid && getegid() == uid;
}

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    if (argc == 6 && getuid() == 0 && (!strcmp(argv[1], "station") || !strcmp(argv[1], "hotspot"))) {
        return radioEdge(!strcmp(argv[1], "hotspot"), argv[2], argv[3], argv[4], argv[5]);
    }
    if (argc == 5 && !strcmp(argv[1], "access") && getuid() == 0) {
        return createTun(argv[2], argv[3], argv[4]);
    }
    if (argc == 3 && !strcmp(argv[1], "convert")) {
        if (!assumeAppIdentity(argv[2])) {
            fputs("Invalid application identity or privilege drop failed\n", stderr);
            return 1;
        }
        return convert();
    }
    fputs("Invalid network component invocation\n", stderr);
    return 1;
}
