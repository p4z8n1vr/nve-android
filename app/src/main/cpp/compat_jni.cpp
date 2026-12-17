#include "compatibility.hpp"
#include <jni.h>
#include <stdexcept>
namespace {
std::string readBytes(JNIEnv* env,jbyteArray data) {
    if(!data) throw std::runtime_error("Missing compatibility input");
    const auto n=env->GetArrayLength(data);
    if(n>(16<<20)) throw std::runtime_error("Oversized compatibility input");
    std::string value(n,0);
    if(n) env->GetByteArrayRegion(data,0,n,reinterpret_cast<jbyte*>(value.data()));
    if(env->ExceptionCheck()) throw std::runtime_error("Cannot read compatibility input");
    return value;
}
void fail(JNIEnv* env,const char* message) {
    if(!env->ExceptionCheck())
        if(auto cls=env->FindClass("java/io/IOException")) env->ThrowNew(cls,message);
}
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_compatCall(JNIEnv* env,jobject,jint mode,
        jbyteArray original,jbyteArray donor) {
    try {
        auto a=readBytes(env,original);
        auto b=readBytes(env,donor);
        const auto out=nve::compat::process(mode,a,b);
        auto result=env->NewByteArray(static_cast<jsize>(out.size()));
        if(result && !out.empty()) env->SetByteArrayRegion(result,0,static_cast<jsize>(out.size()),
            reinterpret_cast<const jbyte*>(out.data()));
        return result;
    } catch(const std::exception& e) { fail(env,e.what()); }
      catch(...) { fail(env,"Native XML processing failed"); }
    return nullptr;
}
