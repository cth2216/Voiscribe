#include <algorithm>
#include <atomic>
#include <vector>

#include "jni_common.h"
#include "tinyasr.h"

namespace {
struct Engine {
    tinyasr_models *models = nullptr;
    std::atomic<bool> cancel{false};
};

void drain(tinyasr_file *file, std::string &out) {
    for (const char *json = tinyasr_file_next(file); json != nullptr; json = tinyasr_file_next(file)) {
        out += json;
        out += '\n';
    }
}
}  // namespace

#define TINYASR_FN(name) Java_com_cth2216_voiscribe_providers_local_TinyAsrBridge_##name

extern "C" JNIEXPORT jlong JNICALL
TINYASR_FN(nativeLoad)(JNIEnv *env, jobject, jstring asr_path, jstring vad_path) {
    char error[512] = {0};
    const int threads = pin_to_big_cores();
    tinyasr_models *models = tinyasr_load_file(to_string(env, asr_path).c_str(), to_string(env, vad_path).c_str(),
                                               error, sizeof error);
    if (models == nullptr) {
        throw_java(env, error);
        return 0;
    }
    tinyasr_set_threads(models, static_cast<uint32_t>(threads));
    auto *engine = new Engine();
    engine->models = models;
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT jbyteArray JNICALL
TINYASR_FN(nativeTranscribe)(JNIEnv *env, jobject, jlong handle, jfloatArray pcm) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    std::vector<float> samples(static_cast<size_t>(env->GetArrayLength(pcm)));
    env->GetFloatArrayRegion(pcm, 0, static_cast<jsize>(samples.size()), samples.data());

    char error[512] = {0};
    tinyasr_file *file = tinyasr_file_new(engine->models, "ko", 0, error, sizeof error);
    if (file == nullptr) {
        throw_java(env, error);
        return nullptr;
    }
    std::string out;
    // One second per push bounds how long a cancel waits.
    for (size_t offset = 0; offset < samples.size() && !engine->cancel.load(); offset += 16000) {
        tinyasr_file_push(file, samples.data() + offset, std::min<size_t>(16000, samples.size() - offset));
        drain(file, out);
    }
    if (!engine->cancel.load()) {
        tinyasr_file_finish(file);
        drain(file, out);
    }
    tinyasr_file_free(file);
    std::fill(samples.begin(), samples.end(), 0.0f);
    return to_bytes(env, out);
}

extern "C" JNIEXPORT void JNICALL
TINYASR_FN(nativeSetCancel)(JNIEnv *, jobject, jlong handle, jboolean cancel) {
    reinterpret_cast<Engine *>(handle)->cancel.store(cancel == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
TINYASR_FN(nativeFree)(JNIEnv *, jobject, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    tinyasr_free(engine->models);
    delete engine;
}
