#include "rpf7.hpp"
#include <stdexcept>
#include <algorithm>
#include <limits>

namespace nve::rpf {
using I = std::int64_t;
using Bytes = std::span<unsigned char>;
constexpr I magic=0x52504637, dir=0x7fffff00, sentinel=0xffffff;
constexpr I maxToc=32LL<<20, limit=0x7fffffLL*512;
static void check(bool ok, const char* why) {
    if (!ok) throw std::runtime_error(why);
}
static I get(Bytes b, int p, int n=4) {
    I x=0;
    for(int i=0;i<n;++i) x |= I(b[p+i])<<(8*i);
    return x;
}
static void put(Bytes b, int p, I x, int n=4) {
    check(x>=0 && x<(I(1)<<(8*n)), "RPF field overflow");
    for(int i=0;i<n;++i) b[p+i]=static_cast<unsigned char>(x>>(8*i));
}
static I align(I x) { return (x+511)&~I(511); }
static I pages(I f) {
    check(f>=0 && f<=0xffffffffLL,"Invalid page flags");
    constexpr int shifts[]={27,26,25,24,17,11,7,5,4}, masks[]={1,1,1,1,127,63,15,3,1};
    I n=0;
    for(int i=0;i<9;++i) n+=((f>>shifts[i])&masks[i])<<i;
    return n*(512LL<<(f&15));
}
void codec(int op, Bytes b, std::span<I> v, I arg, I extra) {
    if(op==1 || op==2) {
        const bool write=op==2;
        check(b.size()<=maxToc && b.size()>=size_t(write?32:16) && b.size()%16==0,"Invalid TOC table");
        const I count=I(b.size()/16)-(write?1:0);
        check(I(v.size())==count*7+1 && arg>0 && arg<=maxToc,"Invalid TOC fields");
        const I toc=16+count*16+arg;
        check(toc<=maxToc && (write || toc<=extra),"TOC exceeds archive");
        I cursor=align(toc);
        if(write) {
            check(extra==0 || extra==0x4e45504f,"Invalid output mode");
            put(b,0,magic); put(b,4,count); put(b,8,arg); put(b,12,extra);
            b=b.subspan(16);
        }
        for(I i=0;i<count;++i) {
            auto row=b.subspan(i*16,16);
            auto f=v.subspan(i*7,7);
            if(!write) {
                f[1]=get(row,4)==dir?1:((get(row,5,3)&0x800000)?2:0);
                f[0]=get(row,0,f[1]==1?4:2);
                f[4]=get(row,8); f[5]=get(row,12);
            }
            check(f[0]>=0 && f[0]<arg,"Name offset out of range");
            check(f[1]>=0 && f[1]<=2 && (i!=0 || f[1]==1),"Invalid RPF entry kind or root");
            if(write) {
                put(row,0,f[0],f[1]==1?4:2);
                put(row,8,f[4]); put(row,12,f[5]);
            }
            if(f[1]==1) {
                check(f[4]>=0 && f[4]<=count && f[5]>=0 && f[5]<=count-f[4],"Directory range");
                if(write) put(row,4,dir);
                continue;
            }
            if(write) {
                check(cursor<limit && f[6]>=0 && f[6]<=limit-cursor,"RPF7 offset limit");
                check(f[3]==(f[1]==2?std::min(f[6],sentinel):(f[3]?f[6]:0)) &&
                      (f[1]==2 || f[3] || f[4]==f[6]),"Invalid stored length");
                f[2]=cursor;
                put(row,2,f[3],3);
                put(row,5,(cursor/512)|(f[1]==2?0x800000:0),3);
                check(get(row,4)!=dir,"RPF directory marker collision");
                cursor=align(cursor+f[6]);
            } else {
                f[2]=(get(row,5,3)&0x7fffff)*512;
                f[3]=get(row,2,3);
                f[6]=(f[1]==2 || f[3])?f[3]:f[4];
                check(f[2]<=extra && f[6]<=extra-f[2] && (!f[6] || f[2]>=cursor),"Entry out of bounds");
            }
        }
        v.back()=cursor;
        return;
    }
    check(v.size()==3 && b.size()==16,"Invalid header arguments");
    switch(op) {
    case 0:
        check(get(b,0)==magic,"Not RPF7");
        v[0]=get(b,4); v[1]=get(b,8); v[2]=get(b,12);
        check(v[0]>0 && v[1]>0 && 16+16*v[0]+v[1]<=std::min(arg,maxToc),"Invalid RPF TOC");
        break;
    case 3: v[0]=pages(arg); break;
    case 4: v[0]=I(b[7])|(I(b[14])<<8)|(I(b[5])<<16)|(I(b[2])<<24); break;
    case 5:
        check(arg>=17 && arg<=0xffffffffLL,"Invalid RSC7 length");
        if(arg>=sentinel) { b[7]=arg; b[14]=arg>>8; b[5]=arg>>16; b[2]=arg>>24; }
        break;
    case 6:
        v[0]=get(b,8); v[1]=get(b,12);
        check(get(b,0)==0x37435352 && get(b,4)==(((v[0]>>28)<<4)|(v[1]>>28)),"RSC7 version/flags mismatch");
        v[2]=pages(v[0])+pages(v[1]);
        check(pages(v[0])>0 && v[2]<=(512LL<<20),"Invalid RSC7 pages");
        break;
    default: throw std::runtime_error("Invalid RPF command");
    }
}
}
