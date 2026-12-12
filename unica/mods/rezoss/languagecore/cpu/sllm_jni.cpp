// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ssch71
//
// CPU replacement for Samsung Language Core's libsllm-native.so (2.0.00.4) on
// SoCs without a usable NPU (SM8250). It keeps the JNI contract of
// com.samsung.android.offline.languagemodel.engine.sllm.SLLM and runs ss_llm_1b
// through llama.cpp: the GGUF model and per-operation LoRA adapters live in
// <apk dir>/sllm (or the ROM location if the APK was updated to /data/app),
// mapped by sllm.cfg lines "<op> <lang> <file.gguf>" (lang "*" = any language,
// file "-" = plain ss_llm_1b).
#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <unistd.h>
#include <atomic>
#include <chrono>
#include <fstream>
#include <map>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>
#include "llama.h"

#pragma clang diagnostic ignored "-Wdeprecated-declarations"
#define TAG "RezossSllmCpu"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
constexpr int kCtx = 1024;       // stock total_generation is 640
constexpr int kMaxGen = 256;     // stock max_generation
constexpr int kThreads = 4;      // Kryo 585 gold/prime cores
enum Ret { OK = 0, INTERNAL = 1, INPUT_TOO_LONG = 4, UNSUPPORTED = 6 };

std::mutex g_lock;
std::atomic<bool> g_cancel{false};
llama_model *g_model = nullptr;
llama_context *g_ctx = nullptr;
std::string g_dir;
std::map<std::string, std::string> g_cfg;                 // "op/lang" -> file
std::map<std::string, llama_adapter_lora *> g_adapters;   // file -> adapter

std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// SM8250: cpu4-6 gold, cpu7 prime; the little cores only slow ggml down.
// LC runs as a bound service, so its cpuset can be the background one (only
// little cores). ggml's workers spin-wait, so asking for more threads than
// the CPUs we may run on makes every token crawl. Pin the calling (shared
// coroutine) thread to the allowed big cores for one inference and use as
// many threads as CPUs we actually got; restore the old mask afterwards.
struct CpuPlan {
    cpu_set_t old{};
    bool pinned = false;
    int threads = 1;
    std::string desc;
    CpuPlan() {
        long n = sysconf(_SC_NPROCESSORS_CONF);
        if (sched_getaffinity(0, sizeof(old), &old) != 0) { threads = 2; desc = "affinity ?"; return; }
        cpu_set_t big; CPU_ZERO(&big);
        int nbig = 0, nall = 0;
        for (int c = 0; c < n && c < CPU_SETSIZE; c++) {
            if (!CPU_ISSET(c, &old)) continue;
            nall++;
            if (!desc.empty()) desc += ","; desc += std::to_string(c);
            if (n >= 8 && c >= n - 4) { CPU_SET(c, &big); nbig++; }
        }
        if (nbig > 0 && sched_setaffinity(0, sizeof(big), &big) == 0) {
            pinned = true;
            threads = nbig;
        } else {
            threads = nall < kThreads ? (nall > 0 ? nall : 1) : kThreads;
        }
    }
    ~CpuPlan() { if (pinned) sched_setaffinity(0, sizeof(old), &old); }
};

void load_cfg() {
    g_cfg.clear();
    std::ifstream f(g_dir + "/sllm.cfg");
    std::string op, lang, file;
    while (f >> op >> lang >> file) g_cfg[op + "/" + lang] = file;
}

llama_adapter_lora *adapter_for(const std::string &op, const std::string &lang) {
    auto it = g_cfg.find(op + "/" + lang);
    if (it == g_cfg.end()) it = g_cfg.find(op + "/*");
    if (it == g_cfg.end() || it->second == "-") return nullptr;
    auto a = g_adapters.find(it->second);
    if (a != g_adapters.end()) return a->second;
    llama_adapter_lora *ad = llama_adapter_lora_init(g_model, (g_dir + "/" + it->second).c_str());
    if (!ad) LOGE("LoRA %s failed to load", it->second.c_str());
    g_adapters[it->second] = ad;
    return ad;
}

std::vector<llama_token> tokenize(const std::string &s) {
    const llama_vocab *v = llama_model_get_vocab(g_model);
    int n = -llama_tokenize(v, s.c_str(), (int)s.size(), nullptr, 0, false, true);
    std::vector<llama_token> t(n > 0 ? n : 0);
    if (n > 0) llama_tokenize(v, s.c_str(), (int)s.size(), t.data(), n, false, true);
    return t;
}

void deliver(JNIEnv *env, jobject thiz, const std::string &text) {
    jclass cls = env->GetObjectClass(thiz);
    jmethodID started = env->GetMethodID(cls, "onDataStarted", "()V");
    jmethodID set = env->GetMethodID(cls, "onDataSet", "([B)V");
    jmethodID end = env->GetMethodID(cls, "onDataEnd", "()V");
    env->CallVoidMethod(thiz, started);
    jbyteArray b = env->NewByteArray((jsize)text.size());
    env->SetByteArrayRegion(b, 0, (jsize)text.size(), (const jbyte *)text.data());
    env->CallVoidMethod(thiz, set, b);
    env->DeleteLocalRef(b);
    env->CallVoidMethod(thiz, end);
}
}  // namespace

#define JNI(name) extern "C" JNIEXPORT
#define FN(name) Java_com_samsung_android_offline_languagemodel_engine_sllm_SLLM_##name

