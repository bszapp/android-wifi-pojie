#include "store.h"

#include <algorithm>
#include <array>
#include <cstddef>
#include <filesystem>
#include <iostream>
#include <stdexcept>
#include <sys/statvfs.h>
#include <unistd.h>
#include <vector>

using namespace pcap;
namespace {
constexpr uint64_t mib = 1024 * 1024;
void expect(bool value, const char *message) { if (!value) throw std::runtime_error(message); }
struct Directory {
    std::string path;
    Directory() {
        char pattern[] = "/var/tmp/pcapparser-quota-XXXXXX";
        const char *created = mkdtemp(pattern);
        if (!created) throw std::runtime_error("mkdtemp failed");
        path = created;
    }
};
uint64_t used(const std::string &directory) {
    uint64_t total = 0;
    for (const auto &file : std::filesystem::directory_iterator(directory)) total += (file.file_size() + 4095) / 4096 * 4096;
    return total;
}
struct Space {
    uint64_t volume = 16 * mib, external = 0, calls = 0;
    bool failure = false;
    bool operator()(const std::string &directory, uint64_t &free) {
        ++calls;
        if (failure) return false;
        uint64_t own = used(directory);
        free = external >= volume || own >= volume - external ? 0 : volume - external - own;
        return true;
    }
};
struct File {
    std::vector<std::max_align_t> storage;
    sqlite3_file *file = nullptr;
    File(QuotaVfs &quota) {
        auto *vfs = sqlite3_vfs_find(quota.name());
        storage.resize((size_t(vfs->szOsFile) + sizeof(std::max_align_t) - 1) / sizeof(std::max_align_t));
        file = reinterpret_cast<sqlite3_file *>(storage.data());
        std::string path = quota.directory() + "/fixture.bin";
        expect(vfs->xOpen(vfs, path.c_str(), file, SQLITE_OPEN_MAIN_DB | SQLITE_OPEN_CREATE | SQLITE_OPEN_READWRITE, nullptr) == SQLITE_OK, "quota fixture open");
    }
    ~File() { if (file && file->pMethods) file->pMethods->xClose(file); }
    int write(uint64_t offset) {
        std::array<uint8_t, 4096> data{}; data.fill(42);
        return file->pMethods->xWrite(file, data.data(), int(data.size()), sqlite3_int64(offset));
    }
};
void dynamic_vfs() {
    Directory directory; Space space;
    QuotaVfs quota(directory.path, 0, std::ref(space));
    expect(quota.dynamic() && quota.limit() == space.volume, "zero selects all available space");
    {
        File file(quota);
        expect(file.write(0) == SQLITE_OK && quota.used() == 4096, "dynamic quota accounts new file growth");
        expect(quota.limit() == space.volume, "own growth is added back to available space");
        space.external = 8 * mib;
        expect(quota.limit() == 8 * mib, "external allocation reduces a live quota");
        expect(file.write(8 * mib) == SQLITE_FULL && quota.used() == 4096, "growth beyond current available space is rejected without accounting drift");
        space.external = space.volume - quota.used();
        expect(quota.limit() == quota.used(), "zero available bytes retain the existing session allowance");
        expect(file.write(0) == SQLITE_OK && file.write(4096) == SQLITE_FULL, "full filesystem permits overwrite but rejects growth");
        space.external = 4 * mib;
        expect(quota.limit() == 12 * mib && file.write(8 * mib) == SQLITE_OK, "released external space permits new growth immediately");
        space.failure = true;
        bool failed = false;
        try { quota.limit(); } catch (const std::runtime_error &) { failed = true; }
        expect(failed && file.write(12 * mib) == SQLITE_IOERR_FSTAT, "failed space lookup cannot silently remove the limit");
        expect(file.file->pMethods->xTruncate(file.file, 4096) == SQLITE_OK && quota.used() == 4096, "shrinking remains possible during a space lookup failure");
        space.failure = false;
        expect(quota.limit() == 12 * mib, "space lookup can recover");
    }
    expect(quota.used() == used(directory.path), "dynamic VFS accounting matches retained files");
}
void fixed_vfs() {
    Directory directory; Space space;
    QuotaVfs quota(directory.path, mib, std::ref(space));
    File file(quota);
    expect(!quota.dynamic() && quota.limit() == mib && space.calls == 0, "fixed quota does not read the dynamic provider");
    expect(file.write(mib - 4096) == SQLITE_OK && file.write(mib) == SQLITE_FULL, "fixed boundary remains enforced");
    space.failure = true;
    expect(file.write(0) == SQLITE_OK && quota.limit() == mib, "fixed quota is independent of filesystem-query failure");
}
void check_packet_totals(Store &store) {
    Json health = store.health();
    expect(health.at("sessionGeneration") == store.meta("session"), "wrong session in health query");
    for (const char *key : {"revision", "packets", "capturedBytes", "retainedPackets", "evictedPackets", "droppedPackets",
                            "analysisCapacitySkips", "recordCount", "accessPointCount"})
        expect(health.at(key) == store.meta(key), "health query disagrees with persisted counter");
    expect(health.at("disconnectionCount") == store.scalar("SELECT count(*) FROM disconnections"), "wrong disconnection count");
    expect(!health.contains("latestTimestamp"), "health query exposed a private counter");
    expect(health["retainedCaptureBytes"] == store.scalar("SELECT COALESCE(sum(16+length(payload)),0) FROM packets"), "retained PCAP size differs from stored frames");
    expect(health["nonHandshakeBytes"] == store.scalar("SELECT COALESCE(sum(16+length(payload)),0) FROM packets WHERE priority=0 AND subtype NOT IN ('management.4','management.5','management.8')"), "clearable byte total differs from the reference filter");
}
void byte_totals() {
    Directory directory;
    {
        Store store(directory.path, 16 * mib, 8 * mib);
        check_packet_totals(store);
        Packet packet{1, 1000000000, 105, 900, Bytes(257, 42)};
        store.begin();
        auto first = store.insert(packet, Priority::other, "", "", "data.0", false, 128);
        store.meta("latestTimestamp", 1000000000);
        store.sql("INSERT INTO disconnections(packet,metadata) VALUES(?,'{}')").bind(1, first).step();
        for (const char *name : {"management.4", "management.5", "management.8", "data.0"}) {
            packet.bytes.push_back(0);
            store.insert(packet, Priority::other, "", "", name, false);
        }
        store.insert(packet, Priority::ssid, "", "", "management.8", false);
        store.insert(packet, Priority::dhcp, "", "", "data.0", false);
        check_packet_totals(store);
        store.commit();
        store.begin();
        store.packet_priority(first, Priority::dhcp);
        store.packet_priority(first, Priority::dhcp);
        check_packet_totals(store);
        store.exec("DELETE FROM packets WHERE id IN (SELECT id FROM clearable_packets)");
        check_packet_totals(store);
        expect(store.health()["nonHandshakeBytes"] == 0, "partial clear left clearable bytes");
        store.rollback();
        check_packet_totals(store);
        expect(store.health()["nonHandshakeBytes"] == 550, "rollback lost an ordinary frame");
        expect(store.evict(Priority::other), "failed to roll the oldest frame");
        check_packet_totals(store);
    }
    Store reopened(directory.path, 16 * mib, 8 * mib);
    check_packet_totals(reopened);
    reopened.exec("DELETE FROM packets");
    check_packet_totals(reopened);
}
void retention_order() {
    Directory directory;
    Store store(directory.path, 16 * mib, 8 * mib);
    store.begin();
    const Packet packet{1, 1000000000, 105, 64, Bytes(64, 42)};
    // Opaque equal-sized rows. Only the storage priority and insertion order differ.
    for (auto priority : {Priority::handshake, Priority::ssid, Priority::dhcp, Priority::other,
                          Priority::other, Priority::dhcp, Priority::ssid, Priority::handshake})
        store.insert(packet, priority, "", "", "data.0", false);
    int64_t remaining = 8;
    for (int64_t id : {4, 5, 3, 6, 2, 7, 1, 8}) {
        if (id == 3) expect(!store.evict(Priority::other), "ordinary input displaced protected packets");
        if (id == 2) expect(!store.evict(Priority::dhcp), "DHCP displaced higher-priority packets");
        if (id == 1) expect(!store.evict(Priority::ssid), "SSID displaced higher-priority packets");
        expect(store.evict(Priority::handshake), "missing eviction candidate");
        expect(!store.sql("SELECT 1 FROM packets WHERE id=?").bind(1, id).step(), "retention priority or age order changed");
        expect(store.health().at("retainedPackets") == --remaining, "unexpected number of evictions");
        check_packet_totals(store);
    }
    expect(!store.evict(Priority::handshake), "eviction succeeded on an empty store");
    store.commit();
}
void dynamic_store() {
    Directory directory; Space space; space.external = 8 * mib;
    int64_t retained = 0;
    uint64_t journal_size = 0;
    const std::string journal = directory.path + "/capture.sqlite-journal";
    {
        Store store(directory.path, 0, 8 * mib, std::ref(space));
        Json before = store.health();
        expect(before["diskLimitDynamic"] == true && before["diskLimitBytes"] == 8 * mib, "store exposes its dynamic limit");
        { auto journal = store.sql("PRAGMA journal_mode"); expect(journal.step() && journal.text(0) == "persist", "dynamic store reuses allocated rollback journal space"); }
        Packet packet{1, 1000000000, 105, 4096, Bytes(4096, 42)};
        for (unsigned i = 0; i < 768; ++i) {
            store.begin();
            while (store.low_space(32768)) expect(store.evict(Priority::other), "old ordinary packets can roll under a changing budget");
            store.insert(packet, Priority::other, "", "", "", false);
            store.commit();
        }
        expect(store.health()["diskBytes"].get<uint64_t>() <= 8 * mib, "dynamic store remains within simulated available capacity");
        space.external = 12 * mib;
        expect(store.health()["diskLimitBytes"] == 4 * mib, "existing store observes another program taking space");
        expect(store.low_space(4 * mib), "space reduction reaches the recording admission check");
        for (unsigned i = 0; i < 256; ++i) {
            store.begin();
            while (store.low_space(32768)) expect(store.evict(Priority::other), "ordinary packets continue rolling after external allocation");
            store.insert(packet, Priority::other, "", "", "", false);
            store.commit();
        }
        expect(store.meta("evictedPackets") > 0 && store.scalar("SELECT min(id) FROM packets") > 1, "reduced capacity rolls out older ordinary packets");
        space.external = 0;
        expect(store.health()["diskLimitBytes"] == 16 * mib && !store.low_space(32768), "external release expands recording capacity without reopening");
        expect(store.scalar("PRAGMA max_page_count") == (16 * mib - store.journal_reserve()) / 4096, "SQLite page allowance follows the expanded dynamic quota");
        retained = store.health()["retainedPackets"];
        expect(retained > 0 && store.scalar("SELECT count(*) FROM pragma_foreign_key_check") == 0, "dynamic rolling retains consistent data");
        journal_size = std::filesystem::file_size(journal);
        expect(journal_size > 0, "dynamic store has allocated a reusable transaction journal");
    }
    expect(std::filesystem::file_size(journal) == journal_size, "normal close retains the reusable journal");
    space.external = 6 * mib;
    Store reopened(directory.path, 0, 8 * mib, std::ref(space));
    check_packet_totals(reopened);
    Json after = reopened.health();
    expect(after["diskLimitBytes"] == 10 * mib && after["retainedPackets"] == retained, "reopen recomputes current capacity without losing retained packets");
    expect(std::filesystem::file_size(journal) >= journal_size, "initialization cannot discard the retained journal before selecting persistent mode");
}
void page_budget() {
    Directory directory;
    Space space;
    space.volume = 256 * mib;
    {
        Store store(directory.path, 0, 32 * mib, std::ref(space));
        expect(store.scalar("PRAGMA page_size") == 16384, "large dynamic store did not use larger pages");
        expect(store.health()["maintenanceReserveBytes"] == 16 * mib, "page size changed the maintenance reserve");
        expect(store.scalar("PRAGMA max_page_count") == 224 * mib / 16384, "large page allowance differs from byte budget");
    }
    space.external = 224 * mib;
    Store reopened(directory.path, 0, 8 * mib, std::ref(space));
    expect(reopened.scalar("PRAGMA page_size") == 16384, "reopening changed the stored page size");
    expect(reopened.scalar("PRAGMA max_page_count") == 24 * mib / 16384, "reopen after shrink used an incorrect page allowance");
    expect(reopened.health()["maintenanceReserveBytes"] == 6 * mib, "reopen after shrink used an incorrect maintenance reserve");
}
void dynamic_transactions() {
    Directory directory;
    const Packet packet{1, 1000000000, 105, 4096, Bytes(4096, 42)};
    {
        Store store(directory.path, 0, 8 * mib);
        store.begin();
        for (unsigned i = 0; i < 384; ++i) store.insert(packet, Priority::other, "", "", "", false);
        store.commit();
        // Grow the reusable journal, then overwrite several buffer lengths and roll back.
        store.begin();
        store.exec("UPDATE packets SET payload=zeroblob(4096)");
        store.commit();
        store.begin();
        store.exec("UPDATE packets SET payload=randomblob(4096)");
        store.rollback();
        expect(store.scalar("SELECT count(*) FROM packets WHERE payload=zeroblob(4096)") == 384, "journal rollback changed packet bytes");
        store.begin();
        store.exec("UPDATE packets SET payload=CAST(zeroblob(4095)||x'12' AS BLOB) WHERE id%2=0");
        store.commit();
        expect(store.health()["diskBytes"] == used(directory.path), "journal reuse changed quota accounting");
    }
    Store reopened(directory.path, 0, 8 * mib);
    expect(reopened.scalar("SELECT count(*) FROM packets WHERE id%2=0 AND payload=CAST(zeroblob(4095)||x'12' AS BLOB)") == 192, "reopen lost committed bytes");
    expect(reopened.scalar("SELECT count(*) FROM packets WHERE id%2=1 AND payload=zeroblob(4096)") == 192, "reopen exposed uncommitted bytes");
    check_packet_totals(reopened);
}
void udp_window() {
    Directory directory;
    int64_t first, second, id;
    {
        Store store(directory.path, 0, 8 * mib);
        store.begin();
        const Packet packet{1, 1000000000, 105, 64, Bytes(64, 42)};
        first = store.insert(packet, Priority::other, "", "", "", false);
        second = store.insert(packet, Priority::other, "", "", "", false);
        id = store.record(first, Json{{"kind", "udp"}}, Priority::other);
        for (int i = 0; i < 4096; ++i) store.touch_udp(std::to_string(i), id, second);
        expect(store.udp_record("0") == id && store.udp_record("4095") == id, "UDP window evicted too early");
        store.touch_udp("0", id, first);
        store.touch_udp("4096", id, second);
        expect(store.udp_record("0") == id && !store.udp_record("1"), "UDP order must follow use even with older packet IDs");
        expect(store.scalar("SELECT count(*) FROM udp_flows") == 4096 && store.meta("recordCount") == 1, "UDP eviction removed history or exceeded the window");
        store.commit();
        store.begin();
        store.touch_udp("4097", id, second);
        store.rollback();
    }
    Store reopened(directory.path, 0, 8 * mib);
    expect(reopened.udp_record("2") == id && !reopened.udp_record("4097"), "rollback lost the UDP window");
    reopened.sql("DELETE FROM packets WHERE id=?").bind(1, second).step();
    expect(reopened.scalar("SELECT count(*) FROM udp_flows") == 1 && reopened.udp_record("0") == id, "UDP packet eviction removed a refreshed mapping");
    reopened.exec("DELETE FROM records");
    expect(!reopened.udp_record("0"), "cleared record kept an active UDP mapping");
}
void body_index_batch() {
    Directory directory;
    {
        Store store(directory.path, 0, 32 * mib);
        store.begin();
        Packet packet{1, 1000000000, 105, 64, Bytes(64, 42)};
        auto add = [&](const std::string &body) {
            int64_t p = store.insert(packet, Priority::other, "", "", "", false);
            int64_t id = store.record(p, Json{{"kind", "udp"}}, Priority::other);
            store.append(id, "detail", View(body.data(), body.size()), p);
        };
        add("firstword"); add("discardword");
        expect(store.scalar("SELECT count(*) FROM pending_text") == 2, "text is not queued in the transaction");
        store.exec("DELETE FROM packets WHERE id=2");
        add("lastword");
        store.commit();
        expect(store.scalar("SELECT count(*) FROM pending_text") == 0, "publication left pending terms");
        expect(store.scalar("SELECT count(*) FROM body_search WHERE body_search MATCH 'firstword OR lastword'") == 2, "publication lost retained text");
        expect(!store.scalar("SELECT count(*) FROM body_search WHERE body_search MATCH 'discardword'"), "deleted text was published");
        store.begin();
        store.exec("DELETE FROM packets");
        add("rollbackword");
        store.rollback();
        expect(store.evict(Priority::other), "eviction of published text failed");
        add("immediateword");
    }
    Store reopened(directory.path, 0, 32 * mib);
    expect(reopened.scalar("SELECT count(*) FROM body_search WHERE body_search MATCH 'lastword OR immediateword'") == 2, "reopen lost published text");
    expect(!reopened.scalar("SELECT count(*) FROM body_search WHERE body_search MATCH 'firstword OR rollbackword'"), "evicted or rolled back text still searchable");
    reopened.exec("INSERT INTO body_search(body_search,rank) VALUES('integrity-check',1)");
}
void actual_filesystem() {
    Directory directory;
    QuotaVfs quota(directory.path, 0);
    struct statvfs before{}, after{};
    expect(statvfs(directory.path.c_str(), &before) == 0, "statvfs before quota query");
    uint64_t allowance = quota.limit() - quota.used();
    expect(statvfs(directory.path.c_str(), &after) == 0, "statvfs after quota query");
    uint64_t a = uint64_t(before.f_bavail) * before.f_frsize, b = uint64_t(after.f_bavail) * after.f_frsize;
    expect(allowance >= std::min(a, b) && allowance <= std::max(a, b), "production reader uses current filesystem available bytes");
}
}
int main() {
    try {
        dynamic_vfs(); fixed_vfs(); byte_totals(); retention_order(); dynamic_store(); page_budget(); dynamic_transactions(); udp_window(); body_index_batch(); actual_filesystem();
        std::cout << "dynamic and fixed quota tests passed\n";
        return 0;
    } catch (const std::exception &error) { std::cerr << error.what() << '\n'; return 1; }
}
