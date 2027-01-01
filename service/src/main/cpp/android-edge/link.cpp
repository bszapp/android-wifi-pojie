#include "radio.h"
#include "lwip/inet_chksum.h"
#include <net/if.h>
#include <linux/if_packet.h>
#include <optional>
#include <future>

namespace radio {
namespace {
constexpr uint16_t IPv4=0x0800, IPv6=0x86dd, ARP=0x0806;
const Bytes broadcast(6,255);

uint16_t word(const Bytes& b,size_t i) {return (b.at(i)<<8)|b.at(i+1);}
uint32_t wide(const Bytes& b,size_t i) {return uint32_t(word(b,i))<<16|word(b,i+2);}
Bytes be16(unsigned n) {return {uint8_t(n>>8),uint8_t(n)};}
Bytes be32(uint32_t n) {return {uint8_t(n>>24),uint8_t(n>>16),uint8_t(n>>8),uint8_t(n)};}
Bytes& operator+=(Bytes& b,const Bytes& tail) {
    b.insert(b.end(),tail.begin(),tail.end());
    return b;
}
Bytes operator+(Bytes b,const Bytes& tail) {b+=tail;return b;}
Bytes slice(const Bytes& b,size_t at,size_t count) {
    if (at>b.size() || count>b.size()-at) throw std::invalid_argument("报文长度无效");
    return Bytes(b.begin()+at,b.begin()+at+count);
}
string macText(const Bytes& mac,bool colon=true) {return hex(mac.data(),6,colon);}
bool v6(const string& s) {return s.find(':')!=string::npos;}
string ip(const Bytes& b,size_t i,bool six) {
    char buf[INET6_ADDRSTRLEN];
    if (i+(six?16:4)>b.size() || !inet_ntop(six?AF_INET6:AF_INET,b.data()+i,buf,sizeof(buf)))
        throw std::invalid_argument("地址无效");
    return buf;
}
Bytes packed(const string& s) {
    Bytes b(v6(s)?16:4);
    if (inet_pton(v6(s)?AF_INET6:AF_INET,s.c_str(),b.data())!=1) throw std::invalid_argument("地址无效");
    return b;
}
bool multicast(const Bytes& b) {return b.size()==16?b[0]==255:(b[0]&240)==224;}
bool linkLocal(const Bytes& b) {return b[0]==0xfe && (b[1]&0xc0)==0x80;}

struct Subnet {
    Bytes first,last,mask;
    unsigned bits;
    Subnet(const string& cidr) {
        auto pos=cidr.find('/');
        require(pos!=string::npos,"缺少网络前缀");
        first=packed(cidr.substr(0,pos));
        bits=std::stoul(cidr.substr(pos+1));
        require(bits<=first.size()*8,"网络前缀超出范围");
        mask.resize(first.size());
        last.resize(first.size());
        for (unsigned i=0;i<first.size();i++) {
            unsigned shift=std::clamp(int(i*8+8)-int(bits),0,8);
            mask[i]=uint8_t(0xff<<shift);
            first[i]&=mask[i];
            last[i]=first[i]|uint8_t(~mask[i]);
        }
    }
    bool contains(const string& addr) const {
        auto bytes=packed(addr);
        return bytes.size()==first.size() && bytes>=first && bytes<=last;
    }
    string gateway() const {
        Bytes addr=last;
        if (addr.size()==4) {
            for (size_t i=4;i>0;--i) if (addr[i-1]--!=0) break;
        }
        return ip(addr,0,addr.size()==16);
    }
};

void checksum(Bytes& packet,size_t pos,const Bytes& data,bool udp=false) {
    auto sum=inet_chksum(data.data(),data.size());
    if (!sum && udp) sum=0xffff;
    memcpy(packet.data()+pos,&sum,2);
}

// lwIP computes the Internet checksums; the router owns addressing and leases.
Bytes network(const string& src,const string& dst,Bytes body,int sport=0,int dport=0) {
    auto addresses=packed(src)+packed(dst);
    bool six=v6(src);
    if (sport) body=be16(sport)+be16(dport)+be16(body.size()+8)+Bytes(2)+body;
    unsigned proto=sport?17:58;
    auto length=be16(body.size());
    Bytes pseudo=addresses;
    if (six) pseudo+=Bytes(2)+length+be32(proto);
    else pseudo+=be16(proto)+length;
    checksum(body,sport?6:2,pseudo+body,sport!=0);
    if (six) return Bytes{0x60,0,0,0}+length+Bytes{uint8_t(proto),uint8_t(sport?64:255)}+addresses+body;
    auto header=Bytes{0x45,0}+be16(body.size()+20)+Bytes{0,1,0,0,64,17,0,0}+addresses;
    checksum(header,10,header);
    return header+body;
}

using Options=std::map<int,Bytes>;
Options options(const Bytes& bytes,size_t off,bool six) {
    Options result;
    while (off<bytes.size()) {
        int key=six?word(bytes,off):bytes.at(off);
        off+=six?2:1;
        if (!six && key==0) continue;
        if (!six && key==255) break;
        size_t len=six?word(bytes,off):bytes.at(off);
        off+=six?2:1;
        result[key]=slice(bytes,off,len);
        off+=len;
    }
    return result;
}
Bytes option(int id,const Bytes& data) {return be16(id)+be16(data.size())+data;}
Bytes dns(Channel& bus,bool six,size_t limit) {
    auto response=bus.ask("dns");
    Bytes out;
    for (auto& entry:response.at("servers")) {
        auto text=entry.get<string>();
        if (v6(text)==six && out.size()<limit*(six?16:4)) out+=packed(text);
    }
    return out;
}

struct Lease {
    std::map<string,string> clients,names;
    std::map<string,Clock::time_point> expires;
    std::map<string,Bytes> nodes;
};
struct Record {
    string address;
    Clock::time_point until;
    bool onLink;
};
using Records=std::vector<Record>;
void renew(Records& records,const string& address,uint32_t seconds,bool onLink=true) {
    auto i=std::find_if(records.begin(),records.end(),[&](auto& r){return r.address==address;});
    Record value{address,Clock::now()+std::chrono::seconds(seconds),onLink};
    if (i==records.end()) records.push_back(value);
    else *i=value;
}

struct Link : Lease {
    Channel& bus;
    Hotspot ap;
    std::unique_ptr<Gateway> gateway;
    Subnet net;
    std::optional<Subnet> prefix;
    string own,own6,ll,default6;
    Fd fd;
    Bytes mac;
    bool forwarding=false, onLink=true;
    std::map<string,std::deque<Bytes>> backlog;
    Records prefixes,gateways,resolvers;
    std::vector<string> lastDns;
    string lastIp;
    Clock::time_point refreshAt=Clock::time_point::max();

