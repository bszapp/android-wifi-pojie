#include "pcapparser.h"

#include <jni.h>
#include <algorithm>
#include <codecvt>
#include <locale>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
pcapparser_session *session(jlong value) { return reinterpret_cast<pcapparser_session *>(value); }
std::string text(JNIEnv *env, jstring value) {
    if (!value) throw std::invalid_argument("null string");
    const jchar *chars = env->GetStringChars(value, nullptr);
    if (!chars) throw std::bad_alloc();
    std::u16string input(reinterpret_cast<const char16_t *>(chars), size_t(env->GetStringLength(value)));
    env->ReleaseStringChars(value, chars);
    return std::wstring_convert<std::codecvt_utf8_utf16<char16_t>, char16_t>().to_bytes(input);
}
void failure(JNIEnv *env, const char *message) { if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message); }
void check(JNIEnv *env, int status, char *error) {
    if (status) failure(env, error ? error : "native parser failed");
    pcapparser_free(error);
}
template<typename F> auto guarded(JNIEnv *env, F fn) -> decltype(fn()) {
    try { return fn(); } catch (const std::exception &error) { failure(env, error.what()); return {}; }
}
}
struct EventSink { JNIEnv *env; jobject consumer; jmethodID method; };
static int dispatch_event(void *context, const char *json) {
    auto &sink = *static_cast<EventSink *>(context);
    jstring value = sink.env->NewStringUTF(json);
    if (!value) return 0;
    sink.env->CallVoidMethod(sink.consumer,sink.method,value);
    sink.env->DeleteLocalRef(value);
    return !sink.env->ExceptionCheck();
}
extern "C" {
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_listen(JNIEnv *env, jclass, jlong handle, jobject consumer) {
    auto method = env->GetMethodID(env->GetObjectClass(consumer),"accept","(Ljava/lang/Object;)V");
    if (!method) return;
    EventSink sink{env,consumer,method};
    char *error = nullptr;
    int result = pcapparser_events(session(handle), dispatch_event, &sink, &error);
    check(env,result,error);
}
JNIEXPORT jboolean JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_offerFrame(
    JNIEnv *env, jclass, jlong handle, jstring type, jlong source, jlong timestamp, jint link, jint original,
    jbyteArray bytes, jint length, jobject descriptor, jlong offset, jboolean defer) {
    return guarded(env, [&]() -> jboolean {
        if (!bytes || length < 0 || length > env->GetArrayLength(bytes) || original < length ||
            timestamp < 0 || length > 16*1024*1024) throw std::invalid_argument("invalid input");
        int fd = -1;
        if (descriptor) {
#ifdef __ANDROID__
            auto field = env->GetFieldID(env->GetObjectClass(descriptor),"descriptor","I");
#else
            auto field = env->GetFieldID(env->GetObjectClass(descriptor),"fd","I");
#endif
            if (!field) return JNI_FALSE;
            fd = env->GetIntField(descriptor,field);
        }
        // Seekable files only need a prefix for statistics. Never expose a dummy
        // pointer with a claimed full-packet length to the native reader.
        jbyte prefix[96];
        std::vector<jbyte> payload;
        jbyte *data = prefix;
        jsize size = length;
        if (defer && fd >= 0 && offset >= 0) {
            size = std::min<jsize>(length, sizeof(prefix));
            if (size) env->GetByteArrayRegion(bytes, 0, size, prefix);
            if (env->ExceptionCheck()) return JNI_FALSE;
            if (link == 127 && size >= 8) {
                const auto rt = uint8_t(prefix[2]) | (uint8_t(prefix[3]) << 8);
                size = std::min<jsize>(length, rt + 24);
            }
        }
        if (size > jsize(sizeof(prefix)) || !defer || fd < 0 || offset < 0) {
            if (size > jsize(sizeof(prefix))) { payload.resize(size); data = payload.data(); }
            if (size) env->GetByteArrayRegion(bytes, 0, size, data);
            if (env->ExceptionCheck()) return JNI_FALSE;
        }
        int sent = 0; char *error = nullptr;
        int result = pcapparser_offer(session(handle),text(env,type).c_str(),source,timestamp,link,original,fd,offset,
            data,size,length,defer,&sent,&error);
        check(env,result,error);
        return sent ? JNI_TRUE : JNI_FALSE;
    });
}
JNIEXPORT jlong JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_open(JNIEnv *env, jobject, jstring path, jlong disk, jlong memory) {
    return guarded(env, [&]() -> jlong { if (disk < 0 || memory < 0) throw std::invalid_argument("negative quota"); char *error = nullptr; auto *result = pcapparser_open(text(env, path).c_str(), uint64_t(disk), uint64_t(memory), &error); check(env, result ? 0 : -1, error); return reinterpret_cast<jlong>(result); });
}
JNIEXPORT jstring JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_query(JNIEnv *env, jobject, jlong handle, jstring request) {
    return guarded(env, [&]() -> jstring { char *error = nullptr; char *result = pcapparser_query(session(handle), text(env, request).c_str(), &error); check(env, result ? 0 : -1, error); if (!result) return nullptr; jstring value = env->NewStringUTF(result); pcapparser_free(result); return value; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_importPcap(JNIEnv *env, jobject, jlong handle, jlong source, jstring path) {
    guarded(env, [&]() { char *error = nullptr; int result = pcapparser_import(session(handle), uint64_t(source), text(env, path).c_str(), &error); check(env, result, error); return 0; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_packet(JNIEnv *env, jobject, jlong handle, jlong source, jlong timestamp, jint link, jint original, jbyteArray bytes) {
    guarded(env, [&]() { if (!bytes || timestamp < 0 || original < 0) throw std::invalid_argument("invalid packet"); jsize length = env->GetArrayLength(bytes); if (length > 16 * 1024 * 1024) throw std::invalid_argument("packet exceeds native maximum"); std::string buffer(size_t(length), '\0'); env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte *>(buffer.data())); if (env->ExceptionCheck()) return 0; char *error = nullptr; int result = pcapparser_packet(session(handle), uint64_t(source), uint64_t(timestamp), uint32_t(link), uint32_t(original), buffer.data(), buffer.size(), &error); check(env, result, error); return 0; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_credential(JNIEnv *env, jclass, jlong handle, jbyteArray ssid, jstring password, jboolean raw) {
    guarded(env, [&]() { if (!ssid || env->GetArrayLength(ssid) > 32) throw std::invalid_argument("invalid SSID"); std::vector<jbyte> bytes(size_t(env->GetArrayLength(ssid))); env->GetByteArrayRegion(ssid, 0, jsize(bytes.size()), bytes.data()); if (env->ExceptionCheck()) return 0; char *error = nullptr; int result = pcapparser_credential(session(handle), bytes.data(), bytes.size(), text(env, password).c_str(), raw != 0, &error); check(env, result, error); return 0; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_credentialResult(JNIEnv *env, jclass, jlong handle, jbyteArray ssid, jstring password, jboolean raw, jboolean failed, jlong epoch) {
    guarded(env, [&]() { if (!ssid || env->GetArrayLength(ssid) > 32) throw std::invalid_argument("invalid SSID"); std::vector<jbyte> bytes(size_t(env->GetArrayLength(ssid))); env->GetByteArrayRegion(ssid, 0, jsize(bytes.size()), bytes.data()); if (env->ExceptionCheck()) return 0; std::string value = !password && failed ? "" : text(env, password); char *error = nullptr; int result = pcapparser_credential_result(session(handle), bytes.data(), bytes.size(), value.c_str(), raw != 0, failed != 0, epoch, &error); check(env, result, error); return 0; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_invalidateCredentials(JNIEnv *env, jclass, jlong handle) { char *error = nullptr; int result = pcapparser_credentials_invalidate(session(handle), &error); check(env, result, error); }
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_exportPcap(JNIEnv *env, jclass, jlong handle, jint fd, jstring filter) {
    guarded(env, [&]() { char *error = nullptr; int result = pcapparser_export(session(handle), fd, text(env, filter).c_str(), &error); check(env, result, error); return 0; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_flush(JNIEnv *env, jobject, jlong handle) { char *error = nullptr; int result = pcapparser_flush(session(handle), &error); check(env, result, error); }
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_clear(JNIEnv *env, jclass, jlong handle, jboolean handshakes_only) {
    guarded(env, [&]() { char *error = nullptr; int result = pcapparser_clear(session(handle), handshakes_only != 0, &error); check(env, result, error); return 0; });
}
JNIEXPORT void JNICALL Java_io_github_bszapp_wifitoolbox_contract_world_modules_capture_NativePcapParser_close(JNIEnv *, jobject, jlong handle) { pcapparser_close(session(handle)); }
}
