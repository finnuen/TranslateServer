// JNI bridge between TranslateServer's Kotlin engine and llama.cpp.
//
// One native Engine owns one loaded model and one context. Generation is
// serialized by a mutex, because a single KV cache cannot serve two requests
// at once. Tokens are handed to Kotlin as raw UTF-8 bytes: a token can end in
// the middle of a multi-byte character, so Kotlin (not this layer) decides
// when a complete character has arrived.
//
// Two performance decisions live here:
//  - arm64 builds target ARMv8.2-A with dot-product + fp16 (tools/build-native.ps1),
//    which enables llama.cpp's repacked Q4_K/Q6_K GEMM kernels. A HWCAP check
//    at load refuses a phone without dot-product with a clear message instead
//    of executing an illegal instruction.
//  - Threads run on one pool pinned to the fastest CPU cluster when cpufreq is
//    readable (4 big cores on a 4+4 phone, etc.). Separate batch and decode
//    pools were measured much slower: the idle pool polls for work and eight
//    prefill threads including little cores wait on the slowest core.
//
// Prompt prefix reuse: a built-in model's prompt is shared_prefix + suffix.
// The prefix (the long manga instructions for Hy-MT2, the PFML3 opening for
// PLaMo) is evaluated once into the KV cache and kept there; each segment or
// request only prefills its suffix, then removes positions >= prefix length
// before returning. A prompt without a shared prefix clears the cache as before.
//
// Hy-MT2 and PLaMo additionally run nativeGenerateBatch: up to eight segments
// are prefilled in one llama_process call on separate KV sequences and decoded
// in parallel, one token per sequence per step (much higher decode throughput
// and a fraction of the per-segment prefill latency).

#include <jni.h>
#include <android/log.h>

#if defined(__aarch64__)
#include <sys/auxv.h>
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1UL << 20)
#endif
#endif

#include "ggml-cpu.h"
#include "llama.h"

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {

std::once_flag g_backend_once;
std::mutex g_error_mutex;
std::string g_last_error;

// Stats for the most recent nativeGenerate call on this thread, in doubles:
//   [0] generated tokens (excluding EOG and stop tokens)
//   [1] decode seconds (the generation loop; excludes prompt prefill)
//   [2] prompt tokens actually evaluated this call (suffix only when the
//       shared prefix was already cached)
//   [3] prefill seconds (evaluating those prompt tokens)
// The JNI caller reads these right after a successful generate while it still
// holds the engine lock, so a thread-local slot needs no extra locking.
struct LastStats {
    double generated_tokens = 0.0;
    double decode_seconds = 0.0;
    double prompt_tokens = 0.0;
    double prefill_seconds = 0.0;
};
thread_local LastStats t_last_stats;

double seconds_between(const std::chrono::steady_clock::time_point & start,
                       const std::chrono::steady_clock::time_point & end) {
    return std::chrono::duration_cast<std::chrono::duration<double>>(end - start).count();
}

void set_error(const std::string & message) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = message;
}

std::string get_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

void log_callback(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr) return;
    int priority = ANDROID_LOG_DEBUG;
    if (level == GGML_LOG_LEVEL_ERROR) priority = ANDROID_LOG_ERROR;
    else if (level == GGML_LOG_LEVEL_WARN) priority = ANDROID_LOG_WARN;
    __android_log_print(priority, "LlamaCpp", "%s", text);
}

struct Engine {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_batch_ext * batch = nullptr;
    int n_ctx = 0;
    int n_ctx_seq = 0;
    int n_batch = 1024;

    // Sequence layout. A single-sequence engine (custom models) has
    // max_seqs == 1 and caches its prefix in sequence 0. Hy-MT2 and PLaMo run
    // batch translation: max_seqs == 9, sequences 0..7 are working slots and
    // sequence 8 holds the cached prompt prefix.
    int max_seqs = 1;
    int n_working = 1;
    int prefix_seq = 0;

    ggml_threadpool * tp_decode = nullptr;
    ggml_threadpool * tp_batch = nullptr;
    int n_threads = 1;
    int n_threads_batch = 1;

    // Shared-prefix KV cache: positions [0, cached_prefix.size()) stay in the
    // context between calls. prefix_cached is false whenever the memory holds
    // something else (a full prompt or a failed cleanup).
    std::vector<llama_token> cached_prefix;
    bool prefix_cached = false;

    std::mutex mutex;
};

std::string token_piece(const llama_vocab * vocab, llama_token token, bool special) {
    char buffer[4096];
    int32_t n = llama_token_to_piece(vocab, token, buffer, sizeof(buffer), 0, special);
    if (n >= 0) return std::string(buffer, n);
    // A negative result is the buffer size still needed.
    int32_t needed = -n;
    if (needed <= 0 || needed > (1 << 20)) return std::string();
    std::vector<char> big(static_cast<size_t>(needed));
    int32_t got = llama_token_to_piece(vocab, token, big.data(), needed, 0, special);
    if (got <= 0) return std::string();
    return std::string(big.data(), got);
}

std::string read_bytes(JNIEnv * env, jbyteArray array) {
    if (array == nullptr) return std::string();
    jsize len = env->GetArrayLength(array);
    std::string out(static_cast<size_t>(len), '\0');
    if (len > 0) env->GetByteArrayRegion(array, 0, len, reinterpret_cast<jbyte *>(&out[0]));
    return out;
}

jbyteArray to_bytes(JNIEnv * env, const std::string & text) {
    jbyteArray out = env->NewByteArray(static_cast<jsize>(text.size()));
    if (out == nullptr) return nullptr;
    if (!text.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(text.size()),
                                reinterpret_cast<const jbyte *>(text.data()));
    }
    return out;
}

bool tokenize_text(const llama_vocab * vocab, const std::string & text,
                   bool add_special, bool parse_special,
                   std::vector<llama_token> & out) {
    out.clear();
    if (text.empty()) return true;
    int32_t n = llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()),
                               nullptr, 0, add_special, parse_special);
    if (n < 0) n = -n;
    if (n <= 0) return true;
    std::vector<llama_token> buffer(static_cast<size_t>(n));
    int32_t got = llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()),
                                 buffer.data(), n, add_special, parse_special);
    if (got < 0) return false;
    buffer.resize(static_cast<size_t>(got));
    out = std::move(buffer);
    return true;
}

