// JNI bridge of the plugin runtime: org.telegram.veingram.engine.runtime.NativeRuntime.
//
// All text crosses as UTF-8 byte[]: JNI's own string functions use "modified UTF-8", which cannot carry emoji or
// NUL characters faithfully. The handle is a pointer; the Java side (NativeRuntime) serializes calls and refuses use
// after close, this layer only refuses a zero handle.
#include <jni.h>

#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "vg_runtime.h"

namespace {

struct Bridge {
    JavaVM *vm;
    jobject host;        // global reference to NativeRuntime.Host
    jmethodID call;      // byte[] call(byte[] method, byte[] args) throws Exception
    jmethodID describe;  // String Throwable.toString()
    VgRuntime *runtime;
};

std::vector<char> bytes_of(JNIEnv *env, jbyteArray array) {
    std::vector<char> out;
    if (array == nullptr) {
        return out;
    }
    jsize n = env->GetArrayLength(array);
    out.resize(static_cast<size_t>(n));
    if (n > 0) {
        env->GetByteArrayRegion(array, 0, n, reinterpret_cast<jbyte *>(out.data()));
    }
    return out;
}

jbyteArray to_array(JNIEnv *env, const char *data, size_t length) {
    jbyteArray array = env->NewByteArray(static_cast<jsize>(length));
    if (array != nullptr && length > 0) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte *>(data));
    }
    return array;
}

char *copy_text(const char *s, size_t n) {
    char *out = static_cast<char *>(malloc(n + 1));
    if (out != nullptr) {
        memcpy(out, s, n);
        out[n] = 0;
    }
    return out;
}

// Called by the runtime on the thread that is inside vg_load/vg_call, i.e. a Java thread inside a native method.
int host_call(void *user, const char *method, const char *args, size_t args_length, char **result,
        size_t *result_length, char **error) {
    Bridge *b = static_cast<Bridge *>(user);
    JNIEnv *env = nullptr;
    if (b->vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || env == nullptr) {
        *error = copy_text("no host", 7);
        return 1;
    }
    jbyteArray jmethod = to_array(env, method, strlen(method));
    jbyteArray jargs = to_array(env, args, args_length);
    if (jmethod == nullptr || jargs == nullptr) {
        env->ExceptionClear();
        *error = copy_text("out of memory", 13);
        return 1;
    }
    jobject answer = env->CallObjectMethod(b->host, b->call, jmethod, jargs);
    env->DeleteLocalRef(jmethod);
    env->DeleteLocalRef(jargs);
    if (env->ExceptionCheck()) {
        jthrowable thrown = env->ExceptionOccurred();
        env->ExceptionClear();
        std::string message = "host error";
        jstring text = static_cast<jstring>(env->CallObjectMethod(thrown, b->describe));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        } else if (text != nullptr) {
            const char *utf = env->GetStringUTFChars(text, nullptr);
            if (utf != nullptr) {
                message = utf;
                env->ReleaseStringUTFChars(text, utf);
            }
            env->DeleteLocalRef(text);
        }
        env->DeleteLocalRef(thrown);
        if (message.size() > 1024) {
            message.resize(1024);
        }
        *error = copy_text(message.c_str(), message.size());
        return 1;
    }
    if (answer == nullptr) {
        *result = nullptr;
        *result_length = 0;
        return 0;
    }
    std::vector<char> data = bytes_of(env, static_cast<jbyteArray>(answer));
    env->DeleteLocalRef(answer);
    *result = copy_text(data.data(), data.size());
    *result_length = data.size();
    return *result != nullptr ? 0 : 1;
}

