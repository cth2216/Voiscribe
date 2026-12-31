#pragma once

#include <jni.h>
#include <sched.h>
#include <cstdio>
#include <string>

inline void throw_java(JNIEnv *env, const char *message) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) env->ThrowNew(cls, message);
}

inline std::string to_string(JNIEnv *env, jstring value) {
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return out;
}

// Results cross JNI as bytes: NewStringUTF expects modified UTF-8 and would reject some real UTF-8.
inline jbyteArray to_bytes(JNIEnv *env, const std::string &value) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(value.size()));
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(value.size()),
                                reinterpret_cast<const jbyte *>(value.data()));
    }
    return out;
}

// Pins the calling (dedicated STT) thread to the fastest cores; see tinyasr.h. Returns the thread count to use.
inline int pin_to_big_cores() {
    int capacity[CPU_SETSIZE];
    int count = 0, max = 0, big = 0;
    for (; count < CPU_SETSIZE; count++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", count);
        FILE *file = fopen(path, "r");
        if (file == nullptr) break;
        if (fscanf(file, "%d", &capacity[count]) != 1) capacity[count] = 0;
        fclose(file);
        if (capacity[count] > max) max = capacity[count];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    // 60% keeps the prime and big clusters, which single-prime-core SoCs need for more than one thread.
    for (int i = 0; i < count; i++) {
        if (max > 0 && capacity[i] * 10 >= max * 6) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big > 4 ? 4 : (big > 0 ? big : 2);
}
