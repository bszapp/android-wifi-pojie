#include "protocols.h"
#include "quic_initial.h"

#include <tins/arp.h>
#include <tins/bootp.h>
#include <tins/dhcp.h>
#include <tins/dns.h>
#include <tins/exceptions.h>
#include <tins/icmp.h>
#include <tins/icmpv6.h>
#include <tins/ip.h>
#include <tins/ipv6.h>
#include <tins/rawpdu.h>
#include <tins/tcp.h>
#include <tins/tcp_ip/data_tracker.h>
#include <tins/udp.h>
#include <memory>
#include <algorithm>
#include <cctype>

namespace pcap {
namespace {
Json metadata(const ProtocolContext &c, const std::string &kind, const std::string &source,
        const std::string &destination, const std::string &summary, size_t size) {
    return Json{{"timestampUnixMillis", c.timestamp}, {"kind", kind}, {"sourceAddress", source},
        {"destinationAddress", destination}, {"summary", summary}, {"complete", true},
        {"bssid", c.bssid}, {"deviceMac", c.device}, {"ssid", c.ssid}, {"deviceName", ""},
        {"uploadBytes", c.direction == 1 ? size : 0}, {"downloadBytes", c.direction == 2 ? size : 0},
        {"transport", "other"}, {"protocol", [&] { std::string name = kind; for (char &c : name) c = char(std::toupper(static_cast<unsigned char>(c))); return name; }()}, {"streamContainer", false}};
}
View payload(const Tins::PDU &pdu) {
    const auto *raw = pdu.find_pdu<Tins::RawPDU>();
    return raw ? View(raw->payload().data(), raw->payload().size()) : View();
}
std::string client_hello_name(View hello) {
    if (hello.size < 35) return {};
    size_t offset = 35 + hello[34];
    if (offset + 2 > hello.size) return {};
    offset += 2 + be16(hello, offset);
    if (offset >= hello.size) return {};
    offset += 1 + hello[offset];
    if (offset + 2 > hello.size) return {};
    size_t end = offset + 2 + be16(hello, offset); offset += 2;
    if (end > hello.size) return {};
    std::string name;
    while (offset + 4 <= end) {
        uint16_t kind = be16(hello, offset), length = be16(hello, offset + 2); offset += 4;
        if (offset + length > end) return {};
        if (kind == 0xfe0d) return {};
        if (kind == 0 && length >= 5) {
            View names = hello.sub(offset, length);
            size_t limit = 2 + be16(names);
            if (limit > names.size) return {};
            for (size_t item = 2; item + 3 <= limit;) {
                unsigned type = names[item]; size_t size = be16(names, item + 1); item += 3;
                if (item + size > limit) return {};
                if (type == 0 && size <= 253) name = utf8(names.sub(item, size));
                item += size;
            }
        }
        offset += length;
    }
    return name;
}
Bytes get_binary(const Json &value) { return value.is_binary() ? Bytes(value.get_binary().begin(), value.get_binary().end()) : Bytes(); }
void inspect_tls(Json &stream, Json &record, View data, const ProtocolContext &context, Store &store, int64_t id) {
    if (stream.value("inspected", false)) return;
    Bytes probe = stream.contains("probe") ? get_binary(stream["probe"]) : Bytes();
    size_t append = std::min<size_t>(65536 - std::min<size_t>(65536, probe.size()), data.size);
    probe.insert(probe.end(), data.data, data.data + append);
    if (probe.empty()) return;
    if (probe[0] < 20 || probe[0] > 23 || (probe.size() >= 2 && probe[1] != 3)) { stream.erase("probe"); return; }
    record["kind"] = "https"; record["protocol"] = "TLS";
    if (context.direction == 2) { stream["inspected"] = true; stream.erase("probe"); return; }
    Bytes handshake;
    size_t offset = 0;
    while (offset + 5 <= probe.size()) {
        View all(probe);
        size_t size = be16(all, offset + 3);
        if (size > 18432) { stream["inspected"] = true; break; }
        if (offset + 5 + size > probe.size()) break;
        if (probe[offset] != 22) { stream["inspected"] = true; break; }
        View part = all.sub(offset + 5, size); handshake.insert(handshake.end(), part.data, part.data + part.size);
        offset += 5 + size;
        if (handshake.size() < 4) continue;
        size_t length = size_t(handshake[1]) << 16 | size_t(handshake[2]) << 8 | handshake[3];
        if (handshake[0] != 1 || length > 65532) { stream["inspected"] = true; break; }
        if (handshake.size() < 4 + length) continue;
        std::string name = client_hello_name(View(handshake).sub(4, length));
        const std::string detail = "TLS ClientHello SNI: " + (name.empty() ? "<unknown>" : name) +
            "\nHTTPS application data remains encrypted.\n";
        store.append(id, "detail", View(detail.data(), detail.size()), context.packet);
        if (name.empty()) record["summary"] = "TLS · domain not captured / ECH";
        else { record["domain"] = name; record["summary"] = name; record["url"] = "https://" + name; }
        stream["inspected"] = true; break;
    }
    if (probe.size() == 65536) stream["inspected"] = true;
    if (stream.value("inspected", false)) stream.erase("probe");
    else stream["probe"] = Json::binary(std::move(probe));
}
bool dhcp_datagram(uint16_t source, uint16_t destination, View payload) {
    // BOOTP and ordinary UDP can share these ports. Only DHCP carries the options cookie.
    return ((source == 67 && destination == 68) || (source == 68 && destination == 67)) &&
        payload.size > 240 && be32(payload, 236) == 0x63825363;
}
std::string dhcp_name(const Tins::DHCP &dhcp) {
    auto trim = [](std::string name) {
        auto start = name.find_first_not_of(std::string("\0 ", 2));
        if (start == std::string::npos) return std::string();
        return name.substr(start, name.find_last_not_of(std::string("\0 ", 2)) - start + 1);
    };
    try { std::string name = dhcp.hostname(); name = trim(utf8(View(name.data(), name.size()))); if (!name.empty()) return name; } catch (const Tins::option_not_found &) { }
    const auto *option = dhcp.search_option(Tins::DHCP::FQDN);
    if (!option || option->data_size() <= 3) return {};
    View data(option->data_ptr(), option->data_size());
    if (!(data[0] & 4)) return trim(utf8(data.sub(3)));
    std::string name;
    for (size_t offset = 3; offset < data.size && data[offset];) {
        size_t count = data[offset++];
        if (count > 63 || count > data.size - offset) return {};
        if (!name.empty()) name.push_back('.');
        name += utf8(data.sub(offset, count)); offset += count;
    }
    return name;
}
}
Priority Protocols::priority(uint16_t type, View bytes) const {
    if (type == 0x0800 && bytes.size >= 20 && bytes[0] >> 4 == 4 && bytes[9] == 17) {
        size_t header = (bytes[0] & 15) * 4;
        if (header >= 20 && header + 8 <= bytes.size && !(be16(bytes, 6) & 0x1fff)) {
            const size_t length = be16(bytes, header + 4);
            const size_t total = std::min<size_t>(be16(bytes, 2), bytes.size);
            if (length >= 8 && total >= header + 8 && dhcp_datagram(be16(bytes, header), be16(bytes, header + 2),
                    bytes.sub(header + 8, std::min(length - 8, total - header - 8)))) return Priority::dhcp;
        }
    }
    return Priority::other;
}
void Protocols::consume(const ProtocolContext &input, uint16_t type, View bytes) {
    if (!bytes.size) return;
    ProtocolContext c = input;
    auto save = [&](Json value, View raw, Priority retention = Priority::other) {
        Json summary = value; summary.erase("queries"); summary.erase("answers");
        int64_t id = store_.record(c.packet, summary, retention);
        std::string text = value.dump(2, ' ', false, Json::error_handler_t::replace) + "\n";
        store_.append(id, "detail", View(text.data(), text.size()), c.packet);
        store_.append(id, c.direction == 2 ? "rawDownload" : "rawUpload", raw, c.packet);
        return id;
    };
    if (type == 0x0806) {
        Tins::ARP arp(bytes.data, uint32_t(bytes.size));
        Json value = metadata(c, "arp", arp.sender_ip_addr().to_string(), arp.target_ip_addr().to_string(), "ARP", bytes.size);
        value["operation"] = arp.opcode(); value["senderMac"] = arp.sender_hw_addr().to_string(); value["targetMac"] = arp.target_hw_addr().to_string();
        value["summary"] = arp.opcode() == 1 ? "ARP who-has " + arp.target_ip_addr().to_string() : "ARP is-at " + arp.sender_hw_addr().to_string();
        value["hardwareType"] = be16(bytes); value["protocolType"] = be16(bytes, 2);
        save(value, bytes); return;
    }
    std::unique_ptr<Tins::PDU> packet;
    std::optional<Bytes> assembled;
    std::string source, destination;
    if (type == 0x0800) {
        auto ip = std::make_unique<Tins::IP>(bytes.data, uint32_t(bytes.size));
        if (ip->fragment_offset() || ip->flags() & Tins::IP::MORE_FRAGMENTS) {
            assembled = fragments_.ipv4(c.bssid + "/" + c.device, bytes, c.timestamp, c.packet, c.fragment_packets);
            if (!assembled) return;
            bytes = View(*assembled); ip = std::make_unique<Tins::IP>(bytes.data, uint32_t(bytes.size));
        }
        source = ip->src_addr().to_string(); destination = ip->dst_addr().to_string(); packet = std::move(ip);
    } else if (type == 0x86dd) {
        auto ip = std::make_unique<Tins::IPv6>(bytes.data, uint32_t(bytes.size));
        source = ip->src_addr().to_string(); destination = ip->dst_addr().to_string(); packet = std::move(ip);
    } else { save(metadata(c, "other", "", "", "EtherType " + std::to_string(type), bytes.size), bytes); return; }
    if (const auto *udp = packet->find_pdu<Tins::UDP>()) {
        View raw = payload(*udp);
        source += ":" + std::to_string(udp->sport()); destination += ":" + std::to_string(udp->dport());
        if (dhcp_datagram(udp->sport(), udp->dport(), raw)) {
            Tins::DHCP dhcp(raw.data, uint32_t(raw.size));
            if (dhcp.htype() != 1 || dhcp.hlen() != 6) return;
            std::string device = dhcp.chaddr().to_string().substr(0, 17);
            if (!unicast(device) || (!c.device.empty() && c.device != device)) return;
            if (c.device.empty()) {
                c.device = device;
                store_.sql("UPDATE packets SET mac=? WHERE id=?").bind(1, device).bind(2, c.packet).step();
                store_.sql("UPDATE samples SET mac=? WHERE id=?").bind(1, device).bind(2, c.packet).step();
                auto packet = store_.sql("SELECT subtype,frame_bytes FROM packets WHERE id=?"); packet.bind(1, c.packet);
                if (packet.step()) {
                    store_.sql("UPDATE counters SET packets=packets-1,bytes=bytes-? WHERE bssid=? AND mac='' AND subtype=?").bind(1, packet.integer(1)).bind(2, c.bssid).bind(3, packet.text(0)).step();
                    store_.sql("INSERT INTO counters VALUES(?,?,?,1,?) ON CONFLICT(bssid,mac,subtype) DO UPDATE SET packets=packets+1,bytes=bytes+excluded.bytes").bind(1, c.bssid).bind(2, device).bind(3, packet.text(0)).bind(4, packet.integer(1)).step();
                }
            }
            Json value = metadata(c, "dhcp", source, destination, "DHCP", raw.size);
            value["transport"] = "udp"; value["messageType"] = 0;
            value["transactionId"] = dhcp.xid(); value["elapsedSeconds"] = dhcp.secs();
            value["relayAddress"] = dhcp.giaddr().to_string(); value["nextServer"] = dhcp.siaddr().to_string();
            auto optional = [&](const char *field, auto get) {
                try { auto result = get(); value[field] = std::move(result); }
                catch (const Tins::exception_base &) { /* A missing or malformed option is local to this field. */ }
            };
            auto addresses = [](const auto &items) {
                Json result = Json::array();
                for (const auto &ip : items) result.push_back(ip.to_string());
                return result;
            };
            optional("messageType", [&] { return dhcp.type(); });
            optional("requestedAddress", [&] { return dhcp.requested_ip().to_string(); });
            optional("serverAddress", [&] { return dhcp.server_identifier().to_string(); });
            optional("leaseSeconds", [&] { return dhcp.lease_time(); });
            optional("subnetMask", [&] { return dhcp.subnet_mask().to_string(); });
            optional("routers", [&] { return addresses(dhcp.routers()); });
            optional("dnsServers", [&] { return addresses(dhcp.domain_name_servers()); });
            optional("domainName", [&] { auto domain = dhcp.domain_name(); return utf8(View(domain.data(), domain.size())); });
            value["clientMac"] = dhcp.chaddr().to_string().substr(0, 17); value["clientAddress"] = dhcp.ciaddr().to_string(); value["assignedAddress"] = dhcp.yiaddr().to_string();
            std::string name = dhcp_name(dhcp);
            if (!name.empty()) { value["hostname"] = name; value["deviceName"] = name; value["summary"] = "DHCP · " + name; }
            value["retainDeviceName"] = !name.empty();
            Json entity;
            { auto s = store_.sql("SELECT metadata FROM devices WHERE bssid=? AND mac=?"); s.bind(1, c.bssid).bind(2, c.device); if (s.step()) entity = Json::parse(s.text(0)); }
            if (entity.empty()) entity = Json{{"mac", c.device}, {"protocol", "unknown"}, {"decryptionStatus", "protocolUnknown"}, {"probeOnly", false}, {"name", nullptr}};
            store_.sql("INSERT INTO devices VALUES(?,?,?) ON CONFLICT(bssid,mac) DO UPDATE SET metadata=excluded.metadata").bind(1, c.bssid).bind(2, c.device).bind(3, entity.dump()).step();
            if (!name.empty()) store_.identify(c.device, name, 35, c.packet);
            store_.changed("device", c.bssid + "/" + c.device);
            store_.packet_priority(c.packet, Priority::dhcp);
            for (auto id : c.fragment_packets) if (id != c.packet) store_.packet_priority(id, Priority::dhcp);
            int64_t saved = save(value, raw, Priority::dhcp);
            auto related = store_.sql("INSERT OR IGNORE INTO record_refresh_pending SELECT id FROM records WHERE kind='dhcp' AND bssid=? AND mac=? AND json_extract(metadata,'$.transactionId')=? AND id<?");
            related.bind(1, c.bssid).bind(2, c.device).bind(3, int64_t(dhcp.xid())).bind(4, saved).step();
            return;
        }
        if (udp->sport() == 53 || udp->dport() == 53 || udp->sport() == 5353 || udp->dport() == 5353) {
            this->dns(c, raw, source, destination, "udp"); return;
        }
        std::string local = c.direction == 2 ? destination : source, remote = c.direction == 2 ? source : destination;
        std::string key = "udp:" + c.bssid + "/" + c.device + "/" + local + "/" + remote;
        Json state = store_.state(key), value = state.empty() ? Json::object() : store_.record(state.value("record", int64_t(0)));
        int64_t id;
        if (value.empty()) { value = metadata(c, "udp", source, destination, "UDP", 0); value["transport"] = "udp"; id = store_.record(c.packet, value, Priority::other); }
        else id = state.at("record");
        std::string counter = c.direction == 2 ? "downloadBytes" : "uploadBytes";
        value[counter] = value.value(counter, uint64_t(0)) + raw.size;
        store_.append(id, c.direction == 2 ? "rawDownload" : "rawUpload", raw, c.packet);
        if (c.direction == 1) {
            auto initial = inspect_initial(store_, id, c.packet, raw);
            if (initial.recognized) {
                if (value.value("kind", "") != "https") value["summary"] = "QUIC · domain not captured / ECH";
                value["kind"] = "https"; value["protocol"] = "QUIC";
                if (!initial.client_hello.empty()) {
                    auto name = client_hello_name(View(initial.client_hello));
                    if (!name.empty()) {
                        value["summary"] = name; value["domain"] = name; value["url"] = "https://" + name;
                        std::string text = "QUIC Initial / TLS ClientHello SNI: " + name + "\nHTTPS 正文保持加密。";
                        store_.append(id, "detail", View(text.data(), text.size()), c.packet);
                    }
                }
            }
        }
        if (value.value("kind", "") == "udp") {
            std::string text = (c.direction == 2 ? "download " : "upload ") + source + " -> " + destination + "\n" + utf8(raw) + "\n";
            store_.append(id, "detail", View(text.data(), text.size()), c.packet);
        }
        store_.update_record(id, value);
        store_.state(key, Json{{"record", id}}, c.packet); return;
    }
    if (const auto *tcp = packet->find_pdu<Tins::TCP>()) {
        this->tcp(c, *tcp, source, destination); return;
    }
    // Use the captured IP payload like the Python reader. Link padding must not shift the ICMP header.
    size_t header = type == 0x0800 ? size_t(bytes[0] & 15) * 4 : 40;
    View raw = bytes.sub(std::min(header, bytes.size));
    if (const auto *icmp = packet->find_pdu<Tins::ICMP>()) {
        Json value = metadata(c, "icmp", source, destination, "ICMP", raw.size); value["icmpType"] = int(icmp->type()); value["icmpCode"] = icmp->code();
        value["ipVersion"] = 4;
        if (icmp->type() == 8 || icmp->type() == 0) { value["identifier"] = icmp->id(); value["sequence"] = icmp->sequence(); }
        save(value, raw); return;
    }
    if (const auto *icmp = packet->find_pdu<Tins::ICMPv6>()) {
        View message = bytes.sub(std::min<size_t>(packet->header_size(), bytes.size));
        Json value = metadata(c, "icmp", source, destination, "ICMPv6", raw.size); value["icmpType"] = int(icmp->type()); value["icmpCode"] = icmp->code();
        value["ipVersion"] = 6;
        if ((icmp->type() == 128 || icmp->type() == 129) && message.size >= 8) { value["identifier"] = be16(message, 4); value["sequence"] = be16(message, 6); }
        save(value, raw); return;
    }
    Json value = metadata(c, "other", source, destination, "Raw", raw.size);
    value["ipVersion"] = type == 0x0800 ? 4 : 6;
    value["ipProtocol"] = bytes[type == 0x0800 ? 9 : 6];
    save(value, raw);
}
void Protocols::dns(const ProtocolContext &c, View raw, const std::string &source, const std::string &destination, const std::string &transport) {
    Tins::DNS dns(raw.data, uint32_t(raw.size));
    if (c.direction == 1 && transport == "udp" && ((source.size() >= 5 && source.compare(source.size() - 5, 5, ":5353") == 0) || (destination.size() >= 5 && destination.compare(destination.size() - 5, 5, ":5353") == 0))) {
        auto identify = [&](const auto &records) {
            for (const auto &record : records) {
                std::string name = record.dname(); while (!name.empty() && name.back() == '.') name.pop_back();
                std::string lower = name; for (char &byte : lower) byte = char(std::tolower(static_cast<unsigned char>(byte)));
                if (lower.size() <= 6 || lower.compare(lower.size() - 6, 6, ".local") || lower.find("._tcp.") != std::string::npos || lower.find("._udp.") != std::string::npos) continue;
                name.resize(name.size() - 6); while (!name.empty() && name.back() == '.') name.pop_back();
                if (name.empty() || name.front() == '_') continue;
                store_.identify(c.device, utf8(View(name.data(), name.size())), 20, c.packet); return true;
            }
            return false;
        };
        if (!identify(dns.answers()) && !identify(dns.authority())) identify(dns.additional());
    }
    Json value = metadata(c, "dns", source, destination, "DNS", raw.size);
    value["transport"] = transport; value["transactionId"] = dns.id(); value["response"] = dns.type() == Tins::DNS::RESPONSE;
    value["responseCode"] = dns.rcode();
    Json detail = value;
    detail["authoritative"] = bool(dns.authoritative_answer()); detail["truncated"] = bool(dns.truncated());
    detail["recursionDesired"] = bool(dns.recursion_desired()); detail["recursionAvailable"] = bool(dns.recursion_available());
    detail["opcode"] = dns.opcode(); detail["queries"] = Json::array();
    std::string summary = dns.type() == Tins::DNS::RESPONSE ? "Response " : "Query ";
    for (const auto &query : dns.queries()) {
        std::string name = utf8(View(query.dname().data(), query.dname().size()));
        if (detail["queries"].empty()) value["domain"] = name;
        else if (summary.size() < 512) summary += ", ";
        if (summary.size() < 512) summary += name;
        detail["queries"].push_back(Json{{"name", name}, {"type", int(query.query_type())}, {"class", int(query.query_class())}});
    }
    value["summary"] = utf8(View(summary.data(), std::min<size_t>(summary.size(), 512)));
    auto resources = [&](const char *field, const auto &entries) {
        Json items = Json::array();
        for (const auto &entry : entries) {
            const auto &data = entry.data();
            items.push_back(Json{{"name", utf8(View(entry.dname().data(), entry.dname().size()))}, {"type", entry.query_type()},
                {"ttl", entry.ttl()}, {"class", entry.query_class()}, {"data", utf8(View(data.data(), data.size()))}});
        }
        detail[field] = std::move(items);
    };
    resources("answers", dns.answers()); resources("authority", dns.authority()); resources("additional", dns.additional());
    int64_t id = store_.record(c.packet, value, Priority::other);
    std::string text = detail.dump(2, ' ', false, Json::error_handler_t::replace) + "\n";
    store_.append(id, "detail", View(text.data(), text.size()), c.packet); store_.append(id, "rawDns", raw, c.packet);
}
void Protocols::tcp(const ProtocolContext &c, const Tins::TCP &tcp, const std::string &source_ip, const std::string &destination_ip) {
    std::string source = source_ip + ":" + std::to_string(tcp.sport()), destination = destination_ip + ":" + std::to_string(tcp.dport());
    const std::string &local = c.direction == 2 ? destination : source, &remote = c.direction == 2 ? source : destination;
    std::string key = "tcp:" + c.bssid + "/" + c.device + "/" + local + "/" + remote;
    Json state = store_.state(key), record;
    unsigned flags = tcp.flags();
    bool new_syn = (flags & 2) && !(flags & 16);
    if (!state.empty()) record = store_.record(state.value("record", int64_t(0)));
    if (!state.empty() && (c.timestamp - state.value("lastSeen", c.timestamp) > 60000 || state.value("ended", false) ||
        (new_syn && (!state.contains("syn") || state["syn"] != tcp.seq())))) {
        if (!record.empty() && !state.value("ended", false)) {
            for (auto direction : {"upload", "download"}) http_.consume(state, state[direction], record, c, View(), false, true);
        }
        state = Json::object();
    }
    if (state.empty() || record.empty()) {
        record = metadata(c, "tcp", local, remote, "TCP stream", 0); record["transport"] = "tcp"; record["complete"] = false;
        int64_t id = store_.record(c.packet, record, Priority::other);
        record = store_.record(id); record["tcpStreamId"] = std::to_string(id);
        state = Json{{"record", id}, {"lastSeen", c.timestamp}, {"partial", !(flags & 2)}, {"upload", Json::object()}, {"download", Json::object()}};
        if (new_syn) state["syn"] = tcp.seq();
    }
    int64_t id = state.at("record");
    state["lastSeen"] = c.timestamp;
    Json &stream = state[c.direction == 2 ? "download" : "upload"];
    uint32_t sequence = tcp.seq() + ((flags & 2) ? 1u : 0u);
    Tins::TCPIP::DataTracker tracker(stream.value("sequence", sequence));
    if (stream.contains("pending")) for (const auto &part : stream["pending"]) tracker.process_payload(part[0].get<uint32_t>(), get_binary(part[1]));
    View raw = payload(tcp);
    tracker.process_payload(sequence, raw.copy());
    View contiguous(tracker.payload());
    if (!contiguous.empty()) {
        store_.append(id, c.direction == 2 ? "rawDownload" : "rawUpload", contiguous, c.packet);
        std::string counter = c.direction == 2 ? "downloadBytes" : "uploadBytes";
        record[counter] = record.value(counter, uint64_t(0)) + contiguous.size;
        unsigned remote_port = c.direction == 2 ? tcp.sport() : tcp.dport();
        if (remote_port == 53 || remote_port == 5353) {
            Bytes buffer = stream.contains("dnsBuffer") ? get_binary(stream["dnsBuffer"]) : Bytes();
            buffer.insert(buffer.end(), contiguous.data, contiguous.data + contiguous.size);
            size_t offset = 0;
            while (offset + 2 <= buffer.size()) {
                size_t length = be16(View(buffer), offset);
                if (length > buffer.size() - offset - 2) break;
                try { dns(c, View(buffer).sub(offset + 2, length), source, destination, "tcp"); }
                catch (const Tins::exception_base &) { store_.add_meta("malformedPayloads", 1); }
                offset += 2 + length;
            }
            stream["dnsBuffer"] = Json::binary(View(buffer).sub(offset).copy());
        } else if (!record.value("streamContainer", false)) inspect_tls(stream, record, contiguous, c, store_, id);
    }
    const bool fin_gap = (flags & 1) && (sequence + uint32_t(raw.size) != tracker.sequence_number() || !tracker.buffered_payload().empty());
    if (fin_gap) state["partial"] = true;
    http_.consume(state, stream, record, c, contiguous, flags & 1, (flags & 4) || fin_gap);
    if (flags & 4) http_.consume(state, state[c.direction == 2 ? "upload" : "download"], record, c, View(), false, true);
    if (flags & 1) stream["fin"] = true;
    stream["sequence"] = tracker.sequence_number(); stream["pending"] = Json::array();
    const uint64_t limit = std::min<uint64_t>(1024 * 1024, std::min(store_.memory_budget() / 8, store_.disk_limit() / 16));
    if (tracker.total_buffered_bytes() <= limit && tracker.buffered_payload().size() <= 256) {
        for (const auto &part : tracker.buffered_payload()) stream["pending"].push_back(Json::array({part.first, Json::binary(part.second)}));
    } else { state["partial"] = true; stream["inspected"] = true; stream.erase("probe"); }
    if (flags & 4 || (state["upload"].value("fin", false) && state["download"].value("fin", false))) {
        state["ended"] = true;
        record["complete"] = !state.value("partial", false) && state["upload"].value("pending", Json::array()).empty() && state["download"].value("pending", Json::array()).empty();
    }
    store_.update_record(id, record);
    store_.state(key, state, c.packet);
}
}
