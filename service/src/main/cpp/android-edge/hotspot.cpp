#include "radio.h"
#include <net/if.h>
#include <sstream>
#include <sys/file.h>
#include <sys/prctl.h>
#include <sys/un.h>
#include <sys/wait.h>

namespace radio {
namespace {
using Set = std::set<string>;
bool macValid(const string& s) {
    if (s.size()!=17) return false;
    for (size_t i=0; i<s.size(); ++i)
        if (i%3==2 ? s[i]!=':' : !isxdigit(static_cast<unsigned char>(s[i]))) return false;
    return true;
}

Set members(const Json& policy, const string& key) {
    if (policy.value("whitelist", false) != (key=="allowed")) return {};
    auto list = policy.value(key, Set{});
    for (auto& mac : list) require(macValid(mac), "MAC地址无效");
    return list;
}

string configuration(const Channel& bus) {
    const auto& c = bus.cfg;
    auto band = c.at("band").get<string>();
    auto ch = c.at("channel").get<int>();
    require((band=="g" && ch>=1 && ch<=13) ||
            (band=="a" && (((ch>=36 && ch<=64) || (ch>=100 && ch<=144)) && ch%4==0)) ||
            (band=="a" && ch>=149 && ch<=177 && (ch-149)%4==0), "信道与频段不匹配");
    auto ssid = c.at("ssid").get<string>();
    auto auth = c.at("auth").get<string>();
    std::ostringstream text;
    text<<"interface="<<bus.iface<<"\ndriver=nl80211\nhw_mode="<<band<<"\nchannel="<<ch
        <<"\nssid2="<<hex(reinterpret_cast<const uint8_t*>(ssid.data()), ssid.size())<<"\nauth_algs=1\n";
    if (auth=="OPEN") return text.str()+"wpa=0\n";
    static const Set types{"WPA","WPA2","WPA3","WPA_WPA2","WPA2_WPA3","WPA_WPA2_WPA3"};
    require(types.count(auth), "认证方式无效");
    auto password = c.at("password").get<string>();
    require(password.size()>=8 && password.size()<=63 &&
        std::all_of(password.begin(), password.end(), [](unsigned char b){return b>=32 && b<=126;}),
        "热点口令无效");
    bool v1 = auth=="WPA" || auth.find("WPA_")==0;
    bool v2 = auth.find("WPA2")!=string::npos;
    bool v3 = auth.find("WPA3")!=string::npos;
    text<<"wpa="<<(int(v1)+2*int(v2||v3))<<"\nwpa_passphrase="<<password<<"\n";
    if (v1) text<<"wpa_pairwise=CCMP TKIP\n";
    if (v2||v3) text<<"rsn_pairwise=CCMP\n";
    if (v3) text<<"ieee80211w="<<(v2?1:2)<<"\nsae_require_mfp=1\nsae_pwe=2\n";
    text<<"wpa_key_mgmt="<<(v1||v2?"WPA-PSK":"")<<(v3?(v2?" SAE":"SAE"):"")<<"\n";
    if (c.value("wps",false)) {
        require(v2, "WPS需要WPA2");
        text<<"eap_server=1\nwps_state=2\ndevice_name=Router\nmanufacturer=WiFiToolbox\n"
              "model_name=Router\nmodel_number=1\nserial_number=1\ndevice_type=6-0050F204-1\n"
              "config_methods=label push_button\n";
        auto pin = c.value("pin","");
        if (!pin.empty()) {
            require(pin.size()==8 && pin.find_first_not_of("0123456789")==string::npos,"WPS PIN无效");
            text<<"ap_pin="<<pin<<"\n";
        }
        if (c.value("wpsLockDisabled",false)) text<<"wps_lock_disabled=1\n";
        if (c.value("wpsRandomDefect",false)) text<<"wps_random_defect=1\n";
    }
    return text.str();
}

void save(Cleanup& cleanup, const string& path, const string& data) {
    Fd f(checked(open(path.c_str(),O_CREAT|O_EXCL|O_WRONLY|O_CLOEXEC,0600),path));
    cleanup.tasks.emplace_back([path]{unlink(path.c_str());});
    size_t off=0;
    while (off<data.size()) {
        int n=checked(write(f.get(),data.data()+off,data.size()-off),path);
        require(n>0,"写入热点配置失败");
        off+=n;
    }
}

std::map<string,string> fields(const string& reply) {
    std::istringstream input(reply);
    std::map<string,string> result;
    for (string s; std::getline(input,s);) {
        auto k=s.find('=');
        if (k!=string::npos) result[s.substr(0,k)]=s.substr(k+1);
    }
    return result;
}
}

string Hotspot::command(const string& request, int timeoutMs) {
    Fd fd(checked(socket(AF_UNIX,SOCK_DGRAM|SOCK_CLOEXEC|SOCK_NONBLOCK,0),"hostapd socket"));
    sockaddr_un addr{};
    addr.sun_family=AF_UNIX;
    // Linux assigns a unique abstract return address.
    checked(bind(fd.get(),reinterpret_cast<sockaddr*>(&addr),sizeof(sa_family_t)),"hostapd bind");
    auto dest=bus.dir+"/ctrl/"+bus.iface;
    require(dest.size()<sizeof(addr.sun_path),"热点控制路径过长");
    memcpy(addr.sun_path,dest.c_str(),dest.size()+1);
    checked(connect(fd.get(),reinterpret_cast<sockaddr*>(&addr),sizeof(addr)),"hostapd connect");
    checked(send(fd.get(),request.data(),request.size(),MSG_NOSIGNAL),"hostapd send");
    pollfd p{fd.get(),POLLIN,0};
    require(poll(&p,1,timeoutMs)>0,"热点控制超时");
    char response[16384];
    string text(response,checked(recv(fd.get(),response,sizeof(response),0),"hostapd recv"));
    while (!text.empty() && (text.back()=='\r'||text.back()=='\n')) text.pop_back();
    return text;
}

void Hotspot::drain() {
    char buf[4096];
    while (true) {
        auto n=read(log.get(),buf,sizeof(buf));
        if (n<=0) break;
        partial.append(buf,n);
        for (size_t at; (at=partial.find('\n'))!=string::npos;) {
            string line=partial.substr(0,at);
            partial.erase(0,at+1);
            string lower=line;
            for (char& c:lower) c=tolower(static_cast<unsigned char>(c));
            if (bus.policy.value("whitelist",false)) {
                if (lower.find("not allowed")!=string::npos || lower.find("not in accept")!=string::npos ||
                    lower.find("denied")!=string::npos) {
                    for (size_t i=0;i+17<=lower.size();++i) {
                        if (!macValid(lower.substr(i,17))) continue;
                        bus.event({{"op","rejected"},{"mac",lower.substr(i,17)}});
                        break;
                    }
                }
                bool keep=false;
                for (auto marker:{"ap-enabled","ap-disabled","error","failed","unknown configuration","invalid"})
                    keep |= lower.find(marker)!=string::npos;
                if (!keep) continue;
            }
            if (messages.size()>=16) messages.pop_front();
            messages.push_back(line);
            fprintf(stderr,"%s\n",line.c_str());
        }
        if (partial.size()>65536) partial.clear();
    }
    if (pid>0 && waitpid(pid,nullptr,WNOHANG)==pid) {
        pid=-1;
        string error="hostapd启动失败或已退出";
        for (auto& m:messages) error+="\n"+m;
        throw std::runtime_error(error);
    }
}

Hotspot::~Hotspot() {
    if (pid<=0) return;
    kill(pid,SIGTERM);
    for (int i=0;i<40;++i) {
        if (waitpid(pid,nullptr,WNOHANG)==pid) return;
        usleep(15000);
    }
    kill(pid,SIGKILL);
    while (waitpid(pid,nullptr,0)<0 && errno==EINTR) {}
}

void Hotspot::start(const string& gateway) {
    auto dev=bus.iface;
    string lease="/tmp/wlantool-if-"+std::to_string(if_nametoindex(dev.c_str()))+".lock";
    lock=Fd(checked(open(lease.c_str(),O_CREAT|O_WRONLY|O_NOFOLLOW|O_CLOEXEC,0600),lease));
    checked(flock(lock.get(),LOCK_EX|LOCK_NB),"网卡正在使用");
    require(run({"iw","dev",dev,"info"}).find("type managed")!=string::npos &&
            run({"iw","dev",dev,"link"}).find("Not connected")!=string::npos,
            "热点需要空闲的managed网卡");
    string conf=configuration(bus)+"ctrl_interface="+bus.dir+"/ctrl\n";
    bool whitelist=bus.policy.value("whitelist",false);
    for (auto key:{"deny","accept"}) {
        auto path=bus.dir+"/"+key;
        string rows;
        for (auto& mac:members(bus.policy,key==string("deny")?"blocked":"allowed")) rows+=mac+"\n";
        save(cleanup,path,rows);
        conf+=string(key)+"_mac_file="+path+"\n";
    }
    auto config=bus.dir+"/hostapd.conf";
    save(cleanup,config,conf+"macaddr_acl="+(whitelist?"1\n":"0\n"));
    auto link=run({"ip","link","show","dev",dev});
    auto flags=link.substr(link.find('<')+1);
    if ((","+flags.substr(0,flags.find('>'))+",").find(",UP,")!=string::npos)
        cleanup.tasks.emplace_back([dev]{run({"ip","link","set",dev,"up"});});
    cleanup.tasks.emplace_back([dev]{run({"iw","dev",dev,"set","type","managed"});});
    auto down=[dev]{run({"ip","link","set",dev,"down"});};
    cleanup.tasks.emplace_back(down);
    auto mac=bus.cfg.value("mac","");
    if (!mac.empty()) {
        require(macValid(mac),"MAC地址无效");
        Fd address(checked(open(("/sys/class/net/"+dev+"/address").c_str(),O_RDONLY|O_CLOEXEC),"网卡地址"));
        char bytes[17];
        string old(bytes,checked(read(address.get(),bytes,sizeof(bytes)),"读取网卡地址"));
        require(macValid(old),"无法读取网卡地址");
        down();
        run({"ip","link","set",dev,"address",mac});
        cleanup.tasks.emplace_back([dev,old]{run({"ip","link","set",dev,"address",old});});
        cleanup.tasks.emplace_back(down);
    }
    int pipes[2];
    checked(pipe2(pipes,O_CLOEXEC),"hostapd pipe");
    log=Fd(pipes[0]);
    Fd writer(pipes[1]);
    checked(fcntl(log.get(),F_SETFL,O_NONBLOCK),"hostapd log");
    pid=checked(fork(),"hostapd");
    if (pid==0) {
        prctl(PR_SET_PDEATHSIG,SIGTERM);
        dup2(writer.get(),STDOUT_FILENO);
        dup2(writer.get(),STDERR_FILENO);
        if (whitelist) execlp("hostapd","hostapd","-d",config.c_str(),nullptr);
        else execlp("hostapd","hostapd",config.c_str(),nullptr);
        _exit(127);
    }
    writer=Fd();
    const auto now=Clock::now();
    auto deadline=now+15s;
    string state="未就绪";
    auto nextStatus=now;
    while (!stopped) {
        drain();
        try {
            auto values=fields(command("STATUS"));
            if (values.count("state")) {
                state=values["state"];
                if (Clock::now()>=nextStatus && state!="ENABLED") {
                    bus.event({{"op","radio"},{"state",state},{"mac",values["bssid[0]"]},
                               {"channel",values["channel"]},{"freq",values["freq"]}});
                    nextStatus=Clock::now()+500ms;
                }
            }
        } catch (const std::runtime_error&) {}
        if (state=="ENABLED") break;
        if (state=="DFS") deadline=now+660s;
        require(Clock::now()<deadline,"hostapd启动超时 "+state);
        usleep(100000);
    }
    require(!stopped,"热点已停止");
    string cidr=bus.cfg.at("v4").get<string>();
    string address=gateway+cidr.substr(cidr.find('/'));
    auto addresses=run({"ip","-4","addr","show","dev",dev});
    if (addresses.find("inet "+address+" ")==string::npos) {
        run({"ip","addr","add",address,"dev",dev});
        cleanup.tasks.emplace_back([address,dev]{run({"ip","addr","del",address,"dev",dev});});
    }
}

void Hotspot::actions() {
    while (!bus.actions.empty()) {
        auto event=std::move(bus.actions.front());
        bus.actions.pop_front();
        if (event["op"]=="pbc") {
            bool ok=false;
            try { ok=bus.cfg.value("wps",false) && command("WPS_PBC")=="OK"; }
            catch (const std::exception&) {}
            bus.event({{"op","pbcResult"},{"token",event.at("token")},{"ok",ok}});
        } else if (event["op"]=="access") {
            auto next=event.at("access");
            for (string key:{"blocked","allowed"}) {
                auto before=members(bus.policy,key), after=members(next,key);
                string cmd=key=="blocked"?"DENY_ACL ":"ACCEPT_ACL ";
                for (auto& addr:after) if (!before.count(addr))
                    require(command(cmd+"ADD_MAC "+addr)=="OK","更新访问控制失败");
                for (auto& addr:before) if (!after.count(addr))
                    require(command(cmd+"DEL_MAC "+addr)=="OK","更新访问控制失败");
            }
            bus.policy=std::move(next);
        }
    }
}

Json Hotspot::status(const string& mac) {
    auto values=fields(command("STATUS",350));
    require(!values["state"].empty(),"热点状态不可用");
    Json data={{"op","radio"},{"state",values["state"]},{"mac",values.count("bssid[0]")?values["bssid[0]"]:mac},
               {"channel",values["channel"]},{"freq",values["freq"]}};
    if (bus.cfg.value("wps",false)) {
        try {
            auto s=command("WPS_GET_STATUS",100);
            auto at=s.find("PBC Status: ");
            if (at!=string::npos) data["pbc"]=s.substr(at+12,s.find('\n',at)-at-12);
        } catch (const std::runtime_error&) {
            // WPS查询失败时仍发布本轮基本状态。
        }
    }
    return data;
}

std::vector<Json> Hotspot::report(const std::map<string,string>& leases,
                                  const std::map<string,string>& names) {
    std::vector<Json> batches;
    std::map<string,Json> rows;
    Set seen;
    auto response=command("STA-FIRST",400);
    while (!response.empty()) {
        // hostapd以空报文结束枚举。FAIL表示当前游标失效，不能将半份列表当成完整快照。
        require(!stopped && response.find("FAIL")!=0,"设备列表读取中断");
        string id=response.substr(0,response.find('\n'));
        for (char& c:id) c=tolower(static_cast<unsigned char>(c));
        require(macValid(id) && seen.insert(id).second,"关联表已变化");
        auto info=fields(response);
        if (info["flags"].find("[AUTHORIZED]")!=string::npos)
            rows[id]={{"online",true},{"seconds",info["connected_time"]},{"signal",info["signal"]},{"ips",Json::array()}};
        response=command("STA-NEXT "+id,400);
    }
    for (auto& [key,address]:leases) {
        string id=key.substr(0,12);
        for (int i=10;i>0;i-=2) id.insert(i,":");
        if (!rows.count(id)) rows[id]={{"online",false},{"ips",Json::array()}};
        rows[id]["ips"].push_back(address);
    }
    Json data={{"op","stations"},{"first",true},{"clients",Json::array()}};
    for (auto& [id,row]:rows) {
        if (data["clients"].size()==24) {
            data["last"]=false;
            batches.push_back(data);
            data["first"]=false;
            data["clients"]=Json::array();
        }
        row["mac"]=id;
        row["name"]=names.count(id)?names.at(id):"";
        data["clients"].push_back(row);
    }
    data["last"]=true;
    batches.push_back(std::move(data));
    return batches;
}
}