// ---- CPU topology ----------------------------------------------------------

struct CpuEntry {
    int id;
    long max_mhz;
};

bool read_cpu_online(int cpu) {
    if (cpu == 0) return true; // cpu0 is always online and has no online file on many kernels
    char path[128];
    std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/online", cpu);
    FILE * file = std::fopen(path, "r");
    if (file == nullptr) return true;
    int value = 1;
    if (std::fscanf(file, "%d", &value) != 1) value = 1;
    std::fclose(file);
    return value != 0;
}

long read_cpu_max_mhz(int cpu) {
    static const char * names[] = {"scaling_max_freq", "cpuinfo_max_freq"};
    for (const char * name : names) {
        char path[160];
        std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/%s", cpu, name);
        FILE * file = std::fopen(path, "r");
        if (file == nullptr) continue;
        long khz = 0;
        bool ok = std::fscanf(file, "%ld", &khz) == 1 && khz > 0;
        std::fclose(file);
        if (ok) return khz / 1000;
    }
    return 0;
}

std::vector<CpuEntry> read_cpu_topology() {
    std::vector<CpuEntry> cpus;
    for (int cpu = 0; cpu < GGML_MAX_N_THREADS; ++cpu) {
        long mhz = read_cpu_max_mhz(cpu);
        if (mhz <= 0) continue;
        if (!read_cpu_online(cpu)) continue;
        cpus.push_back({cpu, mhz});
    }
    return cpus;
}

// Picks [n] CPUs, the fastest cluster first, then the next-fastest cores.
// "Fastest cluster" means within 85% of the top clock: a 2.2 GHz big core and
// a 1.8 GHz little core differ by more, while two big tiers (2.8 / 2.4 GHz)
// stay together. If cpufreq is unreadable this returns empty and threads use
// the kernel's default affinity.
std::vector<int> pick_cpus(const std::vector<CpuEntry> & cpus, int n) {
    if (cpus.empty() || n <= 0) return {};
    long max_mhz = 0;
    for (const CpuEntry & cpu : cpus) max_mhz = std::max(max_mhz, cpu.max_mhz);
    std::vector<CpuEntry> sorted = cpus;
    std::sort(sorted.begin(), sorted.end(), [max_mhz](const CpuEntry & a, const CpuEntry & b) {
        bool a_fast = a.max_mhz * 100 >= max_mhz * 85;
        bool b_fast = b.max_mhz * 100 >= max_mhz * 85;
        if (a_fast != b_fast) return a_fast > b_fast;
        if (a.max_mhz != b.max_mhz) return a.max_mhz > b.max_mhz;
        return a.id < b.id;
    });
    int take = std::min(n, static_cast<int>(sorted.size()));
    std::vector<int> ids;
    ids.reserve(static_cast<size_t>(take));
    for (int i = 0; i < take; ++i) ids.push_back(sorted[static_cast<size_t>(i)].id);
    std::sort(ids.begin(), ids.end());
    return ids;
}

ggml_threadpool * create_threadpool(int n_threads, const std::vector<int> & cpus) {
    if (n_threads <= 0) return nullptr;
    ggml_threadpool_params params = ggml_threadpool_params_default(n_threads);
    if (!cpus.empty()) {
        for (int id : cpus) {
            if (id >= 0 && id < GGML_MAX_N_THREADS) params.cpumask[id] = true;
        }
        params.strict_cpu = false; // every worker may run on any selected core
    }
    return ggml_threadpool_new(&params);
}

