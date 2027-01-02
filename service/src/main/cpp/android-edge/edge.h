#pragma once

#include <unistd.h>

class Fd {
public:
    explicit Fd(int n = -1) : fd(n) {}
    ~Fd() { if (fd >= 0) close(fd); }
    Fd(const Fd&) = delete;
    Fd& operator=(const Fd&) = delete;
    Fd(Fd&& other) noexcept : fd(other.fd) { other.fd = -1; }
    Fd& operator=(Fd&& other) noexcept {
        if (this != &other) {
            if (fd >= 0) close(fd);
            fd = other.fd;
            other.fd = -1;
        }
        return *this;
    }
    int get() const { return fd; }
private:
    int fd;
};

int createTun(const char* device, const char* ipv4, const char* ipv6, const char* recipient);
int convert();
int radioEdge(bool hotspot, const char* mountPid, const char* root, const char* dir, const char* hostPath);
