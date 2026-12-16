#include "ng.hpp"
#include <jni.h>
#include <algorithm>
#include <stdexcept>
#include <vector>

namespace {
using Bytes=std::vector<nve::ng::Byte>;
void fail(JNIEnv* env,const char* reason) {
    if (!env->ExceptionCheck())
        if (auto cls=env->FindClass("java/io/IOException")) env->ThrowNew(cls,reason);
}
Bytes readArray(JNIEnv* env,jbyteArray a,jsize limit) {
    if (!a) throw std::runtime_error("Missing NG argument");
    auto n=env->GetArrayLength(a);
    if (!n || n>limit) throw std::runtime_error("Invalid NG argument length");
    Bytes data(n);
    env->GetByteArrayRegion(a,0,n,reinterpret_cast<jbyte*>(data.data()));
    if (env->ExceptionCheck()) throw std::runtime_error("NG input failed");
    return data;
}
}
extern "C" JNIEXPORT void JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_transformNg(JNIEnv* env,jobject,jbyteArray data,
        jbyteArray material,jbyteArray name,jlong size) {
    try {
        if (!data || size<0 || size>0xffffffffLL) throw std::runtime_error("Invalid NG identity");
        const auto m=readArray(env,material,nve::ng::materialSize);
        const auto n=readArray(env,name,32<<20);
        const nve::ng::Schedule schedule(m,n,static_cast<std::uint32_t>(size));
        constexpr jsize chunk=128*1024;
        const jsize end=env->GetArrayLength(data)/16*16;
        Bytes scratch(std::min(chunk,end));
        auto p=reinterpret_cast<jbyte*>(scratch.data());
        for(jsize pos=0;pos<end;) {
            const auto count=std::min(chunk,end-pos);
            env->GetByteArrayRegion(data,pos,count,p);
            if(env->ExceptionCheck()) return;
            nve::ng::transform(m,schedule,nve::ng::Buffer(scratch).first(count));
            env->SetByteArrayRegion(data,pos,count,p);
            if(env->ExceptionCheck()) return;
            pos+=count;
        }
    } catch(const std::exception& e) { fail(env,e.what()); }
      catch(...) { fail(env,"Native NG processing failed"); }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_expandBinary(JNIEnv* env,jobject,jbyteArray data,jint size) {
    try {
        if(size<1 || size>(4<<20)) throw std::runtime_error("Invalid binary output length");
        const auto packed=readArray(env,data,4<<20);
        Bytes out(size);
        nve::ng::expand(packed,out);
        auto result=env->NewByteArray(size);
        if(result) env->SetByteArrayRegion(result,0,size,reinterpret_cast<const jbyte*>(out.data()));
        return result;
    } catch(const std::exception& e) { fail(env,e.what()); }
      catch(...) { fail(env,"Native binary expansion failed"); }
    return nullptr;
}