    explicit Link(Channel& b):bus(b),ap(b),net(b.ap?b.cfg.at("v4").get<string>():
        b.cfg.at("ip").get<string>()+"/"+std::to_string(b.cfg.at("prefix").get<int>())) {
        require(net.first.size()==4,"IPv4网段无效");
        own=bus.ap?net.gateway():bus.cfg.at("ip").get<string>();
    }

    void forwardingState(bool active) {
        if (forwarding==active) return;
        auto address=own+"/"+std::to_string(net.bits);
        if (active) run({"ip","addr","del",address,"dev",bus.iface});
        else if (!bus.cfg.value("owned",false) ||
                 run({"iw","dev",bus.iface,"link"}).find("Connected to")!=string::npos)
            run({"ip","addr","add",address,"dev",bus.iface});
        forwarding=active;
    }

    void open() {
        if (bus.ap) {
            prefix.emplace(bus.cfg.at("v6").get<string>());
            require(prefix->first.size()==16,"IPv6网段无效");
            own6=prefix->gateway();
            ap.start(own);
            forwarding=true;
            gateway=std::make_unique<Gateway>(bus,own);
        } else {
            forwardingState(bus.forward);
            bus.ask("link",{{"v4",own},{"dns",bus.cfg.at("dns")}});
        }
        auto protocol=htons(3);
        fd=Fd(checked(socket(AF_PACKET,SOCK_RAW|SOCK_CLOEXEC|SOCK_NONBLOCK,protocol),"网卡套接字"));
        sockaddr_ll address{};
        address.sll_family=AF_PACKET;
        address.sll_protocol=protocol;
        address.sll_ifindex=if_nametoindex(bus.iface.c_str());
        auto* sa=reinterpret_cast<sockaddr*>(&address);
        checked(bind(fd.get(),sa,sizeof(address)),"网卡绑定");
        int yes=1;
        setsockopt(fd.get(),SOL_PACKET,23,&yes,sizeof(yes)); // PACKET_IGNORE_OUTGOING
        socklen_t len=sizeof(address);
        checked(getsockname(fd.get(),sa,&len),"网卡地址");
        require(address.sll_halen==6,"仅支持以太网链路");
        mac.assign(address.sll_addr,address.sll_addr+6);
        auto local=packed("fe80::");
        auto ident=slice(mac,0,3)+Bytes{255,254}+slice(mac,3,3);
        ident[0]^=2;
        std::copy(ident.begin(),ident.end(),local.begin()+8);
        ll=ip(local,0,true);
    }

