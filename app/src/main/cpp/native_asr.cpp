#include <jni.h>
#include <android/log.h>
#include <tinyasr.h>
#include <tinylid.h>

#include <cstdio>
#include <fstream>
#include <iterator>
#include <mutex>
#include <string>
#include <algorithm>
#include <vector>

#define LOG_TAG "AndiVoNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static tinyasr_models* g_models = nullptr;
static TinylidModel* g_lid = nullptr;
static std::mutex g_mutex;

static std::vector<uint8_t> read_file(const std::string& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) return {};
    return std::vector<uint8_t>(std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>());
}

static jstring to_java(JNIEnv* env, const std::string& value) {
    return env->NewStringUTF(value.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_ir_mehrdad32_andivo_NativeAsr_nativeInit(
    JNIEnv* env, jobject /* thiz */, jstring asr_path, jstring vad_path, jstring lid_path) {
    const char* asr_chars = env->GetStringUTFChars(asr_path, nullptr);
    const char* vad_chars = env->GetStringUTFChars(vad_path, nullptr);
    const char* lid_chars = env->GetStringUTFChars(lid_path, nullptr);
    const std::string asr(asr_chars ? asr_chars : "");
    const std::string vad(vad_chars ? vad_chars : "");
    const std::string lid(lid_chars ? lid_chars : "");
    if (asr_chars) env->ReleaseStringUTFChars(asr_path, asr_chars);
    if (vad_chars) env->ReleaseStringUTFChars(vad_path, vad_chars);
    if (lid_chars) env->ReleaseStringUTFChars(lid_path, lid_chars);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_models && g_lid) return nullptr;

    char error[512] = {};
    g_models = tinyasr_load_file(asr.c_str(), vad.c_str(), error, sizeof(error));
    if (!g_models) {
        const std::string message = std::string("TinyASR load failed: ") + error;
        LOGE("%s", message.c_str());
        return to_java(env, message);
    }

    const auto lid_bytes = read_file(lid);
    if (lid_bytes.empty()) {
        tinyasr_free(g_models);
        g_models = nullptr;
        return to_java(env, "TinyLID model file is missing or empty");
    }
    g_lid = tinylid_load(lid_bytes.data(), lid_bytes.size());
    if (!g_lid) {
        tinyasr_free(g_models);
        g_models = nullptr;
        return to_java(env, "TinyLID model could not be loaded");
    }

    const auto vad_bytes = read_file(vad);
    if (vad_bytes.empty() || tinylid_set_vad(g_lid, vad_bytes.data(), vad_bytes.size()) != 0) {
        tinylid_free(g_lid);
        tinyasr_free(g_models);
        g_lid = nullptr;
        g_models = nullptr;
        return to_java(env, "Silero VAD could not be initialized for language detection");
    }

    tinyasr_set_threads(g_models, 2);
    tinylid_set_threads(g_lid, 1);
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_ir_mehrdad32_andivo_NativeAsr_nativeTranscribe(
    JNIEnv* env, jobject /* thiz */, jfloatArray input) {
    if (!input) return to_java(env, "ERROR:No audio buffer");
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_models || !g_lid) return to_java(env, "ERROR:ASR engine is not initialized");

    const jsize length = env->GetArrayLength(input);
    if (length <= 0) return to_java(env, "ERROR:No audio was captured");
    std::vector<float> audio(static_cast<size_t>(length));
    env->GetFloatArrayRegion(input, 0, length, audio.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return to_java(env, "ERROR:Could not read audio samples");
    }

    std::vector<float> speech(audio.size());
    const int64_t speech_count = tinylid_speech(g_lid, audio.data(), audio.size(), speech.data());
    const float* detect_audio = audio.data();
    size_t detect_count = audio.size();
    if (speech_count > 0) {
        detect_audio = speech.data();
        detect_count = static_cast<size_t>(speech_count);
    }

    char language[32] = "fa";
    float probability = 0.0f;
    const int detected = tinylid_detect(
        g_lid, detect_audio, detect_count, "fa,en", language, sizeof(language), &probability);
    if (detected != 1 || probability < 0.20f) {
        std::snprintf(language, sizeof(language), "%s", "fa");
    }

    char error[512] = {};
    tinyasr_file* file = tinyasr_file_new(g_models, language, 4, error, sizeof(error));
    if (!file) {
        const std::string message = std::string("TinyASR session failed: ") + error;
        return to_java(env, "ERROR:" + message);
    }

    // Feed bounded chunks and drain completed pieces between pushes. This is the
    // documented file API usage and avoids holding the entire recording in the
    // recognizer's pending-input queue.
    constexpr size_t kPushChunkSamples = 5 * 16'000;
    std::string output;
    size_t pushed = 0;
    auto drain_ready = [&]() {
        while (const char* result = tinyasr_file_next(file)) {
            if (!output.empty()) output.push_back('\n');
            output.append(result);
        }
    };

    while (pushed < audio.size()) {
        const size_t count = std::min(kPushChunkSamples, audio.size() - pushed);
        tinyasr_file_push(file, audio.data() + pushed, count);
        pushed += count;
        drain_ready();
    }

    tinyasr_file_finish(file);
    drain_ready();
    tinyasr_file_free(file);

    __android_log_print(ANDROID_LOG_INFO, LOG_TAG,
        "Transcription input: %.2f seconds, %zu samples, language=%s, speech_samples=%lld",
        static_cast<double>(audio.size()) / 16000.0, audio.size(), language,
        static_cast<long long>(speech_count));

    if (output.empty()) return to_java(env, "ERROR:No transcription returned");
    return to_java(env, output);
}