std::string join_cpus(const std::vector<int> & cpus) {
    std::string out;
    for (size_t i = 0; i < cpus.size(); ++i) {
        if (i > 0) out += ",";
        out += std::to_string(cpus[i]);
    }
    return out;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeInit(JNIEnv *, jobject) {
    std::call_once(g_backend_once, [] {
        llama_log_set(log_callback, nullptr);
        llama_backend_init();
    });
}

extern "C" JNIEXPORT jstring JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeLastError(JNIEnv * env, jobject) {
    std::string error = get_error();
    return env->NewStringUTF(error.c_str());
}

// Loads a GGUF file, creates the context and attaches CPU thread pools.
// Returns a handle, or 0 on failure (the reason is in nativeLastError).
extern "C" JNIEXPORT jlong JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeLoad(
        JNIEnv * env, jobject, jstring path, jint n_ctx, jint n_threads, jint n_threads_batch,
        jint n_seq_max) {
    std::call_once(g_backend_once, [] {
        llama_log_set(log_callback, nullptr);
        llama_backend_init();
    });

#if defined(__aarch64__)
    // The library is compiled for ARMv8.2-A + dotprod + fp16. A phone from
    // before that extension would SIGILL in the first matrix multiply; say so
    // instead of crashing.
    if ((getauxval(AT_HWCAP) & HWCAP_ASIMDDP) == 0) {
        set_error("This phone's CPU lacks ARMv8.2 dot-product support, which this build requires. "
                  "A 64-bit phone from 2018 or newer is needed.");
        return 0;
    }
#endif

    const char * utf_path = env->GetStringUTFChars(path, nullptr);
    if (utf_path == nullptr) {
        set_error("Could not read the model path.");
        return 0;
    }
    std::string model_path(utf_path);
    env->ReleaseStringUTFChars(path, utf_path);

    auto * engine = new Engine();
    engine->n_ctx = std::max(512, static_cast<int>(n_ctx));
    engine->n_batch = 1024;
    int seqs = std::max(1, std::min(static_cast<int>(n_seq_max), 16));

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0;
    engine->model = llama_model_load_from_file(model_path.c_str(), model_params);
    if (engine->model == nullptr) {
        set_error("Could not load the GGUF file. It may be incomplete, corrupt, or not supported by llama.cpp.");
        delete engine;
        return 0;
    }

    engine->vocab = llama_model_get_vocab(engine->model);
    int train_ctx = llama_model_n_ctx_train(engine->model);
    if (train_ctx > 0 && engine->n_ctx > train_ctx) engine->n_ctx = train_ctx;

    int decode_threads = std::max(1, static_cast<int>(n_threads));
    int batch_threads = std::max(1, static_cast<int>(n_threads_batch));
    // Benchmarks on a 4+4 big.LITTLE phone: one thread pool pinned to the big
    // cores is much faster than two pools (a batch pool on all eight cores and
    // a decode pool on four); the idle pool's workers poll for work and steal
    // cycles from the active one, and eight-way prefill waits on little cores.
    // Both decode and prefill use the same pool of the smaller requested size.
    decode_threads = std::min(decode_threads, batch_threads);
    batch_threads = decode_threads;
    std::vector<CpuEntry> topology = read_cpu_topology();
    std::vector<int> decode_cpus;
    if (!topology.empty()) {
        int available = static_cast<int>(topology.size());
        decode_threads = std::min(decode_threads, available);
        batch_threads = decode_threads;
        decode_cpus = pick_cpus(topology, decode_threads);
    }
    engine->n_threads = decode_threads;
    engine->n_threads_batch = decode_threads;

    llama_context_params context_params = llama_context_default_params();
    context_params.n_ctx = static_cast<uint32_t>(engine->n_ctx);
    // n_batch is the logical batch limit (one prefill can hold a whole page of
    // suffixes); n_ubatch is the physical graph batch. Only a handful of
    // output logits are ever needed, so the logits buffer stays small.
    context_params.n_batch = static_cast<uint32_t>(engine->n_batch);
    context_params.n_ubatch = 256;
    context_params.n_seq_max = static_cast<uint32_t>(seqs);
    // llama_context sizes its first logits buffer to max(n_outputs, n_seq_max),
    // so n_outputs_max must be at least the sequence count even though only one
    // output per working sequence is ever requested.
    context_params.n_outputs_max = static_cast<uint32_t>(seqs);
    context_params.n_outputs_max_per_seq = 1;
    context_params.n_threads = decode_threads;
    context_params.n_threads_batch = batch_threads;
    context_params.no_perf = true;
    engine->ctx = llama_init_from_model(engine->model, context_params);
    if (engine->ctx == nullptr) {
        set_error("The model loaded, but its context could not be created. The phone may be low on memory.");
        llama_model_free(engine->model);
        delete engine;
        return 0;
    }
    engine->n_ctx = static_cast<int>(llama_n_ctx(engine->ctx));
    engine->max_seqs = seqs;
    engine->n_working = seqs > 1 ? seqs - 1 : 1;
    engine->prefix_seq = seqs > 1 ? seqs - 1 : 0;
    engine->n_ctx_seq = static_cast<int>(llama_n_ctx_seq(engine->ctx));

    if (!decode_cpus.empty()) {
        engine->tp_decode = create_threadpool(decode_threads, decode_cpus);
        if (engine->tp_decode != nullptr) {
            // One pool for both modes; see the benchmark note above.
            llama_attach_threadpool(engine->ctx, engine->tp_decode, engine->tp_decode);
        }
    }

    engine->batch = llama_batch_ext_init(engine->ctx);
    if (engine->batch == nullptr) {
        set_error("Could not allocate the inference batch.");
        if (engine->tp_decode != nullptr || engine->tp_batch != nullptr) llama_detach_threadpool(engine->ctx);
        llama_free(engine->ctx);
        if (engine->tp_decode != nullptr) ggml_threadpool_free(engine->tp_decode);
        if (engine->tp_batch != nullptr) ggml_threadpool_free(engine->tp_batch);
        llama_model_free(engine->model);
        delete engine;
        return 0;
    }

    char description[256] = {0};
    llama_model_desc(engine->model, description, sizeof(description));
    __android_log_print(ANDROID_LOG_INFO, "TranslateServer",
                        "model loaded: %s (n_ctx=%d, threads=%d on [%s], layers=%d, dotprod=%d)",
                        description, engine->n_ctx,
                        engine->n_threads, join_cpus(decode_cpus).c_str(),
                        llama_model_n_layer(engine->model),
                        ggml_cpu_has_dotprod());
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeFree(JNIEnv *, jobject, jlong handle) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(engine->mutex);
        if (engine->batch != nullptr) llama_batch_ext_free(engine->batch);
        if (engine->ctx != nullptr) {
            if (engine->tp_decode != nullptr || engine->tp_batch != nullptr) llama_detach_threadpool(engine->ctx);
            llama_free(engine->ctx);
        }
        if (engine->tp_decode != nullptr) ggml_threadpool_free(engine->tp_decode);
        if (engine->tp_batch != nullptr) ggml_threadpool_free(engine->tp_batch);
        if (engine->model != nullptr) llama_model_free(engine->model);
        engine->batch = nullptr;
        engine->ctx = nullptr;
        engine->model = nullptr;
        engine->tp_decode = nullptr;
        engine->tp_batch = nullptr;
        engine->cached_prefix.clear();
        engine->prefix_cached = false;
    }
    delete engine;
}

// Applies the GGUF's embedded chat template (or the supplied template) to the
// messages. Returns null when llama.cpp does not recognise the template.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeFormatChat(
        JNIEnv * env, jobject, jlong handle, jbyteArray template_bytes,
        jobjectArray roles, jobjectArray contents, jboolean add_assistant) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine == nullptr) return nullptr;

    std::string custom_template = read_bytes(env, template_bytes);
    const char * tmpl = nullptr;
    if (template_bytes != nullptr) {
        tmpl = custom_template.c_str();
    } else {
        tmpl = llama_model_chat_template(engine->model, nullptr);
    }
    if (tmpl == nullptr) return nullptr;

    jsize count = env->GetArrayLength(roles);
    std::vector<std::string> role_storage;
    std::vector<std::string> content_storage;
    std::vector<llama_chat_message> messages;
    role_storage.reserve(static_cast<size_t>(count));
    content_storage.reserve(static_cast<size_t>(count));
    messages.reserve(static_cast<size_t>(count));

    for (jsize i = 0; i < count; ++i) {
        auto role = static_cast<jstring>(env->GetObjectArrayElement(roles, i));
        auto content = static_cast<jbyteArray>(env->GetObjectArrayElement(contents, i));
        if (role == nullptr || content == nullptr) continue;
        const char * utf_role = env->GetStringUTFChars(role, nullptr);
        if (utf_role != nullptr) {
            role_storage.emplace_back(utf_role);
            env->ReleaseStringUTFChars(role, utf_role);
        } else {
            role_storage.emplace_back("user");
        }
        content_storage.push_back(read_bytes(env, content));
        env->DeleteLocalRef(role);
        env->DeleteLocalRef(content);
    }
    for (size_t i = 0; i < role_storage.size(); ++i) {
        messages.push_back({role_storage[i].c_str(), content_storage[i].c_str()});
    }

    int32_t length = llama_chat_apply_template(
            tmpl, messages.data(), messages.size(), add_assistant == JNI_TRUE, nullptr, 0);
    if (length < 0) return nullptr;
    std::string formatted(static_cast<size_t>(length) + 1, '\0');
    int32_t written = llama_chat_apply_template(
            tmpl, messages.data(), messages.size(), add_assistant == JNI_TRUE,
            &formatted[0], static_cast<int32_t>(formatted.size()));
    if (written < 0) return nullptr;
    formatted.resize(static_cast<size_t>(written));
    return to_bytes(env, formatted);
}

