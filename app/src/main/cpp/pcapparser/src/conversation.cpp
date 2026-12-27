#include "conversation.h"
#include "protocols.h"

#include <algorithm>
#include <cctype>
#include <limits>
#include <map>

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
 offset INTEGER NOT NULL,body BLOB NOT NULL,position INTEGER NOT NULL,peer TEXT,residual BLOB,spans TEXT,
 tls_gap INTEGER NOT NULL DEFAULT 0,
 visible_bytes INTEGER AS (COALESCE(length(residual),length(body)-offset)) VIRTUAL);
CREATE INDEX IF NOT EXISTS events_tls_gap ON conversation_events(owner,direction,position) WHERE tls_gap=1;
-- Reference one retained segment per position. Eviction removes the reference as well.
CREATE TABLE IF NOT EXISTS tcp_pending(
 owner INTEGER NOT NULL,direction INTEGER NOT NULL,position INTEGER NOT NULL,
 event INTEGER NOT NULL REFERENCES conversation_events(id) ON DELETE CASCADE,bytes INTEGER NOT NULL,
 PRIMARY KEY(owner,direction,position)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS pending_event ON tcp_pending(event);
CREATE TABLE IF NOT EXISTS conversation_dns(
 peer TEXT NOT NULL,ts INTEGER NOT NULL,packet INTEGER NOT NULL REFERENCES packets(id) ON DELETE CASCADE,
 expires INTEGER NOT NULL,name TEXT NOT NULL,PRIMARY KEY(peer,ts,packet)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS dns_packet ON conversation_dns(packet);
CREATE INDEX IF NOT EXISTS events_peer ON conversation_events(peer,ts) WHERE grp IS NOT NULL AND peer IS NOT NULL;
CREATE TABLE IF NOT EXISTS stream_claims(
 owner INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,direction INTEGER NOT NULL,
 start INTEGER NOT NULL,finish INTEGER NOT NULL,PRIMARY KEY(owner,direction,start)) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS events_position ON conversation_events(owner,direction,position) WHERE flags>=0 AND grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_controls ON conversation_events(owner) WHERE grp IS NOT NULL AND length(body)=offset;
CREATE INDEX IF NOT EXISTS events_time ON conversation_events(scope,ts) WHERE grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_group ON conversation_events(grp,ts);
CREATE INDEX IF NOT EXISTS events_best ON conversation_events(grp,rank,ts,id) WHERE grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_owner ON conversation_events(owner,ts);
-- TLS timelines include control packets, unframed segments and mixed payloads.
-- Count and seek in timestamp order without reading the body of every earlier packet.
CREATE INDEX IF NOT EXISTS events_tls_timeline ON conversation_events(owner,ts)
 WHERE flags>=0 AND (grp IS NULL OR residual IS NOT NULL);
CREATE INDEX IF NOT EXISTS events_pending ON conversation_events(owner) WHERE grp IS NOT NULL;
CREATE INDEX IF NOT EXISTS events_packet ON conversation_events(packet);
CREATE TABLE IF NOT EXISTS conversation_gaps(grp INTEGER,ts INTEGER,span INTEGER,PRIMARY KEY(grp,ts)) WITHOUT ROWID;
CREATE TRIGGER IF NOT EXISTS event_added AFTER INSERT ON conversation_events WHEN NEW.grp IS NOT NULL BEGIN
 UPDATE conversation_totals SET n=n+1,
 up=up+(NEW.direction!=2)*NEW.visible_bytes,down=down+(NEW.direction=2)*NEW.visible_bytes WHERE id=NEW.grp;
END;
CREATE TRIGGER IF NOT EXISTS event_removed AFTER DELETE ON conversation_events WHEN OLD.grp IS NOT NULL BEGIN
 UPDATE conversation_totals SET n=n-1,
 up=up-(OLD.direction!=2)*OLD.visible_bytes,down=down-(OLD.direction=2)*OLD.visible_bytes WHERE id=OLD.grp;
 INSERT OR IGNORE INTO conversation_gaps VALUES(OLD.grp,OLD.ts,OLD.span);
END;
CREATE TRIGGER IF NOT EXISTS event_moved AFTER UPDATE OF grp,residual ON conversation_events WHEN OLD.grp IS NOT NEW.grp OR OLD.visible_bytes!=NEW.visible_bytes BEGIN
 UPDATE conversation_totals SET n=n-1,
 up=up-(OLD.direction!=2)*OLD.visible_bytes,down=down-(OLD.direction=2)*OLD.visible_bytes WHERE id=OLD.grp;
 UPDATE conversation_totals SET n=n+1,
 up=up+(NEW.direction!=2)*NEW.visible_bytes,down=down+(NEW.direction=2)*NEW.visible_bytes WHERE id=NEW.grp;
END;
)SQL");
}

