#include "quota_vfs.h"

#include <sqlite3.h>
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstddef>
#include <cstring>
#include <filesystem>
#include <fcntl.h>
#include <map>
#include <mutex>
#include <stdexcept>
#include <string_view>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

namespace pcap {
namespace {
uint64_t allocated(uint64_t size) {
    return size > UINT64_MAX - 4095 ? UINT64_MAX : (size + 4095) / 4096 * 4096;
}
bool available_space(const std::string &directory, uint64_t &bytes) {
    struct statvfs status{};
    if (statvfs(directory.c_str(), &status) != 0) return false;
    uint64_t block = status.f_frsize ? status.f_frsize : status.f_bsize;
    if (!block) return false;
    bytes = uint64_t(status.f_bavail) > UINT64_MAX / block ? UINT64_MAX : uint64_t(status.f_bavail) * block;
    return true;
}
constexpr size_t alignment = alignof(std::max_align_t);
constexpr int journal_buffer_size = 64 * 1024;
struct QuotaFile {
    sqlite3_file base;
    sqlite3_file *real;
    QuotaVfs::Impl *owner;
    char *path;
    unsigned char *journal;
    sqlite3_int64 journal_size, pending_offset;
    int pending;
};
constexpr size_t file_offset = (sizeof(QuotaFile) + alignment - 1) / alignment * alignment;
QuotaFile *qf(sqlite3_file *file) { return reinterpret_cast<QuotaFile *>(file); }
}

struct QuotaVfs::Impl {
    sqlite3_vfs vfs{};
    sqlite3_vfs *real = nullptr;
    std::string root, id;
    uint64_t cap = 0, total = 0;
    bool dynamic = false;
    QuotaVfs::AvailableSpace available;
    std::map<std::string, uint64_t, std::less<>> sizes;
    std::mutex mutex;
    int lock = -1;
    uint64_t denied_request = 0, denied_total = 0, denied_previous = 0;
    bool denied_journal = false;

