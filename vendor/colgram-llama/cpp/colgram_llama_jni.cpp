/*
 * Pure-NEXUS v59.0 FRONTIER Zero-llama.cpp Android JNI Bridge (libcolgram_llama.so)
 *
 * ZERO llama.cpp / ggml / mtmd dependencies!
 * CRITICAL ANR FIX:
 *   nativeGetSystemInfo, nativeGetNexusStats, nativeGetModelInfo, nativeConfigureNexus,
 *   and nativeClearNexusVault NEVER acquire the generation mutex (exec_mutex_), so
 *   opening Koliti Studio while Koliti generates in background is 100% instant & deadlock-free!
 */

#include <jni.h>
#include <android/log.h>

#include "nexus_c_api.h"
#include "nexus_engine.hpp"

#include <algorithm>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#define LOG_TAG "ColgramNexusJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_backend_once;
nexus::engine::NexusEngine * g_engine = nullptr;

void ensure_backend_initialized() {
    std::call_once(g_backend_once, []() {
        g_engine = new nexus::engine::NexusEngine();
        LOGI("NEXUS v59.0 FRONTIER Pure Native Engine initialized (Zero-llama, ISA=%s)", nexus_isa_name());
    });
}

std::string jstring_to_std(JNIEnv * env, jstring s) {
    if (!env || !s) return "";
    const char * utf = env->GetStringUTFChars(s, nullptr);
    if (!utf) return "";
    std::string out(utf);
    env->ReleaseStringUTFChars(s, utf);
    return out;
}

jstring utf8_to_jstring(JNIEnv * env, const std::string & s) {
    if (!env) return nullptr;
    // Sanitize UTF-8 to valid Modified UTF-8 / BMP + surrogate pairs (safe up to 0x10FFFFu).
    std::vector<jchar> u16;
    u16.reserve(s.size());
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const uint8_t b0 = static_cast<uint8_t>(s[i]);
        uint32_t cp = 0xFFFDu;
        size_t adv = 1;
        if (b0 < 0x80u) {
            cp = b0;
            adv = 1;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < n) {
            cp = ((b0 & 0x1Fu) << 6) | (static_cast<uint8_t>(s[i + 1]) & 0x3Fu);
            adv = 2;
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < n) {
            cp = ((b0 & 0x0Fu) << 12)
                    | ((static_cast<uint8_t>(s[i + 1]) & 0x3Fu) << 6)
                    | (static_cast<uint8_t>(s[i + 2]) & 0x3Fu);
            adv = 3;
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < n) {
            cp = ((b0 & 0x07u) << 18)
                    | ((static_cast<uint8_t>(s[i + 1]) & 0x3Fu) << 12)
                    | ((static_cast<uint8_t>(s[i + 2]) & 0x3Fu) << 6)
                    | (static_cast<uint8_t>(s[i + 3]) & 0x3Fu);
            adv = 4;
        }
        i += adv;
        if (cp <= 0xFFFFu) {
            u16.push_back(static_cast<jchar>(cp));
        } else if (cp <= 0x10FFFFu) {
            cp -= 0x10000u;
            u16.push_back(static_cast<jchar>(0xD800u + (cp >> 10)));
            u16.push_back(static_cast<jchar>(0xDC00u + (cp & 0x3FFu)));
        } else {
            u16.push_back(static_cast<jchar>(0xFFFDu));
        }
    }
    return env->NewString(u16.data(), static_cast<jsize>(u16.size()));
}

std::vector<std::string> jstring_array_to_vec(JNIEnv * env, jobjectArray arr) {
    std::vector<std::string> out;
    if (!env || !arr) return out;
    const jsize n = env->GetArrayLength(arr);
    out.reserve(static_cast<size_t>(std::max<jsize>(0, n)));
    for (jsize i = 0; i < n; ++i) {
        jobject obj = env->GetObjectArrayElement(arr, i);
        if (obj) {
            out.push_back(jstring_to_std(env, static_cast<jstring>(obj)));
            env->DeleteLocalRef(obj);
        } else {
            out.emplace_back();
        }
    }
    return out;
}

jint native_init_impl(
        JNIEnv * env,
        jstring jModelPath,
        jstring jMmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn) {
    ensure_backend_initialized();
    const std::string modelPath = jstring_to_std(env, jModelPath);
    const std::string mmprojPath = jstring_to_std(env, jMmprojPath);
    std::string err;
    if (!g_engine->load_from_path(modelPath, mmprojPath, nCtx, nThreads, kvQuantBits, flashAttn != JNI_FALSE, &err)) {
        LOGE("nativeInit failed: %s", err.c_str());
        return -1;
    }
    LOGI("nativeInit OK: %s", g_engine->get_model_info_string().c_str());
    return 0;
}