// Generates at most max_tokens tokens. Returns null on success or an error
// message. Each piece is offered to listener.onToken(byte[]); returning false
// from it stops generation cleanly.
//
// prompt_bytes is the full prompt. When shared_prefix_bytes is non-null and
// prompt_bytes begins with it, the prefix is tokenized separately and kept in
// the KV cache; only the suffix is prefilled per call. The KV cache is trimmed
// back to the prefix on every exit path.
extern "C" JNIEXPORT jstring JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeGenerate(
        JNIEnv * env, jobject, jlong handle, jbyteArray prompt_bytes, jbyteArray shared_prefix_bytes,
        jint max_tokens, jfloat temperature, jint top_k, jfloat top_p,
        jfloat min_p, jfloat repeat_penalty, jint repeat_last_n,
        jbyteArray stop_a, jbyteArray stop_b, jboolean add_special,
        jboolean parse_special, jobject listener) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine == nullptr) return env->NewStringUTF("The model is not loaded.");

    std::lock_guard<std::mutex> lock(engine->mutex);
    t_last_stats = LastStats{};
    if (engine->max_seqs > 1) {
        return env->NewStringUTF("Internal error: a batched model was called through single generation.");
    }
    const llama_vocab * vocab = engine->vocab;
    llama_context * ctx = engine->ctx;
    llama_memory_t memory = llama_get_memory(ctx);

    std::string prompt = read_bytes(env, prompt_bytes);
    std::vector<std::string> stops;
    if (stop_a != nullptr) stops.push_back(read_bytes(env, stop_a));
    if (stop_b != nullptr) stops.push_back(read_bytes(env, stop_b));
    stops.erase(std::remove_if(stops.begin(), stops.end(),
                               [](const std::string & s) { return s.empty(); }),
                stops.end());

    // Decide whether the prompt has a usable shared prefix and tokenize.
    bool shared_ok = false;
    std::vector<llama_token> prefix_tokens;
    std::vector<llama_token> suffix_tokens;
    std::vector<llama_token> full_tokens;
    if (shared_prefix_bytes != nullptr) {
        std::string shared_prefix = read_bytes(env, shared_prefix_bytes);
        if (!shared_prefix.empty() && shared_prefix.size() < prompt.size() &&
            prompt.compare(0, shared_prefix.size(), shared_prefix) == 0) {
            std::string suffix = prompt.substr(shared_prefix.size());
            if (!tokenize_text(vocab, shared_prefix, add_special == JNI_TRUE,
                               parse_special == JNI_TRUE, prefix_tokens)) {
                return env->NewStringUTF("The prompt prefix could not be tokenized.");
            }
            if (!tokenize_text(vocab, suffix, false, parse_special == JNI_TRUE, suffix_tokens)) {
                return env->NewStringUTF("The prompt suffix could not be tokenized.");
            }
            shared_ok = !prefix_tokens.empty() && !suffix_tokens.empty();
        }
    }
    if (!shared_ok) {
        prefix_tokens.clear();
        suffix_tokens.clear();
        if (!tokenize_text(vocab, prompt, add_special == JNI_TRUE,
                           parse_special == JNI_TRUE, full_tokens)) {
            return env->NewStringUTF("The prompt could not be tokenized.");
        }
        if (full_tokens.empty()) return env->NewStringUTF("The prompt produced no tokens.");
    }

    const int prefix_len = shared_ok ? static_cast<int>(prefix_tokens.size()) : 0;
    const int suffix_len = shared_ok ? static_cast<int>(suffix_tokens.size())
                                     : static_cast<int>(full_tokens.size());
    const int total_prompt = prefix_len + suffix_len;
    const int n_ctx = engine->n_ctx;
    if (total_prompt >= n_ctx) {
        return env->NewStringUTF("The prompt is longer than the model's context window.");
    }
    int limit = max_tokens <= 0 ? 512 : static_cast<int>(max_tokens);
    limit = std::min(limit, n_ctx - total_prompt);
    if (limit <= 0) return env->NewStringUTF("No room is left for generated tokens.");

    jclass listener_class = env->GetObjectClass(listener);
    jmethodID on_token = env->GetMethodID(listener_class, "onToken", "([B)Z");
    if (on_token == nullptr) return env->NewStringUTF("Internal error: token listener is missing.");

    // On a shared-prefix exit, drop the suffix and generated tokens so the
    // prefix stays cached for the next segment. If partial removal is not
    // supported, clear everything and mark the prefix cache invalid.
    // Single-sequence engines cache the prefix in sequence 0; a multi-sequence
    // Hy-MT2/PLaMo engine keeps its prefix in the last sequence instead (batch path).
    const int cache_seq = engine->prefix_seq;
    struct PrefixCleanup {
        Engine * engine;
        int seq;
        int prefix_len;
        bool active;
        ~PrefixCleanup() {
            if (!active) return;
            llama_memory_t mem = llama_get_memory(engine->ctx);
            if (!llama_memory_seq_rm(mem, seq, prefix_len, -1)) {
                llama_memory_clear(mem, true);
                engine->prefix_cached = false;
                engine->cached_prefix.clear();
            }
        }
    } cleanup{engine, cache_seq, prefix_len, shared_ok};

    if (!shared_ok) {
        engine->prefix_cached = false;
        engine->cached_prefix.clear();
        llama_memory_clear(memory, true);
        llama_synchronize(ctx);
    } else {
        bool valid = engine->prefix_cached && engine->cached_prefix == prefix_tokens;
        if (valid) {
            llama_pos pos_max = llama_memory_seq_pos_max(memory, cache_seq);
            if (pos_max >= prefix_len) {
                if (!llama_memory_seq_rm(memory, cache_seq, prefix_len, -1)) valid = false;
            }
            if (valid && llama_memory_seq_pos_max(memory, cache_seq) != prefix_len - 1) {
                // The cache must hold exactly positions [0, prefix_len).
                valid = false;
            }
        }
        if (!valid) {
            engine->prefix_cached = false;
            engine->cached_prefix.clear();
            llama_memory_clear(memory, true);
            llama_synchronize(ctx);
        }
    }

    auto run_batch = [&](const std::vector<llama_token> & toks, int seq, int start_pos,
                         bool logits_on_last) -> int32_t {
        constexpr int32_t BUILD_FAILED = -100000;
        size_t offset = 0;
        while (offset < toks.size()) {
            size_t chunk = std::min(static_cast<size_t>(engine->n_batch), toks.size() - offset);
            llama_batch_ext_clear(engine->batch);
            for (size_t j = 0; j < chunk; ++j) {
                int32_t idx = llama_batch_ext_add_token(engine->batch, seq, toks[offset + j]);
                if (idx < 0) return BUILD_FAILED;
                llama_pos pos = static_cast<llama_pos>(start_pos + offset + j);
                llama_batch_ext_set_pos(engine->batch, idx, &pos);
                bool output = logits_on_last && (offset + j + 1 == toks.size());
                llama_batch_ext_set_output_logits(engine->batch, idx, output);
            }
            int32_t rc = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch);
            if (rc != 0) return rc;
            offset += chunk;
        }
        return 0;
    };

    // Prefill what is actually needed: the whole prompt normally, or only the
    // suffix when the shared prefix is already in the KV cache.
    const auto prefill_start = std::chrono::steady_clock::now();
    int prompt_processed = 0;
    int n_past = 0;
    if (shared_ok) {
        bool need_prefix = !(engine->prefix_cached && engine->cached_prefix == prefix_tokens);
        if (need_prefix) {
            // Mark the prefix's last token as an output even though its logits
            // are unused: the small logits buffer is sized for outputs >= 1.
            int32_t rc = run_batch(prefix_tokens, cache_seq, 0, true);
            if (rc == -100000) return env->NewStringUTF("Could not build the prompt batch.");
            if (rc != 0) {
                char message[160];
                std::snprintf(message, sizeof(message),
                              "The model failed while reading the prompt prefix (code %d).", rc);
                return env->NewStringUTF(message);
            }
            engine->cached_prefix = prefix_tokens;
            engine->prefix_cached = true;
            prompt_processed += prefix_len;
        }
        // The working output of a single-sequence request always lives in seq 0.
        int32_t rc = run_batch(suffix_tokens, 0, prefix_len, true);
        if (rc == -100000) return env->NewStringUTF("Could not build the prompt batch.");
        if (rc != 0) {
            char message[160];
            std::snprintf(message, sizeof(message),
                          "The model failed while reading the prompt (code %d).", rc);
            return env->NewStringUTF(message);
        }
        prompt_processed += suffix_len;
        n_past = prefix_len + suffix_len;
    } else {
        int32_t rc = run_batch(full_tokens, 0, 0, true);
        if (rc == -100000) return env->NewStringUTF("Could not build the prompt batch.");
        if (rc != 0) {
            char message[160];
            std::snprintf(message, sizeof(message),
                          "The model failed while reading the prompt (code %d).", rc);
            return env->NewStringUTF(message);
        }
        prompt_processed = suffix_len;
        n_past = suffix_len;
    }
    const auto prefill_end = std::chrono::steady_clock::now();

    llama_sampler_chain_params chain_params = llama_sampler_chain_default_params();
    chain_params.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(chain_params);
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        if (repeat_penalty > 0.0f && repeat_last_n > 0) {
            llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                    llama_vocab_n_tokens(vocab), repeat_last_n, repeat_penalty, 0.0f, 0.0f));
        }
        if (top_k > 0) llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
        if (top_p > 0.0f && top_p < 1.0f) {
            llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
        }
        if (min_p > 0.0f) llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    std::string error;
    int generated = 0;
    const auto generation_start = std::chrono::steady_clock::now();
    for (int step = 0; step < limit; ++step) {
        llama_token token = llama_sampler_sample(chain, ctx, -1);
        if (llama_vocab_is_eog(vocab, token)) break;

        std::string raw = token_piece(vocab, token, true);

        // Stop strings are checked against the raw token text, so special
        // tokens such as "<|plamo:tag|>" are found as well as ordinary text.
        bool stopped = false;
        size_t cut = std::string::npos;
        for (const std::string & stop : stops) {
            size_t at = raw.find(stop);
            if (at != std::string::npos) {
                stopped = true;
                cut = std::min(cut, at);
            }
        }

        std::string piece = token_piece(vocab, token, false);
        if (stopped) {
            if (cut != std::string::npos && cut > 0 && raw == piece && cut < piece.size()) {
                std::string prefix = piece.substr(0, cut);
                if (!prefix.empty()) {
                    jbyteArray array = to_bytes(env, prefix);
                    if (array == nullptr) { error = "Out of memory."; break; }
                    env->CallBooleanMethod(listener, on_token, array);
                    env->DeleteLocalRef(array);
                }
            }
            break;
        }
        ++generated;

        if (!piece.empty()) {
            jbyteArray array = to_bytes(env, piece);
            if (array == nullptr) { error = "Out of memory."; break; }
            jboolean keep_going = env->CallBooleanMethod(listener, on_token, array);
            env->DeleteLocalRef(array);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                error = "The token callback failed.";
                break;
            }
            if (keep_going == JNI_FALSE) break;
        }

        if (step + 1 >= limit || n_past >= n_ctx) break;

        // Feed the sampled token back so the next token has context.
        llama_batch_ext_clear(engine->batch);
        int32_t idx = llama_batch_ext_add_token(engine->batch, 0, token);
        if (idx < 0) { error = "Could not build the token batch."; break; }
        llama_pos pos = static_cast<llama_pos>(n_past);
        llama_batch_ext_set_pos(engine->batch, idx, &pos);
        llama_batch_ext_set_output_logits(engine->batch, idx, true);
        int32_t rc = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch);
        if (rc != 0) {
            char message[160];
            std::snprintf(message, sizeof(message),
                          "The model failed while generating (code %d).", rc);
            error = message;
            break;
        }
        ++n_past;
    }

    const auto generation_end = std::chrono::steady_clock::now();
    t_last_stats.generated_tokens = static_cast<double>(generated);
    t_last_stats.decode_seconds = seconds_between(generation_start, generation_end);
    t_last_stats.prompt_tokens = static_cast<double>(prompt_processed);
    t_last_stats.prefill_seconds = seconds_between(prefill_start, prefill_end);

    llama_sampler_free(chain);
    if (!error.empty()) return env->NewStringUTF(error.c_str());
    return nullptr;
}

