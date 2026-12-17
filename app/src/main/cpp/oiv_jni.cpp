#include "oiv.hpp"
#include <jni.h>
#include <stdexcept>
#include <string>
namespace {
void fail(JNIEnv* env,const char* why) {
    if(!env->ExceptionCheck())
        if(auto cls=env->FindClass("java/io/IOException")) env->ThrowNew(cls,why);
}
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_oivCall(JNIEnv* env,jobject,jint op,jint src,jint dst,
        jlong offset,jlong packed,jlong size,jlong crc,jlong method,jbyteArray tokens) {
    try {
        std::string result;
        if(op==0) result=nve::oiv::index(src);
        else if(op==1) result=nve::oiv::extract(src,dst,offset,packed,size,crc,method);
        else if(op==2 && tokens) {
            auto n=env->GetArrayLength(tokens);
            if(n>(32<<20)) throw std::runtime_error("OIV token limit");
            std::string bytes(n,0);
            if(n) env->GetByteArrayRegion(tokens,0,n,reinterpret_cast<jbyte*>(bytes.data()));
            if(env->ExceptionCheck()) return nullptr;
            result=nve::oiv::map(bytes);
        } else throw std::runtime_error("Unknown OIV operation");
        auto out=env->NewByteArray(static_cast<jsize>(result.size()));
        if(out && !result.empty()) env->SetByteArrayRegion(out,0,static_cast<jsize>(result.size()),reinterpret_cast<const jbyte*>(result.data()));
        return out;
    } catch(const std::exception& ex) { fail(env,ex.what()); }
      catch(...) { fail(env,"Native OIV failure"); }
    return nullptr;
}