// out[0] = answer text (byte[] or null), out[1] = message text (byte[] or null)
void publish(JNIEnv *env, jobjectArray out, char *result, size_t result_length, char *message) {
    if (out == nullptr || env->GetArrayLength(out) < 2) {
        vg_free(result);
        vg_free(message);
        return;
    }
    if (result != nullptr) {
        jbyteArray a = to_array(env, result, result_length);
        env->SetObjectArrayElement(out, 0, a);
        env->DeleteLocalRef(a);
    }
    if (message != nullptr) {
        jbyteArray a = to_array(env, message, strlen(message));
        env->SetObjectArrayElement(out, 1, a);
        env->DeleteLocalRef(a);
    }
    vg_free(result);
    vg_free(message);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_org_telegram_veingram_engine_runtime_NativeRuntime_nativeCreate(JNIEnv *env, jclass,
        jlong memory_limit, jlong stack_limit, jobject host) {
    if (host == nullptr || memory_limit < 0 || stack_limit < 0) {
        return 0;
    }
    jclass host_class = env->GetObjectClass(host);
    jmethodID call = env->GetMethodID(host_class, "call", "([B[B)[B");
    jclass throwable = env->FindClass("java/lang/Throwable");
    jmethodID describe = throwable != nullptr ? env->GetMethodID(throwable, "toString", "()Ljava/lang/String;") : nullptr;
    if (call == nullptr || describe == nullptr) {
        env->ExceptionClear();
        return 0;
    }
    Bridge *b = new Bridge();
    if (env->GetJavaVM(&b->vm) != JNI_OK) {
        delete b;
        return 0;
    }
    b->host = env->NewGlobalRef(host);
    b->call = call;
    b->describe = describe;
    b->runtime = vg_create(static_cast<size_t>(memory_limit), static_cast<size_t>(stack_limit), host_call, b);
    if (b->runtime == nullptr || b->host == nullptr) {
        if (b->host != nullptr) {
            env->DeleteGlobalRef(b->host);
        }
        delete b;
        return 0;
    }
    return reinterpret_cast<jlong>(b);
}

JNIEXPORT jint JNICALL Java_org_telegram_veingram_engine_runtime_NativeRuntime_nativeLoad(JNIEnv *env, jclass,
        jlong handle, jbyteArray source, jbyteArray name, jint timeout_ms, jobjectArray out) {
    Bridge *b = reinterpret_cast<Bridge *>(handle);
    if (b == nullptr || source == nullptr) {
        return VG_INVALID;
    }
    std::vector<char> src = bytes_of(env, source);
    size_t src_length = src.size();
    src.push_back(0);  // data() of an empty vector may be null, which the runtime reads as "no script"
    std::vector<char> nm = bytes_of(env, name);
    nm.push_back(0);
    char *message = nullptr;
    int rc = vg_load(b->runtime, src.data(), src_length, nm.data(), timeout_ms, &message);
    publish(env, out, nullptr, 0, message);
    return rc;
}

JNIEXPORT jint JNICALL Java_org_telegram_veingram_engine_runtime_NativeRuntime_nativeCall(JNIEnv *env, jclass,
        jlong handle, jbyteArray function, jbyteArray argument, jint timeout_ms, jobjectArray out) {
    Bridge *b = reinterpret_cast<Bridge *>(handle);
    if (b == nullptr || function == nullptr || argument == nullptr) {
        return VG_INVALID;
    }
    std::vector<char> fn = bytes_of(env, function);
    fn.push_back(0);
    std::vector<char> arg = bytes_of(env, argument);
    size_t arg_length = arg.size();
    arg.push_back(0);  // see nativeLoad
    char *result = nullptr;
    char *message = nullptr;
    size_t result_length = 0;
    int rc = vg_call(b->runtime, fn.data(), arg.data(), arg_length, timeout_ms, &result, &result_length, &message);
    publish(env, out, result, result_length, message);
    return rc;
}

JNIEXPORT jlong JNICALL Java_org_telegram_veingram_engine_runtime_NativeRuntime_nativeMemoryUsed(JNIEnv *, jclass,
        jlong handle) {
    Bridge *b = reinterpret_cast<Bridge *>(handle);
    return b == nullptr ? 0 : static_cast<jlong>(vg_memory_used(b->runtime));
}

JNIEXPORT jboolean JNICALL Java_org_telegram_veingram_engine_runtime_NativeRuntime_nativeIsDead(JNIEnv *, jclass,
        jlong handle) {
    Bridge *b = reinterpret_cast<Bridge *>(handle);
    return b == nullptr || vg_is_dead(b->runtime) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_org_telegram_veingram_engine_runtime_NativeRuntime_nativeDestroy(JNIEnv *env, jclass,
        jlong handle) {
    Bridge *b = reinterpret_cast<Bridge *>(handle);
    if (b == nullptr) {
        return;
    }
    vg_destroy(b->runtime);
    env->DeleteGlobalRef(b->host);
    delete b;
}

}  // extern "C"