// Batched translation for Hy-MT2 and PLaMo. Each prompt is sharedPrefix + suffix; the
// prefix lives in KV sequence prefix_seq and working sequences 0..n_working-1
// each get a copy. Up to n_working segments have their suffixes prefilled in
// one llama_process call and are then generated in parallel, one token per
// active sequence per decode step. Tokens reach Kotlin in segment order:
// segment 0 streams live and later segments (already generated while waiting)
// are buffered and flushed in order.
extern "C" JNIEXPORT jstring JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeGenerateBatch(
        JNIEnv * env, jobject, jlong handle, jbyteArray shared_prefix_bytes,
        jobjectArray prompts_array, jint max_tokens, jfloat temperature, jint top_k,
        jfloat top_p, jfloat min_p, jfloat repeat_penalty, jint repeat_last_n,
        jbyteArray stop_a, jbyteArray stop_b, jboolean add_special, jboolean parse_special,
        jobject listener) {
    auto * engine = reinterpret_cast<Engine *>(handle);
    if (engine == nullptr) return env->NewStringUTF("The model is not loaded.");
    if (engine->max_seqs <= 1) return env->NewStringUTF("This model is not configured for batched generation.");

    std::lock_guard<std::mutex> lock(engine->mutex);
    t_last_stats = LastStats{};
    const llama_vocab * vocab = engine->vocab;
    llama_context * ctx = engine->ctx;
    llama_memory_t memory = llama_get_memory(ctx);

    std::string prefix_text = read_bytes(env, shared_prefix_bytes);
    if (prefix_text.empty()) return env->NewStringUTF("Batched generation needs a shared prompt prefix.");
    std::vector<llama_token> prefix_tokens;
    if (!tokenize_text(vocab, prefix_text, add_special == JNI_TRUE, parse_special == JNI_TRUE, prefix_tokens) ||
        prefix_tokens.empty()) {
        return env->NewStringUTF("The prompt prefix could not be tokenized.");
    }

    jsize count = prompts_array == nullptr ? 0 : env->GetArrayLength(prompts_array);
    if (count <= 0) return env->NewStringUTF("No segments to translate.");
    std::vector<std::vector<llama_token>> suffixes;
    suffixes.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jbyteArray>(env->GetObjectArrayElement(prompts_array, i));
        if (item == nullptr) return env->NewStringUTF("A segment prompt is missing.");
        std::string prompt = read_bytes(env, item);
        env->DeleteLocalRef(item);
        if (prompt.size() <= prefix_text.size() ||
            prompt.compare(0, prefix_text.size(), prefix_text) != 0) {
            return env->NewStringUTF("A segment prompt does not start with the shared prefix.");
        }
        std::vector<llama_token> suffix;
        if (!tokenize_text(vocab, prompt.substr(prefix_text.size()), false, parse_special == JNI_TRUE, suffix) ||
            suffix.empty()) {
            return env->NewStringUTF("A segment prompt could not be tokenized.");
        }
        suffixes.push_back(std::move(suffix));
    }

    std::vector<std::string> stops;
    if (stop_a != nullptr) stops.push_back(read_bytes(env, stop_a));
    if (stop_b != nullptr) stops.push_back(read_bytes(env, stop_b));
    stops.erase(std::remove_if(stops.begin(), stops.end(),
                               [](const std::string & s) { return s.empty(); }),
                stops.end());

    const int P = static_cast<int>(prefix_tokens.size());
    const int n_ctx_seq = engine->n_ctx_seq;
    std::vector<int> limits(static_cast<size_t>(count));
    for (int i = 0; i < static_cast<int>(count); ++i) {
        int S = static_cast<int>(suffixes[static_cast<size_t>(i)].size());
        if (P + S >= n_ctx_seq) {
            char message[160];
            std::snprintf(message, sizeof(message),
                          "Segment %d is longer than this model's context window allows.", i + 1);
            return env->NewStringUTF(message);
        }
        int lim = max_tokens <= 0 ? 512 : static_cast<int>(max_tokens);
        lim = std::min(lim, n_ctx_seq - P - S);
        if (lim <= 0) {
            char message[160];
            std::snprintf(message, sizeof(message), "No room is left for translating segment %d.", i + 1);
            return env->NewStringUTF(message);
        }
        limits[static_cast<size_t>(i)] = lim;
    }

    jclass listener_class = env->GetObjectClass(listener);
    jmethodID m_start = env->GetMethodID(listener_class, "onSegmentStart", "(I)V");
    jmethodID m_token = env->GetMethodID(listener_class, "onToken", "(I[B)Z");
    jmethodID m_end = env->GetMethodID(listener_class, "onSegmentEnd", "(I)V");
    if (m_start == nullptr || m_token == nullptr || m_end == nullptr) {
        return env->NewStringUTF("Internal error: batch listener methods are missing.");
    }

    const int prefix_seq = engine->prefix_seq;
    const int n_working = engine->n_working;

    // Removes only the working sequences used by the current group (a
    // sequence that was never populated is left alone), leaving prefix_seq.
    bool clear_failed = false;
    int used_working = 0;
    auto clean_used = [&]() -> bool {
        int n = used_working;
        used_working = 0;
        if (n <= 0) return !clear_failed;
        bool ok = true;
        for (int s = 0; s < n; ++s) {
            if (!llama_memory_seq_rm(memory, s, 0, -1)) { ok = false; break; }
        }
        if (!ok) {
            llama_memory_clear(memory, true);
            engine->prefix_cached = false;
            engine->cached_prefix.clear();
            clear_failed = true;
        }
        return ok;
    };
    struct BatchCleanup {
        Engine * engine;
        int * used;
        ~BatchCleanup() {
            int n = *used;
            if (n <= 0) return;
            llama_memory_t mem = llama_get_memory(engine->ctx);
            bool ok = true;
            for (int s = 0; s < n; ++s) {
                if (!llama_memory_seq_rm(mem, s, 0, -1)) { ok = false; break; }
            }
            *used = 0;
            if (!ok) {
                llama_memory_clear(mem, true);
                engine->prefix_cached = false;
                engine->cached_prefix.clear();
            }
        }
    } final_cleanup{engine, &used_working};

    struct SamplerList {
        std::vector<llama_sampler *> chains;
        ~SamplerList() {
            for (llama_sampler * chain : chains) {
                if (chain != nullptr) llama_sampler_free(chain);
            }
        }
    };

    int prompt_processed = 0;
    long long generated_total = 0;
    double prefill_seconds = 0.0;
    double decode_seconds = 0.0;
    bool cancelled = false;
    std::string failure;

    int base = 0;
    while (base < static_cast<int>(count) && !cancelled && failure.empty()) {
        // Keep a group inside one physical ubatch (256 tokens) so every
        // segment's last-token logits come from a single llama_process call.
        // A single unusually long suffix is allowed through on its own.
        int G = 0;
        int suffix_total = 0;
        while (G < n_working && base + G < static_cast<int>(count)) {
            int S = static_cast<int>(suffixes[static_cast<size_t>(base + G)].size());
            if (G > 0 && suffix_total + S > 256) break;
            suffix_total += S;
            ++G;
        }

        // Ensure the prefix is in its cache sequence, evaluating it once.
        bool prefix_valid = engine->prefix_cached && engine->cached_prefix == prefix_tokens &&
                            llama_memory_seq_pos_max(memory, prefix_seq) == P - 1;
        if (!prefix_valid) {
            engine->prefix_cached = false;
            engine->cached_prefix.clear();
            llama_memory_clear(memory, true);
            llama_synchronize(ctx);
            const auto pstart = std::chrono::steady_clock::now();
            size_t offset = 0;
            while (offset < prefix_tokens.size()) {
                size_t chunk = std::min(static_cast<size_t>(engine->n_batch), prefix_tokens.size() - offset);
                llama_batch_ext_clear(engine->batch);
                for (size_t j = 0; j < chunk; ++j) {
                    int32_t idx = llama_batch_ext_add_token(engine->batch, prefix_seq, prefix_tokens[offset + j]);
                    if (idx < 0) { failure = "Could not build the prompt batch."; break; }
                    llama_pos pos = static_cast<llama_pos>(offset + j);
                    llama_batch_ext_set_pos(engine->batch, idx, &pos);
                    llama_batch_ext_set_output_logits(engine->batch, idx, offset + j + 1 == prefix_tokens.size());
                }
                if (!failure.empty()) break;
                int32_t rc = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch);
                if (rc != 0) {
                    char message[160];
                    std::snprintf(message, sizeof(message),
                                  "The model failed while reading the prompt prefix (code %d).", rc);
                    failure = message;
                    break;
                }
                offset += chunk;
            }
            prefill_seconds += seconds_between(pstart, std::chrono::steady_clock::now());
            if (!failure.empty()) break;
            engine->cached_prefix = prefix_tokens;
            engine->prefix_cached = true;
            prompt_processed += P;
        }

        // Give every working sequence its own copy of the prefix KV.
        used_working = G;
        for (int s = 0; s < G; ++s) {
            llama_memory_seq_cp(memory, prefix_seq, s, 0, -1);
        }

        // One prefill call for all suffixes in the group.
        llama_batch_ext_clear(engine->batch);
        std::vector<int32_t> prefill_out(static_cast<size_t>(G), -1);
        for (int s = 0; s < G; ++s) {
            const auto & toks = suffixes[static_cast<size_t>(base + s)];
            for (size_t j = 0; j < toks.size(); ++j) {
                int32_t idx = llama_batch_ext_add_token(engine->batch, s, toks[j]);
                if (idx < 0) { failure = "Could not build the prompt batch."; break; }
                llama_pos pos = static_cast<llama_pos>(P + static_cast<int>(j));
                llama_batch_ext_set_pos(engine->batch, idx, &pos);
                bool output = (j + 1 == toks.size());
                llama_batch_ext_set_output_logits(engine->batch, idx, output);
                if (output) prefill_out[static_cast<size_t>(s)] = idx;
            }
            if (!failure.empty()) break;
        }
        if (!failure.empty()) break;
        const auto group_prefill_start = std::chrono::steady_clock::now();
        int32_t prefill_rc = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch);
        prefill_seconds += seconds_between(group_prefill_start, std::chrono::steady_clock::now());
        if (prefill_rc != 0) {
            char message[160];
            std::snprintf(message, sizeof(message),
                          "The model failed while reading the segments (code %d).", prefill_rc);
            failure = message;
            break;
        }
        prompt_processed += suffix_total;

        // One sampler chain per sequence: private RNG and repetition state.
        SamplerList samplers;
        samplers.chains.resize(static_cast<size_t>(G), nullptr);
        for (int s = 0; s < G; ++s) {
            llama_sampler_chain_params chain_params = llama_sampler_chain_default_params();
            chain_params.no_perf = true;
            llama_sampler * chain = llama_sampler_chain_init(chain_params);
            if (temperature <= 0.0f) {
                llama_sampler_chain_add(chain, llama_sampler_init_greedy());
            } else {
                if (repeat_penalty > 0.0f && repeat_last_n > 0) {
                    llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                            llama_vocab_n_tokens(vocab), repeat_last_n, repeat_penalty, 0.0f, 0.0f));
                }
                if (top_k > 0) llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
                if (top_p > 0.0f && top_p < 1.0f) {
                    llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
                }
                if (min_p > 0.0f) llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p, 1));
                llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
                llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
            }
            samplers.chains[static_cast<size_t>(s)] = chain;
        }

        struct SeqState {
            bool done = false;
            llama_token pending = 0;
            int generated = 0;
            int n_past = 0;
        };
        std::vector<SeqState> state(static_cast<size_t>(G));
        for (int s = 0; s < G; ++s) {
            SeqState & q = state[static_cast<size_t>(s)];
            q.n_past = P + static_cast<int>(suffixes[static_cast<size_t>(base + s)].size());
            q.pending = llama_sampler_sample(samplers.chains[static_cast<size_t>(s)], ctx,
                                             prefill_out[static_cast<size_t>(s)]);
        }

        // Ordered delivery: segment 0 streams live; later segments buffer
        // their pieces until every earlier segment has ended, then flush.
        std::vector<std::vector<std::string>> buffered(static_cast<size_t>(G));
        std::vector<bool> done_flags(static_cast<size_t>(G), false);
        int direct = 0;
        bool direct_started = false;
        auto call_start = [&](int gs) -> bool {
            env->CallVoidMethod(listener, m_start, base + gs);
            if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
            return true;
        };
        auto call_piece = [&](int gs, const std::string & piece) -> bool {
            jbyteArray arr = to_bytes(env, piece);
            if (arr == nullptr) return false;
            jboolean keep = env->CallBooleanMethod(listener, m_token, base + gs, arr);
            env->DeleteLocalRef(arr);
            if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
            return keep == JNI_TRUE;
        };
        auto call_end = [&](int gs) -> bool {
            env->CallVoidMethod(listener, m_end, base + gs);
            if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
            return true;
        };
        auto advance_direct = [&]() -> bool {
            while (direct < G) {
                if (!direct_started) {
                    if (!call_start(direct)) return false;
                    direct_started = true;
                    for (const std::string & piece : buffered[static_cast<size_t>(direct)]) {
                        if (!call_piece(direct, piece)) return false;
                    }
                    buffered[static_cast<size_t>(direct)].clear();
                }
                if (!done_flags[static_cast<size_t>(direct)]) return true;
                if (!call_end(direct)) return false;
                ++direct;
                direct_started = false;
            }
            return true;
        };
        auto emit_piece = [&](int gs, const std::string & piece) -> bool {
            if (gs == direct && direct_started) return call_piece(gs, piece);
            if (gs >= direct) {
                buffered[static_cast<size_t>(gs)].push_back(piece);
                return true;
            }
            return true;
        };

        if (!advance_direct()) { cancelled = true; break; }

        const auto decode_start = std::chrono::steady_clock::now();
        while (!cancelled && failure.empty()) {
            llama_batch_ext_clear(engine->batch);
            std::vector<int> fed;
            std::vector<int32_t> fed_idx(static_cast<size_t>(G), -1);
            for (int s = 0; s < G && !cancelled && failure.empty(); ++s) {
                SeqState & q = state[static_cast<size_t>(s)];
                if (q.done) continue;
                llama_token token = q.pending;
                if (llama_vocab_is_eog(vocab, token)) {
                    q.done = true;
                    done_flags[static_cast<size_t>(s)] = true;
                    if (!advance_direct()) cancelled = true;
                    continue;
                }
                std::string raw = token_piece(vocab, token, true);
                bool stopped = false;
                size_t cut = std::string::npos;
                for (const std::string & stop : stops) {
                    size_t at = raw.find(stop);
                    if (at != std::string::npos) {
                        stopped = true;
                        cut = std::min(cut, at);
                    }
                }
                std::string piece = token_piece(vocab, token, false);
                if (stopped) {
                    if (cut != std::string::npos && cut > 0 && raw == piece && cut < piece.size()) {
                        if (!emit_piece(s, piece.substr(0, cut))) { cancelled = true; break; }
                    }
                    q.done = true;
                    done_flags[static_cast<size_t>(s)] = true;
                    if (!advance_direct()) cancelled = true;
                    continue;
                }
                ++q.generated;
                ++generated_total;
                if (!piece.empty() && !emit_piece(s, piece)) { cancelled = true; break; }
                if (q.generated >= limits[static_cast<size_t>(base + s)] || q.n_past >= n_ctx_seq) {
                    q.done = true;
                    done_flags[static_cast<size_t>(s)] = true;
                    if (!advance_direct()) cancelled = true;
                    continue;
                }
                int32_t idx = llama_batch_ext_add_token(engine->batch, s, token);
                if (idx < 0) { failure = "Could not build the token batch."; break; }
                llama_pos pos = static_cast<llama_pos>(q.n_past);
                llama_batch_ext_set_pos(engine->batch, idx, &pos);
                llama_batch_ext_set_output_logits(engine->batch, idx, true);
                ++q.n_past;
                fed.push_back(s);
                fed_idx[static_cast<size_t>(s)] = idx;
            }
            if (cancelled || !failure.empty()) break;
            if (fed.empty()) break;
            int32_t rc = llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch);
            if (rc != 0) {
                char message[160];
                std::snprintf(message, sizeof(message),
                              "The model failed while generating (code %d).", rc);
                failure = message;
                break;
            }
            for (int s : fed) {
                state[static_cast<size_t>(s)].pending = llama_sampler_sample(
                        samplers.chains[static_cast<size_t>(s)], ctx, fed_idx[static_cast<size_t>(s)]);
            }
        }
        decode_seconds += seconds_between(decode_start, std::chrono::steady_clock::now());
        if (cancelled || !failure.empty()) break;
        if (!advance_direct()) { cancelled = true; break; }

        clean_used();
        base += G;
    }

    t_last_stats.generated_tokens = static_cast<double>(generated_total);
    t_last_stats.decode_seconds = decode_seconds;
    t_last_stats.prompt_tokens = static_cast<double>(prompt_processed);
    t_last_stats.prefill_seconds = prefill_seconds;
    if (!failure.empty()) return env->NewStringUTF(failure.c_str());
    return nullptr;
}

// Returns the four values described at LastStats for this thread's most recent
// nativeGenerate call.
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_lemon_translateserver_llm_NativeLlama_nativeLastStats(JNIEnv * env, jobject) {
    jdouble values[4] = {
        t_last_stats.generated_tokens,
        t_last_stats.decode_seconds,
        t_last_stats.prompt_tokens,
        t_last_stats.prefill_seconds,
    };
    jdoubleArray out = env->NewDoubleArray(4);
    if (out == nullptr) return nullptr;
    env->SetDoubleArrayRegion(out, 0, 4, values);
    return out;
}
