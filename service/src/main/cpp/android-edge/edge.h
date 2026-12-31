#pragma once

#include <unistd.h>

class Fd {
public:
    explicit Fd(int n = -1) : fd(n) {}
    ~Fd() { if (fd >= 0) close(fd); }
    Fd(const Fd&) = delete;
    Fd& operator=(const Fd&) = delete;
    int get() const { return fd; }
private:
    int fd;
};

int createTun(const char* ipv4, const char* ipv6, const char* recipient);
int convert();
