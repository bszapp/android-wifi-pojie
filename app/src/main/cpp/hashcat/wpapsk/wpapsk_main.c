/* SPDX-License-Identifier: MIT */
/* Native CPU WPA/WPA2 PSK evaluator using the John the Ripper wpapsk core. */
#define _GNU_SOURCE
#include "wpapsk.h"
#include "pbkdf2_hmac_sha1.h"

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define MAX_TARGETS 4096
#define MAX_ESSIDS 64
#define BATCH_LINES 64
#define MAX_LINE 1024
#define RESTORE_MAGIC 0x5750534bu /* "WPSK" */

typedef struct {
    hccap_t hccap;
    int essid_index;
} wpapsk_target_t;

typedef struct {
    uint8_t essid[36];
    uint32_t length;
} wpapsk_essid_t;

typedef struct {
    const char *session;
    const char *dict_path;
    const char *dict_name;
    const char *outfile_path;
    const char *restore_path;
    uint64_t start_line;
    uint64_t total_lines;
    int status_interval_ms;
    int threads;

    wpapsk_target_t *targets;
    size_t target_count;
    wpapsk_essid_t *essids;
    size_t essid_count;

    FILE *dict;
    FILE *outfile;
    pthread_mutex_t read_lock;
    pthread_mutex_t state_lock;
    pthread_cond_t state_cond;
    atomic_int stop;
    atomic_int paused;
    atomic_int found;
    atomic_int active;
    uint64_t lines_done;
    uint64_t found_count;
    int64_t start_ms;
    int64_t start_epoch;
} wpapsk_ctx_t;

