#include "radio.h"
#include <net/if.h>
#include <sstream>

namespace radio {
namespace {
const string service="urn:schemas-upnp-org:service:WANIPConnection:1";
const string device="urn:schemas-upnp-org:device:";
const string spec="<specVersion><major>1</major><minor>0</minor></specVersion>";

Fd endpoint(const string& iface, const string& ip, int port, int type) {
    Fd fd(checked(socket(AF_INET,type|SOCK_NONBLOCK|SOCK_CLOEXEC,0),"gateway socket"));
    int yes=1;
    checked(setsockopt(fd.get(),SOL_SOCKET,SO_BINDTODEVICE,iface.c_str(),iface.size()+1),"gateway interface");
    checked(setsockopt(fd.get(),SOL_SOCKET,SO_REUSEADDR,&yes,sizeof(yes)),"reuseaddr");
    sockaddr_in a{};
    a.sin_family=AF_INET;
    a.sin_port=htons(port);
    require(inet_pton(AF_INET,ip.c_str(),&a.sin_addr)==1,"网关地址无效");
    checked(bind(fd.get(),reinterpret_cast<sockaddr*>(&a),sizeof(a)),"gateway bind");
    return fd;
}

string field(const string& headers, const string& key) {
    std::istringstream lines(headers);
    for (string line;std::getline(lines,line);) {
        size_t colon=line.find(':');
        if (colon==string::npos) continue;
        auto name=line.substr(0,colon);
        for (char& c:name) c=tolower(static_cast<unsigned char>(c));
        if (name!=key) continue;
        auto start=line.find_first_not_of(" \t\r",colon+1);
        if (start!=string::npos) return line.substr(start,line.find_last_not_of(" \t\r")-start+1);
    }
    return {};
}

string describe(const string& uuid) {
    auto node=[](string kind,string body,string id) {
        return "<device><deviceType>"+device+kind+":1</deviceType><friendlyName>"+kind+
            "</friendlyName><manufacturer>WiFiToolbox</manufacturer><modelName>Hotspot</modelName><UDN>"+
            id+"</UDN>"+body+"</device>";
    };
    auto identifier=[] {
        std::array<uint8_t,16> b{};
        arc4random_buf(b.data(),b.size());
        b[6]=(b[6]&15)|64;
        b[8]=(b[8]&63)|128;
        auto id=hex(b.data(),16);
        for (int i:{20,16,12,8}) id.insert(i,"-");
        return "uuid:"+id;
    };
    auto body=node("WANConnectionDevice","<serviceList><service><serviceType>"+service+
        "</serviceType><serviceId>urn:upnp-org:serviceId:WANIPConn1</serviceId><SCPDURL>/service.xml</SCPDURL>"
        "<controlURL>/control</controlURL><eventSubURL>/events</eventSubURL></service></serviceList>",identifier());
    body=node("WANDevice","<deviceList>"+body+"</deviceList>",identifier());
    return "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"+spec+
        node("InternetGatewayDevice","<deviceList>"+body+"</deviceList>",uuid)+"</root>";
}

string serviceXml() {
    string xml="<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"+spec+"<actionList>";
    for (auto name:{"GetExternalIPAddress","GetStatusInfo","GetNATRSIPStatus","GetConnectionTypeInfo",
                    "AddPortMapping","DeletePortMapping","GetSpecificPortMappingEntry","GetGenericPortMappingEntry"})
        xml+=string("<action><name>")+name+"</name></action>";
    return xml+"</actionList><serviceStateTable/></scpd>";
}
}

Gateway::Gateway(Channel& channel,const string& ip)
    :bus(channel),gateway(ip),http(endpoint(bus.iface,ip,0,SOCK_STREAM)),
     ssdp(endpoint(bus.iface,"0.0.0.0",1900,SOCK_DGRAM)),nat(endpoint(bus.iface,ip,5351,SOCK_DGRAM)) {
    checked(listen(http.get(),16),"gateway listen");
    sockaddr_in here{};
    socklen_t size=sizeof(here);
    checked(getsockname(http.get(),reinterpret_cast<sockaddr*>(&here),&size),"gateway address");
    location="http://"+ip+":"+std::to_string(ntohs(here.sin_port))+"/root.xml";
    uuid=bus.ask("gateway",{{"iface",bus.iface}}).at("uuid").get<string>();
    description=describe(uuid);
    ip_mreqn group{};
    group.imr_ifindex=if_nametoindex(bus.iface.c_str());
    group.imr_address=here.sin_addr;
    inet_pton(AF_INET,"239.255.255.250",&group.imr_multiaddr);
    checked(setsockopt(ssdp.get(),IPPROTO_IP,IP_ADD_MEMBERSHIP,&group,sizeof(group)),"SSDP");
}

void Gateway::discover() {
    char bytes[4096];
    sockaddr_in source{};
    socklen_t size=sizeof(source);
    auto* peer=reinterpret_cast<sockaddr*>(&source);
    auto n=recvfrom(ssdp.get(),bytes,sizeof(bytes),0,peer,&size);
    if (n<9 || memcmp(bytes,"M-SEARCH ",9)) return;
    auto st=field(string(bytes,n),"st");
    for (auto& target:std::array<string,4>{"upnp:rootdevice",device+"InternetGatewayDevice:1",service,uuid}) {
        if (st!="ssdp:all" && st!=target) continue;
        string response="HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=120\r\nEXT:\r\nLOCATION: "+location+
            "\r\nSERVER: Linux/1 UPnP/1.0 WiFiToolbox/1\r\nST: "+target+"\r\nUSN: "+
            (target==uuid?uuid:uuid+"::"+target)+"\r\n\r\n";
        sendto(ssdp.get(),response.data(),response.size(),0,peer,size);
    }
}

void Gateway::mapPort() {
    uint8_t b[4096];
    sockaddr_in source{};
    socklen_t size=sizeof(source);
    auto* peer=reinterpret_cast<sockaddr*>(&source);
    auto n=recvfrom(nat.get(),b,sizeof(b),0,peer,&size);
    if (n<2 || b[1]>=128) return;
    string ip=inet_ntoa(source.sin_addr);
    auto get=[&](int i){return (b[i]<<8)|b[i+1];};
    auto put=[&](int i,int v){b[i]=v>>8;b[i+1]=v;};
    auto respond=[&](int code,size_t len=8){
        b[0]=0;
        b[1]+=128;
        put(2,code);
        auto elapsed=std::chrono::duration_cast<std::chrono::seconds>(Clock::now()-start).count();
        uint32_t seconds=htonl(elapsed);
        memcpy(b+4,&seconds,4);
        sendto(nat.get(),b,len,0,peer,size);
    };
    if (b[0]) return respond(1);
    if (!b[1] && n==2) {
        auto external=bus.ask("public").at("ip").get<string>();
        if (inet_pton(AF_INET,external.c_str(),b+8)==1) respond(external=="0.0.0.0"?3:0,12);
        return;
    }
    if (b[1]!=1 && b[1]!=2) return respond(5);
    if (n!=12) return;
    int protocol=b[1]==1?17:6, inside=get(4), chosen=get(6)?get(6):inside;
    uint32_t life;
    memcpy(&life,b+8,4);
    auto rules=bus.ask("list",{{"ip",ip}}).at("rules");
    for (auto& rule:rules) {
        if (rule.at("protocol")!=protocol || (inside && rule.at("internal")!=inside)) continue;
        chosen=rule.at("external").get<int>();
        if (life) break;
        bus.ask("remove",{{"ip",ip},{"protocol",protocol},{"external",chosen}});
    }
    bool ok=!life || (inside && bus.ask("add",{{"ip",ip},{"protocol",protocol},{"external",chosen},
        {"internal",inside},{"seconds",ntohl(life)}}).at("ok").get<bool>());
    put(8,inside);
    put(10,ok&&life?chosen:0);
    if (!ok) life=0;
    memcpy(b+12,&life,4);
    respond(ok?0:4,16);
}

void Gateway::serve(Client& client) {
    int fd=client.fd.get();
    if (client.response.empty()) {
        char chunk[4096];
        auto n=recv(fd,chunk,sizeof(chunk),0);
        if (n<0 && (errno==EAGAIN || errno==EINTR)) return;
        auto& request=client.request;
        require(n>0 && request.size()+n<=32768,"HTTP");
        request.append(chunk,n);
        size_t pos=request.find("\r\n\r\n");
        if (pos==string::npos) return;
        string header=request.substr(0,pos);
        int status=200;
        string body;
        if (!request.find("GET /root.xml ")) body=description;
        else if (!request.find("GET /service.xml ")) body=serviceXml();
        else if (!request.find("POST /control ")) {
            auto length=std::stoul(field(header,"content-length"));
            require(length && length<=16384,"SOAP");
            if (request.size()<pos+4+length) return;
            auto reply=bus.ask("soap",{{"peer",client.peer},{"xml",request.substr(pos+4,length)}});
            status=reply.at("status").get<int>();
            body=reply.at("body").get<string>();
        } else status=404;
        body="<?xml version=\"1.0\"?>"+body;
        string code=status==200?"200 OK":status==404?"404 Not Found":"500 Internal Server Error";
        client.response="HTTP/1.1 "+code+"\r\nConnection: close\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: "+
            std::to_string(body.size())+"\r\n\r\n"+body;
    }
    auto& text=client.response;
    auto n=send(fd,text.data(),text.size(),MSG_NOSIGNAL);
    if (n<0 && (errno==EAGAIN || errno==EINTR)) return;
    if (n>0) text.erase(0,n);
    if (n<=0 || text.empty()) client.until=Clock::time_point::min();
}

void Gateway::process() {
    discover();
    try { mapPort(); } catch (const std::invalid_argument&) {}
    if (clients.size()<32) {
        sockaddr_in source{};
        socklen_t len=sizeof(source);
        int fd=accept4(http.get(),reinterpret_cast<sockaddr*>(&source),&len,SOCK_CLOEXEC|SOCK_NONBLOCK);
        if (fd>=0) clients.push_back({Fd(fd),inet_ntoa(source.sin_addr),{},{},Clock::now()+4s});
    }
    for (auto i=clients.begin();i!=clients.end();) {
        try { serve(*i); }
        catch (const std::exception&) { i->until=Clock::time_point::min(); }
        if (Clock::now()>=i->until) i=clients.erase(i);
        else ++i;
    }
}
}
