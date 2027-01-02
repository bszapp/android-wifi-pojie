#pragma once
#include "wire.h"
#include <atomic>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <thread>
#include <tuple>
#include <fcntl.h>
#include <unistd.h>

namespace pcap {
// File-backed queues keep only offsets for excluded frames. The descriptor is
// retained until its last outstanding offset has been submitted.
class InputQueue {
public:
    struct Count { int64_t packets = 0, bytes = 0; };
    // For control frames the two addresses are RA and TA, resolved against known APs at publication.
    using Key = std::tuple<uint64_t,uint64_t,std::string>;
    using Totals = std::map<Key,Count>;
private:
    struct File {
        int fd;
        explicit File(int value) : fd(value) { if (fd < 0) throw std::runtime_error("cannot retain input file"); }
        ~File() { ::close(fd); }
    };
    struct Entry {
        uint64_t order, source, timestamp;
        uint32_t link, original;
        std::shared_ptr<File> file;
        int64_t offset;
        size_t length;
        uint32_t frame_size;
    };
    struct Queue {
        std::deque<Entry> items;
        int64_t bytes = 0, frame_bytes = 0;
        Count total;
        bool enabled = true;
    };
    Queue *submitting_ = nullptr;
    Totals counts_;
    bool dirty_ = false;
    static uint64_t address(View header, size_t pos) {
        if (header.size < pos + 6 || (header[pos] & 1)) return 0;
        uint64_t result = 0;
        for (unsigned i=0; i<6; ++i) result = (result << 8) | header[pos+i];
        return result;
    }
    void attribute(View header, const std::string &type, uint32_t size) {
        if (header.size < 10 || type == "other.unclassified") return;
        const unsigned kind = (header[0] >> 2) & 3;
        const auto a1 = address(header, 4), a2 = address(header, 10);
        uint64_t ap = 0, device = 0;
        if (kind == 0) {
            ap = address(header, 16);
            device = a2 && a2 != ap ? a2 : a1;
        } else if (kind == 2) {
            switch (header[1] & 3) {
                case 0: ap = address(header, 16); break;
                case 1: ap = a1; device = a2; break;
                case 2: ap = a2; device = a1; break;
            }
        } else if (kind == 1) {
            ap = a1 ? a1 : a2;
            device = a1 ? a2 : 0;
        }
        if (!ap) return;
        auto &count = counts_[{ap, device == ap ? 0 : device, type}];
        ++count.packets;
        count.bytes += size;
    }
    std::string directory_, error_;
    std::map<std::string, Queue> queues_;
    std::map<std::pair<uint64_t,int>,std::weak_ptr<File>> files_;
    std::weak_ptr<File> spool_;
    std::set<std::string> types_;
    bool scoped_ = false, closed_ = false;
    uint64_t order_ = 0;
    int64_t pending_ = 0, active_ = 0;
    std::mutex mutex_;
    std::condition_variable ready_;
    std::thread worker_;
    std::function<void(const Packet &)> deliver_;
    std::function<void()> finish_, changed_;
    std::shared_ptr<File> retain(uint64_t source, int fd, int64_t &offset, View bytes) {
        if (fd >= 0 && offset >= 0) {
            auto &ref = files_[{source, fd}];
            auto file = ref.lock();
            if (!file) ref = file = std::make_shared<File>(fcntl(fd, F_DUPFD_CLOEXEC, 0));
            return file;
        }
        auto file = spool_.lock();
        if (!file) {
            std::string path = directory_ + "/input-XXXXXX";
            file = std::make_shared<File>(mkstemp(path.data()));
            unlink(path.c_str());
            spool_ = file;
        }
        offset = lseek(file->fd, 0, SEEK_END);
        if (offset < 0) throw std::runtime_error("cannot seek input cache");
        for (size_t pos = 0; pos < bytes.size;) {
            auto n = write(file->fd, bytes.data + pos, bytes.size - pos);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) throw std::runtime_error("cannot write input cache");
            pos += size_t(n);
        }
        return file;
    }
    void run() {
        std::unique_lock<std::mutex> lock(mutex_);
        for (;;) {
            ready_.wait(lock,[&]{ return closed_ || (active_ && error_.empty()); });
            if (closed_) return;
            Queue *next = nullptr;
            for (auto &entry : queues_) {
                auto &q = entry.second;
                if (q.enabled && !q.items.empty() && (!next || q.items.front().order < next->items.front().order)) next = &q;
            }
            const auto item = next->items.front();
            const auto generation = generation_;
            lock.unlock();
            try {
                Packet packet{item.source,item.timestamp,item.link,item.original,Bytes(item.length)};
                for (size_t pos = 0; pos < item.length;) {
                    auto n = pread(item.file->fd,packet.bytes.data()+pos,item.length-pos,item.offset+pos);
                    if (n < 0 && errno == EINTR) continue;
                    if (n <= 0) throw std::runtime_error("truncated input");
                    pos += size_t(n);
                }
                std::lock_guard<std::mutex> gate(submission);
                lock.lock();
                if (closed_ || generation != generation_ || !next->enabled) continue;
                submitting_ = next;
                packet.queued = true;
                lock.unlock();
                deliver_(packet);
                lock.lock();
                if (!active_) {
                    lock.unlock();
                    finish_();
                    changed_();
                    lock.lock();
                }
            } catch (const std::exception &e) {
                if (!lock.owns_lock()) lock.lock();
                if (generation == generation_) error_ = e.what();
                lock.unlock();
                changed_();
                lock.lock();
            }
        }
    }
    uint64_t generation_ = 0;
public:
    std::mutex submission;
    InputQueue(std::string dir, std::function<void(const Packet &)> deliver,
        std::function<void()> finish, std::function<void()> changed)
        : directory_(std::move(dir)), deliver_(std::move(deliver)), finish_(std::move(finish)), changed_(std::move(changed)) {}
    void stop() {
        { std::lock_guard<std::mutex> lock(mutex_); closed_ = true; }
        ready_.notify_all();
        if (worker_.joinable()) worker_.join();
    }
    ~InputQueue() { stop(); }
    void reset() {
        std::lock_guard<std::mutex> lock(mutex_);
        ++generation_;
        queues_.clear(); files_.clear(); spool_.reset();
        active_ = pending_ = 0; error_.clear();
        counts_.clear(); submitting_ = nullptr; dirty_ = false;
    }
    // Called while holding the parser lock. A snapshot cannot include a row in both
    // the retained and the pending totals during the handoff.
    void accepted() {
        std::lock_guard<std::mutex> lock(mutex_);
        auto &item = submitting_->items.front();
        const auto size = int64_t(item.length) + 16;
        submitting_->frame_bytes -= item.frame_size;
        submitting_->bytes -= size;
        pending_ -= size; active_ -= size;
        submitting_->items.pop_front();
        submitting_ = nullptr;
    }
    Totals take_counts() {
        std::lock_guard<std::mutex> lock(mutex_);
        dirty_ = false;
        Totals result;
        result.swap(counts_);
        return result;
    }
    void restore_counts(const Totals &batch) {
        std::lock_guard<std::mutex> lock(mutex_);
        for (auto &[key, count] : batch) {
            auto &target = counts_[key];
            target.packets += count.packets; target.bytes += count.bytes;
        }
    }
    void seed(const std::string &type, int64_t packets, int64_t bytes) {
        std::lock_guard<std::mutex> lock(mutex_);
        queues_[type].total = {packets, bytes};
    }
    void configure(const std::set<std::string> &types) {
        std::lock_guard<std::mutex> lock(mutex_);
        scoped_ = true; types_ = types;
        active_ = 0; error_.clear();
        for (auto &entry : queues_) {
            auto &q = entry.second;
            q.enabled = types.count(entry.first);
            if (q.enabled) active_ += q.bytes;
        }
        if (active_) ready_.notify_one();
    }
    bool offer(const std::string &type, uint64_t source, uint64_t ts, uint32_t link, uint32_t original,
               int fd, int64_t offset, View bytes, size_t captured, bool defer) {
        std::unique_lock<std::mutex> gate(submission, std::defer_lock);
        if (!defer) gate.lock();
        std::unique_lock<std::mutex> lock(mutex_);
        auto &q = queues_[type];
        q.enabled = !scoped_ || types_.count(type);
        size_t start = 0;
        if (link == 127 && bytes.size >= 8 && bytes[0] == 0) {
            size_t rt = le16(bytes,2);
            if (rt >= 8 && rt <= bytes.size) start = rt;
        }
        const uint32_t size_on_air = uint32_t(captured - start);
        if (!defer && q.enabled && q.items.empty()) {
            ++q.total.packets; q.total.bytes += size_on_air;
            lock.unlock();
            deliver_(Packet{source,ts,link,original,bytes.copy()});
            return true;
        }
        auto file = retain(source,fd,offset,bytes);
        if (!worker_.joinable()) worker_ = std::thread([this]{ run(); });
        q.items.push_back({++order_,source,ts,link,original,std::move(file),offset,captured,size_on_air});
        ++q.total.packets; q.total.bytes += size_on_air;
        q.frame_bytes += size_on_air;
        attribute(bytes.sub(start), type, size_on_air);
        auto size = int64_t(captured)+16;
        q.bytes += size; pending_ += size;
        if (q.enabled) { active_ += size; ready_.notify_one(); }
        const bool notify = !dirty_;
        dirty_ = true;
        lock.unlock();
        if (notify) changed_();
        return false;
    }
    bool replaying() {
        std::lock_guard<std::mutex> lock(mutex_);
        return active_ > 0 && error_.empty();
    }
    void snapshot(Json &result, bool totals = false) {
        std::lock_guard<std::mutex> lock(mutex_);
        result["activeBytes"] = active_;
        result["pendingBytes"] = pending_;
        result["inputError"] = error_;
        if (!totals) return;
        int64_t packets = 0, skipped = 0;
        auto &sizes = result["frameBytes"] = Json::object();
        auto &counts = result["framePackets"] = Json::object();
        for (auto &[type, queue] : queues_) {
            packets += int64_t(queue.items.size());
            if (!queue.enabled) skipped += queue.frame_bytes;
            sizes[type] = queue.total.bytes;
            counts[type] = queue.total.packets;
        }
        result["skippedBytes"] = skipped;
        result["totalPackets"] = result.at("retainedPackets").get<int64_t>() + packets;
        result["totalCaptureBytes"] = result.at("retainedCaptureBytes").get<int64_t>() + pending_;
    }
};
}