jint native_init_from_fd_impl(
        JNIEnv * env,
        jint fd,
        jlong offset,
        jlong length,
        jstring jMmprojPath,
        jint nCtx,
        jint nThreads,
        jint kvQuantBits,
        jboolean flashAttn) {
    ensure_backend_initialized();
    const std::string mmprojPath = jstring_to_std(env, jMmprojPath);
    std::string err;
    const uint64_t offU = offset >= 0 ? static_cast<uint64_t>(offset) : 0ULL;
    const uint64_t lenU = length >= 0 ? static_cast<uint64_t>(length) : 0ULL;
    if (!g_engine->load_from_fd(static_cast<int>(fd), offU, lenU, mmprojPath, nCtx, nThreads, kvQuantBits, flashAttn != JNI_FALSE, &err)) {
        LOGE("nativeInitFromFd failed: %s", err.c_str());
        return -1;
    }
    LOGI("nativeInitFromFd OK: %s", g_engine->get_model_info_string().c_str());
    return 0;
}

jint generate_dispatch(
        JNIEnv * env,
        jstring jSessionId,
        jstring jSystemPrompt,
        jobjectArray jHistoryPairs,
        jstring jUserPrompt,
        jobjectArray jImagePaths,
        jint maxTokens,
        jint thinkSoftLimit,
        jint thinkHardLimit,
        jfloat temperature,
        jfloat topP,
        jint topK,
        jfloat minP,
        jint repeatPenalty100,
        jfloat presencePenalty,
        jfloat dryMultiplier,
        jboolean enableThinking,
        jobject jCallback) {
    ensure_backend_initialized();
    const std::string sysPrompt = jstring_to_std(env, jSystemPrompt);
    const std::string userPrompt = jstring_to_std(env, jUserPrompt);
    const std::vector<std::string> rawHistory = jstring_array_to_vec(env, jHistoryPairs);
    const std::vector<std::string> rawBitmaps = jstring_array_to_vec(env, jImagePaths);
    const bool hadVision = !rawBitmaps.empty();

    std::vector<std::pair<std::string, std::string>> history;
    for (size_t i = 0; i + 1 < rawHistory.size(); i += 2) {
        history.emplace_back(rawHistory[i], rawHistory[i + 1]);
    }

    nexus::engine::SamplingParams sp;
    sp.session_id = jstring_to_std(env, jSessionId);
    sp.max_tokens = std::max<int32_t>(32, static_cast<int32_t>(maxTokens));
    sp.think_soft_limit = static_cast<int32_t>(thinkSoftLimit);
    sp.think_hard_limit = static_cast<int32_t>(thinkHardLimit);
    sp.temperature = static_cast<float>(temperature);
    sp.top_p = static_cast<float>(topP);
    sp.top_k = static_cast<int32_t>(topK);
    sp.min_p = (minP >= 0.0f) ? static_cast<float>(minP) : 0.04f;
    sp.repeat_penalty = (repeatPenalty100 > 100) ? (static_cast<float>(repeatPenalty100) / 100.0f) : 1.0f;
    sp.presence_penalty = presencePenalty >= 0.0f ? static_cast<float>(presencePenalty) : 0.85f;
    sp.dry_multiplier = dryMultiplier >= 0.0f ? static_cast<float>(dryMultiplier) : 0.65f;
    sp.enable_thinking = (enableThinking != JNI_FALSE);

    jmethodID onTokenMethod = nullptr;
    if (jCallback != nullptr) {
        jclass cbCls = env->GetObjectClass(jCallback);
        if (cbCls != nullptr) {
            onTokenMethod = env->GetMethodID(cbCls, "onToken", "(Ljava/lang/String;)Z");
            env->DeleteLocalRef(cbCls);
        }
    }

    auto cb = [&](const std::string & chunk) -> bool {
        if (!jCallback || !onTokenMethod) return true;
        jstring js = utf8_to_jstring(env, chunk);
        const jboolean keep = env->CallBooleanMethod(jCallback, onTokenMethod, js);
        if (js) env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return keep != JNI_FALSE;
    };

    std::string timings;
    std::string err;
    const int32_t rc = g_engine->generate(sysPrompt, history, userPrompt, rawBitmaps, sp, cb, &timings, &err);
    if (!hadVision) {
        if (rc == 0) LOGI("%s", timings.c_str());
    }
    if (rc < 0) {
        LOGE("generate failed rc=%d err=%s", rc, err.c_str());
    }
    return static_cast<jint>(rc);
}

}  // namespace