static int64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int hex_nibble(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

static int parse_hex(const char *text, size_t len, uint8_t *out, size_t max)
{
    if ((len & 1) || len / 2 > max) return -1;
    for (size_t i = 0; i < len; i += 2) {
        int hi = hex_nibble(text[i]), lo = hex_nibble(text[i + 1]);
        if (hi < 0 || lo < 0) return -1;
        out[i / 2] = (uint8_t)((hi << 4) | lo);
    }
    return (int)(len / 2);
}

static int parse_password(const char *line, size_t len, uint8_t *out, size_t max, size_t *out_len)
{
    if (len >= 6 && memcmp(line, "$HEX[", 5) == 0 && line[len - 1] == ']') {
        int size = parse_hex(line + 5, len - 6, out, max);
        if (size < 0) return 0;
        *out_len = (size_t)size;
        return 1;
    }
    if (len > max) len = max;
    memcpy(out, line, len);
    *out_len = len;
    return 1;
}

static int essid_index(wpapsk_ctx_t *ctx, const uint8_t *essid, uint32_t len)
{
    for (size_t i = 0; i < ctx->essid_count; i++) {
        if (ctx->essids[i].length == len && memcmp(ctx->essids[i].essid, essid, len) == 0)
            return (int)i;
    }
    if (ctx->essid_count >= MAX_ESSIDS) return -1;
    ctx->essids[ctx->essid_count].length = len;
    memcpy(ctx->essids[ctx->essid_count].essid, essid, len);
    return (int)ctx->essid_count++;
}

static int parse_hc22000_line(wpapsk_ctx_t *ctx, const char *line, size_t len)
{
    const char *fields[9];
    size_t lens[9];
    const char *p = line;
    const char *end = line + len;
    for (int field = 0; field < 8; field++) {
        const char *sep = memchr(p, '*', (size_t)(end - p));
        if (!sep) return 0;
        fields[field] = p;
        lens[field] = (size_t)(sep - p);
        p = sep + 1;
    }
    fields[8] = p;
    lens[8] = (size_t)(end - p);
    if (lens[0] != 3 || memcmp(fields[0], "WPA", 3) != 0) return 0;
    if (!(lens[1] == 2 && (memcmp(fields[1], "01", 2) == 0 || memcmp(fields[1], "02", 2) == 0))) return 0;
    if (ctx->target_count >= MAX_TARGETS) return 0;

    hccap_t hccap;
    memset(&hccap, 0, sizeof(hccap));
    if (parse_hex(fields[3], lens[3], hccap.mac1, 6) != 6) return 0;
    if (parse_hex(fields[4], lens[4], hccap.mac2, 6) != 6) return 0;
    int essid_len = parse_hex(fields[5], lens[5], (uint8_t *)hccap.essid, 32);
    if (essid_len < 0 || essid_len > 32) return 0;
    hccap.essid[essid_len] = '\0';

    int idx = essid_index(ctx, (const uint8_t *)hccap.essid, (uint32_t)essid_len);
    if (idx < 0) return 0;

    if (lens[1] == 2 && fields[1][1] == '1') {
        if (parse_hex(fields[2], lens[2], hccap.keymic, 16) != 16) return 0;
        hccap.keyver = 0;
    } else {
        int mic_len = parse_hex(fields[2], lens[2], hccap.keymic, 16);
        if (mic_len != 16) return 0;
        if (lens[6] == 0) return 0;
        if (parse_hex(fields[6], lens[6], hccap.nonce1, 32) != 32) return 0;
        int eapol_len = parse_hex(fields[7], lens[7], hccap.eapol, sizeof(hccap.eapol));
        if (eapol_len < 99) return 0;
        hccap.eapol_size = (uint32_t)eapol_len;
        hccap.keyver = hccap.eapol[6] & 3u;
        if (hccap.keyver < 1 || hccap.keyver > 3) return 0;
        /* The EAPOL MIC field is zeroed before MIC computation, as in hccap/aircrack-ng. */
        memset(hccap.eapol + 81, 0, 16);
        memcpy(hccap.nonce2, hccap.eapol + 17, 32);
    }

    ctx->targets[ctx->target_count].hccap = hccap;
    ctx->targets[ctx->target_count].essid_index = idx;
    ctx->target_count++;
    return 1;
}

static int load_targets(wpapsk_ctx_t *ctx, const char *path)
{
    FILE *file = fopen(path, "rb");
    if (!file) { fprintf(stderr, "无法打开握手文件：%s\n", path); return 0; }
    ctx->targets = calloc(MAX_TARGETS, sizeof(*ctx->targets));
    ctx->essids = calloc(MAX_ESSIDS, sizeof(*ctx->essids));
    char line[MAX_LINE];
    while (fgets(line, sizeof(line), file)) {
        size_t len = strlen(line);
        while (len && (line[len - 1] == '\n' || line[len - 1] == '\r')) line[--len] = '\0';
        if (len == 0) continue;
        parse_hc22000_line(ctx, line, len);
    }
    fclose(file);
    if (ctx->target_count == 0) { fprintf(stderr, "握手文件没有有效的 hc22000 记录\n"); return 0; }
    return 1;
}

static uint64_t count_lines_exact(const char *path)
{
    FILE *file = fopen(path, "rb");
    if (!file) return 0;
    static char buffer[256 * 1024];
    uint64_t lines = 0;
    size_t count;
    int last = -1;
    while ((count = fread(buffer, 1, sizeof(buffer), file)) > 0) {
        for (size_t i = 0; i < count; i++) if (buffer[i] == '\n') lines++;
        last = buffer[count - 1];
    }
    if (last >= 0 && last != '\n') lines++;
    fclose(file);
    return lines;
}

static void json_escape(FILE *out, const char *text)
{
    for (; *text; text++) {
        unsigned char c = (unsigned char)*text;
        if (c == '"' || c == '\\') fprintf(out, "\\%c", c);
        else if (c < 0x20) fprintf(out, "\\u%04x", c);
        else fputc(c, out);
    }
}

static void print_status(wpapsk_ctx_t *ctx, int status)
{
    int64_t now = now_ms();
    int64_t elapsed = now - ctx->start_ms;
    uint64_t done = ctx->lines_done;
    uint64_t total = ctx->total_lines;
    double speed = elapsed > 0 ? (double)done * 1000.0 / (double)elapsed : 0.0;
    double percent = total > 0 ? (double)done * 100.0 / (double)total : 0.0;
    int64_t remaining = (speed > 0.001 && total > done)
        ? (int64_t)((double)(total - done) / speed) : 0;
    int64_t epoch = (int64_t)time(NULL);
    int64_t estimated = (status == 5 || status == 6 || status == 10 || status == 8)
        ? epoch : ctx->start_epoch + remaining;

    fputs("{\"session\":\"", stdout);
    json_escape(stdout, ctx->session);
    fprintf(stdout, "\",\"progress\":[%llu,%llu],\"recovered_hashes\":[%llu,%llu],"
                    "\"status\":%d,\"time_start\":%lld,\"estimated_stop\":%lld,"
                    "\"guess\":{\"guess_base\":\"",
            (unsigned long long)done, (unsigned long long)total,
            (unsigned long long)ctx->found_count, (unsigned long long)ctx->target_count,
            status, (long long)ctx->start_epoch, (long long)estimated);
    json_escape(stdout, ctx->dict_name);
    fprintf(stdout, "\",\"guess_base_percent\":%.2f},"
                    "\"devices\":[{\"device_id\":0,\"device_name\":\"CPU (wpapsk)\","
                    "\"device_type\":\"CPU\",\"speed\":%lld,\"pbkdf2_completed\":0,\"pbkdf2_total\":0}],"
                    "\"rejected\":0,\"restore_point\":%llu,\"running_millis\":%lld}\n",
            percent, (long long)speed, (unsigned long long)done, (long long)elapsed);
    fflush(stdout);
}

static int write_restore(wpapsk_ctx_t *ctx)
{
    if (!ctx->restore_path) return 1;
    unsigned char data[280];
    memset(data, 0, sizeof(data));
    data[0] = 720 & 0xffu; data[1] = (720 >> 8) & 0xffu;
    char cwd[256];
    if (!getcwd(cwd, sizeof(cwd))) return 0;
    size_t len = strlen(cwd);
    if (len >= sizeof(cwd)) return 0;
    memcpy(data + 4, cwd, len);
    uint64_t line = ctx->lines_done;
    for (int i = 0; i < 8; i++) data[260 + i] = (unsigned char)(line >> (i * 8));
    uint32_t magic = RESTORE_MAGIC;
    for (int i = 0; i < 4; i++) data[268 + i] = (unsigned char)(magic >> (i * 8));
    FILE *file = fopen(ctx->restore_path, "wb");
    if (!file) return 0;
    int ok = fwrite(data, 1, sizeof(data), file) == sizeof(data);
    fflush(file);
    if (fsync(fileno(file)) != 0) ok = 0;
    fclose(file);
    return ok;
}

static uint64_t read_restore_position(const char *path)
{
    if (!path) return 0;
    FILE *file = fopen(path, "rb");
    if (!file) return 0;
    unsigned char data[280];
    size_t n = fread(data, 1, sizeof(data), file);
    fclose(file);
    uint32_t version = (uint32_t)data[0] | ((uint32_t)data[1] << 8) |
                       ((uint32_t)data[2] << 16) | ((uint32_t)data[3] << 24);
    uint32_t magic = (uint32_t)data[268] | ((uint32_t)data[269] << 8) |
                     ((uint32_t)data[270] << 16) | ((uint32_t)data[271] << 24);
    if (n < sizeof(data) || version != 720 || magic != RESTORE_MAGIC) return 0;
    uint64_t line = 0;
    for (int i = 0; i < 8; i++) line |= (uint64_t)data[260 + i] << (i * 8);
    return line;
}

static void record_found(wpapsk_ctx_t *ctx, const uint8_t *password, size_t len)
{
    pthread_mutex_lock(&ctx->state_lock);
    ctx->found_count++;
    atomic_store(&ctx->found, 1);
    if (ctx->outfile) {
        static const char hex[] = "0123456789abcdef";
        for (size_t i = 0; i < len; i++) {
            fputc(hex[password[i] >> 4], ctx->outfile);
            fputc(hex[password[i] & 15], ctx->outfile);
        }
        fputc('\n', ctx->outfile);
        fflush(ctx->outfile);
    }
    pthread_cond_broadcast(&ctx->state_cond);
    pthread_mutex_unlock(&ctx->state_lock);
}

static void *wpapsk_worker(void *arg)
{
    wpapsk_ctx_t *ctx = arg;
    char lines[BATCH_LINES][MAX_LINE];
    size_t lengths[BATCH_LINES];
    uint8_t password[512];
    wpapsk_hash pmk;
    int nonce_swap;

    for (;;) {
        pthread_mutex_lock(&ctx->state_lock);
        while (!atomic_load(&ctx->stop) && atomic_load(&ctx->paused))
            pthread_cond_wait(&ctx->state_cond, &ctx->state_lock);
        if (atomic_load(&ctx->stop)) { pthread_mutex_unlock(&ctx->state_lock); break; }

        atomic_fetch_add(&ctx->active, 1);
        pthread_mutex_lock(&ctx->read_lock);
        size_t count = 0;
        while (count < BATCH_LINES && fgets(lines[count], sizeof(lines[count]), ctx->dict)) {
            size_t len = strlen(lines[count]);
            while (len && (lines[count][len - 1] == '\n' || lines[count][len - 1] == '\r'))
                lines[count][--len] = '\0';
            lengths[count] = len;
            count++;
            ctx->lines_done++;
        }
        pthread_mutex_unlock(&ctx->read_lock);
        pthread_mutex_unlock(&ctx->state_lock);
        if (count == 0) { atomic_fetch_sub(&ctx->active, 1); break; }

        for (size_t i = 0; i < count; i++) {
            if (atomic_load(&ctx->stop)) break;
            size_t pass_len;
            if (!parse_password(lines[i], lengths[i], password, sizeof(password), &pass_len))
                continue;
            for (size_t e = 0; e < ctx->essid_count; e++) {
                pbkdf2_sha1(password, (int)pass_len, ctx->essids[e].essid,
                            (int)ctx->essids[e].length, WPAPSK_PBKDF2_ROUNDS,
                            (unsigned char *)pmk.v, 32, 0);
                for (size_t t = 0; t < ctx->target_count; t++) {
                    if ((int)e != ctx->targets[t].essid_index) continue;
                    const hccap_t *hccap = &ctx->targets[t].hccap;
                    if (wpapsk_verify_pmk(hccap, &pmk, 0) ||
                        (hccap->keyver != 0 && wpapsk_verify_pmk(hccap, &pmk, 1))) {
                        record_found(ctx, password, pass_len);
                        break;
                    }
                }
                if (atomic_load(&ctx->stop)) break;
            }
        }
        atomic_fetch_sub(&ctx->active, 1);
    }
    return NULL;
}

static void set_nonblocking_stdin(void)
{
    int flags = fcntl(STDIN_FILENO, F_GETFL, 0);
    if (flags >= 0) fcntl(STDIN_FILENO, F_SETFL, flags | O_NONBLOCK);
}

int wpapsk_run_main(int argc, char **argv)
{
    wpapsk_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.session = "wpapsk";
    ctx.status_interval_ms = 1000;
    ctx.threads = (int)sysconf(_SC_NPROCESSORS_ONLN);
    if (ctx.threads < 1) ctx.threads = 1;
    if (ctx.threads > 8) ctx.threads = 8;
    const char *env_interval = getenv("HASHCAT_STATUS_INTERVAL_MS");
    if (env_interval) {
        int ms = atoi(env_interval);
        if (ms > 0) ctx.status_interval_ms = ms;
    }
    const char *handshake = NULL, *dictionary = NULL;
    int restore_position = 0;

    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (strcmp(arg, "--wpapsk") == 0 || strcmp(arg, "--status") == 0 ||
            strcmp(arg, "--status-json") == 0 || strcmp(arg, "--potfile-disable") == 0 ||
            strcmp(arg, "--restore-position") == 0) {
            if (strcmp(arg, "--restore-position") == 0) restore_position = 1;
            continue;
        }
        if (strncmp(arg, "--session=", 10) == 0) ctx.session = arg + 10;
        else if (strncmp(arg, "--outfile=", 10) == 0) ctx.outfile_path = arg + 10;
        else if (strncmp(arg, "--restore-file=", 15) == 0) ctx.restore_path = arg + 15;
        else if (strncmp(arg, "--restore-file-path=", 20) == 0) ctx.restore_path = arg + 20;
        else if (strncmp(arg, "--status-timer=", 15) == 0) {
            int sec = atoi(arg + 15);
            if (sec > 0) ctx.status_interval_ms = sec * 1000;
        } else if (strncmp(arg, "--threads=", 10) == 0) {
            int n = atoi(arg + 10);
            if (n > 0) ctx.threads = n > 16 ? 16 : n;
        } else if (arg[0] == '-') {
            /* Ignore other hashcat flags (e.g. -m 22000 -a 0 --outfile-format=3). */
            continue;
        } else if (!handshake) handshake = arg;
        else if (!dictionary) dictionary = arg;
    }
    if (!handshake || !dictionary) {
        fputs("usage: libhashcat.so --wpapsk [--session=NAME] [--outfile=PATH] <handshake.hc22000> <dictionary.txt>\n", stderr);
        return 255;
    }
    if (!load_targets(&ctx, handshake)) return 255;

    char *dict_copy = strdup(dictionary);
    if (!dict_copy) return 255;
    const char *slash = strrchr(dict_copy, '/');
    ctx.dict_name = slash ? slash + 1 : dict_copy;

    fprintf(stdout, "Counting lines in %s. Please be patient...\n", dictionary);
    fflush(stdout);
    ctx.total_lines = count_lines_exact(dictionary);
    fprintf(stdout, "Dictionary cache built: %llu candidates\n", (unsigned long long)ctx.total_lines);
    fflush(stdout);
    ctx.dict = fopen(dictionary, "rb");
    if (!ctx.dict) { fprintf(stderr, "无法打开字典文件：%s\n", dictionary); free(dict_copy); return 255; }
    if (ctx.outfile_path) {
        ctx.outfile = fopen(ctx.outfile_path, "wb");
        if (!ctx.outfile) { fprintf(stderr, "无法创建输出文件：%s\n", ctx.outfile_path); fclose(ctx.dict); free(dict_copy); return 255; }
    }
    pthread_mutex_init(&ctx.read_lock, NULL);
    pthread_mutex_init(&ctx.state_lock, NULL);
    pthread_cond_init(&ctx.state_cond, NULL);

    ctx.start_line = restore_position ? read_restore_position(ctx.restore_path) : 0;
    if (ctx.start_line > ctx.total_lines) ctx.start_line = ctx.total_lines;
    ctx.lines_done = ctx.start_line;
    if (ctx.start_line != 0) {
        char skip[MAX_LINE];
        for (uint64_t i = 0; i < ctx.start_line; i++) {
            if (!fgets(skip, sizeof(skip), ctx.dict)) { ctx.start_line = i; ctx.lines_done = i; break; }
        }
    }
    ctx.start_ms = now_ms();
    ctx.start_epoch = (int64_t)time(NULL);
    fprintf(stdout, "[s]tatus [p]ause [r]esume [b]ypass [c]heckpoint [q]uit\n");
    fflush(stdout);
    print_status(&ctx, 3);

    pthread_t *workers = calloc((size_t)ctx.threads, sizeof(*workers));
    if (!workers) { fprintf(stderr, "无法分配工作线程\n"); return 255; }
    for (int i = 0; i < ctx.threads; i++) pthread_create(&workers[i], NULL, wpapsk_worker, &ctx);

    set_nonblocking_stdin();
    int exit_code = 1;
    int final_status = 5;
    int checkpoint = 0;
    struct pollfd stdin_fd = { .fd = STDIN_FILENO, .events = POLLIN };
    for (;;) {
        int ready = poll(&stdin_fd, 1, ctx.status_interval_ms);
        if (ready < 0 && errno != EINTR) stdin_fd.fd = -1;
        if (ready > 0 && (stdin_fd.revents & (POLLIN | POLLHUP))) {
            char keys[64];
            ssize_t n = read(STDIN_FILENO, keys, sizeof(keys));
            if (n <= 0) stdin_fd.fd = -1;
            for (ssize_t i = 0; i < n; i++) {
                char key = keys[i];
                if (key == 's') print_status(&ctx, atomic_load(&ctx.paused) ? 4 : 3);
                else if (key == 'p') {
                    atomic_store(&ctx.paused, 1);
                    pthread_mutex_lock(&ctx.state_lock);
                    pthread_cond_broadcast(&ctx.state_cond);
                    pthread_mutex_unlock(&ctx.state_lock);
                    print_status(&ctx, 4);
                } else if (key == 'r') {
                    atomic_store(&ctx.paused, 0);
                    pthread_mutex_lock(&ctx.state_lock);
                    pthread_cond_broadcast(&ctx.state_cond);
                    pthread_mutex_unlock(&ctx.state_lock);
                    print_status(&ctx, 3);
                } else if (key == 'c') {
                    checkpoint = 1;
                    final_status = 10;
                    exit_code = 10;
                    atomic_store(&ctx.stop, 1);
                    break;
                } else if (key == 'q') {
                    final_status = 8;
                    exit_code = 8;
                    atomic_store(&ctx.stop, 1);
                    break;
                }
            }
        }
        pthread_mutex_lock(&ctx.state_lock);
        pthread_cond_broadcast(&ctx.state_cond);
        pthread_mutex_unlock(&ctx.state_lock);
        if (checkpoint || exit_code == 8) break;
        if (atomic_load(&ctx.found)) { final_status = 6; exit_code = 0; break; }
        print_status(&ctx, atomic_load(&ctx.paused) ? 4 : 3);
        if (ctx.lines_done >= ctx.total_lines && atomic_load(&ctx.active) == 0) break;
    }

    atomic_store(&ctx.stop, 1);
    pthread_mutex_lock(&ctx.state_lock);
    pthread_cond_broadcast(&ctx.state_cond);
    pthread_mutex_unlock(&ctx.state_lock);
    for (int i = 0; i < ctx.threads; i++) pthread_join(workers[i], NULL);
    free(workers);
    if (!checkpoint && exit_code != 8) {
        if (atomic_load(&ctx.found)) { final_status = 6; exit_code = 0; }
        else { final_status = 5; exit_code = 1; }
    }
    if (checkpoint) {
        pthread_mutex_lock(&ctx.state_lock);
        int ok = write_restore(&ctx);
        pthread_mutex_unlock(&ctx.state_lock);
        if (!ok) { fprintf(stderr, "无法保存恢复点\n"); exit_code = 255; final_status = 13; }
    }
    print_status(&ctx, final_status);
    if (ctx.outfile) fclose(ctx.outfile);
    fclose(ctx.dict);
    pthread_cond_destroy(&ctx.state_cond);
    pthread_mutex_destroy(&ctx.state_lock);
    pthread_mutex_destroy(&ctx.read_lock);
    free(ctx.targets);
    free(ctx.essids);
    free(dict_copy);
    return exit_code;
}