    bool refresh() {
        if (!dynamic) return true;
        uint64_t free = 0;
        try { if (!available(root, free)) return false; }
        catch (...) { return false; }
        cap = free > UINT64_MAX - total ? UINT64_MAX : total + free;
        return true;
    }
    void account(const char *path, uint64_t size) {
        auto it = sizes.find(path);
        if (it == sizes.end()) return;
        size = allocated(size);
        total = total - it->second + size;
        it->second = size;
    }
    int resize(const char *path, uint64_t size) {
        size = allocated(size);
        auto it = sizes.find(path);
        if (it == sizes.end()) return SQLITE_IOERR_WRITE;
        uint64_t previous = it->second;
        if (size > previous) {
            if (!refresh()) return SQLITE_IOERR_FSTAT;
            if (total > cap || size - previous > cap - total) {
                denied_request = size; denied_total = total; denied_previous = previous;
                denied_journal = std::strstr(path, "-journal") != nullptr;
                return SQLITE_FULL;
            }
        }
        account(path, size);
        return SQLITE_OK;
    }
};

namespace {
// SQLite writes rollback page numbers, data and checksums separately. Combine only
// contiguous overwrites inside an existing journal. Its header and all extensions
// stay synchronous with xWrite, and SQLite's sync barriers are never deferred.
int drain_journal(QuotaFile *f) {
    if (!f->pending) return SQLITE_OK;
    int count = f->pending;
    f->pending = 0;
    return f->real->pMethods->xWrite(f->real, f->journal, count, f->pending_offset);
}
int close_file(sqlite3_file *file) {
    auto *f = qf(file);
    int flushed = drain_journal(f);
    int result = f->real->pMethods->xClose(f->real);
    sqlite3_free(f->journal);
    sqlite3_free(f->path);
    f->base.pMethods = nullptr;
    return flushed == SQLITE_OK ? result : flushed;
}
int read_file(sqlite3_file *file, void *data, int count, sqlite3_int64 offset) {
    auto *f = qf(file);
    int result = drain_journal(f);
    return result == SQLITE_OK ? f->real->pMethods->xRead(f->real, data, count, offset) : result;
}
int write_file(sqlite3_file *file, const void *data, int count, sqlite3_int64 offset) {
    auto *f = qf(file);
    if (count < 0 || offset < 0 || offset > INT64_MAX - count) return SQLITE_IOERR_WRITE;
    if (f->journal) {
        const bool overwrite = offset > 0 && count > 0 && count <= journal_buffer_size && offset + count <= f->journal_size;
        if (f->pending && (!overwrite || offset != f->pending_offset + f->pending || count > journal_buffer_size - f->pending)) {
            int result = drain_journal(f);
            if (result != SQLITE_OK) return result;
        }
        if (overwrite) {
            if (!f->pending) f->pending_offset = offset;
            std::memcpy(f->journal + f->pending, data, size_t(count));
            f->pending += count;
            return SQLITE_OK;
        }
    }
    std::lock_guard<std::mutex> lock(f->owner->mutex);
    auto it = f->owner->sizes.find(f->path);
    if (it == f->owner->sizes.end()) return SQLITE_IOERR_WRITE;
    int resized = f->owner->resize(f->path, std::max(it->second, uint64_t(offset) + uint64_t(count)));
    if (resized != SQLITE_OK) return resized;
    int result = f->real->pMethods->xWrite(f->real, data, count, offset);
    if (result == SQLITE_OK && f->journal) f->journal_size = std::max(f->journal_size, offset + count);
    if (result != SQLITE_OK) {
        sqlite3_int64 size = 0;
        if (f->real->pMethods->xFileSize(f->real, &size) == SQLITE_OK) f->owner->account(f->path, uint64_t(size));
    }
    return result;
}
int truncate_file(sqlite3_file *file, sqlite3_int64 size) {
    if (size < 0) return SQLITE_IOERR_TRUNCATE;
    auto *f = qf(file);
    int flushed = drain_journal(f);
    if (flushed != SQLITE_OK) return flushed;
    std::lock_guard<std::mutex> lock(f->owner->mutex);
    auto it = f->owner->sizes.find(f->path);
    if (it == f->owner->sizes.end()) return SQLITE_IOERR_TRUNCATE;
    uint64_t previous = it->second;
    int resized = f->owner->resize(f->path, uint64_t(size));
    if (resized != SQLITE_OK) return resized;
    int result = f->real->pMethods->xTruncate(f->real, size);
    if (result != SQLITE_OK) f->owner->account(f->path, previous);
    else if (f->journal) f->journal_size = size;
    return result;
}
int sync_file(sqlite3_file *file, int flags) {
    auto *f = qf(file);
    int result = drain_journal(f);
    return result == SQLITE_OK ? f->real->pMethods->xSync(f->real, flags) : result;
}
int size_file(sqlite3_file *file, sqlite3_int64 *size) { auto *f = qf(file); return f->real->pMethods->xFileSize(f->real, size); }
int lock_file(sqlite3_file *file, int level) { auto *f = qf(file); return f->real->pMethods->xLock(f->real, level); }
int unlock_file(sqlite3_file *file, int level) { auto *f = qf(file); return f->real->pMethods->xUnlock(f->real, level); }
int reserved_file(sqlite3_file *file, int *value) { auto *f = qf(file); return f->real->pMethods->xCheckReservedLock(f->real, value); }
int control_file(sqlite3_file *file, int op, void *value) {
    if (op == SQLITE_FCNTL_SIZE_HINT || op == SQLITE_FCNTL_CHUNK_SIZE) return SQLITE_OK;
    auto *f = qf(file); return f->real->pMethods->xFileControl(f->real, op, value);
}
int sector_file(sqlite3_file *file) { auto *f = qf(file); return f->real->pMethods->xSectorSize(f->real); }
int device_file(sqlite3_file *file) { auto *f = qf(file); return f->real->pMethods->xDeviceCharacteristics(f->real); }
const sqlite3_io_methods methods = {
    1, close_file, read_file, write_file, truncate_file, sync_file, size_file,
    lock_file, unlock_file, reserved_file, control_file, sector_file, device_file,
    nullptr, nullptr, nullptr, nullptr, nullptr, nullptr,
};

QuotaVfs::Impl *owner(sqlite3_vfs *vfs) { return static_cast<QuotaVfs::Impl *>(vfs->pAppData); }
int open_file(sqlite3_vfs *vfs, const char *path, sqlite3_file *file, int flags, int *out_flags) {
    auto *state = owner(vfs);
    if (!path || std::string_view(path).substr(0, state->root.size() + 1) != state->root + "/") return SQLITE_CANTOPEN;
    if (std::filesystem::path(path).lexically_normal().string() != path) return SQLITE_CANTOPEN;
    auto *f = qf(file);
    std::memset(f, 0, sizeof(*f));
    f->owner = state;
    f->real = reinterpret_cast<sqlite3_file *>(reinterpret_cast<char *>(file) + file_offset);
    f->path = sqlite3_mprintf("%s", path);
    if (!f->path) return SQLITE_NOMEM;
    int result = state->real->xOpen(state->real, path, f->real, flags, out_flags);
    if (result != SQLITE_OK) { sqlite3_free(f->path); return result; }
    sqlite3_int64 size = 0;
    result = f->real->pMethods->xFileSize(f->real, &size);
    try {
        std::lock_guard<std::mutex> lock(state->mutex);
        if (result == SQLITE_OK && state->sizes.find(path) == state->sizes.end()) {
            uint64_t used = allocated(uint64_t(size));
            if (used > UINT64_MAX - state->total) result = SQLITE_FULL;
            else if (!state->dynamic && (state->total > state->cap || used > state->cap - state->total)) result = SQLITE_FULL;
            else { state->sizes.emplace(path, used); state->total += used; }
        }
    } catch (...) { result = SQLITE_NOMEM; }
    if (result != SQLITE_OK) { f->real->pMethods->xClose(f->real); sqlite3_free(f->path); return result; }
    if (state->dynamic && (flags & SQLITE_OPEN_MAIN_JOURNAL)) {
        // A failed optional allocation falls back to the unbuffered VFS.
        f->journal = static_cast<unsigned char *>(sqlite3_malloc(journal_buffer_size));
        f->journal_size = size;
    }
    f->base.pMethods = &methods;
    return SQLITE_OK;
}
int delete_file(sqlite3_vfs *vfs, const char *path, int sync) {
    auto *state = owner(vfs);
    std::lock_guard<std::mutex> lock(state->mutex);
    int result = state->real->xDelete(state->real, path, sync);
    if (result == SQLITE_OK) {
        auto it = state->sizes.find(path);
        if (it != state->sizes.end()) { state->total -= it->second; state->sizes.erase(it); }
    }
    return result;
}
int access_file(sqlite3_vfs *vfs, const char *path, int flags, int *value) { auto *s = owner(vfs); return s->real->xAccess(s->real, path, flags, value); }
int full_path(sqlite3_vfs *vfs, const char *path, int size, char *value) { auto *s = owner(vfs); return s->real->xFullPathname(s->real, path, size, value); }
int random_bytes(sqlite3_vfs *vfs, int size, char *value) { auto *s = owner(vfs); return s->real->xRandomness(s->real, size, value); }
int sleep_vfs(sqlite3_vfs *vfs, int micros) { auto *s = owner(vfs); return s->real->xSleep(s->real, micros); }
int current_time(sqlite3_vfs *vfs, double *value) { auto *s = owner(vfs); return s->real->xCurrentTime(s->real, value); }
int current_time64(sqlite3_vfs *vfs, sqlite3_int64 *value) { auto *s = owner(vfs); return s->real->xCurrentTimeInt64(s->real, value); }
int last_error(sqlite3_vfs *vfs, int size, char *value) { auto *s = owner(vfs); return s->real->xGetLastError ? s->real->xGetLastError(s->real, size, value) : 0; }
}

QuotaVfs::QuotaVfs(const std::string &directory, uint64_t limit, AvailableSpace available) : impl_(std::make_unique<Impl>()) {
    if (limit && limit < 1024 * 1024) throw std::invalid_argument("fixed disk quota must be at least 1 MiB");
    if (sqlite3_initialize() != SQLITE_OK) throw std::runtime_error("cannot initialize SQLite");
    auto &s = *impl_;
    std::filesystem::create_directories(directory);
    s.root = std::filesystem::canonical(directory).string();
    s.cap = limit;
    s.dynamic = limit == 0;
    s.available = available ? std::move(available) : available_space;
    for (const auto &item : std::filesystem::directory_iterator(s.root)) {
        if (!item.is_regular_file() || item.is_symlink()) throw std::invalid_argument("session directory must contain regular files only");
        uint64_t size = allocated(item.file_size());
        if (size > UINT64_MAX - s.total || (!s.dynamic && (s.total > limit || size > limit - s.total))) throw std::invalid_argument("existing session exceeds disk quota");
        s.sizes.emplace(item.path().string(), size); s.total += size;
    }
    if (!s.refresh()) throw std::runtime_error("cannot read session filesystem available space");
    s.lock = ::open((s.root + "/session.lock").c_str(), O_CREAT | O_RDWR | O_CLOEXEC, 0600);
    if (s.lock < 0) throw std::runtime_error("cannot open session lock");
    if (flock(s.lock, LOCK_EX | LOCK_NB) != 0) { ::close(s.lock); s.lock = -1; throw std::runtime_error("session is already open"); }
    static std::atomic<uint64_t> next{0};
    s.id = "pcapparser-quota-" + std::to_string(++next);
    s.real = sqlite3_vfs_find(nullptr);
    if (!s.real) { ::close(s.lock); s.lock = -1; throw std::runtime_error("SQLite file VFS is unavailable"); }
    s.vfs = *s.real;
    s.vfs.iVersion = 2; s.vfs.zName = s.id.c_str(); s.vfs.pNext = nullptr;
    s.vfs.szOsFile = int(file_offset) + s.real->szOsFile;
    s.vfs.pAppData = &s;
    s.vfs.xOpen = open_file; s.vfs.xDelete = delete_file; s.vfs.xAccess = access_file;
    s.vfs.xFullPathname = full_path; s.vfs.xRandomness = random_bytes; s.vfs.xSleep = sleep_vfs;
    s.vfs.xCurrentTime = current_time; s.vfs.xCurrentTimeInt64 = current_time64; s.vfs.xGetLastError = last_error;
    s.vfs.xDlOpen = nullptr; s.vfs.xDlError = nullptr; s.vfs.xDlSym = nullptr; s.vfs.xDlClose = nullptr;
    if (sqlite3_vfs_register(&s.vfs, 0) != SQLITE_OK) { ::close(s.lock); s.lock = -1; throw std::runtime_error("cannot register quota VFS"); }
}
QuotaVfs::~QuotaVfs() {
    if (impl_) { sqlite3_vfs_unregister(&impl_->vfs); if (impl_->lock >= 0) ::close(impl_->lock); }
}
const char *QuotaVfs::name() const { return impl_->id.c_str(); }
const std::string &QuotaVfs::directory() const { return impl_->root; }
uint64_t QuotaVfs::used() const { std::lock_guard<std::mutex> lock(impl_->mutex); return impl_->total; }
uint64_t QuotaVfs::limit() const {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    if (!impl_->refresh()) throw std::runtime_error("cannot read session filesystem available space");
    return impl_->cap;
}
bool QuotaVfs::dynamic() const { return impl_->dynamic; }
std::string QuotaVfs::last_full() const {
    std::lock_guard<std::mutex> lock(impl_->mutex);
    return std::string(impl_->denied_journal ? "journal" : "database") + " requested=" + std::to_string(impl_->denied_request) +
        " previous=" + std::to_string(impl_->denied_previous) + " total=" + std::to_string(impl_->denied_total) + " cap=" + std::to_string(impl_->cap);
}
}
