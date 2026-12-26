#include <dlfcn.h>
#include <jni.h>
#include <sys/auxv.h>

#include "jni_utf8.hpp"

// #449: GenieX's llama plugin links libggml-opencl.so, which links libOpenCL.so, so GenieX cannot start (not even
// on the processor) on a phone whose vendor does not offer that library to apps. This opens it in the app's own
// linker namespace, the one GenieX's loader uses. The probe opens and closes the vendor OpenCL library, then
// GenieX's OpenCL library.
// The processor's feature words straight from the kernel's auxiliary vector (#449). A release build cannot read its
// own /proc/self/auxv: the process is not dumpable, so the kernel gives that file to root. getauxval reads the copy
// the process already holds in memory, which is what the Android NDK recommends. Returns {AT_HWCAP, AT_HWCAP2};
// AT_HWCAP is 0 only when the kernel did not supply it.
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_envi_wispr_polish_CpuFeatures_00024Companion_nativeHwcaps(JNIEnv* env, jobject) {
    jlong values[2] = {static_cast<jlong>(getauxval(AT_HWCAP)), static_cast<jlong>(getauxval(AT_HWCAP2))};
    jlongArray result = env->NewLongArray(2);
    if (result != nullptr) env->SetLongArrayRegion(result, 0, 2, values);
    return result;
}

namespace {

jstring probeLibrary(JNIEnv* env, const char* library, const char* fallbackError) {
    (void)dlerror();
    void* handle = dlopen(library, RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        const char* error = dlerror();
        return ew::jni::toJava(env, error != nullptr ? error : fallbackError);
    }
    dlclose(handle);
    return nullptr;
}

}  // namespace

// Returns null when both libraries opened, otherwise the linker's own error text (library and symbol names only, never
// user content) so the runtime choice can say why in the local log.
//
// #464: On the measured Pixel 8, libOpenCL.so opened but libggml-opencl.so failed to bind clGetDeviceInfo.
// Test Lab 2026-10-21: the latter loaded on Galaxy S24 and A36.
// Each process that reads the runtime choice performs this check.
extern "C" JNIEXPORT jstring JNICALL
Java_com_envi_wispr_polish_OpenClProbe_nativeOpenError(JNIEnv* env, jobject) {
    if (jstring error = probeLibrary(env, "libOpenCL.so", "dlopen failed"); error != nullptr) {
        return error;
    }
    return probeLibrary(env, "libggml-opencl.so", "libggml-opencl.so: dlopen failed");
}
