#include <jni.h>

#include "kompile_harness.h"

#include <cstdint>
#include <cstring>
#include <string>

namespace {

template <typename T>
T* from_handle(jlong value) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(static_cast<uint64_t>(value)));
}

jlong to_handle(const void* value) {
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(value));
}

std::string from_jstring(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

jstring copy_and_free_utf8(JNIEnv* env, graal_isolatethread_t* thread, char* native_str) {
    if (native_str == nullptr) {
        return env->NewStringUTF("{\"ok\":false,\"error\":\"Native harness returned null\"}");
    }
    jstring result = env->NewStringUTF(native_str);
    kmh_free(thread, native_str);
    return result;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_abiVersion(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong thread_handle) {
    return kmh_abi_version(from_handle<graal_isolatethread_t>(thread_handle));
}

JNIEXPORT jlong JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_createIsolate(
    JNIEnv* env, jclass /*clazz*/, jlongArray isolate_out) {
    graal_isolatethread_t* thread = kmh_create_isolate();
    if (thread == nullptr) {
        return 0;
    }
    if (isolate_out != nullptr && env->GetArrayLength(isolate_out) >= 1) {
        jlong iso_handle = 0;
        env->SetLongArrayRegion(isolate_out, 0, 1, &iso_handle);
    }
    return to_handle(thread);
}

JNIEXPORT jint JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_tearDownIsolate(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong thread_handle) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    if (thread == nullptr) {
        return 0;
    }
    return kmh_tear_down_isolate(thread);
}

JNIEXPORT jint JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_init(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle,
    jstring user_home, jstring work_dir, jstring ca_certs_pem) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    std::string home = from_jstring(env, user_home);
    std::string work = from_jstring(env, work_dir);
    std::string pem = from_jstring(env, ca_certs_pem);
    return kmh_init(thread, home.c_str(), work.c_str(), pem.c_str());
}

JNIEXPORT jint JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_shutdown(
    JNIEnv* /*env*/, jclass /*clazz*/, jlong thread_handle) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    if (thread == nullptr) {
        return 0;
    }
    return kmh_shutdown(thread);
}

JNIEXPORT jstring JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_callJson(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle,
    jstring method, jstring params_json) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    std::string m = from_jstring(env, method);
    std::string p = from_jstring(env, params_json);
    char* res = kmh_call(thread, m.c_str(), p.c_str());
    return copy_and_free_utf8(env, thread, res);
}

JNIEXPORT jstring JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_chatStart(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle, jstring params_json) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    std::string p = from_jstring(env, params_json);
    char* res = kmh_chat_start(thread, p.c_str());
    return copy_and_free_utf8(env, thread, res);
}

JNIEXPORT jstring JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_chatPoll(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle, jstring turn_id, jlong timeout_ms) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    std::string id = from_jstring(env, turn_id);
    char* res = kmh_chat_poll(thread, id.c_str(), static_cast<int64_t>(timeout_ms));
    return copy_and_free_utf8(env, thread, res);
}

JNIEXPORT jstring JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_chatToolResult(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle,
    jstring turn_id, jstring call_id, jstring result_json, jboolean is_error) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    std::string id = from_jstring(env, turn_id);
    std::string call = from_jstring(env, call_id);
    std::string out = from_jstring(env, result_json);
    char* res = kmh_chat_tool_result(thread, id.c_str(), call.c_str(), out.c_str(), is_error ? 1 : 0);
    return copy_and_free_utf8(env, thread, res);
}

JNIEXPORT jstring JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_chatCancel(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle, jstring turn_id) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    std::string id = from_jstring(env, turn_id);
    char* res = kmh_chat_cancel(thread, id.c_str());
    return copy_and_free_utf8(env, thread, res);
}

JNIEXPORT jstring JNICALL
Java_ai_kompile_chat_local_android_harness_KompileHarnessNative_lastError(
    JNIEnv* env, jclass /*clazz*/, jlong thread_handle) {
    auto* thread = from_handle<graal_isolatethread_t>(thread_handle);
    char* res = kmh_last_error(thread);
    return copy_and_free_utf8(env, thread, res);
}

}  // extern "C"