    ~Link() {
        if (!bus.ap && forwarding) {
            try { forwardingState(false); } catch (const std::exception& e) {fprintf(stderr,"%s\n",e.what());}
        }
    }

    void emit(const Bytes& dst,const Bytes& msg,uint16_t protocol) {
        auto frame=dst+mac+be16(protocol)+msg;
        if (send(fd.get(),frame.data(),frame.size(),MSG_NOSIGNAL)<0 &&
            errno!=EAGAIN && errno!=ENOBUFS && errno!=EINTR) checked(-1,"写入网卡");
    }

    void remember(const string& addr,const Bytes& src) {
        nodes[addr]=src;
        auto it=backlog.find(addr);
        if (it==backlog.end()) return;
        for (auto& msg:it->second) emit(src,msg,v6(addr)?IPv6:IPv4);
        backlog.erase(it);
    }

    string claim(const Bytes& src,const string& wanted="",bool six=false,int seconds=3600,const string& suffix="") {
        auto token=macText(src,false)+(six?"6"+suffix:"4");
        auto until=Clock::now()+std::chrono::seconds(seconds);
        if (!wanted.empty()) {
            if (six && nodes.count(wanted) && nodes.at(wanted)==src) {
                for (auto& [key,value]:clients) if (value==wanted) {
                    expires[key]=until;
                    return wanted;
                }
            }
            if (clients.count(token) && clients.at(token)==wanted) {
                expires[token]=until;
                return wanted;
            }
        }
        auto reply=bus.ask("address",{{"client",token},{"ip",wanted},{"v6",six}});
        auto address=ip(packed(reply.at("ip").get<string>()),0,six);
        if (clients.count(token) && clients.at(token)!=address) nodes.erase(clients.at(token));
        clients[token]=address;
        expires[token]=until;
        remember(address,src);
        return address;
    }

    void leave(const string& token) {
        if (!clients.count(token)) return;
        nodes.erase(clients.at(token));
        clients.erase(token);
        expires.erase(token);
        auto key=token.substr(0,12);
        auto it=clients.lower_bound(key);
        if (it==clients.end() || it->first.compare(0,12,key)!=0) {
            for (int i=10;i>0;i-=2) key.insert(i,":");
            names.erase(key);
        }
        bus.ask("leave",{{"client",token}});
    }

