#include "edge.h"

#include <charconv>
#include <csignal>
#include <cstdio>
#include <cstring>
#include <grp.h>
#include <limits>
#include <sys/prctl.h>
#include <sys/types.h>
#include <unistd.h>

static bool assumeAppIdentity(const char* value) {
    uid_t uid = 0;
    const char* end = value + strlen(value);
    auto result = std::from_chars(value, end, uid);
    if (result.ec != std::errc{} || result.ptr != end || uid < 1000 ||
        uid > std::numeric_limits<int>::max()) return false;

    // Drop real, effective and saved root before starting lwIP or opening any socket.
    // Only the standard inet group remains so the socket still reaches Android's network stack.
    const gid_t inet = 3003;
    if (getuid() == 0 && (setgroups(1, &inet) || setresgid(uid, uid, uid) ||
                          setresuid(uid, uid, uid))) return false;
    uid_t ruid, euid, suid;
    gid_t rgid, egid, sgid;
    if (getresuid(&ruid, &euid, &suid) || getresgid(&rgid, &egid, &sgid) ||
        ruid != uid || euid != uid || suid != uid ||
        rgid != uid || egid != uid || sgid != uid) return false;
    // Prevent processes sharing the target UID from ptracing or dumping this binary.
    if (prctl(PR_SET_DUMPABLE, 0, 0, 0, 0) != 0) return false;
    return true;
}

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    if (argc == 6 && getuid() == 0 && (!strcmp(argv[1], "station") || !strcmp(argv[1], "hotspot"))) {
        return radioEdge(!strcmp(argv[1], "hotspot"), argv[2], argv[3], argv[4], argv[5]);
    }
    if (argc == 6 && !strcmp(argv[1], "access") && getuid() == 0) {
        return createTun(argv[2], argv[3], argv[4], argv[5]);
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
