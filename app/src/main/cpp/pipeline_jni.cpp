#include "pipeline.hpp"
#include <jni.h>
#include <exception>

namespace {
struct CallbackFailed {};
void fail(JNIEnv* env,const char* why) {
    if(!env->ExceptionCheck())
        if(auto cls=env->FindClass("java/io/IOException")) env->ThrowNew(cls,why);
}
}
extern "C" JNIEXPORT void JNICALL
Java_com_p4z8n1vr_nve_NativeArchive_runPipeline(JNIEnv* env,jobject,jint roots,
        jint dlcs,jboolean registrations,jobject callback) {
    if(!callback) { fail(env,"Missing patch callback"); return; }
    auto cls=env->GetObjectClass(callback);
    if(!cls) return;
    auto step=env->GetMethodID(cls,"applyAsInt","(II)I");
    env->DeleteLocalRef(cls);
    if(!step) return;
    try {
        nve::pipeline::run(roots,dlcs,registrations==JNI_TRUE,
            [&](nve::pipeline::Step op,int index) -> int {
                const auto result=env->CallIntMethod(callback,step,static_cast<jint>(op),static_cast<jint>(index));
                if(env->ExceptionCheck()) throw CallbackFailed{};
                return result;
            });
    } catch(const CallbackFailed&) {
        // Preserve the original Java exception for the session cleanup handler.
        return;
    } catch(const std::exception& e) { fail(env,e.what()); }
      catch(...) { fail(env,"Native patch pipeline failed"); }
}