namespace {
std::string host_part(const std::string &endpoint) {
    if (!endpoint.empty() && endpoint.front() == '[') return endpoint.substr(1,endpoint.find(']')-1);
    const auto colon = endpoint.find(':');
    return colon == endpoint.rfind(':') ? endpoint.substr(0,colon) : endpoint;
}
std::string canonical_name(std::string value) {
    while (!value.empty() && value.back() == '.') value.pop_back();
    for (auto &ch : value) ch = char(std::tolower(static_cast<unsigned char>(ch)));
    return value;
}
std::string peer_key(const ProtocolContext &c, const std::string &ip) {
    return Json::array({c.bssid,c.device,ip}).dump();
}
std::string lookup_name(Store &s, const std::string &peer, int64_t ts) {
    if (peer.empty()) return {};
    auto q = s.sql("SELECT name FROM conversation_dns WHERE peer=? AND ts<=? AND expires>? "
                   "ORDER BY ts DESC,packet DESC LIMIT 1");
    q.bind(1,peer).bind(2,ts).bind(3,ts);
    return q.step() ? q.text(0) : std::string();
}
std::string transport_scope(const ProtocolContext &c, const std::string &kind, const std::string &ip,
                            const std::string &name, const std::string &local) {
    return Json::array({c.bssid,c.device,kind,c.device.empty() ? local : "",name.empty() ? "ip" : "domain",
                        name.empty() ? ip : name}).dump();
}
constexpr int64_t transport_span = 5000000000LL;
struct Portion {
    Bytes bytes;
    Json spans = Json::array();
    bool partial = false;
};
// Unclaimed spans are offsets in the original packet, including its transport header.
// Most packets are either fully recognised or fully unknown and need no second copy.
Portion unclaimed(Store &s, int64_t owner, int direction, int64_t position, View body, size_t offset) {
    Portion result;
    const auto end = position + int64_t(body.size-offset);
    auto ranges = s.sql("SELECT start,finish FROM stream_claims WHERE owner=? AND direction=? AND start<? AND finish>? ORDER BY start");
    ranges.bind(1,owner).bind(2,direction).bind(3,end).bind(4,position);
    auto append = [&](int64_t start, int64_t stop) {
        if (stop <= start) return;
        auto index = offset+size_t(start-position);
        auto part = body.sub(index,size_t(stop-start));
        result.spans.push_back(Json::array({index,part.size}));
        result.bytes.insert(result.bytes.end(),part.data,part.data+part.size);
    };
    int64_t cursor = position;
    while (ranges.step()) {
        result.partial = true;
        append(cursor,ranges.integer(0));
        cursor = std::max(cursor,ranges.integer(1));
    }
    if (result.partial) append(cursor,end);
    return result;
}
struct Key {
    Json parts;
    int seconds = 5, stage = 0, rank = 0;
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
    if (kind == "tcp" || kind == "udp") header["domain"] = v.value("domain","");
    auto id = s.record(0, header, kind == "dhcp" ? Priority::dhcp : Priority::other);
    s.sql("INSERT INTO conversation_totals(id) VALUES(?)").bind(1, id).step();
    return id;
}
void touch(Store &s, int64_t id) {
    if (s.live()) {
        s.sql("UPDATE records SET revision=revision+1,(ts,pending_since)=(SELECT max(ts)/1000000,"
              "CASE WHEN json_extract(records.metadata,'$.groupKind') IN ('tcp','udp') THEN max(ts) END "
              "FROM conversation_events WHERE grp=?) WHERE id=?").bind(1,id).bind(2,id).step();
    } else {
        s.sql("UPDATE records SET revision=revision+1,ts=COALESCE((SELECT max(ts)/1000000 FROM conversation_events WHERE grp=?),ts) WHERE id=?")
            .bind(1,id).bind(2,id).step();
    }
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
    return a ? a : b;
}
// A later file can contain an earlier DNS reply. Only revisit eligible packets for
// this station and address during the answer's lifetime, using capture time throughout.
void regroup_peer(Store &s, const ProtocolContext &c, const std::string &ip, int64_t ts, int64_t expires) {
    const auto peer = peer_key(c,ip);
    int64_t last = 0, from = ts;
    for (;;) {
        auto q = s.sql("SELECT id,ts,grp,scope,flags FROM conversation_events WHERE peer=? AND grp IS NOT NULL "
                       "AND (ts,id)>(?,?) AND ts<? ORDER BY ts,id LIMIT 1");
        q.bind(1,peer).bind(2,from).bind(3,last).bind(4,expires);
        if (!q.step()) break;
        last = q.integer(0); from = q.integer(1);
        const auto name = lookup_name(s,peer,from);
        const auto scope = transport_scope(c,q.integer(4)<0 ? "udp" : "tcp",ip,name,"");
        if (scope == q.text(3)) continue;
        const auto previous = q.integer(2);
        auto header = s.record(previous);
        header["domain"] = name;
        auto group = group_for(s,header,scope,from,transport_span);
        s.sql("INSERT OR IGNORE INTO conversation_gaps VALUES(?,?,?)").bind(1,previous).bind(2,from).bind(3,transport_span).step();
        s.sql("UPDATE conversation_events SET grp=?,scope=? WHERE id=?").bind(1,group).bind(2,scope).bind(3,last).step();
        touch(s,group);
    }
    repair_conversations(s);
}
void remember_dns(Store &s, const ProtocolContext &c, const Json &v, int64_t ts) {
    if (c.direction != 2 || c.device.empty() || !v.value("response",false) || v.value("responseCode",0) ||
        v.value("truncated",false) || !v.contains("answers")) return;
    // Keep the queried name across a CNAME chain. Glue and unrelated additional records
    // must not turn into aliases of the queried host.
    using Alias = std::pair<std::string,uint32_t>;
    std::map<std::string,Alias> aliases;
    for (const auto &rr : v.at("answers")) if (rr.value("type",0)==5 && (rr.value("class",1)&0x7fff)==1)
        aliases[canonical_name(rr.value("name",""))] = {canonical_name(rr.value("data","")),rr.value("ttl",0u)};
    std::map<std::string,Alias> names;
    for (const auto &question : v.at("queries")) {
        const auto name = canonical_name(question.value("name",""));
        if (name.empty() || name.size()>253) continue;
        auto target = name;
        uint32_t ttl = UINT32_MAX;
        while (names.emplace(target,Alias{name,ttl}).second) {
            auto found = aliases.find(target);
            if (found == aliases.end()) break;
            ttl = std::min(ttl,found->second.second);
            target = found->second.first;
        }
    }
    for (const auto &rr : v.at("answers")) {
        const int type = rr.value("type",0);
        if ((type!=1 && type!=28) || (rr.value("class",1)&0x7fff)!=1) continue;
        auto name = canonical_name(rr.value("name",""));
        uint32_t ttl = rr.value("ttl",0u);
        if (!names.empty()) {
            auto found = names.find(name);
            if (found == names.end()) continue;
            name = found->second.first;
            ttl = std::min(ttl,found->second.second);
        }
        const auto ip = rr.value("data","");
        if (!ttl || name.empty() || name.size()>253 || ip.empty()) continue;
        const int64_t lifetime = int64_t(ttl)*1000000000;
        const int64_t expires = ts > INT64_MAX-lifetime ? INT64_MAX : ts+lifetime;
        s.sql("INSERT OR IGNORE INTO conversation_dns(peer,ts,packet,expires,name) VALUES(?,?,?,?,?)")
            .bind(1,peer_key(c,ip)).bind(2,ts).bind(3,c.packet).bind(4,expires).bind(5,name).step();
        if (s.changed_rows()) regroup_peer(s,c,ip,ts,expires);
    }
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
            touch(s,other);
        }
        touch(s,id);
    }
}

