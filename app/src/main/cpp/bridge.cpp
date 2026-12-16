#include "archive_io.hpp"
#include <jni.h>
#include <exception>
#include <stdexcept>

extern "C" JNIEXPORT void JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_process(JNIEnv* env, jobject, jint mode,
        jint src, jlong from, jint dst, jlong to, jlong stored, jlong expanded) {
    try {
        if (mode < 0 || mode > 3) throw std::invalid_argument("Unknown archive operation");
        nve::process(static_cast<nve::Operation>(mode), src, from, dst, to, stored, expanded);
    } catch (const std::exception& e) {
        if (auto cls = env->FindClass("java/io/IOException")) env->ThrowNew(cls, e.what());
    } catch (...) {
        if (auto cls = env->FindClass("java/io/IOException")) env->ThrowNew(cls, "Native archive error");
    }
}

#include "rpf7.hpp"
#include <vector>

extern "C" JNIEXPORT void JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_codec(JNIEnv* env, jobject, jint op,
        jbyteArray bytes, jlongArray fields, jlong arg, jlong extra) {
    try {
        static_assert(sizeof(jlong)==sizeof(std::int64_t));
        const auto n=env->GetArrayLength(bytes), m=env->GetArrayLength(fields);
        if(n>32*1024*1024 || m>7*2097152+1) throw std::runtime_error("Oversized RPF metadata");
        std::vector<unsigned char> data(n);
        std::vector<std::int64_t> values(m);
        if(op!=2) env->GetByteArrayRegion(bytes,0,n,reinterpret_cast<jbyte*>(data.data()));
        if(env->ExceptionCheck()) return;
        if(op==2) env->GetLongArrayRegion(fields,0,m,values.data());
        if(env->ExceptionCheck()) return;
        nve::rpf::codec(op,data,values,arg,extra);
        if(op==2 || op==5) env->SetByteArrayRegion(bytes,0,n,reinterpret_cast<jbyte*>(data.data()));
        if(!env->ExceptionCheck()) env->SetLongArrayRegion(fields,0,m,values.data());
    } catch(const std::exception& e) {
        if(auto cls=env->FindClass("java/io/IOException")) env->ThrowNew(cls,e.what());
    } catch(...) {
        if(auto cls=env->FindClass("java/io/IOException")) env->ThrowNew(cls,"RPF codec failure");
    }
}