    void dhcp(const Bytes& data,const Bytes& source) {
        if (data.size()<240 || slice(data,28,6)!=source || wide(data,236)!=0x63825363) return;
        auto opts=options(data,240,false);
        if (opts.count(54) && opts[54]!=packed(own)) return;
        int type=opts[53].at(0);
        if (type==4 || type==7) return leave(macText(source,false)+"4");
        if (type!=1 && type!=3) return;
        string name;
        for (uint8_t b:opts[12]) if (b>=32 && b!=127) name+=char(b);
        name.erase(0,name.find_first_not_of(' '));
        name.erase(name.find_last_not_of(' ')+1);
        if (!name.empty()) {
            auto client=macText(source);
            auto blocked=bus.policy.value("names",std::vector<string>{});
            if (!bus.policy.value("whitelist",false) &&
                    std::find(blocked.begin(),blocked.end(),name)!=blocked.end()) {
                bus.event({{"op","blockedName"},{"mac",client},{"name",name}});
                try { ap.command("DEAUTHENTICATE "+client); } catch (const std::runtime_error&) {}
                return;
            }
            size_t end=0;
            for (int count=0;end<name.size() && count<64;++count) {
                do {++end;} while (end<name.size() && (name[end]&0xc0)==0x80);
            }
            names[client]=name.substr(0,end);
        }
        auto wanted=opts.count(50)?ip(opts[50],0,false):ip(data,12,false);
        if (wanted=="0.0.0.0") wanted.clear();
        string answer;
        uint8_t kind=type==1?2:5;
        try { answer=claim(source,wanted,false,type==1?60:3600); }
        catch (const std::invalid_argument&) {
            if (type==1) answer=claim(source,"",false,60);
            else {answer="0.0.0.0";kind=6;}
        }
        Bytes reply(236);
        reply[0]=2;reply[1]=1;reply[2]=6;
        std::copy_n(data.begin()+4,4,reply.begin()+4);
        std::copy_n(data.begin()+10,2,reply.begin()+10);
        std::copy_n(data.begin()+28,16,reply.begin()+28);
        auto pair=packed(answer)+packed(own);
        std::copy(pair.begin(),pair.end(),reply.begin()+16);
        reply+=be32(0x63825363)+Bytes{53,1,kind,54,4}+packed(own)+Bytes{51,4}+be32(3600)+
               Bytes{1,4}+net.mask+Bytes{3,4}+packed(own);
        auto servers=dns(bus,false,4);
        if (!servers.empty()) reply+=Bytes{6,uint8_t(servers.size())}+servers;
        reply.push_back(255);
        emit(broadcast,network(own,"255.255.255.255",reply,67,68),IPv4);
    }

    void dhcp6(const Bytes& data,const Bytes& source,const string& src) {
        if (data.size()<4) return;
        auto type=data[0];
        if (!type || type>11 || type==2 || type==7 || type==10) return;
        auto opts=options(data,4,true);
        auto id=be16(3)+be16(1)+mac;
        if (opts.count(2) && opts[2]!=id) return;
        auto reply=Bytes{uint8_t(type==1?2:7)}+slice(data,1,3)+option(2,id);
        if (opts.count(1)) reply+=option(1,opts[1]);
        if (type==8 || type==9) {
            leave(macText(source,false)+"6");
            reply+=option(13,be16(0));
        } else if (opts[3].size()>=12) {
            auto hint=options(opts[3],12,true)[5];
            string wanted=hint.empty()?"":ip(hint,0,true);
            if (wanted=="::") wanted.clear();
            if (type==4) reply+=option(13,be16(!wanted.empty() && prefix->contains(wanted)?0:4));
            else {
                Bytes address;
                try {
                    auto value=claim(source,wanted,true,type==1?60:3600);
                    address=option(5,packed(value)+be32(1800)+be32(3600));
                } catch (const std::invalid_argument&) {address=option(13,be16(2));}
                reply+=option(3,slice(opts[3],0,4)+be32(900)+be32(1500)+address);
            }
        }
        auto servers=dns(bus,true,256);
        if (!servers.empty()) reply+=option(23,servers);
        emit(source,network(ll,src,reply,547,546),IPv6);
    }

