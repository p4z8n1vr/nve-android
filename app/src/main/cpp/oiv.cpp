#include "oiv.hpp"
#include <algorithm>
#include <array>
#include <cerrno>
#include <cstring>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>
#include <zlib.h>

namespace nve::oiv {
using S=std::string;
using V=std::string_view;
constexpr U cap=32ULL<<20, maxEntry=0x7fffffULL*512;
static void check(bool ok,const char* why) { if(!ok) throw std::runtime_error(why); }
static U number(V b,U p,int n) {
    check(p<=b.size() && U(n)<=b.size()-p,"Truncated ZIP field");
    U value=0;
    for(int j=0;j<n;++j) value|=U(static_cast<unsigned char>(b[p+j]))<<(8*j);
    return value;
}
struct File {
    int fd;
    struct stat st{};
    U length;
    explicit File(int f):fd(f) {
        check(fstat(fd,&st)==0 && st.st_size>=0 && S_ISREG(st.st_mode),"Invalid OIV descriptor");
        length=st.st_size;
    }
    void read(U pos,char* p,U n) const {
        check(pos<=length && n<=length-pos,"OIV range outside file");
        while(n) {
            auto got=pread(fd,p,n,pos);
            if(got<0 && errno==EINTR) continue;
            check(got>0,"OIV read failed");
            pos+=got; p+=got; n-=got;
        }
    }
    S get(U pos,U n) const {
        check(n<=cap,"ZIP metadata too large");
        S s(n,'\0'); read(pos,s.data(),n); return s;
    }
};
static S lower(V a) {
    S s(a);
    for(auto& c:s) if(c>='A' && c<='Z') c+=32;
    return s;
}
static S path(V raw,bool target) {
    S result;
    check(!raw.empty() && (target || (raw.front()!='/' && raw.front()!='\\')),"Absolute or empty OIV path");
    while(!raw.empty()) {
        auto k=raw.find_first_of("/\\");
        V p=raw.substr(0,k);
        if(!p.empty()) {
            check(p!="." && p!=".." && p.find(':')==V::npos,"Unsafe OIV path");
            for(unsigned char c:p) check(c>=32 && c!=127,"Control byte in path");
            if(!result.empty()) result+='/';
            if(target && lower(p)=="x64") result+="android";
            else if(target && lower(p)=="x64e.rpf") result+="androide.rpf";
            else result+=p;
        }
        if(k==V::npos) break;
        raw.remove_prefix(k+1);
    }
    check(!result.empty(),"Empty OIV path");
    return result;
}
static void emit(S& out,V text) {
    check(out.size()+text.size()+1<=cap,"OIV metadata limit");
    out+=text;out+='\0';
}
S index(int fd) {
    File file(fd);
    auto tail=file.get(file.length-std::min<U>(65557,file.length),std::min<U>(65557,file.length));
    check(tail.size()>=22,"Missing ZIP directory");
    U e=tail.size()-22;
    while(number(tail,e,4)!=0x06054b50 || e+22+number(tail,e+20,2)!=tail.size()) {
        check(e>0,"Missing ZIP end record");--e;
    }
    check(!number(tail,e+4,4) && number(tail,e+8,2)==number(tail,e+10,2),"Split ZIP unsupported");
    U count=number(tail,e+10,2), size=number(tail,e+12,4), pos=number(tail,e+16,4);
    U end=file.length-tail.size()+e;
    if(count==65535 || pos==0xffffffff || size==0xffffffff) {
        check(end>=20,"Missing ZIP64 locator");
        auto loc=file.get(end-20,20);
        check(number(loc,0,4)==0x07064b50 && !number(loc,4,4) && number(loc,16,4)==1,"Invalid ZIP64 locator");
        U start=number(loc,8,8);
        check(start<=end-20 && end-20-start>=56,"ZIP64 record range");
        auto z=file.get(start,56);
        check(number(z,0,4)==0x06064b50 && number(z,4,8)==end-20-start-12 &&
            !number(z,16,8) && number(z,24,8)==number(z,32,8),"Invalid ZIP64 record");
        count=number(z,32,8); size=number(z,40,8); pos=number(z,48,8);end=start;
    }
    check(pos<=end && size<=end-pos && count<=size/46 && count<=250000,"Invalid ZIP directory bounds");
    const auto bytes=file.get(pos,size);
    V cd(bytes);
    S result;
    for(U i=0;i<count;++i) {
        check(cd.size()>=46 && number(cd,0,4)==0x02014b50 && !number(cd,34,2),"Bad ZIP entry");
        U flags=number(cd,8,2), method=number(cd,10,2), crc=number(cd,16,4);
        U packed=number(cd,20,4), expanded=number(cd,24,4), local=number(cd,42,4);
        U n=number(cd,28,2), x=number(cd,30,2), len=46+n+x+number(cd,32,2);
        check(n && len<=cd.size(),"Invalid ZIP entry length");
        auto name=cd.substr(46,n), extra=cd.substr(46+n,x);
        cd.remove_prefix(len);
        const auto normalized=path(name,false);
        const auto key=lower(normalized);
        if(name.ends_with('/') || name.ends_with('\\')) continue;
        if(key!="assembly.xml" && !key.starts_with("content/mod/")) continue;
        if(key=="assembly.xml") check(lower(name)==key,"Expected root assembly.xml");
        if(packed==0xffffffff || expanded==0xffffffff || local==0xffffffff) {
            bool found=false;
            while(!extra.empty()) {
                U id=number(extra,0,2), l=number(extra,2,2);
                check(l+4<=extra.size(),"Truncated ZIP64 extra");
                if(id==1) {
                    auto data=extra.substr(4,l); U j=0;
                    for(U* field:{&expanded,&packed,&local})
                        if(*field==0xffffffff){*field=number(data,j,8);j+=8;}
                    found=true; break;
                }
                extra.remove_prefix(4+l);
            }
            check(found,"Missing ZIP64 entry sizes");
        }
        check(!(flags&0x41) && (method==0 || method==8),"Unsupported ZIP compression/encryption");
        check(expanded<=maxEntry && (method!=0 || packed==expanded),"OIV entry size invalid");
        check(local<=pos && pos-local>=30,"Invalid local header offset");
        auto h=file.get(local,30);
        check(number(h,0,4)==0x04034b50 && number(h,6,2)==flags && number(h,8,2)==method &&
              number(h,26,2)==n && file.get(local+30,n)==name,"ZIP local header mismatch");
        U offset=local+30+n+number(h,28,2);
        check(offset<=pos && packed<=pos-offset,"Invalid compressed payload range");
        emit(result,normalized);
        for(U v:{offset,packed,expanded,crc,method}) emit(result,std::to_string(v));
    }
    check(cd.empty(),"Unexpected ZIP directory trailer");
    return result;
}

S extract(int fd,int output,U offset,U packed,U expanded,U crc,U method) {
    File src(fd);
    check(offset<=src.length && packed<=src.length-offset && expanded<=maxEntry &&
        ((method==0 && packed==expanded) || method==8),"Invalid OIV extraction range");
    S result;
    if(output<0) {
        check(expanded<=2*1024*1024,"Assembly XML exceeds 2 MiB");
        result.reserve(expanded);
    } else {
        File dst(output);
        check(dst.length==0 && (dst.st.st_dev!=src.st.st_dev || dst.st.st_ino!=src.st.st_ino),"Unsafe OIV destination");
    }
    std::vector<unsigned char> in(128*1024),out(in.size());
    U used=0,written=0;
    uLong checksum=crc32(0,Z_NULL,0);
    auto sink=[&](unsigned char* data,U n) {
        check(n<=expanded-written,"OIV output exceeds declared size");
        checksum=crc32(checksum,data,n);
        if(output<0) result.append(reinterpret_cast<char*>(data),n);
        else for(U i=0;i<n;) {
            auto w=pwrite(output,data+i,n-i,written+i);
            if(w<0 && errno==EINTR) continue;
            check(w>0,"OIV output write failed"); i+=w;
        }
        written+=n;
    };
    auto load=[&] {
        U n=std::min<U>(in.size(),packed-used);
        src.read(offset+used,reinterpret_cast<char*>(in.data()),n);
        used+=n; return static_cast<uInt>(n);
    };
    if(method==0) {
        while(used<packed) sink(in.data(),load());
    } else {
        z_stream z{};
        check(inflateInit2(&z,-MAX_WBITS)==Z_OK,"Cannot initialize ZIP inflater");
        struct End { z_stream* p; ~End(){inflateEnd(p);} } guard{&z};
        for(;;) {
            if(!z.avail_in && used<packed){ z.avail_in=load(); z.next_in=in.data(); }
            z.avail_out=out.size(); z.next_out=out.data();
            auto before=z.avail_in;
            int status=inflate(&z,Z_NO_FLUSH);
            check(status==Z_OK || status==Z_STREAM_END,"Invalid OIV DEFLATE stream");
            sink(out.data(),out.size()-z.avail_out);
            if(status==Z_STREAM_END) break;
            check(before!=z.avail_in || z.avail_out<out.size(),"Stalled OIV inflater");
        }
        check(used==packed && !z.avail_in,"OIV trailing compressed data");
    }
    check(written==expanded && crc==checksum,"OIV size or CRC mismatch");
    return result;
}

// NUL-separated, length-bounded DOM events. Only Android's XML parser handles XML syntax.
S map(V tokens) {
    check(tokens.size()<=cap,"Assembly token limit");
    auto take=[&]() {
        auto n=tokens.find('\0');
        check(n!=V::npos,"Incomplete assembly event");
        auto value=tokens.substr(0,n); tokens.remove_prefix(n+1);return value;
    };
    S output;
    int depth=0;
    bool text=false;
    while(!tokens.empty()) {
        auto tag=take();
        if(tag=="/") {
            if(text) text=false;
            else {check(depth>0,"Unexpected archive close"); --depth; emit(output,"end");}
            continue;
        }
        auto attr=take(), type=take(), source=take(), where=take(), condition=take(), line=take(), value=take();
        if(text) {
            check(tag=="insert" && where=="Before" && condition=="Mask" && line=="*</Paths>*","Unsupported DLC insert");
            constexpr V prefix="<Item>dlcpacks:/",suffix="/</Item>";
            check(value.starts_with(prefix) && value.ends_with(suffix) && value.size()>prefix.size()+suffix.size(),"Invalid DLC registration");
            auto pack=value.substr(prefix.size(),value.size()-prefix.size()-suffix.size());
            check(pack.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_")==V::npos,"Invalid DLC name");
            emit(output,"register");emit(output,pack);
        } else if(tag=="archive") {
            check(depth<17 && type=="RPF7","Unsupported archive type or depth");
            auto target=path(attr,true);
            check(depth || lower(target).ends_with(".rpf"),"Invalid archive path");
            ++depth;emit(output,"archive");emit(output,target);
        } else if(tag=="text" && depth) {
            check(lower(path(attr,true))=="common/data/dlclist.xml","Unsupported text directive");
            text=true;
        } else if(tag=="add") {
            auto target=path(value,true);
            if(!depth) {
                constexpr V prefix="update/android/dlcpacks/",suffix="/dlc.rpf";
                S key=lower(target);
                if(!key.starts_with(prefix) || !key.ends_with(suffix) ||
                   key.size()<=prefix.size()+suffix.size() ||
                   key.find('/',prefix.size())!=key.size()-suffix.size()) {
                    emit(output,"ignore");continue;
                }
            }
            emit(output,depth?"add":"external");emit(output,target);emit(output,path(source,false));
        } else if(tag=="delete" && !depth) emit(output,"ignore");
        else throw std::runtime_error("Unsupported assembly directive");
    }
    check(depth==0 && !text,"Unclosed assembly directive");
    return output;
}
}
