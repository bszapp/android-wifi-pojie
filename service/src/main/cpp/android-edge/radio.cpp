#include "radio.h"
#include <net/if.h>
#include <sched.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>

namespace radio {
volatile sig_atomic_t stopped = 0;

static Fd fifo(const string& file, int mode) {
    Fd fd(checked(open(file.c_str(), mode | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC), file));
    struct stat st{};
    require(!fstat(fd.get(), &st) && S_ISFIFO(st.st_mode), "无效网卡管道");
    return fd;
}

static bool waitFd(int fd, short events, Clock::time_point until) {
    pollfd item{fd, events, 0};
    while (!stopped && Clock::now() < until) {
        int n = poll(&item, 1, 100);
        if (n < 0 && errno == EINTR) continue;
        checked(n, "poll");
        if (n) return (item.revents & events) != 0;
    }
    return false;
}

Channel::Channel(const string& path, bool hotspot)
    : dir(path), ap(hotspot), rx(fifo(dir+"/rx", O_WRONLY)), tx(fifo(dir+"/tx", O_RDONLY)) {
    auto control = fifo(dir+"/control", O_RDONLY);
    auto until = Clock::now() + 6s;
    string line;
    while (line.empty() || line.back() != '\n') {
        require(waitFd(control.get(), POLLIN, until), "读取网卡配置超时");
        char buf[4096];
        auto n = read(control.get(), buf, sizeof(buf));
        require(n > 0 && line.size() + n <= 1024*1024, "网卡配置无效");
        line.append(buf, n);
    }
    cfg = Json::parse(line);
    require(cfg.at("mode") == (ap ? "ap" : "station"), "网卡工作模式不符");
    iface = cfg.at("iface").get<string>();
    require(!iface.empty() && iface.size() < IFNAMSIZ && iface != "." && iface != ".." &&
            iface.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_.") == string::npos &&
            if_nametoindex(iface.c_str()), "无效网卡");
    forward = cfg.value("forward", true);
    policy = cfg.value("access", Json::object());
}

void Channel::send(const uint8_t* data, size_t size) {
    require(size && size <= 65535, "网卡消息长度异常");
    Bytes frame{uint8_t(size >> 8), uint8_t(size)};
    frame.insert(frame.end(), data, data + size);
    const auto deadline = Clock::now() + 3s;
    for (size_t sent = 0; sent < frame.size();) {
        auto n = write(rx.get(), frame.data()+sent, frame.size()-sent);
        if (n < 0 && (errno == EAGAIN || errno == EINTR)) {
            require(waitFd(rx.get(), POLLOUT, deadline), "写入网卡通道超时");
        } else {
            require(n > 0, "网卡通道已关闭");
            sent += n;
        }
    }
}

void Channel::event(const Json& message) {
    string text = message.dump(-1, ' ', false, Json::error_handler_t::replace);
    send(reinterpret_cast<const uint8_t*>(text.data()), text.size());
}

// One owner reads the FIFO. While waiting for a router reply, queue unrelated
// commands and data without re-entering the packet handler.
void Channel::readEvents() {
    uint8_t buf[65536];
    auto n = read(tx.get(), buf, sizeof(buf));
    if (n < 0 && (errno == EINTR || errno == EAGAIN)) return;
    require(n > 0, "网卡服务已断开");
    input.insert(input.end(), buf, buf+n);
    size_t off = 0;
    while (input.size() >= off+2) {
        size_t length = (input[off]<<8) | input[off+1];
        if (input.size() < off+2+length) break;
        off += 2;
        auto begin = input.begin()+off;
        if (length && *begin == '{') {
            auto e = Json::parse(begin, begin+length);
            if (e.contains("op")) {
                if (e["op"] == "forward") forward = e.at("active").get<bool>();
                else actions.emplace_back(std::move(e));
            } else if (e.value("id", 0) == sequence) reply = std::move(e);
        } else if (length && frames.size() < 512) frames.emplace_back(begin, begin+length);
        off += length;
    }
    input.erase(input.begin(), input.begin()+off);
}

Json Channel::ask(const string& op, Json data) {
    if (sequence == INT_MAX) sequence = 0;
    data["id"] = ++sequence;
    data["op"] = op;
    reply = nullptr;
    event(data);
    auto deadline = Clock::now() + 3s;
    while (reply.is_null()) {
        require(waitFd(tx.get(), POLLIN, deadline), "网卡控制请求超时");
        readEvents();
    }
    if (reply.contains("error")) throw std::invalid_argument(reply.at("error").get<string>());
    return std::move(reply);
}

string run(const std::vector<string>& args) {
    std::vector<char*> argv;
    for (auto& a : args) argv.push_back(const_cast<char*>(a.c_str()));
    argv.push_back(nullptr);
    int pipes[2];
    checked(pipe2(pipes, O_CLOEXEC), "pipe");
    Fd input(pipes[0]), output(pipes[1]);
    pid_t child = checked(fork(), args.front());
    if (!child) {
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        dup2(output.get(), STDOUT_FILENO);
        dup2(output.get(), STDERR_FILENO);
        execvp(argv.front(), argv.data());
        _exit(127);
    }
    output = Fd();
    string text;
    char buf[2048];
    while (true) {
        auto count = read(input.get(), buf, sizeof(buf));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) break;
        text.append(buf, count);
    }
    int status = 0;
    while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    require(WIFEXITED(status) && WEXITSTATUS(status)==0, args.front()+" 执行失败 "+text);
    return text;
}

static void finish(int) { stopped = 1; }
}

int radioEdge(bool hotspot, const char* mountPid, const char* root, const char* dir, const char* hostPath) {
    using namespace radio;
    try {
        struct sigaction sa{};
        sa.sa_handler = finish;
        for (int sig : {SIGTERM, SIGINT, SIGHUP}) sigaction(sig, &sa, nullptr);
        checked(prctl(PR_SET_PDEATHSIG, SIGTERM), "prctl");
        require(getppid() != 1 && *mountPid && strspn(mountPid,"0123456789")==strlen(mountPid) &&
                *root == '/' && !strncmp(dir, "/tmp/wlantool-ipc/", 18), "无效网卡会话");
        {
            string path = string("/proc/")+mountPid+"/ns/mnt";
            Fd ns(checked(open(path.c_str(), O_RDONLY|O_CLOEXEC), "mount namespace"));
            checked(syscall(SYS_setns, ns.get(), CLONE_NEWNS), "setns");
        }
        checked(chroot(root), "chroot");
        checked(chdir("/wlantool"), "chdir");
        umask(0077);
        setenv("PATH", (string("/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:")+hostPath).c_str(), 1);
        Channel bus(dir, hotspot);
        try {
            route(bus);
        } catch (const std::exception& err) {
            if (!stopped) bus.event({{"op","error"},{"reason",err.what()}});
            throw;
        }
    } catch (const std::exception& err) {
        if (stopped) return 0;
        fprintf(stderr, "%s\n", err.what());
        return 1;
    }
    return 0;
}