    void refresh() {
        const auto now=Clock::now();
        refreshAt=Clock::time_point::max();
        for (auto* list:{&prefixes,&gateways,&resolvers}) {
            list->erase(std::remove_if(list->begin(),list->end(),
                [&](auto& item){return item.until<=now;}),list->end());
            for (auto& item:*list) refreshAt=std::min(refreshAt,item.until);
        }
        if (std::none_of(gateways.begin(),gateways.end(),[&](auto& r){return r.address==default6;}))
            default6=gateways.empty()?"":gateways.front().address;
        if (prefixes.empty()) {
            prefix.reset();
            own6.clear();
        } else {
            auto rank=[&](const Record& r){
                auto bytes=packed(r.address);
                bool global=(bytes[0]&0xe0)==0x20 && wide(bytes,0)!=0x20010db8;
                return (global?0:2)+(prefix && prefix->first==bytes?0:1);
            };
            auto best=std::min_element(prefixes.begin(),prefixes.end(),
                [&](auto& a,auto& b){return rank(a)<rank(b);});
            onLink=best->onLink;
            if (!prefix || prefix->first!=packed(best->address)) {
                prefix.emplace(best->address+"/64");
                Bytes address=prefix->first;
                arc4random_buf(address.data()+8,8);
                own6=ip(address,0,true);
            }
        }
        std::vector<string> current;
        if (!own6.empty()) for (auto& dns:resolvers) current.push_back(dns.address);
        if (own6==lastIp && current==lastDns) return;
        Json servers=bus.cfg.at("dns");
        for (auto& s:current) servers.push_back(s);
        bus.ask("link",{{"v4",own},{"v6",own6},{"dns",servers}});
        lastIp=own6;
        lastDns=current;
    }

    void advertise() {
        if (bus.ap) {
            auto ra=Bytes{134,0,0,0,0,0xc0}+be16(1800)+Bytes(8)+Bytes{1,1}+mac+
                Bytes{3,4,uint8_t(prefix->bits),uint8_t(prefix->bits==64?0xc0:0x80)}+
                be32(3600)+be32(1800)+Bytes(4)+prefix->first;
            auto servers=dns(bus,true,3);
            if (!servers.empty()) ra+=Bytes{25,uint8_t(1+servers.size()/8),0,0}+be32(90)+servers;
            emit({0x33,0x33,0,0,0,1},network(ll,"ff02::1",ra),IPv6);
        } else if (own6.empty() || default6.empty()) {
            emit({0x33,0x33,0,0,0,2},network(ll,"ff02::2",Bytes{133,0,0,0,0,0,0,0,1,1}+mac),IPv6);
        }
    }

    void neighbor(const Bytes& f,const Bytes& src,const string& address,size_t end) {
        if (f.at(21)!=255 || end<62 || f[55]!=0) return;
        int type=f[54];
        if (bus.ap && type==133) return advertise();
        if (!bus.ap && type==134 && linkLocal(packed(address)) && end>=70) {
            renew(gateways,address,word(f,60));
            remember(address,src);
            for (size_t pos=70; pos+2<=end;) {
                size_t n=f[pos+1]*8;
                if (!n || pos+n>end) return;
                if (f[pos]==3 && n==32 && f[pos+2]==64 && (f[pos+3]&64)) {
                    Subnet candidate(ip(f,pos+16,true)+"/64");
                    if (!linkLocal(candidate.first) && !multicast(candidate.first))
                        renew(prefixes,ip(candidate.first,0,true),wide(f,pos+4),f[pos+3]&128);
                } else if (f[pos]==25 && n>=24) {
                    for (size_t i=pos+8;i+16<=pos+n;i+=16) {
                        string server=ip(f,i,true);
                        Bytes bytes=packed(server);
                        if (server!="::" && server!="::1" && !linkLocal(bytes) && !multicast(bytes))
                            renew(resolvers,server,wide(f,pos+4));
                    }
                }
                pos+=n;
            }
            refresh();
            return;
        }
        if (end<78) return;
        auto target=ip(f,62,true);
        if (!bus.ap && type==136 && backlog.count(target)) remember(target,src);
        if (type!=135) return;
        if (target!=ll && target!=own6) {
            if (!bus.ap || !prefix->contains(target)) return;
            if (address=="::") {
                try { claim(src,target,true,3600,target); return; }
                catch (const std::invalid_argument&) {}
            } else if (nodes.count(target) || !bus.ask("local",{{"ip",target}}).at("found").get<bool>()) return;
        }
        bool duplicateCheck=address=="::";
        auto flags=uint8_t((bus.ap?128:0)|(duplicateCheck?0:64)|32);
        auto msg=Bytes{136,0,0,0,flags,0,0,0}+packed(target)+Bytes{2,1}+mac;
        emit(duplicateCheck?Bytes{0x33,0x33,0,0,0,1}:src,
             network(target,duplicateCheck?"ff02::1":address,msg),IPv6);
    }