void claim_stream_bytes(Store &s, int64_t owner, int direction, int64_t start, int64_t count) {
    if (count <= 0) return;
    const auto end = start+count;
    // Reassembly emits contiguous bytes once. Extend the current interval for successive
    // header/body writes, keeping holes for intervening opaque data on a reused connection.
    s.sql("UPDATE stream_claims SET finish=? WHERE owner=? AND direction=? AND finish=?")
        .bind(1,end).bind(2,owner).bind(3,direction).bind(4,start).step();
    if (!s.changed_rows()) s.sql("INSERT INTO stream_claims VALUES(?,?,?,?) ON CONFLICT(owner,direction,start) "
                                 "DO UPDATE SET finish=max(finish,excluded.finish)")
        .bind(1,owner).bind(2,direction).bind(3,start).bind(4,end).step();
    // Earlier, out-of-order or retransmitted segments may already appear in a TCP group.
    // Seek only segments intersecting the newly claimed bytes, never the whole connection.
    int64_t lastPosition = start-65536, lastId = 0;
    for (;;) {
        auto q = s.sql("SELECT id,position,body,offset,grp,ts,span FROM conversation_events WHERE owner=? AND direction=? "
                       "AND flags>=0 AND grp IS NOT NULL AND (position,id)>(?,?) AND position<? AND position+length(body)-offset>? "
                       "ORDER BY position,id LIMIT 1");
        q.bind(1,owner).bind(2,direction).bind(3,lastPosition).bind(4,lastId).bind(5,end).bind(6,start);
        if (!q.step()) break;
        lastId = q.integer(0); lastPosition = q.integer(1);
        auto body = q.blob(2);
        auto part = unclaimed(s,owner,direction,lastPosition,View(body),size_t(q.integer(3)));
        if (part.bytes.empty()) {
            s.sql("INSERT OR IGNORE INTO conversation_gaps VALUES(?,?,?)").bind(1,q.integer(4)).bind(2,q.integer(5)).bind(3,q.integer(6)).step();
            s.sql("UPDATE conversation_events SET grp=NULL,scope=NULL,peer=NULL,residual=NULL,spans=NULL WHERE id=?").bind(1,lastId).step();
        } else {
            s.sql("UPDATE conversation_events SET residual=?,spans=? WHERE id=?").bind(1,View(part.bytes)).bind(2,part.spans.dump()).bind(3,lastId).step();
            touch(s,q.integer(4));
        }
    }
}

