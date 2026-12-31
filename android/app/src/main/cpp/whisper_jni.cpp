#include <algorithm>
#include <atomic>
#include <vector>
#include <asm/hwcap.h>
#include <sys/auxv.h>

#include "jni_common.h"
#include "whisper.h"

namespace {
struct Engine {
    whisper_context *context = nullptr;
    int threads = 2;
    std::atomic<bool> cancel{false};
};

bool aborted(void *user) { return static_cast<std::atomic<bool> *>(user)->load(); }
}  // namespace

#define WHISPER_FN(name) Java_com_cth2216_voiscribe_providers_local_WhisperBridge_##name

extern "C" JNIEXPORT jlong JNICALL
WHISPER_FN(nativeLoad)(JNIEnv *env, jobject, jstring model_path) {
    // ggml is compiled with dotprod; older cores would die with SIGILL instead of an error.
    if ((getauxval(AT_HWCAP) & HWCAP_ASIMDDP) == 0) {
        throw_java(env, "이 기기의 CPU는 Whisper 모델을 지원하지 않습니다. TinyASR 모델을 사용해 주세요.");
        return 0;
    }
    const int threads = pin_to_big_cores();
    whisper_context_params params = whisper_context_default_params();
    params.use_gpu = false;
    whisper_context *context = whisper_init_from_file_with_params(to_string(env, model_path).c_str(), params);
    if (context == nullptr) {
        throw_java(env, "Whisper 모델을 불러올 수 없습니다.");
        return 0;
    }
    auto *engine = new Engine();
    engine->context = context;
    engine->threads = threads;
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT jbyteArray JNICALL
WHISPER_FN(nativeTranscribe)(JNIEnv *env, jobject, jlong handle, jfloatArray pcm, jbyteArray prompt) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    std::vector<float> samples(static_cast<size_t>(env->GetArrayLength(pcm)));
    env->GetFloatArrayRegion(pcm, 0, static_cast<jsize>(samples.size()), samples.data());
    std::string initial(static_cast<size_t>(env->GetArrayLength(prompt)), '\0');
    env->GetByteArrayRegion(prompt, 0, static_cast<jsize>(initial.size()), reinterpret_cast<jbyte *>(initial.data()));

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = engine->threads;
    params.language = "ko";
    params.no_timestamps = true;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_special = false;
    params.print_timestamps = false;
    params.initial_prompt = initial.empty() ? nullptr : initial.c_str();
    params.abort_callback = aborted;
    params.abort_callback_user_data = &engine->cancel;

    const int status = whisper_full(engine->context, params, samples.data(), static_cast<int>(samples.size()));
    std::fill(samples.begin(), samples.end(), 0.0f);
    if (status != 0 && !engine->cancel.load()) {
        throw_java(env, "Whisper 추론에 실패했습니다.");
        return nullptr;
    }
    std::string out;
    if (status == 0) {
        const int segments = whisper_full_n_segments(engine->context);
        for (int i = 0; i < segments; i++) out += whisper_full_get_segment_text(engine->context, i);
    }
    return to_bytes(env, out);
}

extern "C" JNIEXPORT void JNICALL
WHISPER_FN(nativeSetCancel)(JNIEnv *, jobject, jlong handle, jboolean cancel) {
    reinterpret_cast<Engine *>(handle)->cancel.store(cancel == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
WHISPER_FN(nativeFree)(JNIEnv *, jobject, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    whisper_free(engine->context);
    delete engine;
}
