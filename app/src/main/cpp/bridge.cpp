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
