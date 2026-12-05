// v172 — ponte JNI mínima para o whisper.cpp (Upgrade Lab / Hey Up).
#include <jni.h>
#include <string>
#include <vector>
#include <cstdio>
#include <android/log.h>
#include "whisper.h"

#define TAG "UbydWhisper"

extern "C" JNIEXPORT jlong JNICALL
Java_com_euler_catalog_assistant_WhisperLib_init(JNIEnv* env, jclass, jstring jpath) {
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    cp.flash_attn = true;   // v174: atenção "flash" — codificador bem mais rápido na CPU
    whisper_context* ctx = whisper_init_from_file_with_params(path, cp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ctx) __android_log_print(ANDROID_LOG_ERROR, TAG, "falha ao carregar o modelo");
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_euler_catalog_assistant_WhisperLib_free(JNIEnv*, jclass, jlong h) {
    if (h) whisper_free(reinterpret_cast<whisper_context*>(h));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_euler_catalog_assistant_WhisperLib_transcribe(JNIEnv* env, jclass, jlong h, jfloatArray jpcm,
                                                       jint threads, jstring jprompt, jint audioCtx) {
    auto* ctx = reinterpret_cast<whisper_context*>(h);
    if (!ctx) return env->NewStringUTF("");
    const jsize n = env->GetArrayLength(jpcm);
    std::vector<float> pcm(n);
    env->GetFloatArrayRegion(jpcm, 0, n, pcm.data());

    std::string prompt;
    if (jprompt) { const char* p = env->GetStringUTFChars(jprompt, nullptr); prompt = p; env->ReleaseStringUTFChars(jprompt, p); }

    whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wp.n_threads        = threads > 0 ? threads : 4;
    wp.language         = "pt";
    wp.translate        = false;
    wp.no_context       = true;
    wp.no_timestamps    = true;
    wp.single_segment   = false;
    wp.print_special    = false;
    wp.print_progress   = false;
    wp.print_realtime   = false;
    wp.print_timestamps = false;
    wp.suppress_blank   = true;
    wp.temperature_inc  = 0.0f;     // sem re-decodificar (mais rápido e previsível)
    wp.max_tokens       = 64;       // comando curto: limita a decodificação
    if (audioCtx > 0) wp.audio_ctx = audioCtx;
    if (!prompt.empty()) wp.initial_prompt = prompt.c_str();

    if (whisper_full(ctx, wp, pcm.data(), (int) pcm.size()) != 0) return env->NewStringUTF("");
    std::string out;
    // v174: tempos por etapa (carregar áudio / codificar / decodificar), p/ achar o gargalo no carro
    whisper_timings* tm = whisper_get_timings(ctx);
    if (tm) {
        char b[160];
        snprintf(b, sizeof b, "\x01" "enc=%.0fms dec=%.0fms batch=%.0fms prompt=%.0fms mel=%.0fms\x01",
                 tm->encode_ms, tm->decode_ms, tm->batchd_ms, tm->prompt_ms, tm->sample_ms);
        out += b;
    }
    const int ns = whisper_full_n_segments(ctx);
    for (int i = 0; i < ns; i++) { const char* t = whisper_full_get_segment_text(ctx, i); if (t) out += t; }
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_euler_catalog_assistant_WhisperLib_systemInfo(JNIEnv* env, jclass) {
    return env->NewStringUTF(whisper_print_system_info());
}