JNI() jint JNICALL FN(nativeInit)(JNIEnv *env, jobject, jstring filesDir, jstring apkPath, jobject) {
    std::lock_guard<std::mutex> l(g_lock);
    if (g_ctx) return OK;
    std::string apk = jstr(env, apkPath);
    g_dir = apk.substr(0, apk.rfind('/')) + "/sllm";
    if (access((g_dir + "/model.gguf").c_str(), R_OK) != 0)
        g_dir = "/system/priv-app/OfflineLanguageModel_stub/sllm";
    load_cfg();
    auto t0 = std::chrono::steady_clock::now();
    llama_backend_init();
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;
    // Read the weights into memory instead of mapping /system: a bound
    // service's file pages are the first to go under memory pressure, and
    // re-faulting them from flash costs seconds per token.
    mp.load_mode = LLAMA_LOAD_MODE_NONE;
    g_model = llama_model_load_from_file((g_dir + "/model.gguf").c_str(), mp);
    if (!g_model) { LOGE("model load failed from %s", g_dir.c_str()); return INTERNAL; }
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = kCtx; cp.n_batch = kCtx; cp.n_ubatch = 128;
    cp.n_threads = kThreads; cp.n_threads_batch = kThreads;
    g_ctx = llama_init_from_model(g_model, cp);
    if (!g_ctx) { LOGE("context init failed"); llama_model_free(g_model); g_model = nullptr; return INTERNAL; }
    long ms = (long)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    std::string cg;
    std::getline(std::ifstream("/proc/self/cpuset"), cg);
    LOGI("ss_llm_1b loaded from %s in %ld ms, %zu LoRA routes, cpuset %s", g_dir.c_str(), ms, g_cfg.size(), cg.c_str());
    return OK;
}

JNI() void JNICALL FN(nativeDeInit)(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> l(g_lock);
    for (auto &a : g_adapters) if (a.second) llama_adapter_lora_free(a.second);
    g_adapters.clear();
    if (g_ctx) llama_free(g_ctx);
    if (g_model) llama_model_free(g_model);
    g_ctx = nullptr; g_model = nullptr;
}

JNI() void JNICALL FN(nativeCancel)(JNIEnv *, jobject) { g_cancel = true; }

JNI() jobject JNICALL FN(nativeGetPipelineStatsLog)(JNIEnv *, jobject) { return nullptr; }

JNI() jint JNICALL FN(nativeGetTokenCount)(JNIEnv *env, jobject, jstring text) {
    std::lock_guard<std::mutex> l(g_lock);
    if (!g_model) return 0;
    return (jint)tokenize(jstr(env, text)).size();
}

JNI() jint JNICALL FN(nativeInference)(JNIEnv *env, jobject thiz, jstring input, jstring task, jstring locale) {
    std::lock_guard<std::mutex> l(g_lock);
    if (!g_ctx) return INTERNAL;
    g_cancel = false;
    CpuPlan cpu;
    llama_set_n_threads(g_ctx, cpu.threads, cpu.threads);
    std::string prompt = jstr(env, input), op = jstr(env, task), lang = jstr(env, locale).substr(0, 2);
    auto t0 = std::chrono::steady_clock::now();

    llama_adapter_lora *ad = adapter_for(op, lang);
    float scale = 1.0f;
    llama_set_adapters_lora(g_ctx, ad ? &ad : nullptr, ad ? 1 : 0, ad ? &scale : nullptr);
    llama_memory_clear(llama_get_memory(g_ctx), true);

    std::vector<llama_token> toks = tokenize(prompt);
    if (toks.empty()) return INTERNAL;
    if ((int)toks.size() + 8 > kCtx - kMaxGen) return INPUT_TOO_LONG;
    if (llama_decode(g_ctx, llama_batch_get_one(toks.data(), (int)toks.size())) != 0) return INTERNAL;
    auto t1 = std::chrono::steady_clock::now();

    const llama_vocab *v = llama_model_get_vocab(g_model);
    llama_sampler *smp = llama_sampler_init_greedy();
    std::string out;
    int n = 0;
    for (; n < kMaxGen && !g_cancel; n++) {
        llama_token t = llama_sampler_sample(smp, g_ctx, -1);
        if (llama_vocab_is_eog(v, t)) break;
        char buf[256];
        int k = llama_token_to_piece(v, t, buf, sizeof(buf), 0, false);
        if (k > 0) out.append(buf, k);
        if (llama_decode(g_ctx, llama_batch_get_one(&t, 1)) != 0) break;
    }
    llama_sampler_free(smp);
    auto t2 = std::chrono::steady_clock::now();
    auto ms = [](auto a, auto b) { return (long)std::chrono::duration_cast<std::chrono::milliseconds>(b - a).count(); };
    LOGI("%s/%s lora=%s cpus %s -> %d threads%s, prompt %zu tok %ld ms, gen %d tok %ld ms", op.c_str(),
         lang.c_str(), ad ? "yes" : "no", cpu.desc.c_str(), cpu.threads, cpu.pinned ? " (big)" : "",
         toks.size(), ms(t0, t1), n, ms(t1, t2));
    deliver(env, thiz, out);
    return OK;
}

JNI() jint JNICALL FN(nativeInferenceLLMV)(JNIEnv *, jobject, jstring, jstring, jstring, jobject) { return UNSUPPORTED; }
