#include "conversation.h"
#include "protocols.h"

#include <algorithm>
#include <cctype>
#include <limits>

namespace pcap {
void create_conversation_schema(Store &store) {
    store.exec(R"SQL(
-- The low-level records API retains the original messages and streams. A group is
-- a stable, separately addressable row for the communication list only.
CREATE TABLE IF NOT EXISTS conversation_totals(
 id INTEGER PRIMARY KEY REFERENCES records(id) ON DELETE CASCADE,
 n INTEGER NOT NULL DEFAULT 0,up INTEGER NOT NULL DEFAULT 0,down INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS conversation_events(
 id INTEGER PRIMARY KEY AUTOINCREMENT,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,
 owner INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,
 grp INTEGER REFERENCES conversation_totals(id) ON DELETE SET NULL,
 scope TEXT,ts INTEGER NOT NULL,span INTEGER NOT NULL,direction INTEGER NOT NULL,
 src TEXT NOT NULL,dst TEXT NOT NULL,stage INTEGER NOT NULL,rank INTEGER NOT NULL,
 flags INTEGER NOT NULL,seq INTEGER NOT NULL,ack INTEGER NOT NULL,
 offset INTEGER NOT NULL,body BLOB NOT NULL,position INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS events_time ON conversation_events(scope,ts) WHERE grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_group ON conversation_events(grp,ts);
CREATE INDEX IF NOT EXISTS events_best ON conversation_events(grp,rank,ts,id) WHERE grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_owner ON conversation_events(owner,ts);
CREATE INDEX IF NOT EXISTS events_pending ON conversation_events(owner) WHERE grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_packet ON conversation_events(packet);
CREATE TABLE IF NOT EXISTS conversation_gaps(grp INTEGER,ts INTEGER,span INTEGER,PRIMARY KEY(grp,ts)) WITHOUT ROWID;
CREATE TRIGGER IF NOT EXISTS event_added AFTER INSERT ON conversation_events WHEN NEW.grp IS NOT NULL BEGIN
 UPDATE conversation_totals SET n=n+1,
 up=up+(NEW.direction!=2)*(length(NEW.body)-NEW.offset),down=down+(NEW.direction=2)*(length(NEW.body)-NEW.offset) WHERE id=NEW.grp;
END;
CREATE TRIGGER IF NOT EXISTS event_removed AFTER DELETE ON conversation_events WHEN OLD.grp IS NOT NULL BEGIN
 UPDATE conversation_totals SET n=n-1,
 up=up-(OLD.direction!=2)*(length(OLD.body)-OLD.offset),down=down-(OLD.direction=2)*(length(OLD.body)-OLD.offset) WHERE id=OLD.grp;
 INSERT OR IGNORE INTO conversation_gaps VALUES(OLD.grp,OLD.ts,OLD.span);
END;
CREATE TRIGGER IF NOT EXISTS event_moved AFTER UPDATE OF grp ON conversation_events WHEN OLD.grp IS NOT NEW.grp BEGIN
 UPDATE conversation_totals SET n=n-1,
 up=up-(OLD.direction!=2)*(length(OLD.body)-OLD.offset),down=down-(OLD.direction=2)*(length(OLD.body)-OLD.offset) WHERE id=OLD.grp;
 UPDATE conversation_totals SET n=n+1,
 up=up+(NEW.direction!=2)*(length(NEW.body)-NEW.offset),down=down+(NEW.direction=2)*(length(NEW.body)-NEW.offset) WHERE id=NEW.grp;
END;
)SQL");
}

namespace {
struct Key {
    Json parts;
    int seconds = 8, stage = 0, rank = 0;
};
Key classification(const ProtocolContext &c, const Json &v, const std::string &src, const std::string &dst) {
    const auto kind = v.value("kind", "");
    Key key{Json::array({c.bssid, c.device, kind})};
    // A broadcast with no station identity cannot serve as a bridge between devices.
    if (c.device.empty()) key.parts.push_back(src);
    auto pair = [&](bool reply) {
        key.parts.push_back(reply ? dst : src);
        key.parts.push_back(reply ? src : dst);
    };
    if (kind == "dhcp") {
        key.parts.push_back(v.at("transactionId"));
        key.seconds = 120;
        key.stage = v.value("messageType", 0);
        key.rank = key.stage == 5 || key.stage == 6 ? 10 : key.stage;
    } else if (kind == "dns") {
        key.seconds = 10;
        key.rank = key.stage = v.value("response", false) ? 1 : 0;
        pair(key.stage != 0);
        key.parts.push_back(v.at("transport"));
        key.parts.push_back(v.at("transactionId"));
        key.parts.push_back(v.value("tcpStreamId", ""));
        auto questions = v.at("queries").dump();
        for (char &ch : questions) ch = char(std::tolower(static_cast<unsigned char>(ch)));
        key.parts.push_back(questions);
        if (v.at("queries").empty()) key.parts.push_back(v.at("answers"));
    } else if (kind == "arp") {
        key.seconds = 5;
        key.rank = key.stage = v.value("operation", 0);
        pair(key.stage == 2);
        if (key.stage != 1 && key.stage != 2) key.parts.push_back(key.stage);
    } else if (kind == "icmp") {
        key.seconds = 15;
        auto type = key.stage = v.value("icmpType", 0);
        const bool v6 = v.value("ipVersion", 4) == 6;
        key.parts.push_back(v6);
        if (v.contains("sequence")) {
            key.rank = type == (v6 ? 129 : 0);
            pair(key.rank != 0);
            key.parts.push_back(v.at("identifier"));
            key.parts.push_back(v.at("sequence"));
        } else if (v.contains("targetAddress")) {
            key.rank = type == 136;
            key.parts.push_back(v.at("targetAddress"));
        } else {
            pair(false);
            key.parts.push_back(type);
            key.parts.push_back(v.at("icmpCode"));
            if (v.contains("multicastGroups")) key.parts.push_back(v.at("multicastGroups"));
        }
    }
    return key;
}
int64_t make_group(Store &s, const Json &v, int64_t ts) {
    const auto kind = v.value("groupKind", v.value("kind", ""));
    Json header{{"kind", "group"}, {"groupKind", kind}, {"bssid", v.at("bssid")}, {"deviceMac", v.at("deviceMac")},
                {"timestampUnixMillis", ts / 1000000}, {"protocol", v.value("protocol", "")}};
    auto id = s.record(0, header, kind == "dhcp" ? Priority::dhcp : Priority::other);
    s.sql("INSERT INTO conversation_totals(id) VALUES(?)").bind(1, id).step();
    return id;
}
void touch(Store &s, int64_t id) {
    s.sql("UPDATE records SET revision=revision+1 WHERE id=?").bind(1,id).step();
    s.changed("record", std::to_string(id));
}
int64_t group_for(Store &s, const Json &v, const std::string &scope, int64_t ts, int64_t span) {
    // Neighbours on both sides are needed when importing an earlier capture or replaying history.
    auto left = s.sql("SELECT grp FROM conversation_events WHERE grp IS NOT NULL AND scope=? AND ts<=? AND ts>? ORDER BY ts DESC LIMIT 1");
    left.bind(1,scope).bind(2,ts).bind(3,ts < INT64_MIN+span ? INT64_MIN : ts-span);
    auto right = s.sql("SELECT grp FROM conversation_events WHERE grp IS NOT NULL AND scope=? AND ts>? AND ts<=? ORDER BY ts LIMIT 1");
    right.bind(1,scope).bind(2,ts).bind(3,std::min<int64_t>(ts, INT64_MAX-(span-1))+(span-1));
    int64_t a = left.step() ? left.integer(0) : 0, b = right.step() ? right.integer(0) : 0;
    if (!a && !b) return make_group(s, v, ts);
    if (a && b && a != b) {
        if (b < a) std::swap(a,b);
        s.sql("UPDATE conversation_events SET grp=? WHERE grp=?").bind(1,a).bind(2,b).step();
        s.sql("DELETE FROM records WHERE id=?").bind(1,b).step();
    }
    const auto id = a ? a : b;
    touch(s, id);
    return id;
}
}

// Recheck only the neighbours of removed packets. In descending order the left
// portion always keeps its original id, even if several bridges disappeared.
void repair_conversations(Store &s) {
    while (true) {
        auto gap = s.sql("SELECT grp,ts,span FROM conversation_gaps ORDER BY grp DESC,ts DESC LIMIT 1");
        if (!gap.step()) return;
        const auto id = gap.integer(0), ts = gap.integer(1), span = gap.integer(2);
        s.sql("DELETE FROM conversation_gaps WHERE grp=? AND ts=?").bind(1,id).bind(2,ts).step();
        auto around = s.sql("SELECT (SELECT max(ts) FROM conversation_events WHERE grp=? AND ts<=?),"
                            "(SELECT min(ts) FROM conversation_events WHERE grp=? AND ts>?)");
        around.bind(1,id).bind(2,ts).bind(3,id).bind(4,ts).step();
        if (around.is_null(0) && around.is_null(1)) {
            s.sql("DELETE FROM records WHERE id=?").bind(1,id).step();
            continue;
        }
        if (!around.is_null(0) && !around.is_null(1) && around.integer(1)-around.integer(0) >= span) {
            auto other = make_group(s, s.record(id), around.integer(1));
            s.sql("UPDATE conversation_events SET grp=? WHERE grp=? AND ts>?").bind(1,other).bind(2,id).bind(3,ts).step();
        }
        touch(s,id);
    }
}

void observe_message(Store &s, const ProtocolContext &c, int64_t owner, const Json &v,
                     const Segment &segment, const std::string &src, const std::string &dst) {
    auto time = s.sql("SELECT ts FROM packets WHERE id=?");
    time.bind(1,c.packet);
    if (!time.step()) return;
    const auto ts = time.integer(0);
    const bool upper = v.value("streamContainer", false) || v.value("kind", "") == "https";
    std::string scope;
    int64_t group = 0, span = 0;
    Key key{};
    if (upper) {
        // The first segment need not contain enough bytes to recognise the protocol.
        auto pending = s.sql("SELECT 1 FROM conversation_events WHERE owner=? AND grp IS NOT NULL LIMIT 1");
        pending.bind(1,owner);
        if (pending.step()) {
            s.sql("INSERT OR IGNORE INTO conversation_gaps SELECT grp,ts,span FROM conversation_events WHERE owner=? AND grp IS NOT NULL").bind(1,owner).step();
            s.sql("UPDATE conversation_events SET grp=NULL,scope=NULL WHERE owner=? AND grp IS NOT NULL").bind(1,owner).step();
            repair_conversations(s);
        }
    } else {
        key = classification(c, v, src, dst);
        scope = key.parts.dump();
        span = int64_t(key.seconds)*1000000000;
        group = group_for(s,v,scope,ts,span);
    }
    s.sql("INSERT INTO conversation_events(packet,owner,grp,scope,ts,span,direction,src,dst,stage,rank,flags,seq,ack,offset,body,position) "
          "VALUES(?,?,NULLIF(?,0),NULLIF(?,''),?,?,?,?,?,?,?,?,?,?,?,?,?)")
        .bind(1,c.packet).bind(2,owner).bind(3,group).bind(4,scope).bind(5,ts).bind(6,span)
        .bind(7,c.direction).bind(8,src).bind(9,dst).bind(10,key.stage).bind(11,key.rank)
        .bind(12,segment.flags).bind(13,segment.sequence).bind(14,segment.acknowledgement)
        .bind(15,int64_t(segment.payload_offset)).bind(16,segment.bytes).bind(17,segment.position).step();
}

namespace {
std::string icmp_description(const Json &v) {
    const auto type = v.value("icmpType", 0);
    const bool v6 = v.value("ipVersion", 4) == 6;
    if (v6) switch (type) {
        case 1: return "IPv6目标不可达";
        case 2: return "IPv6数据包过大";
        case 3: return "IPv6转发超时";
        case 4: return "IPv6报头参数错误";
        case 128: return "IPv6连通性测试，未捕获应答";
        case 129: return "收到IPv6连通性应答";
        case 130: return "查询IPv6组播成员";
        case 131: case 143: return "报告IPv6组播成员";
        case 132: return "离开IPv6组播组";
        case 133: return "查找IPv6路由器";
        case 134: return "通告IPv6路由配置";
        case 135: return (v.value("sourceAddress", "") == "::" ? "检测地址冲突" : "查询邻居地址") + v.value("targetAddress", "");
        case 136: return "通告邻居地址" + v.value("targetAddress", "");
        case 137: return "IPv6路由重定向";
    } else switch (type) {
        case 0: return "收到连通性应答";
        case 3: return "目标不可达";
        case 5: return "路由重定向";
        case 8: return "连通性测试，未捕获应答";
        case 11: return "转发超时";
        case 12: return "报头参数错误";
    }
    return std::string(v6 ? "ICMPv6类型" : "ICMP类型") + std::to_string(type) + "，代码" + std::to_string(v.value("icmpCode", 0));
}
Json message_detail(Store &s, int64_t owner) {
    auto body = s.content(owner,"detail",0,65536);
    auto result = Json::parse(body.bytes.begin(), body.bytes.end(), nullptr, false);
    return result.is_object() ? result : s.record(owner);
}
}

Json communication_record(Store &s, int64_t id, bool detail) {
    Json header = s.record(id);
    if (header.value("kind", "") != "group") {
        if (header.value("grouped",false)) header["streamContainer"] = true;
        return header;
    }
    auto best = s.sql("SELECT owner,src,dst,ts FROM conversation_events WHERE grp=? ORDER BY rank DESC,ts DESC,id DESC LIMIT 1");
    best.bind(1,id);
    if (!best.step()) return Json::object();
    auto totals = s.sql("SELECT n,up,down,(SELECT min(ts) FROM conversation_events WHERE grp=?),"
                        "(SELECT max(ts) FROM conversation_events WHERE grp=?) FROM conversation_totals WHERE id=?");
    totals.bind(1,id).bind(2,id).bind(3,id);
    if (!totals.step()) return Json::object();
    const auto owner = best.integer(0);
    const auto kind = header.at("groupKind").get<std::string>();
    const bool transport = kind == "tcp" || kind == "udp";
    Json result = s.record(owner);
    if (detail && kind == "dns") result.update(message_detail(s, owner));
    result.erase("grouped");
    result["id"] = std::to_string(id);
    result["revision"] = header.at("revision");
    result["timestampUnixMillis"] = totals.integer(4)/1000000;
    result["firstUnixMillis"] = totals.integer(3)/1000000;
    result["messageCount"] = totals.integer(0);
    result["uploadBytes"] = totals.integer(1);
    result["downloadBytes"] = totals.integer(2);
    result["complete"] = true;
    result["streamContainer"] = false;
    std::string label;
    if (transport) {
        result.erase("tcpStreamId");
        result["sourceAddress"] = best.text(1);
        result["destinationAddress"] = best.text(2);
        label = kind == "tcp" ? "未识别的TCP通信" : "未识别的UDP通信";
    } else if (kind == "dhcp") {
        label = result.value("displaySummary", "设备协商网络地址");
        auto pos = label.find("，事务");
        if (pos != std::string::npos) label.resize(pos);
    } else if (kind == "icmp") {
        label = icmp_description(result);
    } else if (kind == "arp") {
        if (result.value("operation", 0) == 2) label = best.text(1) + "对应" + result.value("senderMac", "");
        else label = "查询" + best.text(2) + "的MAC地址";
    } else if (kind == "dns") {
        const auto code = result.value("responseCode", 0);
        label = result.value("domain", "");
        if (label.empty()) label = "DNS";
        if (!result.value("response", false)) label += "，未捕获回复";
        else if (code == 3) label += "，域名不存在";
        else if (code) label += "，返回错误码" + std::to_string(code);
        else label += "，收到解析回复";
    }
    result["displaySummary"] = label + "，共" + std::to_string(totals.integer(0)) + (transport ? "个包" : "条消息");
    if (detail && !transport) {
        result["exchange"] = Json::array();
        auto stages = s.sql("SELECT stage,count(*),min(ts) FROM conversation_events WHERE grp=? GROUP BY stage ORDER BY min(ts)");
        stages.bind(1,id);
        while (stages.step()) result["exchange"].push_back(Json{{"type",stages.integer(0)}, {"count",stages.integer(1)},
                                                              {"firstUnixMillis",stages.integer(2)/1000000}});
        if (kind == "dhcp") {
            auto request = s.sql("SELECT owner FROM conversation_events WHERE grp=? AND stage IN (1,3) ORDER BY ts DESC LIMIT 1");
            request.bind(1,id);
            if (request.step()) {
                auto fields = s.record(request.integer(0));
                for (auto name : {"hostname", "requestedAddress"})
                    if (!result.contains(name) && fields.contains(name)) result[name] = fields.at(name);
            }
        }
    }
    return result;
}

Json conversation_page(Store &s, int64_t session, int64_t id, const std::string &channel, uint64_t cursor, size_t limit) {
    auto record = communication_record(s,id);
    if (record.empty()) throw std::invalid_argument("record is no longer retained");
    const bool grouped = record.contains("messageCount");
    std::string where = grouped ? "grp=?" : "owner=?";
    int64_t source = id;
    const bool http = !grouped && record.value("kind", "") == "http" && !record.value("tcpStreamId", "").empty();
    struct Range { int64_t direction = 0, start = 0, end = 0; } ranges[2];
    if (http) {
        source = std::stoll(record.at("tcpStreamId").get<std::string>());
        // Compare stream positions, not capture order. Retransmissions and shared segments
        // remain visible. A control packet with no payload belongs only to the whole connection.
        auto sizes = s.sql("SELECT channel,bytes FROM channel_totals WHERE record=? AND channel IN ('rawRequest','rawResponse')");
        sizes.bind(1,id);
        while (sizes.step()) {
            bool response = sizes.text(0) == "rawResponse";
            std::string side = response ? "response" : "request";
            auto &range = ranges[response ? 1 : 0];
            range.direction = record.value(side+"Direction",0);
            range.start = record.value(side+"StreamStart",int64_t(0));
            range.end = range.start+sizes.integer(1);
        }
        where += " AND length(body)>offset AND ((direction=? AND position+length(body)-offset>? AND position<?)"
                 " OR (direction=? AND position+length(body)-offset>? AND position<?))";
    }
    auto bind = [&](Statement &q) {
        int column = 1;
        q.bind(column++,source);
        if (http) for (auto &range : ranges) {
            q.bind(column++,range.direction);
            q.bind(column++,range.start);
            q.bind(column++,range.end);
        }
        return column;
    };
    auto page = [&](View bytes, uint64_t previous, uint64_t next, uint64_t total, int64_t line = 1) {
        return Json{{"sessionGeneration",session}, {"recordId",std::to_string(id)}, {"cursor",cursor},
            {"previousCursor",previous}, {"nextCursor",next}, {"dataBase64",base64(bytes)}, {"totalBytes",total},
            {"oldestCursor",0}, {"complete",next>=total}, {"channel",channel}, {"record",record}, {"startLine",line}};
    };
    if (channel == "packets") {
        // Packet list cursors count items, independent of the JSON representation size.
        constexpr uint64_t count = 16;
        auto size = s.sql("SELECT count(*) FROM conversation_events WHERE " + where);
        bind(size);
        size.step();
        uint64_t total = uint64_t(size.integer(0));
        cursor = std::min(cursor,total);
        auto rows = s.sql("SELECT id,ts,direction,src,dst,stage,flags,seq,ack,offset,length(body),packet,position FROM conversation_events WHERE "
                          + where + " ORDER BY ts,id LIMIT 16 OFFSET ?");
        rows.bind(bind(rows),int64_t(cursor));
        Json list = Json::array();
        while (rows.step()) {
            Json item{{"id",rows.integer(0)}, {"timestampUnixMillis",rows.integer(1)/1000000}, {"direction",rows.integer(2)},
                      {"source",rows.text(3)}, {"destination",rows.text(4)}, {"stage",rows.integer(5)},
                      {"headerBytes",rows.integer(9)}, {"bytes",rows.integer(10)}, {"packet",rows.integer(11)}};
            if (rows.integer(6) >= 0) {
                item["flags"] = rows.integer(6); item["seq"] = rows.integer(7); item["ack"] = rows.integer(8);
            }
            if (http) for (auto &range : ranges) {
                if (range.direction != rows.integer(2)) continue;
                auto start = std::max<int64_t>(0,range.start-rows.integer(12));
                auto end = std::min(rows.integer(10)-rows.integer(9),range.end-rows.integer(12));
                if (end <= start) continue;
                item["messageStart"] = rows.integer(9)+start;
                item["messageBytes"] = end-start;
            }
            list.push_back(std::move(item));
        }
        auto data = list.dump();
        return page(View(data.data(),data.size()),cursor>count ? cursor-count : 0,cursor+list.size(),total);
    }
    if (channel == "packetBytes") {
        // The cursor is an event id, never a bare packet id from another session or connection.
        auto row = s.sql("SELECT body FROM conversation_events WHERE " + where + " AND id=?");
        row.bind(bind(row),int64_t(cursor));
        if (!row.step()) throw std::invalid_argument("packet is no longer in this communication");
        auto data = row.blob(0);
        if (data.size()>65536) throw std::invalid_argument("packet exceeds detail limit");
        cursor = 0;
        return page(View(data),0,data.size(),data.size());
    }
    if (channel == "detail") {
        std::string text = communication_record(s,id,true).dump(2) + "\n";
        cursor = std::min<uint64_t>(cursor,text.size());
        auto bytes = View(text.data(),text.size()).sub(size_t(cursor),limit);
        return page(bytes,cursor>limit ? cursor-limit : 0,cursor+bytes.size,text.size(),
                    1 + std::count(text.begin(),text.begin()+ptrdiff_t(cursor),'\n'));
    }
    if (channel != "rawUpload" && channel != "rawDownload" && !(channel == "rawDns" && record.value("kind", "") == "dns")) {
        cursor = 0;
        return page(View(),0,0,0);
    }
    const bool both = channel == "rawDns", download = channel == "rawDownload";
    const uint64_t up = record.value("uploadBytes",uint64_t(0)), down = record.value("downloadBytes",uint64_t(0));
    const uint64_t total = both ? up+down : download ? down : up;
    cursor = std::min(cursor,total);
    Bytes data;
    // Timeline exports concatenate unmodified payloads by timestamp, including retransmissions.
    auto rows = s.sql(std::string("SELECT length(body)-offset,substr(body,offset+1) FROM conversation_events WHERE grp=? ") +
                      (both ? "" : download ? "AND direction=2 " : "AND direction!=2 ") + "ORDER BY ts,id");
    rows.bind(1,id);
    uint64_t skip = cursor;
    while (data.size()<limit && cursor+data.size()<total && rows.step()) {
        auto length = uint64_t(rows.integer(0));
        if (length<=skip) { skip-=length; continue; }
        auto bytes = rows.blob(1);
        auto part = View(bytes).sub(size_t(skip),limit-data.size());
        data.insert(data.end(),part.data,part.data+part.size);
        skip = 0;
    }
    return page(View(data),cursor>limit ? cursor-limit : 0,cursor+data.size(),total);
}
}
