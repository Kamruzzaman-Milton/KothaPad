#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#ifdef __linux__
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <sched.h>
#endif

// Upstream header from https://github.com/dkaraush/tinyasr/blob/main/include/tinyasr.h (API v10)
#include "tinyasr.h"

#define LOG_TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Matches upstream include/tinyasr.h Android big-core pinning recommendation.
int pin_to_big_cores() {
#ifdef __linux__
    int cap[CPU_SETSIZE] = {0};
    int n = 0;
    int max_cap = 0;
    int big = 0;

    for (; n < CPU_SETSIZE; ++n) {
        char path[80];
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = std::fopen(path, "r");
        if (f == nullptr) break;
        if (std::fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        std::fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; ++i) {
        if (max_cap > 0 && cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            ++big;
        }
    }
    if (big > 0) {
        sched_setaffinity(0, sizeof(set), &set);
    }
    return big;
#else
    return 0;
#endif
}

struct TinyAsrContext {
    tinyasr_models *models = nullptr;
    std::string language_code;
    std::string tinypar_path;
    bool tinypar_loaded = false;
    int requested_threads = 0;
    std::atomic<bool> cancel_requested{false};
    std::mutex mutex;

    ~TinyAsrContext() {
        if (models != nullptr) {
            tinyasr_free(models);
            models = nullptr;
        }
    }
};

std::string jstring_to_std(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

void throw_runtime_exception(JNIEnv *env, const std::string &message) {
    jclass ex_cls = env->FindClass("java/lang/IllegalStateException");
    if (ex_cls != nullptr) {
        env->ThrowNew(ex_cls, message.c_str());
        env->DeleteLocalRef(ex_cls);
    }
}

void append_json_piece(std::string &out_array, const char *piece_json) {
    if (piece_json == nullptr || piece_json[0] == '\0') return;
    // Upstream tinyasr_file_next() returns a JSON array of word objects: [{"text":...}, ...]
    // Collect each raw chunk on its own line (JSONL) so Kotlin parses via org.json safely.
    if (!out_array.empty()) {
        out_array.push_back('\n');
    }
    out_array.append(piece_json);
}

void notify_progress(
    JNIEnv *env,
    jobject callback,
    jmethodID method_id,
    float fraction,
    const char *stage_msg
) {
    if (callback == nullptr || method_id == nullptr) return;
    jstring jmsg = env->NewStringUTF(stage_msg != nullptr ? stage_msg : "");
    env->CallVoidMethod(callback, method_id, static_cast<jfloat>(fraction), jmsg);
    if (jmsg != nullptr) env->DeleteLocalRef(jmsg);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_example_engine_voicejournal_tinyasr_TinyAsrNativeBridge_nativeGetApiVersion(
    JNIEnv * /*env*/,
    jobject /*thiz*/
) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jlong JNICALL
Java_com_example_engine_voicejournal_tinyasr_TinyAsrNativeBridge_nativeCreateHandle(
    JNIEnv *env,
    jobject /*thiz*/,
    jstring model_path_j,
    jstring tiny_par_path_j,
    jstring vad_path_j,
    jstring language_code_j,
    jint num_threads
) {
    const std::string model_path = jstring_to_std(env, model_path_j);
    const std::string tinypar_path = jstring_to_std(env, tiny_par_path_j);
    const std::string vad_path = jstring_to_std(env, vad_path_j);
    const std::string language_code = jstring_to_std(env, language_code_j);

    if (model_path.empty()) {
        throw_runtime_exception(env, "TinyASR model path (.tzf) is empty.");
        return 0L;
    }
    if (vad_path.empty()) {
        throw_runtime_exception(
            env,
            "TinyASR requires silero_vad.onnx path (upstream tinyasr_load_file API v10)."
        );
        return 0L;
    }
    if (language_code.empty()) {
        throw_runtime_exception(env, "TinyASR requires a single language code (e.g. \"bn\").");
        return 0L;
    }

    char err[512] = {0};
    tinyasr_models *models = tinyasr_load_file(
        model_path.c_str(),
        vad_path.c_str(),
        err,
        sizeof(err)
    );
    if (models == nullptr) {
        std::string msg = "tinyasr_load_file failed: ";
        msg += (err[0] != '\0') ? err : "unknown error";
        LOGE("%s", msg.c_str());
        throw_runtime_exception(env, msg);
        return 0L;
    }

    auto ctx = std::make_unique<TinyAsrContext>();
    ctx->models = models;
    ctx->language_code = language_code;
    ctx->tinypar_path = tinypar_path;
    ctx->requested_threads = static_cast<int>(num_threads);

    if (!tinypar_path.empty()) {
        char para_err[512] = {0};
        const int ok = tinyasr_set_para_file(
            models,
            tinypar_path.c_str(),
            para_err,
            sizeof(para_err)
        );
        if (ok == 1) {
            ctx->tinypar_loaded = true;
            LOGI("Loaded optional tinypar model from %s", tinypar_path.c_str());
        } else {
            LOGW("Optional tinypar model failed to load: %s", para_err[0] != '\0' ? para_err : "unknown");
        }
    }

    LOGI("TinyASR handle created (API v%u, lang=%s, tinypar=%d)",
         tinyasr_version(),
         language_code.c_str(),
         ctx->tinypar_loaded ? 1 : 0);

    return reinterpret_cast<jlong>(ctx.release());
}

JNIEXPORT jboolean JNICALL
Java_com_example_engine_voicejournal_tinyasr_TinyAsrNativeBridge_nativeSetParagraphModel(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong handle,
    jstring tiny_par_path_j
) {
    if (handle == 0L) return JNI_FALSE;
    auto *ctx = reinterpret_cast<TinyAsrContext *>(handle);
    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (ctx->models == nullptr) return JNI_FALSE;

    const std::string path = jstring_to_std(env, tiny_par_path_j);
    char err[512] = {0};
    const int ok = path.empty()
        ? tinyasr_set_para_file(ctx->models, nullptr, err, sizeof(err))
        : tinyasr_set_para_file(ctx->models, path.c_str(), err, sizeof(err));

    if (ok == 1) {
        ctx->tinypar_path = path;
        ctx->tinypar_loaded = !path.empty();
        return JNI_TRUE;
    }
    LOGW("tinyasr_set_para_file failed: %s", err[0] != '\0' ? err : "unknown");
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_example_engine_voicejournal_tinyasr_TinyAsrNativeBridge_nativeTranscribePcm(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong handle,
    jfloatArray pcm_samples_j,
    jint sample_rate,
    jint beam_size,
    jboolean /*enable_punctuation*/,
    jboolean enable_paragraph_split,
    jboolean /*enable_vad*/,
    jobject progress_callback
) {
    if (handle == 0L) {
        throw_runtime_exception(env, "TinyASR handle is null or already destroyed.");
        return nullptr;
    }
    if (pcm_samples_j == nullptr) {
        throw_runtime_exception(env, "PCM float array is null.");
        return nullptr;
    }
    if (sample_rate != 16000) {
        throw_runtime_exception(env, "TinyASR requires 16 kHz mono float PCM input.");
        return nullptr;
    }

    auto *ctx = reinterpret_cast<TinyAsrContext *>(handle);
    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (ctx->models == nullptr) {
        throw_runtime_exception(env, "TinyASR native models pointer is null.");
        return nullptr;
    }

    ctx->cancel_requested.store(false, std::memory_order_relaxed);

    // Pin worker thread to big cores before configuring thread pool (per include/tinyasr.h).
    const int big_cores = pin_to_big_cores();
    const uint32_t threads = ctx->requested_threads > 0
        ? static_cast<uint32_t>(ctx->requested_threads)
        : static_cast<uint32_t>(big_cores > 0 ? big_cores : 2);
    tinyasr_set_threads(ctx->models, threads);

    // Honor paragraph-splitting toggle without reloading the main ASR model.
    if (!enable_paragraph_split && ctx->tinypar_loaded) {
        char err[256] = {0};
        tinyasr_set_para_file(ctx->models, nullptr, err, sizeof(err));
        ctx->tinypar_loaded = false;
    } else if (enable_paragraph_split && !ctx->tinypar_loaded && !ctx->tinypar_path.empty()) {
        char err[256] = {0};
        if (tinyasr_set_para_file(ctx->models, ctx->tinypar_path.c_str(), err, sizeof(err)) == 1) {
            ctx->tinypar_loaded = true;
        }
    }

    jmethodID on_progress_mid = nullptr;
    if (progress_callback != nullptr) {
        jclass cb_cls = env->GetObjectClass(progress_callback);
        if (cb_cls != nullptr) {
            on_progress_mid = env->GetMethodID(cb_cls, "onProgress", "(FLjava/lang/String;)V");
            env->DeleteLocalRef(cb_cls);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                on_progress_mid = nullptr;
            }
        }
    }

    const uint32_t effective_beam = beam_size <= 0 ? 4u : static_cast<uint32_t>(beam_size);
    char err[512] = {0};
    tinyasr_file *file_session = tinyasr_file_new(
        ctx->models,
        ctx->language_code.c_str(),
        effective_beam,
        err,
        sizeof(err)
    );
    if (file_session == nullptr) {
        std::string msg = "tinyasr_file_new failed: ";
        msg += (err[0] != '\0') ? err : "unknown error";
        throw_runtime_exception(env, msg);
        return nullptr;
    }

    const jsize total_samples = env->GetArrayLength(pcm_samples_j);
    jfloat *pcm_ptr = env->GetFloatArrayElements(pcm_samples_j, nullptr);
    if (pcm_ptr == nullptr) {
        tinyasr_file_free(file_session);
        throw_runtime_exception(env, "Failed to access PCM float array elements.");
        return nullptr;
    }

    std::string collected_jsonl;
    constexpr jsize kChunkSamples = 16000; // 1.0 s chunks keep sliding window minimal

    for (jsize offset = 0; offset < total_samples; offset += kChunkSamples) {
        if (ctx->cancel_requested.load(std::memory_order_relaxed)) {
            break;
        }
        const jsize remaining = total_samples - offset;
        const jsize count = remaining < kChunkSamples ? remaining : kChunkSamples;

        tinyasr_file_push(file_session, pcm_ptr + offset, static_cast<size_t>(count));

        const char *piece = nullptr;
        while ((piece = tinyasr_file_next(file_session)) != nullptr) {
            if (ctx->cancel_requested.load(std::memory_order_relaxed)) {
                break;
            }
            append_json_piece(collected_jsonl, piece);
        }

        const float progress = tinyasr_file_progress(file_session);
        notify_progress(
            env,
            progress_callback,
            on_progress_mid,
            progress >= 0.0f ? progress : static_cast<float>(offset + count) / static_cast<float>(total_samples > 0 ? total_samples : 1),
            "Decoding with TinyASR BN…"
        );
    }

    env->ReleaseFloatArrayElements(pcm_samples_j, pcm_ptr, JNI_ABORT);

    if (!ctx->cancel_requested.load(std::memory_order_relaxed)) {
        tinyasr_file_finish(file_session);
        const char *piece = nullptr;
        while ((piece = tinyasr_file_next(file_session)) != nullptr) {
            if (ctx->cancel_requested.load(std::memory_order_relaxed)) {
                break;
            }
            append_json_piece(collected_jsonl, piece);
        }
        notify_progress(env, progress_callback, on_progress_mid, 1.0f, "Finalizing transcript…");
    }

    tinyasr_file_free(file_session);

    if (ctx->cancel_requested.load(std::memory_order_relaxed)) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(collected_jsonl.c_str());
}

JNIEXPORT void JNICALL
Java_com_example_engine_voicejournal_tinyasr_TinyAsrNativeBridge_nativeCancel(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return;
    auto *ctx = reinterpret_cast<TinyAsrContext *>(handle);
    ctx->cancel_requested.store(true, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_example_engine_voicejournal_tinyasr_TinyAsrNativeBridge_nativeDestroyHandle(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return;
    auto *ctx = reinterpret_cast<TinyAsrContext *>(handle);
    ctx->cancel_requested.store(true, std::memory_order_relaxed);
    delete ctx;
}

} // extern "C"
