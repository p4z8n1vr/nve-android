#include "compatibility.hpp"
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <map>
#include <set>
#include <stdexcept>
#include <vector>
namespace nve::compat {
using S=std::string;
using V=std::string_view;
static void check(bool ok,const char* why) {
    if(!ok) throw std::runtime_error(why);
}
static V take(V& input) {
    auto end=input.find('\0');
    check(end!=V::npos,"Incomplete XML metadata");
    V part=input.substr(0,end);
    input.remove_prefix(end+1);
    return part;
}
static void emit(S& output,V value) {
    check(output.size()+value.size()+1<=16u<<20,"XML changes too large");
    output+=value;output+='\0';
}
struct Field { V value; unsigned index; };
struct Item { V type; std::map<V,Field> fields; };
using Items=std::map<V,Item>;
// Android sends only direct children; all fields, including ineligible
// ones, occupy a slot so that duplicate tags never become eligible.
static Items read(V data) {
    Items result;
    unsigned index=0;
    while(!data.empty()) {
        V name=take(data);
        check(!name.empty() && !result.contains(name),"Empty or duplicate XML item name");
        auto& item=result[name];
        item.type=take(data);
        while(true) {
            V tag=take(data);
            if(tag.empty()) break;
            V value=take(data);
            check(index<150000,"XML field limit");
            auto [at,inserted]=item.fields.emplace(tag,Field{value,index++});
            if(!inserted) at->second.value={};
        }
    }
    return result;
}
static bool numeric(V value,double& number) {
    if(value.empty() || value.size()>128 || value.find_first_not_of("0123456789.eE+-")!=V::npos) return false;
    S s(value);
    char* end=nullptr;
    number=std::strtod(s.c_str(),&end);
    return end==s.data()+s.size() && std::isfinite(number);
}
static bool color(V v) {
    return v.size()==10 && (v.starts_with("0x") || v.starts_with("0X")) &&
        v.substr(2).find_first_not_of("0123456789abcdefABCDEF")==V::npos;
}
static S merge(bool lights,V native,V donor) {
    static const std::set<V> allowed={
        "MainLightIntensity", "MainLightColor", "MainLightRange", "MainLightFalloffExponent",
            "MainLightInnerAngle", "MainLightOuterAngle", "MainLightCoronaIntensity", "MainLightVolumeIntensity",
            "MainLightVolumeSize", "MainLightVolumeExponent", "MainLightVolumeOuterColor", "MainLightShadowFadeDistance",
            "MainLightSpecularFadeDistance", "SecondaryLightIntensity", "SecondaryLightColor", "SecondaryLightRange",
            "SecondaryLightFalloffExponent", "SecondaryLightInnerAngle", "SecondaryLightOuterAngle",
            "SecondaryLightVolumeIntensity", "SecondaryLightVolumeSize", "SecondaryLightVolumeExponent",
            "SecondaryLightVolumeOuterColor", "SecondaryLightFadeDistance"
    };
    auto target=read(native),source=read(donor);
    S edits;
    unsigned extra=source.size(),changes=0;
    for(auto& [name,item]:target) {
        auto other=source.find(name);
        if(other==source.end()) continue;
        --extra;
        if(lights) {
            if(item.type!="CWeaponComponentFlashLightInfo") continue;
            check(item.type==other->second.type,"Light component type mismatch");
        }
        for(auto& [tag,field]:item.fields) {
            if(field.value.empty() || (lights && !allowed.contains(tag))) continue;
            auto from=other->second.fields.find(tag);
            if(from==other->second.fields.end()) continue;
            V before=field.value,after=from->second.value;
            if(after.empty() || before==after) continue;
            if(lights && tag.ends_with("Color")) {
                if(!color(before) || !color(after)) continue;
            } else {
                double a,b;
                if(!numeric(before,a) || !numeric(after,b) || a==b) continue;
            }
            emit(edits,std::to_string(field.index));
            emit(edits,after);
            ++changes;
        }
    }
    S stats;
    for(auto n:{unsigned(target.size()),unsigned(source.size()),extra,changes}) emit(stats,std::to_string(n));
    return stats+edits;
}
static S canonical(V value) {
    S s(value);
    for(auto& c:s) {
        if(c=='\\') c='/';
        if(c>='A' && c<='Z') c+=32;
    }
    return s;
}
static S registerDlc(V xml,V tokens) {
    std::set<S> present;
    S insertion;
    const char* newline=xml.find("\r\n")==V::npos?"\n":"\r\n";
    bool adding=false;
    while(!tokens.empty()) {
        auto op=take(tokens),value=take(tokens);
        if(op=="existing" && !adding) {present.insert(canonical(value));continue;}
        adding=true;
        check(op=="add" && !value.empty() &&
            value.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_")==V::npos,
            "Invalid DLC registration");
        S path="dlcpacks:/"+S(value)+"/";
        if(present.insert(canonical(path)).second) insertion+="\t\t<Item>"+path+"</Item>"+newline;
        check(insertion.size()<2u<<20,"DLC list too large");
    }
    if(insertion.empty()) return S(xml);
    auto close=xml.find("</Paths");
    check(close!=V::npos && xml.find("</Paths",close+1)==V::npos,"Missing or ambiguous Paths close");
    auto end=xml.find_first_not_of(" \t\r\n",close+7);
    check(end!=V::npos && xml[end]=='>',"Invalid Paths close");
    auto line=xml.rfind('\n',close);
    auto at=close;
    if(line!=V::npos && xml.find_first_not_of(" \t",line+1)==close) at=line+1;
    check(xml.size()+insertion.size()<2u<<20,"Registered DLC list too large");
    return S(xml.substr(0,at))+insertion+S(xml.substr(at));
}
S process(int mode,V original,V donor) {
    check(original.size()<=16u<<20 && donor.size()<=16u<<20,"Compatibility input too large");
    if(mode==2) return registerDlc(original,donor);
    check(mode==0 || mode==1,"Invalid compatibility mode");
    return merge(mode==1,original,donor);
}
}
