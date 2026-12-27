#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <unistd.h>

namespace {
using GenieXLogCallback = void (*)(int32_t, const char*);
using GenieXSetLog = int32_t (*)(GenieXLogCallback);

void content_free_log(int32_t, const char*) {
    // Intentionally discard vendor diagnostics because some messages contain the full prompt.
}

int dup2_retry(int oldfd, int newfd) {
    int rc;
    do {
        rc = dup2(oldfd, newfd);
    } while (rc < 0 && errno == EINTR);
    return rc;
}

int silence_native_stdio() {
    int devnull;
    do {
        devnull = open("/dev/null", O_WRONLY | O_CLOEXEC);
    } while (devnull < 0 && errno == EINTR);
    if (devnull < 0) return -10;

    const bool stdout_ok = dup2_retry(devnull, STDOUT_FILENO) >= 0;
    const bool stderr_ok = dup2_retry(devnull, STDERR_FILENO) >= 0;
    if (devnull != STDOUT_FILENO && devnull != STDERR_FILENO) {
        close(devnull);
    }
    // Flush AFTER dup2 so buffered bytes drain to /dev/null, never into libnpu_jni's logcat pipes.
    if (stdout_ok) fflush(stdout);
    if (stderr_ok) fflush(stderr);
    if (!stdout_ok) return -11;
    if (!stderr_ok) return -12;
    return 0;
}
}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_envi_wispr_polish_S1NativeLog_installContentFreeLogger(JNIEnv*, jobject) {
    // libnpu_jni.so JNI_OnLoad redirects stdout/stderr into detached logcat pipe threads. Restore both
    // descriptors to /dev/null unconditionally (closing the sole pipe write ends so both reader threads
    // exit on EOF) even if libgeniex.so lookup fails, so subsequent MNN printf output stays silent.
    const int stdio_rc = silence_native_stdio();

    void* handle = dlopen("libgeniex.so", RTLD_NOW | RTLD_NOLOAD);
    if (handle == nullptr) {
        handle = dlopen("libgeniex.so", RTLD_NOW);
    }
    if (handle == nullptr) return -1;

    auto set_log = reinterpret_cast<GenieXSetLog>(dlsym(handle, "geniex_set_log"));
    if (set_log == nullptr) return -2;
    const int32_t log_rc = set_log(content_free_log);
    if (log_rc != 0) return log_rc;
    return stdio_rc;
}