    void arp(const Bytes& f,const Bytes& src) {
        if (word(f,14)!=1 || word(f,16)!=IPv4 || word(f,18)!=0x0604) return;
        auto from=ip(f,28,false),to=ip(f,38,false);
        if (bus.ap && net.contains(from) && from!=own) claim(src,from);
        if (!bus.ap && backlog.count(from)) remember(from,src);
        if (word(f,20)!=1) return;
        if (bus.ap) {
            if (to==own || nodes.count(to) || !net.contains(to) ||
                !bus.ask("local",{{"ip",to}}).at("found").get<bool>()) return;
        } else if (to!=own) return;
        emit(src,Bytes{0,1,8,0,6,4,0,2}+mac+packed(to)+src+packed(from),ARP);
    }

    void receive() {
        static Bytes f(65536);
        sockaddr_ll sender{};
        socklen_t len=sizeof(sender);
        auto n=recvfrom(fd.get(),f.data(),f.size(),0,reinterpret_cast<sockaddr*>(&sender),&len);
        if (n<34 || sender.sll_pkttype==PACKET_OUTGOING) return;
        auto source=slice(f,6,6);
        if (source==mac) return;
        auto kind=word(f,12);
        if (kind==ARP && forwarding && n>=42) return arp(f,source);
        bool six=kind==IPv6;
        if ((!six && kind!=IPv4) || (six && n<55) || f[14]>>4!=(six?6:4)) return;
        size_t header=six?40:(f[14]&15)*4;
        size_t size=six?40+word(f,18):word(f,16);
        if (header<20 || size<header || size+14>size_t(n)) return;
        auto proto=f[six?20:23];
        auto from=ip(f,six?22:26,six),to=ip(f,six?38:30,six);
        if (six && proto==58 && f[54]>=133 && f[54]<=136)
            return neighbor(f,source,from,size+14);
        if (!forwarding) return;
        if (bus.ap && proto==17 && size>=header+8) {
            size_t offset=14+header;
            auto ports=wide(f,offset);
            if (ports==(six?0x02220223u:0x00440043u)) {
                size_t length=word(f,offset+4);
                if (length<8 || length>size-header) return;
                auto packet=slice(f,offset+8,length-8);
                if (six) return dhcp6(packet,source,from);
                return dhcp(packet,source);
            }
        }
        auto& local=six?own6:own;
        if (local.empty()) return;
        bool group=multicast(packed(to)) || (!six && (to=="255.255.255.255" || to==ip(net.last,0,false)));
        if (group && bus.ap) {
            if (!(f[0]&1) || proto!=17) return;
        } else if (group || !std::equal(mac.begin(),mac.end(),f.begin())) return;
        if (bus.ap) {
            if (!(six?*prefix:net).contains(from) || to==local || from==local) return;
            if (!nodes.count(from) || nodes.at(from)!=source) claim(source,from,six,3600,from);
            string token=macText(source,false)+(six?"6":"4");
            if (six && (!clients.count(token) || clients.at(token)!=from)) token+=from;
            if (clients.count(token)) expires[token]=Clock::now()+3600s;
        } else if (to!=local) return;
        bus.send(f.data()+14,size);
    }

