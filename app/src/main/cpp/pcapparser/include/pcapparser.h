#ifndef PCAPPARSER_H
#define PCAPPARSER_H

#include <stddef.h>
#include <stdint.h>

#if defined(__GNUC__)
#define PCAPPARSER_API __attribute__((visibility("default")))
#else
#define PCAPPARSER_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

typedef struct pcapparser_session pcapparser_session;

/* All returned strings use UTF-8 and are released with pcapparser_free. */
/* disk_limit_bytes=0 tracks session bytes plus current filesystem available bytes. */
PCAPPARSER_API pcapparser_session *pcapparser_open(const char *directory,
    uint64_t disk_limit_bytes, uint64_t memory_limit_bytes, char **error);
typedef int (*pcapparser_event_sink)(void *context, const char *state);
PCAPPARSER_API int pcapparser_events(pcapparser_session *, pcapparser_event_sink, void *, char **);
/* File-backed deferred offers may pass just the prefix through the MAC header. */
PCAPPARSER_API int pcapparser_offer(pcapparser_session *, const char *type, uint64_t source,
    uint64_t timestamp, uint32_t link, uint32_t original, int fd, int64_t offset,
    const void *bytes, size_t length, size_t captured, int defer, int *sent, char **error);
PCAPPARSER_API int pcapparser_packet(pcapparser_session *session, uint64_t source,
    uint64_t timestamp_ns, uint32_t link_type, uint32_t original_length,
    const void *bytes, size_t length, char **error);
PCAPPARSER_API int pcapparser_import(pcapparser_session *session, uint64_t source,
    const char *path, char **error);
PCAPPARSER_API int pcapparser_flush(pcapparser_session *session, char **error);
PCAPPARSER_API int pcapparser_clear(pcapparser_session *session, int handshakes_only, char **error);
PCAPPARSER_API char *pcapparser_query(pcapparser_session *session,
    const char *request_json, char **error);
PCAPPARSER_API int pcapparser_credential(pcapparser_session *session,
    const void *ssid, size_t ssid_length, const char *password, int raw_psk, char **error);
PCAPPARSER_API int pcapparser_credential_result(pcapparser_session *session,
    const void *ssid, size_t ssid_length, const char *password, int raw_psk,
    int lookup_failed, int64_t credential_epoch, char **error);
PCAPPARSER_API int pcapparser_credentials_invalidate(pcapparser_session *session, char **error);
PCAPPARSER_API int pcapparser_export(pcapparser_session *session, int fd,
    const char *filter_json, char **error);
PCAPPARSER_API void pcapparser_close(pcapparser_session *session);
PCAPPARSER_API void pcapparser_free(void *memory);
PCAPPARSER_API int pcapparser_run_cli(int argc, char **argv);

#ifdef __cplusplus
}
#endif
#endif