namespace {
int64_t transport_group(Store &s, const ProtocolContext &c, const Json &v, int64_t ts, int direction,
                        bool tcp, const std::string &src, const std::string &dst,
                        std::string &scope, std::string &peer) {
    const auto ip = host_part(direction == 2 ? src : dst);
    const auto local = host_part(direction == 2 ? dst : src);
    auto name = canonical_name(v.value("domain",""));
    if (name.empty() && !c.device.empty()) {
        peer = peer_key(c,ip);
        name = lookup_name(s,peer,ts);
    }
    const std::string transport = tcp ? "tcp" : "udp";
    scope = transport_scope(c,transport,ip,name,local);
    Json header{{"kind",transport},{"protocol",tcp ? "TCP" : "UDP"},{"domain",name},{"bssid",c.bssid},{"deviceMac",c.device}};
    return group_for(s,header,scope,ts,transport_span);
}

// A missing segment in a confirmed TLS connection prevents framing the following
// bytes. Once the gap closes, transfer only the now provably unclaimed portions.
void resolve_tls_gaps(Store &s, const ProtocolContext &c, const Json &v, int64_t owner, int64_t end) {
    for (;;) {
        auto q = s.sql("SELECT id,position,body,offset,ts,src,dst FROM conversation_events WHERE owner=? AND direction=? "
                       "AND tls_gap=1 AND position<? AND position+length(body)-offset<=? ORDER BY position,id LIMIT 1");
        q.bind(1,owner).bind(2,c.direction).bind(3,end).bind(4,end);
        if (!q.step()) break;
        const auto body = q.blob(2);
        auto part = unclaimed(s,owner,c.direction,q.integer(1),View(body),size_t(q.integer(3)));
        if (part.partial && part.bytes.empty()) {
            s.sql("UPDATE conversation_events SET tls_gap=0 WHERE id=?").bind(1,q.integer(0)).step();
            continue;
        }
        std::string scope, peer;
        auto group = transport_group(s,c,v,q.integer(4),c.direction,true,q.text(5),q.text(6),scope,peer);
        auto update = s.sql("UPDATE conversation_events SET tls_gap=0,grp=?,scope=?,peer=NULLIF(?,''),span=?,residual=?,spans=? WHERE id=?");
        update.bind(1,group).bind(2,scope).bind(3,peer).bind(4,transport_span);
        if (part.partial) update.bind(5,View(part.bytes)).bind(6,part.spans.dump());
        else update.null(5).null(6);
        update.bind(7,q.integer(0)).step();
        touch(s,group);
    }
}
}