    void transmit(const Bytes& data) {
        if (!forwarding || data.size()<20) return;
        bool six=data[0]>>4==6;
        if (six && (!prefix || own6.empty() || data.size()<40)) return;
        auto address=ip(data,six?24:16,six);
        auto target=packed(address);
        if (bus.ap && multicast(target)) {
            Bytes dest=six?Bytes{0x33,0x33}+slice(target,12,4):
                Bytes{1,0,0x5e,uint8_t(target[1]&127),target[2],target[3]};
            return emit(dest,data,six?IPv6:IPv4);
        }
        if (bus.ap && !six && (target==net.last || address=="255.255.255.255"))
            return emit(broadcast,data,IPv4);
        if (!bus.ap && (!(six?*prefix:net).contains(address) || (six && !onLink)))
            address=six?default6:bus.cfg.value("gateway","");
        if (address.empty()) return;
        if (nodes.count(address)) return emit(nodes.at(address),data,six?IPv6:IPv4);
        if (bus.ap || (!backlog.count(address) && backlog.size()>=256)) return;
        auto& pending=backlog[address];
        if (pending.size()<16) pending.push_back(data);
        if (six) {
            auto suffix=slice(packed(address),13,3);
            auto group=packed("ff02::1:ff00:0");
            std::copy(suffix.begin(),suffix.end(),group.begin()+13);
            auto msg=Bytes{135,0,0,0,0,0,0,0}+packed(address)+Bytes{1,1}+mac;
            emit(Bytes{0x33,0x33,0xff}+suffix,network(own6,ip(group,0,true),msg),IPv6);
        } else emit(broadcast,Bytes{0,1,8,0,6,4,0,1}+mac+packed(own)+Bytes(6)+packed(address),ARP);
    }
};
}

void route(Channel& bus) {
    Link link(bus);
    link.open();
    auto nextAd=Clock::now(), nextStatus=nextAd, nextReport=nextAd, nextGateway=nextAd;
    // Join before destroying link. Only the packet loop writes the IPC stream.
    std::future<Json> status;
    std::future<std::vector<Json>> report;
    while (!stopped) {
        if (!bus.ap) {
            link.forwardingState(bus.forward);
            if (Clock::now()>=link.refreshAt) link.refresh();
        } else {
            link.ap.drain();
            link.ap.actions();
            if (Clock::now()>=nextGateway) {
                link.gateway->process();
                nextGateway=Clock::now()+5ms;
            }
            // 每个网卡进程有自己的两条采集任务，按启动时刻计时，同类查询不重入。
            if (status.valid() && status.wait_for(0s)==std::future_status::ready) {
                Json sample;
                try {sample=status.get();}
                catch (const std::exception&) {sample={{"op","radioFailed"}};}
                bus.event(sample);
            }
            if (!status.valid() && Clock::now()>=nextStatus) {
                nextStatus=std::max(nextStatus+500ms,Clock::now()+1ms);
                try {
                    status=std::async(std::launch::async,&Hotspot::status,&link.ap,macText(link.mac));
                } catch (const std::system_error&) {bus.event({{"op","radioFailed"}});}
            }
            if (report.valid() && report.wait_for(0s)==std::future_status::ready) {
                std::vector<Json> batches;
                try {batches=report.get();}
                catch (const std::exception&) {bus.event({{"op","stationsFailed"}});}
                for (const auto& batch:batches) bus.event(batch);
            }
            if (!report.valid() && Clock::now()>=nextReport) {
                nextReport=std::max(nextReport+1s,Clock::now()+1ms);
                try {
                    report=std::async(std::launch::async,&Hotspot::report,&link.ap,link.clients,link.names);
                } catch (const std::system_error&) {bus.event({{"op","stationsFailed"}});}
            }
        }
        if (Clock::now()>=nextAd) {
            link.advertise();
            nextAd=Clock::now()+(bus.ap?30s:5s);
            for (auto i=link.expires.begin();i!=link.expires.end();) {
                auto expired=i++;
                if (expired->second<=Clock::now()) {
                    auto key=expired->first;
                    link.leave(key);
                }
            }
        }
        pollfd input[]={{bus.tx.get(),POLLIN,0},{link.fd.get(),POLLIN,0},{link.ap.log.get(),POLLIN,0}};
        int n=poll(input,3,bus.frames.empty()?40:0);
        if (n<0 && errno==EINTR) continue;
        checked(n,"poll");
        if (input[0].revents) bus.readEvents();
        if (input[1].revents&(POLLERR|POLLHUP|POLLNVAL)) throw std::runtime_error("网卡已断开");
        if (input[1].revents&POLLIN) {
            try {link.receive();}
            catch (const std::invalid_argument&) {}
            catch (const std::out_of_range&) {}
        }
        for (int i=0;i<32 && !bus.frames.empty();++i) {
            link.transmit(bus.frames.front());
            bus.frames.pop_front();
        }
    }
}
}
