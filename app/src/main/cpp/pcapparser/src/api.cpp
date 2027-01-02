#include "pcapparser.h"
#include "parser.h"

#include <cstdlib>
#include <cstring>
#include <new>

struct pcapparser_session { pcap::Parser parser; pcapparser_session(const char *path, uint64_t disk, uint64_t memory) : parser(path, disk, memory) {} };
namespace {
char *copy(const std::string &text) {
    auto *result = static_cast<char *>(std::malloc(text.size() + 1));
    if (!result) throw std::bad_alloc();
    std::memcpy(result, text.c_str(), text.size() + 1); return result;
}
void error(char **out, const char *message) noexcept {
    if (!out) return;
    try { *out = copy(message); } catch (...) { *out = nullptr; }
}
template<typename F> int invoke(pcapparser_session *session, char **out, F body) noexcept {
    if (out) *out = nullptr;
    try { if (!session) throw std::invalid_argument("invalid parser session"); body(session->parser); return 0; }
    catch (const std::exception &e) { error(out, e.what()); return -1; }
    catch (...) { error(out, "unknown parser error"); return -1; }
}
pcap::Json request(const char *json) {
    if (!json || std::strlen(json) > 65536) throw std::invalid_argument("invalid parser request");
    auto value = pcap::Json::parse(json); if (!value.is_object()) throw std::invalid_argument("parser request must be an object"); return value;
}
}
extern "C" {
pcapparser_session *pcapparser_open(const char *directory, uint64_t disk, uint64_t memory, char **out) {
    if (out) *out = nullptr;
    try { if (!directory || !*directory) throw std::invalid_argument("session directory is required"); return new pcapparser_session(directory, disk, memory); }
    catch (const std::exception &e) { error(out, e.what()); return nullptr; }
    catch (...) { error(out, "unknown parser open error"); return nullptr; }
}
int pcapparser_events(pcapparser_session *s, pcapparser_event_sink sink, void *context, char **out) {
    return invoke(s, out, [&](pcap::Parser &parser) {
        if (!sink) throw std::invalid_argument("missing event consumer");
        parser.events([&](const std::string &value){ return sink(context,value.c_str()) != 0; });
    });
}
int pcapparser_offer(pcapparser_session *s, const char *type, uint64_t source, uint64_t timestamp,
    uint32_t link, uint32_t original, int fd, int64_t offset, const void *bytes, size_t length,
    size_t captured, int defer, int *sent, char **out) {
    return invoke(s, out, [&](pcap::Parser &parser) {
        if (!type || !sent || (!bytes && length) || captured > pcap::max_packet_size || original < captured ||
            length > captured || (length != captured && (!defer || fd < 0 || offset < 0)))
            throw std::invalid_argument("invalid input frame");
        *sent = parser.input.offer(type,source,timestamp,link,original,fd,offset,pcap::View(bytes,length),captured,defer);
    });
}
int pcapparser_packet(pcapparser_session *session, uint64_t source, uint64_t timestamp, uint32_t link, uint32_t original, const void *bytes, size_t length, char **out) {
    return invoke(session, out, [&](pcap::Parser &parser) {
        if ((!bytes && length) || length > pcap::max_packet_size) throw std::invalid_argument("invalid packet buffer");
        pcap::Packet packet{source, timestamp, link, original, pcap::View(bytes, length).copy()}; parser.packet(packet);
    });
}
int pcapparser_import(pcapparser_session *session, uint64_t source, const char *path, char **out) { return invoke(session, out, [&](pcap::Parser &parser) { if (!path) throw std::invalid_argument("PCAP path is required"); parser.import(path, source); }); }
int pcapparser_flush(pcapparser_session *session, char **out) { return invoke(session, out, [](pcap::Parser &parser) { parser.flush(); }); }
int pcapparser_clear(pcapparser_session *session, int handshakes_only, char **out) { return invoke(session, out, [&](pcap::Parser &parser) { parser.clear(handshakes_only != 0); }); }
char *pcapparser_query(pcapparser_session *session, const char *json, char **out) {
    char *result = nullptr;
    invoke(session, out, [&](pcap::Parser &parser) { result = copy(parser.query(request(json)).dump(-1, ' ', true, pcap::Json::error_handler_t::replace)); });
    return result;
}
int pcapparser_credential(pcapparser_session *session, const void *ssid, size_t length, const char *password, int raw, char **out) { return invoke(session, out, [&](pcap::Parser &parser) { if ((!ssid && length) || !password || length > 32) throw std::invalid_argument("invalid credential buffer"); parser.credential(pcap::View(ssid, length), password, raw != 0); }); }
int pcapparser_credential_result(pcapparser_session *session, const void *ssid, size_t length, const char *password, int raw, int failed, int64_t epoch, char **out) { return invoke(session, out, [&](pcap::Parser &parser) { if ((!ssid && length) || (!password && !failed) || length > 32) throw std::invalid_argument("invalid credential result"); parser.credential(pcap::View(ssid, length), password ? password : "", raw != 0, failed != 0, epoch); }); }
int pcapparser_credentials_invalidate(pcapparser_session *session, char **out) { return invoke(session, out, [](pcap::Parser &parser) { parser.invalidate_credentials(); }); }
int pcapparser_export(pcapparser_session *session, int fd, const char *filter, char **out) { return invoke(session, out, [&](pcap::Parser &parser) { parser.export_pcap(fd, request(filter)); }); }
void pcapparser_close(pcapparser_session *session) { delete session; }
void pcapparser_free(void *memory) { std::free(memory); }
}
