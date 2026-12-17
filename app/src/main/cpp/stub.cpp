#include <jni.h>

// Non-arm64 ABIs: the accelerated llama.cpp libraries do not exist there.
// NativeLlama.available is false, so nothing calls into this stub.
extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM *, void *) {
    return JNI_VERSION_1_6;
}
