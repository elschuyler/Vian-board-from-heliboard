// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <iterator>
#include <string>
#include <vector>

#include "RHVoice.h"
#include "utf8.h"

namespace {

constexpr const char* kTag = "JNI_RHVoice";

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kTag, __VA_ARGS__)

struct SynthContext {
    JNIEnv* env = nullptr;
    jobject callback = nullptr;
    jmethodID onSampleRate = nullptr;
    jmethodID onAudioSamples = nullptr;
    jbyteArray pcmBuffer = nullptr;
    jsize pcmBufferCapacity = 0;
    std::vector<jbyte> stagingBytes;
    bool stopped = false;
    bool callbackError = false;
};

int cb_set_sample_rate(int sample_rate, void* user_data) {
    auto* ctx = static_cast<SynthContext*>(user_data);
    if (!ctx || !ctx->env || !ctx->callback || !ctx->onSampleRate || ctx->stopped) {
        return 0;
    }
    jboolean ok = ctx->env->CallBooleanMethod(
        ctx->callback,
        ctx->onSampleRate,
        static_cast<jint>(sample_rate)
    );
    if (ctx->env->ExceptionCheck()) {
        ctx->env->ExceptionClear();
        ctx->callbackError = true;
        return 0;
    }
    if (!ok) {
        ctx->stopped = true;
        return 0;
    }
    return 1;
}

int cb_play_speech(const short* samples, unsigned int count, void* user_data) {
    auto* ctx = static_cast<SynthContext*>(user_data);
    if (!ctx || !ctx->env || !ctx->callback || !ctx->onAudioSamples || ctx->stopped || ctx->callbackError) {
        return 0;
    }
    if (!samples || count == 0) {
        return 1;
    }

    const jsize byteCount = static_cast<jsize>(count) * 2;
    if (byteCount <= 0) {
        return 1;
    }

    if (!ctx->pcmBuffer || ctx->pcmBufferCapacity < byteCount) {
        if (ctx->pcmBuffer) {
            ctx->env->DeleteLocalRef(ctx->pcmBuffer);
            ctx->pcmBuffer = nullptr;
            ctx->pcmBufferCapacity = 0;
        }
        jbyteArray newArray = ctx->env->NewByteArray(byteCount);
        if (!newArray) {
            if (ctx->env->ExceptionCheck()) {
                ctx->env->ExceptionClear();
            }
            ctx->callbackError = true;
            return 0;
        }
        ctx->pcmBuffer = newArray;
        ctx->pcmBufferCapacity = byteCount;
    }

    ctx->stagingBytes.resize(static_cast<size_t>(byteCount));
    for (unsigned int i = 0; i < count; ++i) {
        const uint16_t u = static_cast<uint16_t>(samples[i]);
        ctx->stagingBytes[2 * i] = static_cast<jbyte>(u & 0xFFu);
        ctx->stagingBytes[2 * i + 1] = static_cast<jbyte>((u >> 8) & 0xFFu);
    }

    ctx->env->SetByteArrayRegion(ctx->pcmBuffer, 0, byteCount, ctx->stagingBytes.data());
    if (ctx->env->ExceptionCheck()) {
        ctx->env->ExceptionClear();
        ctx->callbackError = true;
        return 0;
    }

    jboolean keepGoing = ctx->env->CallBooleanMethod(
        ctx->callback,
        ctx->onAudioSamples,
        ctx->pcmBuffer,
        byteCount
    );
    if (ctx->env->ExceptionCheck()) {
        ctx->env->ExceptionClear();
        ctx->callbackError = true;
        return 0;
    }
    if (!keepGoing) {
        ctx->stopped = true;
        return 0;
    }
    return 1;
}

void cb_done(void* /* user_data */) {
    // Required non-null callback in RHVoice_callbacks.
}

void throwIllegalState(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exCls = env->FindClass("java/lang/IllegalStateException");
    if (exCls) {
        env->ThrowNew(exCls, message);
        env->DeleteLocalRef(exCls);
    }
}