int64_t observe_message(Store &s, const ProtocolContext &c, int64_t owner, const Json &v,
                     const Segment &segment, const std::string &src, const std::string &dst) {
    auto time = s.sql("SELECT ts FROM packets WHERE id=?");
    time.bind(1,c.packet);
    if (!time.step()) return 0;
    const auto ts = time.integer(0);
    const auto kind = v.value("kind", "");
    if (kind == "dns") remember_dns(s,c,v,ts);
    const bool tcp = segment.flags >= 0;
    const bool tls = tcp && kind == "https";
    const bool http = tcp && v.value("hasHttp",false);
    const bool upper = v.value("streamContainer",false) || kind == "https";
    const bool control = tcp && segment.bytes.size == segment.payload_offset;
    const bool ranged = tls || http;
    const int64_t through = tls ? v.value(c.direction == 2 ? "downloadBytes" : "uploadBytes",int64_t(0)) : 0;
    const bool gap = tls && !control && segment.position > through;
    // After promotion, new control packets never enter a transport group. Repeating
    // the migration for every segment scans an ever growing list of opaque payloads.
    if (upper && !segment.was_upper) {
        // DNS-over-TCP and QUIC own the entire flow. HTTP/TLS claim byte ranges
        // separately. Only their payload-free control packets are removed here.
        const std::string pending = ranged ? " AND length(body)=offset" : "";
        s.sql("INSERT OR IGNORE INTO conversation_gaps SELECT grp,ts,span FROM conversation_events WHERE owner=? AND grp IS NOT NULL"+pending)
            .bind(1,owner).step();
        s.sql("UPDATE conversation_events SET grp=NULL,scope=NULL,peer=NULL WHERE owner=? AND grp IS NOT NULL"+pending)
            .bind(1,owner).step();
        if (tls) {
            for (int direction : {1,2}) {
                auto end = v.value(direction == 2 ? "downloadBytes" : "uploadBytes",int64_t(0));
                auto rows = s.sql("INSERT OR IGNORE INTO conversation_gaps SELECT grp,ts,span FROM conversation_events "
                                  "WHERE owner=? AND direction=? AND grp IS NOT NULL AND position>?");
                rows.bind(1,owner).bind(2,direction).bind(3,end).step();
                s.sql("UPDATE conversation_events SET grp=NULL,scope=NULL,peer=NULL,tls_gap=1 "
                      "WHERE owner=? AND direction=? AND grp IS NOT NULL AND position>?")
                    .bind(1,owner).bind(2,direction).bind(3,end).step();
            }
        }
    }
    if (ranged || (upper && !segment.was_upper)) repair_conversations(s);
    if (tls && !control && !gap) resolve_tls_gaps(s,c,v,owner,through);
    Portion part;
    if (ranged && !control && !gap) part = unclaimed(s,owner,c.direction,segment.position,segment.bytes,segment.payload_offset);
    std::string scope, peer;
    int64_t group = 0, span = 0;
    Key key{};
    if (!upper || (ranged && !control && !gap && (!part.partial || !part.bytes.empty()))) {
        if (tcp || kind == "udp") {
            span = transport_span;
            group = transport_group(s,c,v,ts,c.direction,tcp,src,dst,scope,peer);
        } else {
            key = classification(c,v,src,dst);
            scope = key.parts.dump();
            span = int64_t(key.seconds)*1000000000;
            group = group_for(s,v,scope,ts,span);
        }
    }
    auto insert = s.sql("INSERT INTO conversation_events(packet,owner,grp,scope,ts,span,direction,src,dst,stage,rank,flags,seq,ack,offset,body,position,peer,residual,spans,tls_gap) "
                        "VALUES(?,?,NULLIF(?,0),NULLIF(?,''),?,?,?,?,?,?,?,?,?,?,?,?,?,NULLIF(?,''),?,?,?)");
    insert.bind(1,c.packet).bind(2,owner).bind(3,group).bind(4,scope).bind(5,ts).bind(6,span)
        .bind(7,c.direction).bind(8,src).bind(9,dst).bind(10,key.stage).bind(11,key.rank)
        .bind(12,segment.flags).bind(13,segment.sequence).bind(14,segment.acknowledgement)
        .bind(15,int64_t(segment.payload_offset)).bind(16,segment.bytes).bind(17,segment.position).bind(18,peer);
    if (group && part.partial) insert.bind(19,View(part.bytes)).bind(20,part.spans.dump());
    else insert.null(19).null(20);
    insert.bind(21,gap).step();
    const auto event = s.last_id();
    if (group) touch(s,group);
    return event;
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
    Json header = s.record(id,true);
    if (header.value("kind", "") != "group") {
        if (header.value("grouped",false)) header["streamContainer"] = true;
        if (header.value("kind","")=="https" || header.value("kind","")=="http") {
            const auto ip = host_part(header.value("destinationAddress",""));
            header["peerAddress"] = ip;
            if (!ip.empty() && !header.value("deviceMac","").empty() &&
                (header.value("domain","").empty() || header.value("domain","")==ip)) {
                auto peer = Json::array({header.at("bssid"),header.at("deviceMac"),ip}).dump();
                auto name = lookup_name(s,peer,header.at("timestampUnixMillis").get<int64_t>()*1000000);
                if (!name.empty()) header["domain"] = name;
            }
        }
        if (header.value("protocol","")=="TLS") {
            // The reassembler keeps full stream offsets, the list counts TLS records only.
            header["uploadBytes"] = header.value("tlsUploadBytes",int64_t(0));
            header["downloadBytes"] = header.value("tlsDownloadBytes",int64_t(0));
        }
        return header;
    }
    auto best = s.sql("SELECT owner,src,dst,ts,direction FROM conversation_events WHERE grp=? ORDER BY rank DESC,ts DESC,id DESC LIMIT 1");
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
    if (result.value("transport","")=="tcp" || result.value("transport","")=="udp")
        result["peerAddress"] = host_part(best.text(best.integer(4)==2 ? 1 : 2));
    std::string label;
    if (transport) {
        const bool incoming = best.integer(4) == 2;
        result.erase("tcpStreamId");
        result.erase("url");
        result["kind"] = kind;
        result["protocol"] = kind == "tcp" ? "TCP" : "UDP";
        result["domain"] = header.value("domain", "");
        result["sourceAddress"] = host_part(best.text(incoming ? 2 : 1));
        result["destinationAddress"] = host_part(best.text(incoming ? 1 : 2));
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
        // Match the transaction's stream ranges, including retransmissions. Payload-free
        // connection control packets give context without attributing other requests to it.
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
        where += " AND (length(body)=offset OR (direction=? AND position+length(body)-offset>? AND position<?)"
                 " OR (direction=? AND position+length(body)-offset>? AND position<?))";
    } else if (!grouped && record.value("protocol", "") == "TLS") {
        where += " AND flags>=0 AND (grp IS NULL OR residual IS NOT NULL)";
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
        uint64_t total = record.value("messageCount",uint64_t(0));
        if (!grouped) {
            auto size = s.sql("SELECT count(*) FROM conversation_events WHERE " + where);
            bind(size);
            size.step();
            total = uint64_t(size.integer(0));
        }
        cursor = std::min(cursor,total);
        auto rows = s.sql("SELECT id,ts,direction,src,dst,stage,flags,seq,ack,offset,length(body),packet,position,body,spans,tls_gap FROM conversation_events WHERE "
                          + where + " ORDER BY ts,id LIMIT 16 OFFSET ?");
        rows.bind(bind(rows),int64_t(cursor));
        Json list = Json::array();
        while (rows.step()) {
            Json item{{"id",rows.integer(0)}, {"timestampUnixMillis",rows.integer(1)/1000000}, {"direction",rows.integer(2)},
                      {"source",rows.text(3)}, {"destination",rows.text(4)}, {"stage",rows.integer(5)},
                      {"headerBytes",rows.integer(9)}, {"bytes",rows.integer(10)}, {"packet",rows.integer(11)}};
            if (rows.integer(15)) item["tlsGap"] = true;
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
            // Only the prefix travels with the list. Ranges refer to the intact segment
            // returned by packetBytes, including when several messages share one packet.
            const auto body = rows.blob(13);
            const auto offset = size_t(rows.integer(9));
            Json portions = Json::array();
            if (item.contains("messageBytes")) {
                portions.push_back(Json::array({item.at("messageStart"),item.at("messageBytes")}));
            } else if (!rows.is_null(14) && (grouped || record.value("protocol", "") == "TLS")) {
                const auto unknown = Json::parse(rows.text(14));
                if (grouped) portions = unknown;
                else {
                    size_t start = offset;
                    for (const auto &part : unknown) {
                        const size_t at = part[0];
                        if (at > start) portions.push_back(Json::array({start,at-start}));
                        start = at+part[1].get<size_t>();
                    }
                    if (start < body.size()) portions.push_back(Json::array({start,body.size()-start}));
                }
            } else portions.push_back(Json::array({offset,body.size()-offset}));
            Bytes preview;
            size_t length = 0;
            for (const auto &part : portions) {
                const auto payload = View(body).sub(part[0],part[1]);
                length += payload.size;
                const size_t take = std::min<size_t>(96-preview.size(),payload.size);
                if (take) preview.insert(preview.end(),payload.data,payload.data+take);
            }
            if (length != body.size()-offset) item["spans"] = std::move(portions);
            item["payloadBytes"] = length;
            item["previewBase64"] = base64(View(preview));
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
    // Export the same byte ranges as the timeline, including retransmissions.
    auto rows = s.sql(std::string("SELECT visible_bytes,COALESCE(residual,substr(body,offset+1)) FROM conversation_events WHERE grp=? ") +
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