extern "C" {

// 100% LOCK-FREE: safe to call from Android Main UI thread during active generation!
JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetSystemInfo(JNIEnv * env, jclass /*clazz*/) {
    std::string info = std::string("NEXUS v59.0 FRONTIER Pure Native (Zero-llama) | ") + nexus_isa_name() + " | big.LITTLE dynamic";
    return utf8_to_jstring(env, info);
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeConfigureNexus(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring jVaultDir,
        jboolean samEnabled,
        jboolean guardEnabled,
        jboolean diskVaultEnabled,
        jint maxVaultMb) {
    try {
        ensure_backend_initialized();
        g_engine->configure_nexus(
                jstring_to_std(env, jVaultDir),
                samEnabled != JNI_FALSE,
                guardEnabled != JNI_FALSE,
                diskVaultEnabled != JNI_FALSE,
                static_cast<int32_t>(maxVaultMb));
    } catch (...) {}
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeClearNexusVault(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        g_engine->clear_vault();
    } catch (...) {}
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetNexusStats(JNIEnv * env, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        return utf8_to_jstring(env, g_engine->get_stats_string());
    } catch (...) {
        return utf8_to_jstring(env, "NEXUS v59");
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeInit(
        JNIEnv * env, jclass /*clazz*/,
        jstring jModelPath, jstring jMmprojPath,
        jint nCtx, jint nThreads, jint kvQuantBits, jboolean flashAttn) {
    try {
        return native_init_impl(env, jModelPath, jMmprojPath, nCtx, nThreads, kvQuantBits, flashAttn);
    } catch (const std::exception & e) {
        LOGE("nativeInit exception: %s", e.what());
        return -99;
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd(
        JNIEnv * env, jclass /*clazz*/,
        jint fd, jlong offset, jlong length, jstring jMmprojPath,
        jint nCtx, jint nThreads, jint kvQuantBits, jboolean flashAttn) {
    try {
        return native_init_from_fd_impl(env, fd, offset, length, jMmprojPath, nCtx, nThreads, kvQuantBits, flashAttn);
    } catch (const std::exception & e) {
        LOGE("nativeInitFromFd exception: %s", e.what());
        return -99;
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeWarmUpPrompt(
        JNIEnv * env, jclass /*clazz*/, jstring jSystemPrompt) {
    try {
        ensure_backend_initialized();
        return static_cast<jint>(g_engine->warm_up_prompt(jstring_to_std(env, jSystemPrompt)));
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetModelInfo(JNIEnv * env, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        return utf8_to_jstring(env, g_engine->get_model_info_string());
    } catch (...) {
        return utf8_to_jstring(env, "");
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGenerate(
        JNIEnv * env, jclass /*clazz*/,
        jstring jSystemPrompt, jstring jUserPrompt, jobjectArray jImagePaths,
        jint maxTokens, jfloat temperature, jfloat topP, jint repeatPenalty100,
        jboolean enableThinking, jobject jCallback) {
    try {
        return generate_dispatch(env, nullptr, jSystemPrompt, nullptr, jUserPrompt, jImagePaths,
                maxTokens, -1, -1, temperature, topP, 20, -1.0f, repeatPenalty100, -1.0f, -1.0f,
                enableThinking, jCallback);
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGenerateWithHistory(
        JNIEnv * env, jclass /*clazz*/,
        jstring jSystemPrompt, jobjectArray jHistoryPairs, jstring jUserPrompt, jobjectArray jImagePaths,
        jint maxTokens, jfloat temperature, jfloat topP, jint repeatPenalty100,
        jboolean enableThinking, jobject jCallback) {
    try {
        return generate_dispatch(env, nullptr, jSystemPrompt, jHistoryPairs, jUserPrompt, jImagePaths,
                maxTokens, -1, -1, temperature, topP, 20, -1.0f, repeatPenalty100, -1.0f, -1.0f,
                enableThinking, jCallback);
    } catch (...) {
        return -99;
    }
}

JNIEXPORT jint JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGenerateEx(
        JNIEnv * env, jclass /*clazz*/,
        jstring jSessionId, jstring jSystemPrompt, jobjectArray jHistoryPairs, jstring jUserPrompt,
        jobjectArray jImagePaths, jint maxTokens, jint thinkSoftLimit, jint thinkHardLimit,
        jfloat temperature, jfloat topP, jfloat minP, jint topK, jint repeatPenalty100,
        jfloat presencePenalty, jfloat dryMultiplier, jboolean enableThinking, jobject jCallback) {
    try {
        return generate_dispatch(env, jSessionId, jSystemPrompt, jHistoryPairs, jUserPrompt, jImagePaths,
                maxTokens, thinkSoftLimit, thinkHardLimit, temperature, topP, topK, minP, repeatPenalty100,
                presencePenalty, dryMultiplier, enableThinking, jCallback);
    } catch (...) {
        return -99;
    }
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeClearMemory(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        g_engine->clear_turn_memory();
    } catch (...) {}
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeCancel(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        if (g_engine) g_engine->request_cancel();
    } catch (...) {}
}

JNIEXPORT void JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeUnload(JNIEnv * /*env*/, jclass /*clazz*/) {
    try {
        if (g_engine) g_engine->unload();
    } catch (...) {}
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetLastError(JNIEnv * env, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        return utf8_to_jstring(env, g_engine->get_last_error());
    } catch (...) {
        return utf8_to_jstring(env, "");
    }
}

JNIEXPORT jstring JNICALL
Java_org_colgram_core_ColgramNativeLlama_nativeGetLastTimings(JNIEnv * env, jclass /*clazz*/) {
    try {
        ensure_backend_initialized();
        return utf8_to_jstring(env, g_engine->get_last_timings());
    } catch (...) {
        return utf8_to_jstring(env, "");
    }
}

}  // extern "C"