std::string jstringToStdUtf8(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const jsize len = env->GetStringLength(jstr);
    if (len <= 0) return {};
    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (!chars) return {};
    std::string out;
    out.reserve(static_cast<size_t>(len) * 2);
    try {
        utf8::utf16to8(chars, chars + len, std::back_inserter(out));
    } catch (...) {
        out.clear();
    }
    env->ReleaseStringChars(jstr, chars);
    return out;
}

const char* genderToString(RHVoice_voice_gender gender) {
    switch (gender) {
        case RHVoice_voice_gender_male:
            return "male";
        case RHVoice_voice_gender_female:
            return "female";
        default:
            return "unknown";
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_helium314_keyboard_tts_RhVoiceNativeBridge_nativeCreateEngine(
    JNIEnv* env,
    jobject /* this */,
    jstring jDataPath,
    jstring jConfigPath
) {
    if (!jDataPath || !jConfigPath) {
        throwIllegalState(env, "Missing data or config path");
        return 0L;
    }

    const std::string dataPath = jstringToStdUtf8(env, jDataPath);
    const std::string configPath = jstringToStdUtf8(env, jConfigPath);
    if (dataPath.empty() || configPath.empty()) {
        throwIllegalState(env, "Empty data or config path");
        return 0L;
    }

    RHVoice_init_params params{};
    params.data_path = dataPath.c_str();
    params.config_path = configPath.c_str();
    params.resource_paths = nullptr;
    params.options = 0; // Lazy voice loading (no RHVoice_preload_voices)
    params.callbacks.set_sample_rate = &cb_set_sample_rate;
    params.callbacks.play_speech = &cb_play_speech;
    params.callbacks.done = &cb_done;

    RHVoice_tts_engine engine = RHVoice_new_tts_engine(&params);
    if (!engine) {
        LOGW("RHVoice_new_tts_engine returned null");
        throwIllegalState(env, "RHVoice engine initialization failed");
        return 0L;
    }

    const unsigned int voiceCount = RHVoice_get_number_of_voices(engine);
    LOGI("RHVoice engine created (voices=%u, version=%s)", voiceCount, RHVoice_get_version());
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT void JNICALL
Java_helium314_keyboard_tts_RhVoiceNativeBridge_nativeDestroyEngine(
    JNIEnv* /* env */,
    jobject /* this */,
    jlong enginePtr
) {
    if (enginePtr == 0L) return;
    auto* engine = reinterpret_cast<RHVoice_tts_engine>(enginePtr);
    RHVoice_delete_tts_engine(engine);
    LOGI("RHVoice engine destroyed");
}

JNIEXPORT jobjectArray JNICALL
Java_helium314_keyboard_tts_RhVoiceNativeBridge_nativeGetVoices(
    JNIEnv* env,
    jobject /* this */,
    jlong enginePtr
) {
    jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;

    if (enginePtr == 0L) {
        jobjectArray empty = env->NewObjectArray(0, stringClass, nullptr);
        env->DeleteLocalRef(stringClass);
        return empty;
    }

    auto* engine = reinterpret_cast<RHVoice_tts_engine>(enginePtr);
    const unsigned int count = RHVoice_get_number_of_voices(engine);
    const RHVoice_voice_info* voices = RHVoice_get_voices(engine);

    jobjectArray result = env->NewObjectArray(static_cast<jsize>(count), stringClass, nullptr);
    if (!result || !voices) {
        env->DeleteLocalRef(stringClass);
        return result;
    }

    for (unsigned int i = 0; i < count; ++i) {
        const char* name = voices[i].name ? voices[i].name : "";
        const char* lang = voices[i].language ? voices[i].language : "";
        const char* country = voices[i].country ? voices[i].country : "";
        const char* gender = genderToString(voices[i].gender);
        std::string entry = std::string(name) + "|" + lang + "|" + country + "|" + gender;
        jstring jEntry = env->NewStringUTF(entry.c_str());
        if (jEntry) {
            env->SetObjectArrayElement(result, static_cast<jsize>(i), jEntry);
            env->DeleteLocalRef(jEntry);
        }
    }

    env->DeleteLocalRef(stringClass);
    return result;
}

JNIEXPORT jint JNICALL
Java_helium314_keyboard_tts_RhVoiceNativeBridge_nativeSynthesize(
    JNIEnv* env,
    jobject /* this */,
    jlong enginePtr,
    jstring jText,
    jstring jVoiceProfile,
    jdouble relativeRate,
    jdouble relativePitch,
    jboolean isSsml,
    jobject callback
) {
    if (enginePtr == 0L || !jText || !jVoiceProfile || !callback) {
        LOGE("Invalid argument in nativeSynthesize");
        return -1;
    }

    const std::string utf8Text = jstringToStdUtf8(env, jText);
    if (utf8Text.empty()) {
        return 0;
    }

    const std::string voiceProfile = jstringToStdUtf8(env, jVoiceProfile);
    if (voiceProfile.empty()) {
        LOGE("Empty voice profile in nativeSynthesize");
        return -1;
    }

    jclass cbClass = env->GetObjectClass(callback);
    if (!cbClass) {
        return -1;
    }
    jmethodID onSampleRate = env->GetMethodID(cbClass, "onSampleRate", "(I)Z");
    jmethodID onAudioSamples = env->GetMethodID(cbClass, "onAudioSamples", "([BI)Z");
    env->DeleteLocalRef(cbClass);
    if (!onSampleRate || !onAudioSamples) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("Missing callback methods on SynthesisStreamCallback");
        return -1;
    }

    SynthContext ctx;
    ctx.env = env;
    ctx.callback = callback;
    ctx.onSampleRate = onSampleRate;
    ctx.onAudioSamples = onAudioSamples;

    RHVoice_synth_params synthParams{};
    synthParams.voice_profile = voiceProfile.c_str();
    synthParams.absolute_rate = 0.0;
    synthParams.absolute_pitch = 0.0;
    synthParams.absolute_volume = 0.0;
    synthParams.relative_rate = std::max(0.25, std::min(3.0, static_cast<double>(relativeRate)));
    synthParams.relative_pitch = std::max(0.5, std::min(2.0, static_cast<double>(relativePitch)));
    synthParams.relative_volume = 1.0;
    synthParams.punctuation_mode = RHVoice_punctuation_default;
    synthParams.punctuation_list = nullptr;
    synthParams.capitals_mode = RHVoice_capitals_default;
    synthParams.flags = 0;

    auto* engine = reinterpret_cast<RHVoice_tts_engine>(enginePtr);
    const RHVoice_message_type msgType = isSsml ? RHVoice_message_ssml : RHVoice_message_text;
    RHVoice_message msg = RHVoice_new_message(
        engine,
        utf8Text.c_str(),
        static_cast<unsigned int>(utf8Text.size()),
        msgType,
        &synthParams,
        &ctx
    );

    if (!msg) {
        LOGW("RHVoice_new_message failed (voice=%s, ssml=%d)", voiceProfile.c_str(), isSsml ? 1 : 0);
        return -1;
    }

    const int speakOk = RHVoice_speak(msg);
    RHVoice_delete_message(msg);

    if (ctx.pcmBuffer) {
        env->DeleteLocalRef(ctx.pcmBuffer);
        ctx.pcmBuffer = nullptr;
    }

    if (ctx.stopped) {
        return 1; // Cancelled mid-utterance
    }
    if (ctx.callbackError || speakOk == 0) {
        LOGW("RHVoice_speak failed (speakOk=%d, cbErr=%d)", speakOk, ctx.callbackError ? 1 : 0);
        return -1;
    }
    return 0;
}

} // extern "C"
