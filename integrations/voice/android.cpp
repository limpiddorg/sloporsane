#include <transcribe.h>
#include <transcribe/parakeet.h>
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <memory>
#include <sched.h>
#include <stdexcept>
#include <vector>

namespace {
// AndroidVoice serializes sessions. Only cancellation runs concurrently.
std::unique_ptr<transcribe_model, decltype(&transcribe_model_free)> nemotron(nullptr, transcribe_model_free);
std::unique_ptr<transcribe_session, decltype(&transcribe_session_free)> stream(nullptr, transcribe_session_free);
std::atomic_bool cancelled{false};
constexpr int STREAM_THREADS = 3;

// Keep short encoder jobs on neighboring CPUs. On ARM phones migration
// between clusters can cost more than the work between ggml barriers.
// Workers inherit the calling thread's affinity; restore it before returning
// the coroutine thread to Android. A denied affinity change is harmless.
class StreamAffinity {
public:
    StreamAffinity() {
        if (sched_getaffinity(0, sizeof(original), &original) != 0) return;
        int extra = CPU_COUNT(&original) - STREAM_THREADS;
        if (extra <= 0) return;
        auto subset = original;
        for (int i = 0; i < CPU_SETSIZE && extra > 0; ++i) {
            if (CPU_ISSET(i, &subset)) {
                CPU_CLR(i, &subset);
                --extra;
            }
        }
        changed = sched_setaffinity(0, sizeof(subset), &subset) == 0;
    }
    ~StreamAffinity() {
        if (changed) sched_setaffinity(0, sizeof(original), &original);
    }
private:
    cpu_set_t original{};
    bool changed = false;
};

void check(transcribe_status status) {
    if (status != TRANSCRIBE_OK) throw std::runtime_error("Nemotron inference failed");
}

void beginStream(const char* path) {
    if (!nemotron) {
        transcribe_model* weights = nullptr;
        check(transcribe_model_load_file(path, nullptr, &weights));
        nemotron.reset(weights);
    }
    transcribe_session_params params;
    transcribe_session_params_init(&params);
    cpu_set_t allowed;
    params.n_threads = sched_getaffinity(0, sizeof(allowed), &allowed) == 0
        ? std::clamp(CPU_COUNT(&allowed), 1, STREAM_THREADS) : STREAM_THREADS;
    transcribe_session* decoder = nullptr;
    check(transcribe_session_init(nemotron.get(), &params, &decoder));
    stream.reset(decoder);
    transcribe_set_abort_callback(decoder, [](void*) { return cancelled.load(); }, nullptr);
    transcribe_run_params run;
    transcribe_run_params_init(&run);
    run.language = "auto";
    run.timestamps = TRANSCRIBE_TIMESTAMPS_NONE;
    transcribe_parakeet_stream_ext context;
    transcribe_parakeet_stream_ext_init(&context);
    context.att_context_right = 3; // Current frame + 3 frames of lookahead, 80 ms each.
    transcribe_stream_params config;
    transcribe_stream_params_init(&config);
    config.family = &context.ext;
    check(transcribe_stream_begin(decoder, &run, &config));
}
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    transcribe_log_set([](transcribe_log_level, const char*, void*) {}, nullptr);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_org_limpidd_sos_mobile_AndroidVoice_abortRecognition(JNIEnv*, jobject) {
    cancelled = true;
}

extern "C" JNIEXPORT void JNICALL
Java_org_limpidd_sos_mobile_AndroidVoice_release(JNIEnv*, jobject, jboolean unload) {
    stream.reset();
    if (unload) nemotron.reset();
}

extern "C" JNIEXPORT void JNICALL
Java_org_limpidd_sos_mobile_AndroidVoice_begin(JNIEnv* env, jobject, jstring file) {
    cancelled = false;
    const char* path = env->GetStringUTFChars(file, nullptr);
    if (!path) return;
    try {
        beginStream(path);
    } catch (...) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Could not load the voice model.");
    }
    env->ReleaseStringUTFChars(file, path);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_limpidd_sos_mobile_AndroidVoice_recognize(JNIEnv* env, jobject, jshortArray audio, jboolean finish) {
    const auto count = env->GetArrayLength(audio);
    try {
        const StreamAffinity affinity;
        if (count) {
            std::vector<jshort> pcm(count);
            env->GetShortArrayRegion(audio, 0, count, pcm.data());
            if (env->ExceptionCheck()) return nullptr;
            std::vector<float> samples(count);
            std::transform(pcm.begin(), pcm.end(), samples.begin(), [](auto n) { return n / 32768.f; });
            check(transcribe_stream_feed(stream.get(), samples.data(), count, nullptr));
        }
        if (finish) check(transcribe_stream_finalize(stream.get(), nullptr));
        transcribe_stream_text text;
        transcribe_stream_text_init(&text);
        check(transcribe_stream_get_text(stream.get(), &text));
        auto result = env->NewByteArray(text.full_text_bytes);
        if (result && text.full_text_bytes)
            env->SetByteArrayRegion(result, 0, text.full_text_bytes, reinterpret_cast<const jbyte*>(text.full_text));
        return result;
    } catch (...) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "Local transcription failed. Try again.");
        return nullptr;
    }
}
