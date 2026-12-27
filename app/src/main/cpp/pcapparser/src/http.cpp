#include "http.h"
#include "conversation.h"
#include "protocols.h"

#include <picohttpparser.h>
#include <algorithm>
#include <charconv>
#include <cctype>
#include <map>
#include <string_view>
#include <zlib.h>
#include <array>

namespace pcap {
namespace {
std::string lower(std::string value) {
    for (char &c : value) c = char(std::tolower(static_cast<unsigned char>(c)));
    return value;
}
std::string latin1(View bytes) {
    std::string text;
    for (size_t i = 0; i < bytes.size; ++i) {
        if (bytes[i] < 128) text.push_back(char(bytes[i]));
        else { text.push_back(char(0xc0 | bytes[i] >> 6)); text.push_back(char(0x80 | (bytes[i] & 63))); }
    }
    return text;
}
Bytes binary(const Json &value) { return value.is_binary() ? Bytes(value.get_binary().begin(), value.get_binary().end()) : Bytes(); }
View view(const std::string &text) { return View(text.data(), text.size()); }
struct Charset {
    std::string_view name, canonical;
    const uint16_t *single, *pairs;
};
#include "http_charsets.inc"

void append_character(std::string &text, uint32_t value) {
    if (value > 0x10ffff || (value >= 0xd800 && value <= 0xdfff)) value = 0xfffd;
    if (value < 128) { text.push_back(char(value)); return; }
    int continuation = value < 0x800 ? 1 : value < 0x10000 ? 2 : 3;
    text.push_back(char((continuation == 1 ? 0xc0 : continuation == 2 ? 0xe0 : 0xf0) | (value >> (6 * continuation))));
    while (continuation) text.push_back(char(0x80 | ((value >> (6 * --continuation)) & 63)));
}

size_t legacy_character(const Charset &codec, View data, bool final, uint32_t &value) {
    const auto first = data[0];
    value = 0xfffd;
    if (first == 143 && codec.canonical == "euc_jp") {
        if (data.size < 3) return final ? data.size : 0;
        if (data[1] >= 161 && data[1] <= 254 && data[2] >= 161 && data[2] <= 254)
            value = jis0212[(data[1] - 161) * 94 + data[2] - 161];
        return value == 0xfffd ? 1 : 3;
    }
    const auto single = codec.single[first];
    if (single < 0xd800 || single > 0xdfff) { value = single; return 1; }
    if (data.size < 2) return final ? 1 : 0;
    if (codec.canonical == "gb18030" && data[1] >= '0' && data[1] <= '9') {
        if (data.size < 4) return final ? data.size : 0;
        if (data[2] < 129 || data[2] > 254 || data[3] < '0' || data[3] > '9') return 1;
        const uint32_t index = (((first - 129) * 10 + data[1] - '0') * 126 + data[2] - 129) * 10 + data[3] - '0';
        auto it = std::lower_bound(std::begin(gb_ranges), std::end(gb_ranges), index,
            [](const auto &range, uint32_t n) { return range.last < n; });
        if (it == std::end(gb_ranges) || it->first > index) return 1;
        value = it->code + index - it->first;
        return 4;
    }
    value = codec.pairs[(single - 0xd800) * 256 + data[1]];
    return value == 0xfffd ? 1 : 2;
}

// Only the unfinished code unit and the resolved byte order survive between input chunks.
std::string text(Json &message, View bytes, bool final) {
    std::string charset = message.value("charset", "utf-8");
    std::replace(charset.begin(), charset.end(), '_', '-');
    auto codec = std::lower_bound(std::begin(charsets), std::end(charsets), charset,
        [](const Charset &entry, std::string_view name) { return entry.name < name; });
    if (codec == std::end(charsets) || codec->name != charset) codec = nullptr;
    charset = codec ? std::string(codec->canonical) : "utf-8";
    Bytes pending = message.contains("textCarry") ? binary(message["textCarry"]) : Bytes();
    if (bytes.size) pending.insert(pending.end(), bytes.data, bytes.data + bytes.size);
    View input(pending);
    std::string result;
    auto save = [&] {
        message["charset"] = charset;
        message["textCarry"] = Json::binary(input.copy());
        return std::move(result);
    };
    if (charset == "utf-8-sig") {
        if (input.size < 3 && !final) return save();
        if (input.size >= 3 && input[0] == 0xef && input[1] == 0xbb && input[2] == 0xbf) input = input.sub(3);
        charset = "utf-8";
    }
    if (charset == "utf-8") {
        size_t size = input.size;
        if (!final && size) {
            size_t start = size - 1;
            while (start && size - start < 4 && (input[start] & 0xc0) == 0x80) --start;
            uint8_t first = input[start];
            size_t length = first >= 0xc2 && first <= 0xdf ? 2 : first >= 0xe0 && first <= 0xef ? 3 : first >= 0xf0 && first <= 0xf4 ? 4 : 1;
            if (length > size - start) size = start;
        }
        result = utf8(input.sub(0, size));
        input = input.sub(size);
        return save();
    }
    if (codec && codec->single) {
        while (input.size) {
            uint32_t value;
            size_t consumed = legacy_character(*codec, input, final, value);
            if (!consumed) break;
            append_character(result, value);
            input = input.sub(consumed);
        }
        return save();
    }
    const size_t width = charset.compare(0, 6, "utf-16") == 0 ? 2 : 4;
    if (charset.size() == 6 && input.size >= width) {
        bool big = (width == 2 ? be16(input) : be32(input)) == 0xfeff;
        if (big || (width == 2 ? le16(input) : le32(input)) == 0xfeff) input = input.sub(width);
        charset += big ? "-be" : "-le";
    }
    const bool big = charset.find("-be") != std::string::npos;
    while (input.size >= width) {
        uint32_t value = width == 2 ? (big ? be16(input) : le16(input)) : (big ? be32(input) : le32(input));
        if (width == 2 && value >= 0xd800 && value <= 0xdbff) {
            if (input.size < 4) break;
            uint32_t low = big ? be16(input, 2) : le16(input, 2);
            if (low >= 0xdc00 && low <= 0xdfff) {
                value = 0x10000 + (value - 0xd800) * 1024 + (low - 0xdc00);
                input = input.sub(2);
            }
        }
        append_character(result, value);
        input = input.sub(width);
    }
    if (final && input.size) { append_character(result, 0xfffd); input = View(); }
    return save();
}
phr_chunked_decoder chunk_decoder(const Json &value) {
    phr_chunked_decoder decoder{}; decoder.consume_trailer = 1;
    if (!value.empty()) {
        decoder.bytes_left_in_chunk = value.value("left", size_t(0));
        decoder._hex_count = value.value("hex", char(0)); decoder._state = value.value("state", char(0));
        decoder._total_read = value.value("read", uint64_t(0)); decoder._total_overhead = value.value("overhead", uint64_t(0));
    }
    return decoder;
}
Json chunk_state(const phr_chunked_decoder &decoder) {
    return Json{{"left", decoder.bytes_left_in_chunk}, {"hex", int(decoder._hex_count)}, {"state", int(decoder._state)},
        {"read", decoder._total_read}, {"overhead", decoder._total_overhead}};
}
std::string domain(const std::string &url) {
    size_t start = url.find("://"); start = start == std::string::npos ? 0 : start + 3;
    size_t end = url.find_first_of("/?#", start);
    std::string host = url.substr(start, end == std::string::npos ? end : end - start);
    size_t user = host.find_last_of('@'); if (user != std::string::npos) host.erase(0, user + 1);
    if (!host.empty() && host[0] == '[') { size_t last = host.find(']'); return last == std::string::npos ? "" : host.substr(1, last - 1); }
    return host.substr(0, host.find(':'));
}
bool prefix(std::string_view data) {
    for (std::string_view value : {"GET ", "POST ", "HEAD ", "PUT ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT ", "TRACE ", "HTTP/"})
        if (data.substr(0, value.size()) == value || value.substr(0, data.size()) == data) return true;
    return false;
}
}
struct Http::Cache {
    struct Inflater {
        z_stream stream{};
        Bytes input;
        uint64_t cursor = 0, output = 0, touched = 0;
        int64_t packet = 0;
        explicit Inflater(const std::string &encoding) {
            if (inflateInit2(&stream, encoding == "gzip" ? 31 : 15) != Z_OK) throw std::runtime_error("cannot allocate HTTP inflater");
        }
        ~Inflater() { inflateEnd(&stream); }
    };
    std::map<std::pair<int64_t, std::string>, std::unique_ptr<Inflater>> values;
    uint64_t clock = 0;
};
Http::Http(Store &store) : store_(store), cache_(std::make_unique<Cache>()) {
    work_pending_ = store_.scalar("SELECT EXISTS(SELECT 1 FROM http_bodies WHERE requested=1 AND done=0)") != 0;
}
Http::~Http() = default;
void Http::reset() noexcept {
    cache_->values.clear();
    work_pending_ = true;
}
bool Http::prepare(int64_t id, const std::string &requested) {
    std::string channel = requested == "request" || requested == "requestBody" ? "request" : requested == "response" || requested == "responseBody" ? "response" : "";
    if (channel.empty()) return false;
    { auto s = store_.sql("SELECT done,error FROM http_bodies WHERE record=? AND channel=?"); s.bind(1, id).bind(2, channel); if (!s.step() || s.integer(0)) return false; }
    store_.add_meta("contentRequest", 1);
    store_.sql("UPDATE http_bodies SET requested=1,touched=? WHERE record=? AND channel=?").bind(1, store_.meta("contentRequest")).bind(2, id).bind(3, channel).step();
    work_pending_ = true;
    return true;
}
bool Http::pump() {
    int64_t id = 0, produced = 0; std::string channel, encoding, charset; bool closed = false; Bytes carry;
    {
        auto s = store_.sql("SELECT record,channel,encoding,charset,closed,produced,carry FROM http_bodies WHERE requested=1 AND done=0 ORDER BY touched DESC LIMIT 1");
        if (!s.step()) { work_pending_ = false; return false; }
        id = s.integer(0); channel = s.text(1); encoding = s.text(2); charset = s.text(3); closed = s.integer(4) != 0; produced = s.integer(5); carry = s.blob(6);
    }
    auto key = std::make_pair(id, channel); auto found = cache_->values.find(key);
    if (found == cache_->values.end()) {
        size_t maximum = size_t(std::clamp<uint64_t>(store_.memory_budget() / (1024 * 1024), 1, 8));
        while (cache_->values.size() >= maximum) {
            auto oldest = std::min_element(cache_->values.begin(), cache_->values.end(), [](const auto &a, const auto &b) { return a.second->touched < b.second->touched; });
            cache_->values.erase(oldest);
        }
        found = cache_->values.emplace(key, std::make_unique<Cache::Inflater>(encoding)).first;
    }
    auto &decoder = *found->second; decoder.touched = ++cache_->clock;
    std::string error;
    bool input_empty = false;
    if (!decoder.stream.avail_in) {
        auto source = store_.content(id, channel == "request" ? "rawRequestBody" : "rawResponseBody", decoder.cursor, 16384);
        if (source.cursor != decoder.cursor) error = "compressed body is no longer fully retained";
        else if (source.bytes.empty()) {
            decoder.stream.next_in = nullptr; input_empty = true;
        } else {
            decoder.input = std::move(source.bytes); decoder.packet = source.packet;
            decoder.stream.next_in = decoder.input.data(); decoder.stream.avail_in = uInt(decoder.input.size());
        }
    }
    bool done = false;
    Json conversion{{"charset", charset}, {"textCarry", Json::binary(carry)}};
    if (error.empty()) {
        std::array<uint8_t, 8192> output{};
        decoder.stream.next_out = output.data(); decoder.stream.avail_out = uInt(output.size());
        uInt before = decoder.stream.avail_in;
        int status = inflate(&decoder.stream, Z_NO_FLUSH);
        decoder.cursor += before - decoder.stream.avail_in;
        size_t count = output.size() - decoder.stream.avail_out;
        uint64_t begin = decoder.output; decoder.output += count;
        if (decoder.output > uint64_t(produced)) {
            size_t skip = produced > int64_t(begin) ? size_t(uint64_t(produced) - begin) : 0;
            std::string decoded = text(conversion, View(output.data() + skip, count - skip), false);
            store_.append(id, channel, view(decoded), decoder.packet); store_.append(id, channel + "Body", view(decoded), decoder.packet);
            produced = int64_t(decoder.output);
        }
        done = status == Z_STREAM_END;
        if (status != Z_OK && status != Z_STREAM_END && status != Z_BUF_ERROR) error = "invalid compressed HTTP body";
        else if (status == Z_BUF_ERROR && before == decoder.stream.avail_in && !count) {
            if (input_empty && !closed) {
                store_.sql("UPDATE http_bodies SET requested=2 WHERE record=? AND channel=?").bind(1, id).bind(2, channel).step();
                return true;
            }
            error = input_empty ? "compressed body ended before the decoder finished" : "compressed HTTP body made no progress";
        }
        if (done && decoder.output < uint64_t(produced)) error = "compressed HTTP body changed while decoding";
    }
    if (done && error.empty()) {
        std::string tail = text(conversion, View(), true);
        store_.append(id, channel, view(tail), decoder.packet); store_.append(id, channel + "Body", view(tail), decoder.packet);
    }
    Bytes next_carry = binary(conversion.at("textCarry"));
    store_.sql("UPDATE http_bodies SET produced=?,carry=?,done=?,error=?,charset=? WHERE record=? AND channel=?")
        .bind(1, produced).bind(2, View(next_carry)).bind(3, done || !error.empty()).bind(4, error)
        .bind(5, conversion.at("charset").get<std::string>()).bind(6, id).bind(7, channel).step();
    Json record = store_.record(id);
    if (!record.empty()) {
        if (!error.empty()) { record[channel + "DecodeError"] = error; record[channel + "Done"] = false; record["complete"] = false; }
        store_.update_record(id, record); store_.add_meta("revision", 1);
    }
    if (done || !error.empty()) cache_->values.erase(key);
    return true;
}
void Http::body(Json &message, View bytes, int64_t packet) {
    if (!bytes.size) return;
    int64_t id = message.at("record"); std::string channel = message.at("channel");
    store_.append(id, "raw" + std::string(channel == "request" ? "RequestBody" : "ResponseBody"), bytes, packet);
    store_.sql("UPDATE http_bodies SET requested=CASE WHEN requested=2 THEN 1 ELSE requested END WHERE record=? AND channel=?").bind(1, id).bind(2, channel).step();
    if (message.value("encoding", "") == "gzip" || message.value("encoding", "") == "deflate") work_pending_ = true;
    Json record = store_.record(id);
    if (record.empty()) return;
    std::string direction = message.at("direction");
    record[direction] = record.value(direction, uint64_t(0)) + bytes.size;
    if (message.value("encoding", "") != "gzip" && message.value("encoding", "") != "deflate") {
        std::string content = text(message, bytes, false);
        store_.append(id, channel, view(content), packet); store_.append(id, channel + "Body", view(content), packet);
    }
    store_.update_record(id, record);
}
void Http::finish(Json &message, bool complete, int64_t packet) {
    int64_t id = message.at("record"); Json record = store_.record(id);
    if (!record.empty()) {
        std::string channel = message.at("channel");
        if (message.value("encoding", "") != "gzip" && message.value("encoding", "") != "deflate") {
            std::string tail = text(message, View(), true);
            store_.append(id, channel, view(tail), packet); store_.append(id, channel + "Body", view(tail), packet);
        }
        record[channel + "Done"] = complete;
        record["complete"] = record.value("requestDone", false) && record.value("responseDone", false);
        store_.update_record(id, record);
        store_.sql("UPDATE http_bodies SET closed=?,requested=CASE WHEN requested=2 THEN 1 ELSE requested END WHERE record=? AND channel=?").bind(1, complete ? 1 : 2).bind(2, id).bind(3, channel).step();
        if (message.value("encoding", "") == "gzip" || message.value("encoding", "") == "deflate") work_pending_ = true;
    }
    message = Json::object();
}
void Http::consume(Json &connection, Json &stream, Json &container, const ProtocolContext &context, View input, bool fin, bool reset) {
    if (container.value("kind", "tcp") == "https") return;
    Bytes buffer = stream.contains("httpBuffer") ? binary(stream["httpBuffer"]) : Bytes();
    if (input.size) buffer.insert(buffer.end(), input.data, input.data + input.size);
    const size_t limit = size_t(std::min<uint64_t>(65536, store_.memory_budget() / 8));
    Json message = stream.value("httpMessage", Json::object());
    size_t offset = 0;
    const std::string counter = context.direction == 2 ? "downloadBytes" : "uploadBytes";
    const int64_t buffer_start = container.value(counter,int64_t(0)) - int64_t(buffer.size());
    auto claim = [&](size_t count) {
        claim_stream_bytes(store_,connection.at("record"),context.direction,buffer_start+int64_t(offset),int64_t(count));
    };
    while (offset < buffer.size()) {
        View data = View(buffer).sub(offset);
        if (!message.empty()) {
            if (store_.record(message.value("record", int64_t(0))).empty()) { message = Json::object(); break; }
            size_t count = data.size;
            bool done = false, valid = true;
            if (message.value("chunked", false)) {
                auto decoder = chunk_decoder(message.value("chunkState", Json::object()));
                Bytes part = data.copy(); size_t decoded = part.size();
                ssize_t remaining = phr_decode_chunked(&decoder, reinterpret_cast<char *>(part.data()), &decoded);
                valid = remaining != -1; done = remaining >= 0;
                if (done) count -= size_t(remaining);
                message["chunkState"] = chunk_state(decoder);
                if (valid) body(message, View(part).sub(0, decoded), context.packet);
            } else {
                int64_t remaining = message.value("remaining", int64_t(-1));
                if (remaining >= 0) { count = std::min<uint64_t>(count, uint64_t(remaining)); message["remaining"] = remaining - int64_t(count); done = count == uint64_t(remaining); }
                body(message, data.sub(0, count), context.packet);
            }
            if (!valid) { connection["partial"] = true; finish(message, false, context.packet); offset = buffer.size(); break; }
            store_.append(message.at("record"), message.at("channel") == "request" ? "rawRequest" : "rawResponse", data.sub(0, count), context.packet);
            // Claim the original wire bytes, including chunk sizes and trailers.
            claim(count);
            offset += count;
            if (done) { finish(message, true, context.packet); continue; }
            break;
        }
        std::string_view current(reinterpret_cast<const char *>(data.data), data.size);
        // Coalesced segments may begin with opaque data or include it between two
        // messages. Skip only the opaque prefix, including after a failed candidate.
        if (!prefix(current)) {
            const auto candidate = current.find_first_of("GPHDOCT",1);
            if (candidate == std::string_view::npos) { offset = buffer.size(); break; }
            offset += candidate;
            continue;
        }
        bool response = current.substr(0, 5) == "HTTP/";
        phr_header headers[128]; size_t header_count = 128, method_size = 0, path_size = 0, reason_size = 0;
        const char *method = nullptr, *path = nullptr, *reason = nullptr; int minor = 0, status = 0;
        int size = response ? phr_parse_response(current.data(), current.size(), &minor, &status, &reason, &reason_size, headers, &header_count, 0) :
            phr_parse_request(current.data(), current.size(), &method, &method_size, &path, &path_size, &minor, headers, &header_count, 0);
        if (size == -2) { if (data.size > limit) { connection["partial"] = true; offset = buffer.size(); } break; }
        if (size < 0) { ++offset; continue; }
        std::map<std::string, std::string> fields;
        for (size_t i = 0; i < header_count; ++i) {
            if (!headers[i].name) continue;
            std::string key = lower(std::string(headers[i].name, headers[i].name_len));
            std::string value(headers[i].value, headers[i].value_len);
            auto found = fields.find(key);
            if (found != fields.end()) {
                if (key == "content-length" && found->second != value) { connection["partial"] = true; offset = buffer.size(); break; }
                if (key != "content-length") found->second += "," + value;
            } else fields.emplace(key, value);
        }
        if (offset == buffer.size()) break;
        bool informational = response && status >= 100 && status < 200 && status != 101;
        Json queue = connection.value("httpRequests", Json::array());
        int64_t id = response && !queue.empty() ? queue.front().at("id").get<int64_t>() : 0;
        Json record = id ? store_.record(id) : Json::object();
        std::string request_method = response ? (!queue.empty() ? queue.front().value("method", "") : "") : std::string(method, method_size);
        bool no_body = response && (informational || status == 101 || status == 204 || status == 304 || request_method == "HEAD" || (request_method == "CONNECT" && status >= 200 && status < 300));
        bool chunked = !no_body && lower(fields["transfer-encoding"]).find("chunked") != std::string::npos;
        int64_t remaining = no_body || !response ? 0 : -1;
        if (!no_body && !fields["content-length"].empty() && !chunked) {
            const std::string &length = fields["content-length"];
            auto parsed = std::from_chars(length.data(), length.data() + length.size(), remaining);
            if (parsed.ec != std::errc() || parsed.ptr != length.data() + length.size() || remaining < 0) { connection["partial"] = true; offset = buffer.size(); break; }
        }
        if (record.empty()) {
            record = container; record.erase("id"); record.erase("revision"); record.erase("tcpStreamId");
            record["kind"] = "http"; record["protocol"] = "HTTP/1." + std::to_string(minor);
            record["tcpStreamId"] = container.at("id"); record["streamContainer"] = false;
            record["uploadBytes"] = 0; record["downloadBytes"] = 0; record["complete"] = false;
            record["timestampUnixMillis"] = context.timestamp;
            std::string summary = response ? "HTTP response · request not captured" :
                request_method + " " + std::string(path, path_size) + " HTTP/1." + std::to_string(minor) +
                (fields["host"].empty() ? "" : " · " + fields["host"]);
            record["summary"] = utf8(view(summary.substr(0, 512)));
            id = store_.record(context.packet, record, Priority::other); record = store_.record(id);
        }
        std::string channel = response ? "response" : "request";
        record["contentType"] = utf8(view(fields["content-type"].substr(0, 512)));
        record[channel + "HeaderCount"] = header_count;
        record["protocol"] = "HTTP/1." + std::to_string(minor);
        if (response) { record["statusCode"] = status; if (!informational && !queue.empty()) queue.erase(queue.begin()); }
        else {
            record["method"] = request_method;
            std::string target(path, path_size), host = fields["host"];
            if (host.empty()) {
                host = container.value("destinationAddress", "");
                auto port = host.rfind(':');
                if (port != std::string::npos) host.resize(port);
                if (host.find(':') != std::string::npos && host.front() != '[') host = "[" + host + "]";
            }
            std::string url = target.find("://") != std::string::npos ? target : "http://" + host + target;
            record["url"] = utf8(view(url.substr(0, 2048))); record["domain"] = utf8(view(lower(domain(url)).substr(0, 253)));
            queue.push_back(Json{{"id", id}, {"method", request_method}}); if (queue.size() > 256) queue.erase(queue.begin());
        }
        connection["httpRequests"] = std::move(queue);
        std::string encoding = lower(fields["content-encoding"]);
        record[channel + "Encoding"] = encoding;
        record[channel + "Charset"] = "utf-8";
        std::string content_type = lower(fields["content-type"]); size_t charset = content_type.find("charset=");
        if (charset != std::string::npos) {
            std::string value = content_type.substr(charset + 8); size_t start = value.find_first_not_of(" \"'");
            if (start != std::string::npos) record[channel + "Charset"] = utf8(view(value.substr(start, std::min<size_t>(64, value.find_first_of(" ;\"'", start) - start))));
        }
        container["streamContainer"] = true;
        container["hasHttp"] = true;
        // A single segment can contain the end of one message and the start of the next.
        // Count the buffered prefix too. A 1xx response belongs to the same response range.
        if (!record.contains(channel + "StreamStart")) {
            record[channel + "StreamStart"] = buffer_start + int64_t(offset);
            record[channel + "Direction"] = context.direction;
        }
        record[counter] = record.value(counter, uint64_t(0)) + uint64_t(size);
        store_.update_record(id, record);
        std::string header = latin1(data.sub(0, size));
        store_.append(id, channel, view(header), context.packet); store_.append(id, channel + "Headers", view(header), context.packet);
        store_.append(id, response ? "rawResponse" : "rawRequest", data.sub(0, size), context.packet);
        claim(size_t(size));
        message = Json{{"record", id}, {"channel", channel}, {"direction", counter}, {"remaining", remaining}, {"chunked", chunked},
            {"encoding", encoding}, {"charset", record.at(channel + "Charset")}};
        if (!no_body && (chunked || remaining != 0) && (encoding == "gzip" || encoding == "deflate")) {
            store_.sql("INSERT INTO http_bodies(record,channel,encoding,charset) VALUES(?,?,?,?) ON CONFLICT(record,channel) DO UPDATE SET encoding=excluded.encoding,charset=excluded.charset")
                .bind(1, id).bind(2, channel).bind(3, encoding).bind(4, record.at(channel + "Charset").get<std::string>()).step();
        }
        offset += size_t(size);
        if (!chunked && remaining == 0) { if (informational) message = Json::object(); else finish(message, true, context.packet); }
    }
    if (!message.empty() && (fin || reset)) {
        bool complete = !reset && !message.value("chunked", false) && message.value("remaining", int64_t(-1)) == -1;
        finish(message, complete, context.packet);
    }
    Bytes tail = View(buffer).sub(offset).copy();
    if (tail.size() > limit) { tail.clear(); connection["partial"] = true; }
    stream["httpBuffer"] = Json::binary(std::move(tail)); stream["httpMessage"] = std::move(message);
}
}
