#include <jni.h>
#include <android/log.h>

#include "llama.h"
#include "ggml.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#define LOG_TAG "TypeFreeSlmJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct PrefixCacheEntry {
    std::vector<llama_token> tokens;
    std::vector<uint8_t> state;
};

constexpr size_t kMaxPrefixCacheEntries = 4;
constexpr size_t kMaxPrefixCacheTotalBytes = 64u * 1024u * 1024u;
constexpr size_t kMaxSinglePrefixBytes = 32u * 1024u * 1024u;
constexpr int32_t kMinCachedPrefixTokens = 12;

constexpr uint32_t kScoreMaxSeqs = 8;
constexpr int32_t kMaxParallelScoreCandidates = 6;
constexpr uint32_t kMaxBatchLogitOutputs = 64;
constexpr int32_t kMaxScorePrefixTokens = 256;
constexpr int32_t kMaxScoreCandidateTokens = 48;
constexpr size_t kMaxTrackedCancelledScoreIds = 64;
constexpr float kEmptyCandidateScore = -100.0f;

enum class ActiveOpKind : int32_t {
    NONE = 0,
    GENERATE = 1,
    SCORE = 2,
};

inline int64_t steady_now_ns() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::mutex g_backend_mutex;
std::condition_variable g_backend_cv;
bool g_backend_initialized = false;
bool g_backend_freeing = false;
int32_t g_active_loads = 0;
int32_t g_live_sessions = 0;

struct SlmSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    llama_adapter_lora * lora = nullptr;
    int32_t n_ctx = 2048;
    int32_t n_batch = 512;
    int32_t n_seq_max = 1;
    int32_t n_outputs_max = 64;
    int32_t n_threads = 4;
    bool is_hybrid_or_recurrent = false;

    // Lifecycle & per-request abort tracking.
    std::atomic<bool> session_closing{false};
    std::atomic<uint64_t> gen_seq{0};
    std::atomic<uint64_t> aborted_through_gen{0};

    // Active operation state read lock-free inside slm_abort_callback.
    std::atomic<int32_t> active_op_kind{static_cast<int32_t>(ActiveOpKind::NONE)};
    std::atomic<uint64_t> active_gen_id{0};
    std::atomic<bool> active_score_aborted{false};
    std::atomic<int64_t> active_score_deadline_ns{0};

    // Per-request score cancellation set (synchronizes cancels before & during decode).
    std::mutex score_cancel_mutex;
    int64_t active_score_request_id = 0;
    std::deque<int64_t> cancelled_score_ids;

    // Serializes all llama_context operations on this session.
    std::mutex infer_mutex;

    // Static prompt prefix cache for nativeGenerate (ChatML prompts).
    std::vector<PrefixCacheEntry> prefix_cache; // MRU at back()
    size_t prefix_cache_bytes = 0;

    // Incremental raw-prefix KV/recurrent state tracking on seq_id = 0 for nativeScoreCandidatesBatch.
    std::vector<llama_token> score_prefix_tokens;
    std::vector<float> score_prefix_last_logits;
    double score_prefix_last_log_z = 0.0;
    bool score_prefix_valid = false;

    SlmSession() {
        std::lock_guard<std::mutex> lock(g_backend_mutex);
        ++g_live_sessions;
    }

    void advance_aborted_through_gen(uint64_t target_gen) {
        uint64_t cur = aborted_through_gen.load(std::memory_order_acquire);
        while (cur < target_gen &&
               !aborted_through_gen.compare_exchange_weak(
                       cur,
                       target_gen,
                       std::memory_order_acq_rel,
                       std::memory_order_acquire)) {
        }
    }

    void abort_all_pending() {
        const uint64_t latest_gen = gen_seq.load(std::memory_order_acquire);
        advance_aborted_through_gen(latest_gen);
        active_score_aborted.store(true, std::memory_order_release);
    }

    void mark_closing() {
        session_closing.store(true, std::memory_order_release);
        abort_all_pending();
    }

    bool is_gen_aborted(uint64_t my_gen_id) const {
        return session_closing.load(std::memory_order_acquire) ||
               aborted_through_gen.load(std::memory_order_acquire) >= my_gen_id;
    }

    bool is_score_aborted_or_timed_out() const {
        if (session_closing.load(std::memory_order_acquire)) {
            return true;
        }
        if (active_score_aborted.load(std::memory_order_acquire)) {
            return true;
        }
        const int64_t deadline_ns = active_score_deadline_ns.load(std::memory_order_acquire);
        return deadline_ns > 0 && steady_now_ns() >= deadline_ns;
    }

    void cancel_score_request(int64_t request_id) {
        std::lock_guard<std::mutex> lock(score_cancel_mutex);
        if (request_id <= 0 || active_score_request_id == request_id) {
            active_score_aborted.store(true, std::memory_order_release);
        }
        if (request_id > 0) {
            const auto it = std::find(cancelled_score_ids.begin(), cancelled_score_ids.end(), request_id);
            if (it == cancelled_score_ids.end()) {
                if (cancelled_score_ids.size() >= kMaxTrackedCancelledScoreIds) {
                    cancelled_score_ids.pop_front();
                }
                cancelled_score_ids.push_back(request_id);
            }
        }
    }

    bool has_cancelled_score_id_locked(int64_t request_id) const {
        if (request_id <= 0) return false;
        return std::find(cancelled_score_ids.begin(), cancelled_score_ids.end(), request_id) !=
               cancelled_score_ids.end();
    }

    void erase_cancelled_score_id_locked(int64_t request_id) {
        if (request_id <= 0) return;
        const auto it = std::find(cancelled_score_ids.begin(), cancelled_score_ids.end(), request_id);
        if (it != cancelled_score_ids.end()) {
            cancelled_score_ids.erase(it);
        }
    }

    bool is_score_pre_cancelled(int64_t request_id) {
        if (session_closing.load(std::memory_order_acquire)) {
            return true;
        }
        std::lock_guard<std::mutex> lock(score_cancel_mutex);
        return has_cancelled_score_id_locked(request_id);
    }

    void clear_prefix_cache_locked() {
        prefix_cache.clear();
        prefix_cache_bytes = 0;
    }

    void clear_score_prefix_state_locked() {
        score_prefix_tokens.clear();
        score_prefix_last_logits.clear();
        score_prefix_last_log_z = 0.0;
        score_prefix_valid = false;
    }

    // Must be called with infer_mutex held (or during destruction when no references remain).
    void release_llama_resources_locked() {
        clear_prefix_cache_locked();
        clear_score_prefix_state_locked();
        if (ctx != nullptr) {
            if (lora != nullptr) {
                llama_set_adapters_lora(ctx, nullptr, 0, nullptr);
            }
            llama_free(ctx);
            ctx = nullptr;
        }
        if (lora != nullptr) {
            llama_adapter_lora_free(lora);
            lora = nullptr;
        }
        if (model != nullptr) {
            llama_model_free(model);
            model = nullptr;
        }
    }

    ~SlmSession() {
        release_llama_resources_locked();
        {
            std::lock_guard<std::mutex> lock(g_backend_mutex);
            --g_live_sessions;
        }
        g_backend_cv.notify_all();
    }
};

struct ActiveGenScope {
    SlmSession & session;
    ActiveGenScope(SlmSession & s, uint64_t gen_id) : session(s) {
        session.active_gen_id.store(gen_id, std::memory_order_release);
        session.active_op_kind.store(static_cast<int32_t>(ActiveOpKind::GENERATE), std::memory_order_release);
    }
    ~ActiveGenScope() {
        session.active_op_kind.store(static_cast<int32_t>(ActiveOpKind::NONE), std::memory_order_release);
        session.active_gen_id.store(0, std::memory_order_release);
    }
};

struct ActiveScoreScope {
    SlmSession & session;
    int64_t request_id;
    bool active = false;

    ActiveScoreScope(SlmSession & s, int64_t rid, int64_t deadline_ns) : session(s), request_id(rid) {
        {
            std::lock_guard<std::mutex> lock(session.score_cancel_mutex);
            if (session.has_cancelled_score_id_locked(request_id)) {
                session.erase_cancelled_score_id_locked(request_id);
                return;
            }
            session.active_score_request_id = request_id;
            session.active_score_aborted.store(false, std::memory_order_release);
        }
        session.active_score_deadline_ns.store(deadline_ns, std::memory_order_release);
        session.active_op_kind.store(static_cast<int32_t>(ActiveOpKind::SCORE), std::memory_order_release);
        active = true;
    }

    ~ActiveScoreScope() {
        if (!active) return;
        session.active_op_kind.store(static_cast<int32_t>(ActiveOpKind::NONE), std::memory_order_release);
        session.active_score_deadline_ns.store(0, std::memory_order_release);
        std::lock_guard<std::mutex> lock(session.score_cancel_mutex);
        if (session.active_score_request_id == request_id) {
            session.active_score_request_id = 0;
        }
        session.active_score_aborted.store(false, std::memory_order_release);
        session.erase_cancelled_score_id_locked(request_id);
    }
};

std::mutex g_sessions_mutex;
std::unordered_map<jlong, std::shared_ptr<SlmSession>> g_sessions;
std::atomic<jlong> g_next_handle{1};

void android_llama_log_callback(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr) return;
    if (level == GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        LOGW("%s", text);
    }
    // Suppress noisy INFO/DEBUG model-dump logs in production logcat.
}

bool slm_abort_callback(void * user_data) {
    auto * session = static_cast<SlmSession *>(user_data);
    if (session == nullptr) return false;
    if (session->session_closing.load(std::memory_order_acquire)) {
        return true;
    }
    const auto kind = static_cast<ActiveOpKind>(session->active_op_kind.load(std::memory_order_acquire));
    if (kind == ActiveOpKind::GENERATE) {
        const uint64_t gen_id = session->active_gen_id.load(std::memory_order_acquire);
        return gen_id > 0 && session->aborted_through_gen.load(std::memory_order_acquire) >= gen_id;
    }
    if (kind == ActiveOpKind::SCORE) {
        return session->is_score_aborted_or_timed_out();
    }
    return false;
}

std::shared_ptr<SlmSession> get_session(jlong handle) {
    if (handle <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_sessions_mutex);
    auto it = g_sessions.find(handle);
    return (it != g_sessions.end()) ? it->second : nullptr;
}

/**
 * Safely converts a Java String (UTF-16) into standard UTF-8 std::string,
 * handling supplementary codepoints (emojis) without Modified UTF-8 issues.
 */
std::string jstring_to_utf8(JNIEnv * env, jstring jstr) {
    if (jstr == nullptr) return {};
    const jsize len = env->GetStringLength(jstr);
    if (len <= 0) return {};
    const jchar * chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) return {};

    std::string out;
    out.reserve(static_cast<size_t>(len) * 2);

    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && (i + 1) < len) {
            uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000 + (((cp - 0xD800) << 10) | (low - 0xDC00));
                ++i;
            }
        }
        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    env->ReleaseStringChars(jstr, chars);
    return out;
}

/**
 * Safely converts standard UTF-8 std::string into a Java String via UTF-16 (`NewString`),
 * preventing CheckJNI crashes on 4-byte emojis or malformed bytes.
 */
jstring utf8_to_jstring(JNIEnv * env, const std::string & utf8) {
    if (utf8.empty()) {
        return env->NewString(nullptr, 0);
    }
    std::u16string u16;
    u16.reserve(utf8.size());

    const auto * data = reinterpret_cast<const uint8_t *>(utf8.data());
    const size_t n = utf8.size();
    size_t i = 0;

    while (i < n) {
        uint32_t cp = 0xFFFD;
        uint8_t b0 = data[i];
        if (b0 < 0x80) {
            cp = b0;
            i += 1;
        } else if ((b0 & 0xE0) == 0xC0 && i + 1 < n && (data[i + 1] & 0xC0) == 0x80) {
            cp = ((b0 & 0x1F) << 6) | (data[i + 1] & 0x3F);
            i += 2;
        } else if ((b0 & 0xF0) == 0xE0 && i + 2 < n &&
                   (data[i + 1] & 0xC0) == 0x80 && (data[i + 2] & 0xC0) == 0x80) {
            cp = ((b0 & 0x0F) << 12) | ((data[i + 1] & 0x3F) << 6) | (data[i + 2] & 0x3F);
            i += 3;
        } else if ((b0 & 0xF8) == 0xF0 && i + 3 < n &&
                   (data[i + 1] & 0xC0) == 0x80 && (data[i + 2] & 0xC0) == 0x80 &&
                   (data[i + 3] & 0xC0) == 0x80) {
            cp = ((b0 & 0x07) << 18) | ((data[i + 1] & 0x3F) << 12) |
                 ((data[i + 2] & 0x3F) << 6) | (data[i + 3] & 0x3F);
            i += 4;
        } else {
            i += 1;
        }

        if (cp <= 0xFFFF) {
            u16.push_back(static_cast<char16_t>(cp));
        } else if (cp <= 0x10FFFF) {
            cp -= 0x10000;
            u16.push_back(static_cast<char16_t>(0xD800 | (cp >> 10)));
            u16.push_back(static_cast<char16_t>(0xDC00 | (cp & 0x3FF)));
        } else {
            u16.push_back(static_cast<char16_t>(0xFFFD));
        }
    }

    return env->NewString(reinterpret_cast<const jchar *>(u16.data()), static_cast<jsize>(u16.size()));
}

/**
 * Returns the length (in bytes) of the longest prefix of `buf` containing only
 * complete UTF-8 sequences (holding back trailing incomplete multi-byte BPE pieces).
 */
size_t complete_utf8_prefix_len(const std::string & buf) {
    const size_t n = buf.size();
    if (n == 0) return 0;

    // Inspect at most the last 4 bytes to see if a multi-byte sequence is incomplete.
    size_t back = std::min<size_t>(n, 4);
    for (size_t offset = 1; offset <= back; ++offset) {
        uint8_t b = static_cast<uint8_t>(buf[n - offset]);
        if ((b & 0x80) == 0) {
            return n;
        }
        if ((b & 0xC0) != 0x80) {
            size_t expected = 1;
            if ((b & 0xE0) == 0xC0) expected = 2;
            else if ((b & 0xF0) == 0xE0) expected = 3;
            else if ((b & 0xF8) == 0xF0) expected = 4;
            else return n;

            return (offset < expected) ? (n - offset) : n;
        }
    }
    return n;
}

std::string token_to_piece_str(const llama_vocab * vocab, llama_token token, bool special) {
    char stack_buf[128];
    int32_t n = llama_token_to_piece(vocab, token, stack_buf, sizeof(stack_buf), 0, special);
    if (n >= 0) {
        return std::string(stack_buf, static_cast<size_t>(n));
    }
    int32_t needed = -n;
    if (needed <= 0) return {};
    std::string dyn(static_cast<size_t>(needed), '\0');
    int32_t n2 = llama_token_to_piece(vocab, token, dyn.data(), needed, 0, special);
    if (n2 < 0) return {};
    dyn.resize(static_cast<size_t>(n2));
    return dyn;
}

jobject make_generate_stats(
        JNIEnv * env,
        const std::string & text,
        int64_t ttft_ms,
        int64_t total_ms,
        int32_t total_tokens,
        bool aborted,
        const std::string & error_message) {
    jclass cls = env->FindClass("com/typefree/pro/localai/GenerateStats");
    if (cls == nullptr) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "(Ljava/lang/String;JJIZLjava/lang/String;)V");
    if (ctor == nullptr) {
        env->DeleteLocalRef(cls);
        return nullptr;
    }

    jstring j_text = utf8_to_jstring(env, text);
    jstring j_err = error_message.empty() ? nullptr : utf8_to_jstring(env, error_message);

    jobject obj = env->NewObject(
            cls,
            ctor,
            j_text,
            static_cast<jlong>(ttft_ms),
            static_cast<jlong>(total_ms),
            static_cast<jint>(total_tokens),
            static_cast<jboolean>(aborted ? JNI_TRUE : JNI_FALSE),
            j_err);

    if (j_text != nullptr) env->DeleteLocalRef(j_text);
    if (j_err != nullptr) env->DeleteLocalRef(j_err);
    env->DeleteLocalRef(cls);
    return obj;
}

jfloatArray make_empty_float_array(JNIEnv * env) {
    return env->NewFloatArray(0);
}

bool is_explicit_stop_piece(const std::string & piece) {
    return piece == "<|im_end|>" || piece == "<|endoftext|>" || piece == "<|end|>";
}

/**
 * Computes the byte length of the safe, strictly static prompt prefix (system prompt +
 * `<scene_and_tone>` + optional static opening tag). Never includes user speech, cursor
 * context, selected text, or personal dictionary entries.
 */
size_t find_static_prefix_byte_len(const std::string & prompt) {
    static const std::string kUserStart = "<|im_start|>user\n";
    const size_t user_marker_pos = prompt.find(kUserStart);
    if (user_marker_pos == std::string::npos) return 0;
    const size_t user_body_start = user_marker_pos + kUserStart.size();

    static const std::string kSceneEnd = "</scene_and_tone>\n";
    const size_t scene_end_pos = prompt.find(kSceneEnd, user_body_start);
    if (scene_end_pos != std::string::npos) {
        size_t end_pos = scene_end_pos + kSceneEnd.size();
        static const std::string kRawTag = "<raw_speech_transcript>\n";
        static const std::string kCursorTag = "<cursor_before_context>\n";
        if (prompt.compare(end_pos, kRawTag.size(), kRawTag) == 0) {
            end_pos += kRawTag.size();
        } else if (prompt.compare(end_pos, kCursorTag.size(), kCursorTag) == 0) {
            end_pos += kCursorTag.size();
        }
        return end_pos;
    }

    static const std::string kLangStart = "<target_language>";
    static const std::string kLangEnd = "</target_language>\n";
    if (prompt.compare(user_body_start, kLangStart.size(), kLangStart) == 0) {
        const size_t lang_end_pos = prompt.find(kLangEnd, user_body_start);
        if (lang_end_pos != std::string::npos) {
            size_t end_pos = lang_end_pos + kLangEnd.size();
            static const std::string kRawTag = "<raw_speech_transcript>\n";
            if (prompt.compare(end_pos, kRawTag.size(), kRawTag) == 0) {
                end_pos += kRawTag.size();
            }
            return end_pos;
        }
    }

    return user_body_start;
}

bool tokenize_prompt_str(
        const llama_vocab * vocab,
        const std::string & text,
        std::vector<llama_token> & out_tokens) {
    const int32_t est = -llama_tokenize(
            vocab,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            nullptr,
            0,
            false,
            true);
    if (est <= 0) return false;
    out_tokens.resize(static_cast<size_t>(est));
    const int32_t actual = llama_tokenize(
            vocab,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            out_tokens.data(),
            static_cast<int32_t>(out_tokens.size()),
            false,
            true);
    if (actual <= 0) return false;
    out_tokens.resize(static_cast<size_t>(actual));
    return true;
}

/**
 * Raw plaintext tokenization for L2 scoring: bypasses ChatML, `<think>`, and all special-token
 * parsing so arbitrary user text or candidate strings are tokenized purely as raw tokens.
 */
bool tokenize_raw_text(
        const llama_vocab * vocab,
        const std::string & text,
        std::vector<llama_token> & out_tokens) {
    out_tokens.clear();
    if (text.empty()) return true;
    const int32_t est = -llama_tokenize(
            vocab,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            nullptr,
            0,
            false,
            false);
    if (est <= 0) return false;
    out_tokens.resize(static_cast<size_t>(est));
    const int32_t actual = llama_tokenize(
            vocab,
            text.c_str(),
            static_cast<int32_t>(text.size()),
            out_tokens.data(),
            static_cast<int32_t>(out_tokens.size()),
            false,
            false);
    if (actual < 0) return false;
    out_tokens.resize(static_cast<size_t>(actual));
    return true;
}

llama_token resolve_start_anchor_token(const llama_vocab * vocab) {
    const llama_token bos = llama_vocab_bos(vocab);
    if (bos != LLAMA_TOKEN_NULL) return bos;
    const llama_token eos = llama_vocab_eos(vocab);
    if (eos != LLAMA_TOKEN_NULL) return eos;
    const llama_token eot = llama_vocab_eot(vocab);
    if (eot != LLAMA_TOKEN_NULL) return eot;
    const llama_token nl = llama_vocab_nl(vocab);
    if (nl != LLAMA_TOKEN_NULL) return nl;
    std::vector<llama_token> fallback;
    if (tokenize_raw_text(vocab, "\n", fallback) && !fallback.empty()) {
        return fallback.front();
    }
    return 0;
}

/**
 * Exact log-partition function log(sum_v exp(logits[v])) with max-shift stability.
 * Terms with (logits[v] - max_logit) <= -25.0f contribute < 1.4e-11 each (< 3.5e-6 total even at 250k vocab).
 */
double compute_log_z(const float * logits, int32_t n_vocab) {
    if (logits == nullptr || n_vocab <= 0) return 0.0;
    float max_logit = logits[0];
    for (int32_t v = 1; v < n_vocab; ++v) {
        if (logits[v] > max_logit) {
            max_logit = logits[v];
        }
    }
    double sum_exp = 0.0;
    for (int32_t v = 0; v < n_vocab; ++v) {
        const float diff = logits[v] - max_logit;
        if (diff > -25.0f) {
            sum_exp += static_cast<double>(std::exp(diff));
        }
    }
    return static_cast<double>(max_logit) + std::log(sum_exp > 0.0 ? sum_exp : 1.0);
}

double exact_log_softmax_at(const float * logits, int32_t n_vocab, llama_token target_tok) {
    if (logits == nullptr || n_vocab <= 0 || target_tok < 0 || target_tok >= n_vocab) {
        return static_cast<double>(kEmptyCandidateScore);
    }
    const double log_z = compute_log_z(logits, n_vocab);
    return static_cast<double>(logits[target_tok]) - log_z;
}

int32_t decode_token_range_gen(
        SlmSession & session,
        uint64_t my_gen_id,
        llama_batch & batch,
        const std::vector<llama_token> & tokens,
        int32_t start_idx,
        int32_t end_idx,
        bool emit_last_logit) {
    for (int32_t offset = start_idx; offset < end_idx; offset += session.n_batch) {
        if (session.is_gen_aborted(my_gen_id)) {
            return -2; // aborted
        }
        const int32_t chunk = std::min<int32_t>(session.n_batch, end_idx - offset);
        batch.n_tokens = chunk;
        for (int32_t i = 0; i < chunk; ++i) {
            const int32_t pos = offset + i;
            batch.token[i] = tokens[static_cast<size_t>(pos)];
            batch.pos[i] = pos;
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = 0;
            batch.logits[i] = (emit_last_logit && pos == end_idx - 1) ? 1 : 0;
        }
        const int32_t rc = llama_decode(session.ctx, batch);
        if (session.is_gen_aborted(my_gen_id) || rc == 2) {
            return -2; // aborted
        }
        if (rc != 0) {
            return rc;
        }
    }
    return 0;
}

int32_t decode_token_range_score(
        SlmSession & session,
        llama_batch & batch,
        const std::vector<llama_token> & tokens,
        int32_t start_idx,
        int32_t end_idx,
        llama_seq_id seq_id,
        int32_t base_pos,
        bool emit_all_logits,
        bool emit_last_logit) {
    const int32_t max_chunk = emit_all_logits
            ? std::max<int32_t>(1, std::min(session.n_batch, session.n_outputs_max))
            : std::max<int32_t>(1, session.n_batch);

    for (int32_t offset = start_idx; offset < end_idx; offset += max_chunk) {
        if (session.is_score_aborted_or_timed_out()) {
            return -2; // aborted/timeout
        }
        const int32_t chunk = std::min<int32_t>(max_chunk, end_idx - offset);
        batch.n_tokens = chunk;
        for (int32_t i = 0; i < chunk; ++i) {
            const int32_t idx = offset + i;
            batch.token[i] = tokens[static_cast<size_t>(idx)];
            batch.pos[i] = base_pos + (idx - start_idx);
            batch.n_seq_id[i] = 1;
            batch.seq_id[i][0] = seq_id;
            batch.logits[i] = (emit_all_logits || (emit_last_logit && idx == end_idx - 1)) ? 1 : 0;
        }
        const int32_t rc = llama_decode(session.ctx, batch);
        if (session.is_score_aborted_or_timed_out() || rc == 2) {
            return -2; // aborted/timeout
        }
        if (rc != 0) {
            return rc;
        }
    }
    return 0;
}

/**
 * Ensures seq_id = 0 holds the exact KV/recurrent state for `prefix_tokens` (length >= 1)
 * and populates `session.score_prefix_last_logits` & `session.score_prefix_last_log_z`.
 *
 * Uses incremental LCP reuse:
 * - Exact match: 0 tokens decoded.
 * - Pure extension: appends only delta tokens to seq_id = 0 (works natively on Qwen3.5 hybrid DeltaNet).
 * - Divergence/shrink: tries partial `llama_memory_seq_rm(mem, 0, keep_len, -1)` (succeeds on pure KV
 *   models); if partial removal returns false (hybrid/recurrent layers like Qwen3.5 DeltaNet), cleanly
 *   resets and prefills seq_id = 0 from pos 0 without crashing.
 */
int32_t prepare_score_prefix_locked(
        SlmSession & session,
        llama_batch & batch,
        const std::vector<llama_token> & prefix_tokens,
        int32_t n_vocab) {
    llama_memory_t mem = llama_get_memory(session.ctx);
    const int32_t prefix_len = static_cast<int32_t>(prefix_tokens.size());

    if (session.score_prefix_valid) {
        const llama_pos actual_max = llama_memory_seq_pos_max(mem, 0);
        const llama_pos expected_max = static_cast<llama_pos>(session.score_prefix_tokens.size()) - 1;
        if (actual_max != expected_max ||
            static_cast<int32_t>(session.score_prefix_last_logits.size()) != n_vocab) {
            session.clear_score_prefix_state_locked();
        }
    }

    size_t lcp = 0;
    if (session.score_prefix_valid) {
        const size_t min_len = std::min(session.score_prefix_tokens.size(), prefix_tokens.size());
        while (lcp < min_len && session.score_prefix_tokens[lcp] == prefix_tokens[lcp]) {
            ++lcp;
        }
    }

    // Exact prefix cache hit: seq_id = 0 and last-token logits are already ready.
    if (session.score_prefix_valid &&
        lcp == session.score_prefix_tokens.size() &&
        lcp == prefix_tokens.size()) {
        llama_memory_seq_keep(mem, 0);
        return 0;
    }

    int32_t decode_start = 0;
    if (session.score_prefix_valid &&
        lcp == session.score_prefix_tokens.size() &&
        prefix_tokens.size() > lcp) {
        // Pure prefix append: keep existing seq_id = 0 intact and decode only the newly added tail.
        llama_memory_seq_keep(mem, 0);
        decode_start = static_cast<int32_t>(lcp);
    } else {
        // Diverged or shortened prefix.
        int32_t keep_len = static_cast<int32_t>(lcp);
        if (keep_len == prefix_len && keep_len > 0) {
            // Need last-token logits at position (prefix_len - 1), so re-decode the final token.
            keep_len -= 1;
        }
        bool kept = false;
        if (session.score_prefix_valid && keep_len > 0) {
            llama_memory_seq_keep(mem, 0);
            kept = llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(keep_len), -1);
        }
        if (kept) {
            decode_start = keep_len;
        } else {
            // Hybrid/recurrent layers cannot partially erase a mid-sequence state -> clean full reset.
            llama_memory_clear(mem, true);
            decode_start = 0;
        }
    }

    const int32_t rc = decode_token_range_score(
            session,
            batch,
            prefix_tokens,
            decode_start,
            prefix_len,
            /*seq_id=*/0,
            /*base_pos=*/decode_start,
            /*emit_all_logits=*/false,
            /*emit_last_logit=*/true);
    if (rc != 0) {
        llama_memory_clear(mem, true);
        session.clear_score_prefix_state_locked();
        return rc;
    }

    const float * last_logits = llama_get_logits_ith(session.ctx, -1);
    if (last_logits == nullptr) {
        llama_memory_clear(mem, true);
        session.clear_score_prefix_state_locked();
        return -3;
    }

    session.score_prefix_last_logits.assign(last_logits, last_logits + n_vocab);
    session.score_prefix_last_log_z = compute_log_z(last_logits, n_vocab);
    session.score_prefix_tokens = prefix_tokens;
    session.score_prefix_valid = true;
    return 0;
}

/**
 * Safe sequential fallback for scoring multi-token candidates on seq_id = 0 via state snapshot
 * restore (used if context fell back to n_seq_max == 1 or if a multi-seq batch ever fails).
 */
bool score_candidates_sequential_fallback_locked(
        SlmSession & session,
        llama_batch & batch,
        const std::vector<llama_token> & prefix_tokens,
        const std::vector<std::vector<llama_token>> & cand_tokens,
        const std::vector<size_t> & indices,
        int32_t n_vocab,
        std::vector<float> & scores) {
    llama_memory_t mem = llama_get_memory(session.ctx);
    const int32_t prefix_len = static_cast<int32_t>(prefix_tokens.size());

    // Ensure seq_id = 0 is cleanly at exact prefix_tokens state before snapshotting.
    if (llama_memory_seq_pos_max(mem, 0) != prefix_len - 1) {
        session.clear_score_prefix_state_locked();
        if (prepare_score_prefix_locked(session, batch, prefix_tokens, n_vocab) != 0) {
            return false;
        }
    } else {
        llama_memory_seq_keep(mem, 0);
    }

    std::vector<uint8_t> prefix_snapshot;
    const size_t snap_size = llama_state_seq_get_size(session.ctx, 0);
    if (snap_size > 0 && snap_size <= kMaxSinglePrefixBytes) {
        prefix_snapshot.resize(snap_size);
        const size_t written = llama_state_seq_get_data(
                session.ctx, prefix_snapshot.data(), prefix_snapshot.size(), 0);
        if (written > 0) {
            prefix_snapshot.resize(written);
        } else {
            prefix_snapshot.clear();
        }
    }

    auto restore_prefix = [&]() -> bool {
        if (session.is_score_aborted_or_timed_out()) return false;
        if (!prefix_snapshot.empty()) {
            llama_memory_clear(mem, true);
            const size_t restored = llama_state_seq_set_data(
                    session.ctx, prefix_snapshot.data(), prefix_snapshot.size(), 0);
            if (restored > 0) {
                return true;
            }
            prefix_snapshot.clear();
        }
        llama_memory_clear(mem, true);
        session.clear_score_prefix_state_locked();
        return prepare_score_prefix_locked(session, batch, prefix_tokens, n_vocab) == 0;
    };

    for (size_t idx_pos = 0; idx_pos < indices.size(); ++idx_pos) {
        if (session.is_score_aborted_or_timed_out()) {
            restore_prefix();
            return false;
        }
        if (idx_pos > 0 && !restore_prefix()) {
            return false;
        }

        const size_t cand_idx = indices[idx_pos];
        const auto & toks = cand_tokens[cand_idx];
        const int32_t m = static_cast<int32_t>(toks.size());
        if (m < 2) continue;

        double sum_logp = (toks[0] >= 0 && toks[0] < n_vocab)
                ? (static_cast<double>(session.score_prefix_last_logits[static_cast<size_t>(toks[0])]) -
                   session.score_prefix_last_log_z)
                : static_cast<double>(kEmptyCandidateScore);

        const int32_t max_chunk = std::max<int32_t>(1, std::min(session.n_batch, session.n_outputs_max));
        for (int32_t off = 0; off < m - 1; off += max_chunk) {
            if (session.is_score_aborted_or_timed_out()) {
                restore_prefix();
                return false;
            }
            const int32_t chunk = std::min<int32_t>(max_chunk, (m - 1) - off);
            batch.n_tokens = chunk;
            for (int32_t i = 0; i < chunk; ++i) {
                batch.token[i] = toks[static_cast<size_t>(off + i)];
                batch.pos[i] = prefix_len + off + i;
                batch.n_seq_id[i] = 1;
                batch.seq_id[i][0] = 0;
                batch.logits[i] = 1;
            }
            const int32_t rc = llama_decode(session.ctx, batch);
            if (rc != 0 || session.is_score_aborted_or_timed_out()) {
                restore_prefix();
                return false;
            }
            for (int32_t i = 0; i < chunk; ++i) {
                const float * logits = llama_get_logits_ith(session.ctx, i);
                if (logits == nullptr) {
                    restore_prefix();
                    return false;
                }
                sum_logp += exact_log_softmax_at(logits, n_vocab, toks[static_cast<size_t>(off + i + 1)]);
            }
        }
        scores[cand_idx] = static_cast<float>(sum_logp / static_cast<double>(m));
    }

    // Restore clean prefix state on seq_id = 0 for the next incremental call.
    if (!restore_prefix()) {
        llama_memory_clear(mem, true);
        session.clear_score_prefix_state_locked();
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeInitBackend(JNIEnv * /*env*/, jclass /*clazz*/) {
    std::unique_lock<std::mutex> lock(g_backend_mutex);
    g_backend_cv.wait(lock, []() { return !g_backend_freeing; });
    if (!g_backend_initialized) {
        llama_log_set(android_llama_log_callback, nullptr);
        llama_backend_init();
        g_backend_initialized = true;
        LOGI("llama.cpp backend initialized (version=%s)", llama_version());
    }
}

JNIEXPORT void JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeFreeBackend(JNIEnv * /*env*/, jclass /*clazz*/) {
    // 1. Block new loads/backend frees and drain any in-flight nativeLoadModel calls.
    {
        std::unique_lock<std::mutex> lock(g_backend_mutex);
        g_backend_cv.wait(lock, []() { return !g_backend_freeing; });
        g_backend_freeing = true;
        g_backend_cv.wait(lock, []() { return g_active_loads == 0; });
    }

    // 2. Detach all live sessions and signal immediate abort before draining infer locks.
    std::vector<std::shared_ptr<SlmSession>> drained;
    {
        std::lock_guard<std::mutex> lock(g_sessions_mutex);
        drained.reserve(g_sessions.size());
        for (auto & kv : g_sessions) {
            if (kv.second) {
                kv.second->mark_closing();
                drained.push_back(std::move(kv.second));
            }
        }
        g_sessions.clear();
    }

    // 3. Wait for every in-flight generate/score/clear call to exit and destroy llama objects.
    for (auto & session : drained) {
        std::lock_guard<std::mutex> infer_lock(session->infer_mutex);
        session->release_llama_resources_locked();
    }
    drained.clear();

    // 4. Wait until every external shared_ptr<SlmSession> has been destroyed before freeing backend.
    {
        std::unique_lock<std::mutex> lock(g_backend_mutex);
        g_backend_cv.wait(lock, []() { return g_live_sessions == 0; });
        if (g_backend_initialized) {
            llama_backend_free();
            g_backend_initialized = false;
            LOGI("llama.cpp backend freed cleanly after draining all sessions");
        }
        g_backend_freeing = false;
    }
    g_backend_cv.notify_all();
}

JNIEXPORT jlong JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeLoadModel(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring model_path_j,
        jstring lora_path_j,
        jint n_ctx_j,
        jint n_threads_j,
        jboolean use_mmap_j) {
    const std::string model_path = jstring_to_utf8(env, model_path_j);
    const std::string lora_path = jstring_to_utf8(env, lora_path_j);

    if (model_path.empty()) {
        LOGE("nativeLoadModel: modelPath is empty");
        return 0;
    }

    {
        std::unique_lock<std::mutex> lock(g_backend_mutex);
        g_backend_cv.wait(lock, []() { return !g_backend_freeing; });
        if (!g_backend_initialized) {
            llama_log_set(android_llama_log_callback, nullptr);
            llama_backend_init();
            g_backend_initialized = true;
        }
        ++g_active_loads;
    }

    struct ActiveLoadGuard {
        ~ActiveLoadGuard() {
            {
                std::lock_guard<std::mutex> lock(g_backend_mutex);
                --g_active_loads;
            }
            g_backend_cv.notify_all();
        }
    } load_guard;

    auto session = std::make_shared<SlmSession>();
    session->n_ctx = std::max<int32_t>(512, static_cast<int32_t>(n_ctx_j));
    session->n_batch = std::min<int32_t>(512, session->n_ctx);
    session->n_threads = std::clamp<int32_t>(static_cast<int32_t>(n_threads_j), 1, 8);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    mparams.load_mode = (use_mmap_j == JNI_TRUE) ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;

    session->model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (session->model == nullptr) {
        LOGE("nativeLoadModel: failed to load GGUF model from %s", model_path.c_str());
        return 0;
    }

    session->is_hybrid_or_recurrent =
            llama_model_is_hybrid(session->model) || llama_model_is_recurrent(session->model);

    // Configure n_seq_max = 8 with kv_unified = true so:
    //  1) seq_id = 0 holds the full n_ctx sequence (no n_ctx / 8 truncation for nativeGenerate),
    //  2) attention KV layers share a single unified buffer across seq_id = 0..7 (zero extra KV RAM),
    //  3) Qwen3.5 hybrid DeltaNet uses non-sequential split_equal + copy-on-write recurrent cells,
    //  4) n_outputs_max = 64 caps logits buffer RAM while allowing up to 6 candidates in one batch.
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(session->n_ctx);
    cparams.n_batch = static_cast<uint32_t>(session->n_batch);
    cparams.n_ubatch = std::min<uint32_t>(256u, cparams.n_batch);
    cparams.n_seq_max = kScoreMaxSeqs;
    cparams.n_outputs_max = std::min<uint32_t>(kMaxBatchLogitOutputs, cparams.n_batch);
    cparams.n_outputs_max_per_seq = 0;
    cparams.kv_unified = true;
    cparams.n_threads = session->n_threads;
    cparams.n_threads_batch = session->n_threads;
    cparams.no_perf = true;
    cparams.abort_callback = &slm_abort_callback;
    cparams.abort_callback_data = session.get();

    session->ctx = llama_init_from_model(session->model, cparams);
    if (session->ctx == nullptr) {
        LOGW("nativeLoadModel: llama_init_from_model with n_seq_max=%u failed; retrying with n_seq_max=1 fallback",
             static_cast<unsigned>(cparams.n_seq_max));
        cparams.n_seq_max = 1;
        cparams.kv_unified = false;
        cparams.n_outputs_max = 32;
        cparams.n_outputs_max_per_seq = 0;
        session->ctx = llama_init_from_model(session->model, cparams);
    }
    if (session->ctx == nullptr) {
        LOGE("nativeLoadModel: llama_init_from_model failed for %s", model_path.c_str());
        return 0;
    }

    session->n_ctx = static_cast<int32_t>(llama_n_ctx_seq(session->ctx));
    session->n_batch = static_cast<int32_t>(llama_n_batch(session->ctx));
    session->n_seq_max = static_cast<int32_t>(llama_n_seq_max(session->ctx));
    session->n_outputs_max = std::min<int32_t>(session->n_batch, static_cast<int32_t>(cparams.n_outputs_max));

    llama_set_abort_callback(session->ctx, &slm_abort_callback, session.get());

    if (!lora_path.empty()) {
        session->lora = llama_adapter_lora_init(session->model, lora_path.c_str());
        if (session->lora == nullptr) {
            LOGE("nativeLoadModel: failed to load LoRA adapter from %s", lora_path.c_str());
            return 0;
        }
        llama_adapter_lora * adapters[1] = {session->lora};
        float scales[1] = {1.0f};
        const int32_t rc = llama_set_adapters_lora(session->ctx, adapters, 1, scales);
        if (rc != 0) {
            LOGE("nativeLoadModel: llama_set_adapters_lora failed (rc=%d)", rc);
            return 0;
        }
        LOGI("nativeLoadModel: attached LoRA adapter %s", lora_path.c_str());
    }

    const jlong handle = g_next_handle.fetch_add(1, std::memory_order_relaxed);
    const int32_t actual_ctx = session->n_ctx;
    const int32_t actual_seq_max = session->n_seq_max;
    const bool actual_hybrid = session->is_hybrid_or_recurrent;
    {
        std::lock_guard<std::mutex> lock(g_sessions_mutex);
        g_sessions.emplace(handle, std::move(session));
    }

    LOGI("nativeLoadModel: handle=%lld loaded model=%s (mmap=%d, nCtxSeq=%d, nSeqMax=%d, kvUnified=%d, hybrid=%d, threads=%d, lora=%d)",
         static_cast<long long>(handle),
         model_path.c_str(),
         use_mmap_j == JNI_TRUE ? 1 : 0,
         static_cast<int>(actual_ctx),
         static_cast<int>(actual_seq_max),
         cparams.kv_unified ? 1 : 0,
         actual_hybrid ? 1 : 0,
         static_cast<int>(n_threads_j),
         lora_path.empty() ? 0 : 1);
    return handle;
}

JNIEXPORT jobject JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeGenerate(
        JNIEnv * env,
        jclass /*clazz*/,
        jlong handle,
        jstring system_prompt_j,
        jstring user_prompt_j,
        jint max_tokens_j,
        jfloat temperature_j,
        jboolean allow_prefix_cache_j,
        jobject callback) {
    const auto t_start = std::chrono::steady_clock::now();

    auto session = get_session(handle);
    if (!session) {
        return make_generate_stats(env, "", 0, 0, 0, false, "Invalid or unloaded SLM handle");
    }

    // Allocate a unique monotonic generation ID BEFORE blocking on infer_mutex so any
    // nativeAbort() arriving while waiting on infer_mutex cancels this request instead of being lost.
    const uint64_t my_gen_id = session->gen_seq.fetch_add(1, std::memory_order_acq_rel) + 1;

    std::lock_guard<std::mutex> infer_lock(session->infer_mutex);

    auto elapsed_ms = [&t_start]() -> int64_t {
        const auto now = std::chrono::steady_clock::now();
        return std::chrono::duration_cast<std::chrono::milliseconds>(now - t_start).count();
    };

    if (session->session_closing.load(std::memory_order_acquire) ||
        session->ctx == nullptr ||
        session->model == nullptr) {
        return make_generate_stats(env, "", 0, elapsed_ms(), 0, true, "SLM handle unloaded");
    }

    if (session->is_gen_aborted(my_gen_id)) {
        return make_generate_stats(env, "", 0, elapsed_ms(), 0, true, "");
    }

    ActiveGenScope gen_scope(*session, my_gen_id);

    const bool allow_prefix_cache = (allow_prefix_cache_j == JNI_TRUE);
    const std::string sys = jstring_to_utf8(env, system_prompt_j);
    const std::string usr = jstring_to_utf8(env, user_prompt_j);

    // Exact Qwen3 / Qwen3.5 non-thinking ChatML prompt template.
    std::string prompt;
    prompt.reserve(sys.size() + usr.size() + 128);
    prompt += "<|im_start|>system\n";
    prompt += sys;
    prompt += "<|im_end|>\n<|im_start|>user\n";
    prompt += usr;
    prompt += "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n";

    const llama_vocab * vocab = llama_model_get_vocab(session->model);
    if (vocab == nullptr) {
        return make_generate_stats(env, "", 0, 0, 0, false, "Model vocabulary is null");
    }

    // Tokenize with parse_special=true so ChatML & <think></think> map to special token IDs.
    std::vector<llama_token> prompt_tokens;
    if (!tokenize_prompt_str(vocab, prompt, prompt_tokens)) {
        return make_generate_stats(env, "", 0, 0, 0, false, "Failed to tokenize prompt");
    }
    const int32_t n_prompt = static_cast<int32_t>(prompt_tokens.size());

    if (n_prompt >= session->n_ctx - 4) {
        return make_generate_stats(
                env,
                "",
                0,
                0,
                0,
                false,
                "Prompt exceeds context window (" + std::to_string(n_prompt) + "/" + std::to_string(session->n_ctx) + ")");
    }

    const int32_t max_gen = std::min<int32_t>(
            std::max<int32_t>(1, static_cast<int32_t>(max_tokens_j)),
            session->n_ctx - n_prompt - 1);

    // Resolve callback method once.
    jmethodID on_token_mid = nullptr;
    if (callback != nullptr) {
        jclass cb_cls = env->GetObjectClass(callback);
        if (cb_cls != nullptr) {
            on_token_mid = env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)V");
            env->DeleteLocalRef(cb_cls);
        }
    }

    // Reusable batch for chunked prefill and single-token decode.
    llama_batch batch = llama_batch_init(session->n_batch, 0, 1);

    // 1. Static prefix KV/recurrent state cache lookup/capture (hybrid Qwen3.5 + Qwen3 safe).
    int32_t prefill_start = 0;
    bool prefix_hit = false;
    int32_t prefix_len = 0;
    size_t cached_state_kb = 0;
    int64_t restore_ms = 0;

    std::vector<llama_token> prefix_tokens;
    if (allow_prefix_cache) {
        const size_t prefix_bytes = find_static_prefix_byte_len(prompt);
        if (prefix_bytes > 0 && prefix_bytes < prompt.size()) {
            std::vector<llama_token> candidate;
            if (tokenize_prompt_str(vocab, prompt.substr(0, prefix_bytes), candidate)) {
                int32_t matched = 0;
                const int32_t max_match = std::min<int32_t>(
                        static_cast<int32_t>(candidate.size()),
                        n_prompt - 1);
                while (matched < max_match && candidate[static_cast<size_t>(matched)] == prompt_tokens[static_cast<size_t>(matched)]) {
                    ++matched;
                }
                if (matched >= kMinCachedPrefixTokens) {
                    prefix_len = matched;
                    prefix_tokens.assign(prompt_tokens.begin(), prompt_tokens.begin() + matched);
                }
            }
        }
    }

    // Clear KV cache, recurrent/DeltaNet state, and any scoring prefix cache before prefill.
    session->clear_score_prefix_state_locked();
    llama_memory_clear(llama_get_memory(session->ctx), true);

    if (allow_prefix_cache && prefix_len >= kMinCachedPrefixTokens) {
        for (size_t i = 0; i < session->prefix_cache.size(); ++i) {
            if (session->prefix_cache[i].tokens == prefix_tokens) {
                const auto t_restore0 = std::chrono::steady_clock::now();
                const size_t restored = llama_state_seq_set_data(
                        session->ctx,
                        session->prefix_cache[i].state.data(),
                        session->prefix_cache[i].state.size(),
                        0);
                restore_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                        std::chrono::steady_clock::now() - t_restore0).count();
                if (restored > 0) {
                    prefix_hit = true;
                    prefill_start = prefix_len;
                    cached_state_kb = session->prefix_cache[i].state.size() / 1024u;
                    if (i + 1 < session->prefix_cache.size()) {
                        PrefixCacheEntry hit_entry = std::move(session->prefix_cache[i]);
                        session->prefix_cache.erase(session->prefix_cache.begin() + static_cast<ptrdiff_t>(i));
                        session->prefix_cache.push_back(std::move(hit_entry));
                    }
                } else {
                    session->prefix_cache_bytes -= session->prefix_cache[i].state.size();
                    session->prefix_cache.erase(session->prefix_cache.begin() + static_cast<ptrdiff_t>(i));
                    llama_memory_clear(llama_get_memory(session->ctx), true);
                }
                break;
            }
        }

        if (!prefix_hit) {
            const int32_t rc_prefix = decode_token_range_gen(*session, my_gen_id, batch, prompt_tokens, 0, prefix_len, false);
            if (rc_prefix == -2) {
                llama_batch_free(batch);
                return make_generate_stats(env, "", 0, elapsed_ms(), 0, true, "");
            }
            if (rc_prefix != 0) {
                llama_batch_free(batch);
                return make_generate_stats(
                        env, "", 0, elapsed_ms(), 0, false,
                        "llama_decode prefix failed (rc=" + std::to_string(rc_prefix) + ")");
            }
            prefill_start = prefix_len;

            // Snapshot sequence 0 state (Attention KV + DeltaNet recurrent state) into LRU cache.
            const size_t state_size = llama_state_seq_get_size(session->ctx, 0);
            if (state_size > 0 && state_size <= kMaxSinglePrefixBytes) {
                std::vector<uint8_t> state_buf(state_size);
                const size_t written = llama_state_seq_get_data(session->ctx, state_buf.data(), state_buf.size(), 0);
                if (written > 0) {
                    state_buf.resize(written);
                    cached_state_kb = written / 1024u;
                    while (!session->prefix_cache.empty() &&
                           (session->prefix_cache.size() >= kMaxPrefixCacheEntries ||
                            session->prefix_cache_bytes + state_buf.size() > kMaxPrefixCacheTotalBytes)) {
                        session->prefix_cache_bytes -= session->prefix_cache.front().state.size();
                        session->prefix_cache.erase(session->prefix_cache.begin());
                    }
                    session->prefix_cache_bytes += state_buf.size();
                    session->prefix_cache.push_back(PrefixCacheEntry{std::move(prefix_tokens), std::move(state_buf)});
                }
            }
        }
    }

    // Prefill remaining suffix tokens (or full prompt if prefix caching disabled/ineligible).
    const int32_t rc_suffix = decode_token_range_gen(*session, my_gen_id, batch, prompt_tokens, prefill_start, n_prompt, true);
    if (rc_suffix == -2) {
        llama_batch_free(batch);
        return make_generate_stats(env, "", 0, elapsed_ms(), 0, true, "");
    }
    if (rc_suffix != 0) {
        llama_batch_free(batch);
        return make_generate_stats(
                env, "", 0, elapsed_ms(), 0, false,
                "llama_decode prefill failed (rc=" + std::to_string(rc_suffix) + ")");
    }

    // 2. Build sampler chain.
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);

    const float temp = static_cast<float>(temperature_j);
    if (temp <= 0.01f) {
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.90f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp));
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    // 3. Autoregressive decode loop.
    std::string full_output;
    full_output.reserve(static_cast<size_t>(max_gen) * 4);
    std::string utf8_pending;

    int64_t ttft_ms = 0;
    int32_t generated_tokens = 0;
    int32_t cur_pos = n_prompt;
    bool aborted = false;
    std::string error_msg;

    for (int32_t step = 0; step < max_gen; ++step) {
        if (session->is_gen_aborted(my_gen_id)) {
            aborted = true;
            break;
        }

        const llama_token next_tok = llama_sampler_sample(smpl, session->ctx, -1);

        if (llama_vocab_is_eog(vocab, next_tok)) {
            break;
        }

        const std::string raw_piece = token_to_piece_str(vocab, next_tok, true);
        if (is_explicit_stop_piece(raw_piece)) {
            break;
        }

        if (generated_tokens == 0) {
            ttft_ms = elapsed_ms();
        }
        generated_tokens += 1;

        if (!llama_vocab_is_control(vocab, next_tok) && !raw_piece.empty()) {
            utf8_pending += raw_piece;
            const size_t ready_len = complete_utf8_prefix_len(utf8_pending);
            if (ready_len > 0) {
                std::string emit_chunk = utf8_pending.substr(0, ready_len);
                utf8_pending.erase(0, ready_len);
                full_output += emit_chunk;

                if (callback != nullptr && on_token_mid != nullptr) {
                    jstring j_chunk = utf8_to_jstring(env, emit_chunk);
                    if (j_chunk != nullptr) {
                        env->CallVoidMethod(callback, on_token_mid, j_chunk);
                        env->DeleteLocalRef(j_chunk);
                    }
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        aborted = true;
                        break;
                    }
                }
            }
        }

        if (session->is_gen_aborted(my_gen_id)) {
            aborted = true;
            break;
        }

        if (step + 1 >= max_gen) {
            break;
        }

        batch.n_tokens = 1;
        batch.token[0] = next_tok;
        batch.pos[0] = cur_pos++;
        batch.n_seq_id[0] = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0] = 1;

        const int32_t rc = llama_decode(session->ctx, batch);
        if (session->is_gen_aborted(my_gen_id) || rc == 2) {
            aborted = true;
            break;
        }
        if (rc != 0) {
            error_msg = "llama_decode step failed (rc=" + std::to_string(rc) + ")";
            break;
        }
    }

    // Flush any remaining pending bytes if generation ended normally.
    if (!aborted && error_msg.empty() && !utf8_pending.empty()) {
        full_output += utf8_pending;
        if (callback != nullptr && on_token_mid != nullptr) {
            jstring j_chunk = utf8_to_jstring(env, utf8_pending);
            if (j_chunk != nullptr) {
                env->CallVoidMethod(callback, on_token_mid, j_chunk);
                env->DeleteLocalRef(j_chunk);
            }
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        }
        utf8_pending.clear();
    }

    llama_sampler_free(smpl);
    llama_batch_free(batch);

    const int64_t total_ms = std::max<int64_t>(1, elapsed_ms());
    if (ttft_ms == 0 && generated_tokens > 0) {
        ttft_ms = total_ms;
    }

    LOGI("nativeGenerate: promptToks=%d cachedToks=%d hit=%d stateKb=%zu restoreMs=%lld ttftMs=%lld totalMs=%lld genToks=%d",
         static_cast<int>(n_prompt),
         static_cast<int>(prefix_len),
         prefix_hit ? 1 : 0,
         cached_state_kb,
         static_cast<long long>(restore_ms),
         static_cast<long long>(ttft_ms),
         static_cast<long long>(total_ms),
         static_cast<int>(generated_tokens));

    return make_generate_stats(
            env,
            full_output,
            ttft_ms,
            total_ms,
            generated_tokens,
            aborted,
            error_msg);
}

JNIEXPORT jfloatArray JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeScoreCandidatesBatch(
        JNIEnv * env,
        jclass /*clazz*/,
        jlong handle,
        jstring prefix_context_j,
        jobjectArray candidates_j,
        jint timeout_ms_j,
        jlong request_id_j) {
    if (candidates_j == nullptr || timeout_ms_j <= 0) {
        return make_empty_float_array(env);
    }
    const jsize num_candidates_j = env->GetArrayLength(candidates_j);
    if (num_candidates_j <= 0) {
        return make_empty_float_array(env);
    }

    auto session = get_session(handle);
    if (!session) {
        return make_empty_float_array(env);
    }

    const int64_t request_id = static_cast<int64_t>(request_id_j);
    const int64_t start_ns = steady_now_ns();
    const int64_t deadline_ns = start_ns + static_cast<int64_t>(timeout_ms_j) * 1'000'000LL;

    if (session->is_score_pre_cancelled(request_id) || steady_now_ns() >= deadline_ns) {
        return make_empty_float_array(env);
    }

    // Extract Java strings before acquiring infer_mutex to minimize JNI overhead under lock.
    const std::string raw_prefix = jstring_to_utf8(env, prefix_context_j);
    const size_t num_candidates = static_cast<size_t>(num_candidates_j);
    std::vector<std::string> raw_candidates(num_candidates);
    for (jsize i = 0; i < num_candidates_j; ++i) {
        auto * elem = static_cast<jstring>(env->GetObjectArrayElement(candidates_j, i));
        if (elem != nullptr) {
            raw_candidates[static_cast<size_t>(i)] = jstring_to_utf8(env, elem);
            env->DeleteLocalRef(elem);
        }
    }

    std::lock_guard<std::mutex> infer_lock(session->infer_mutex);

    if (session->session_closing.load(std::memory_order_acquire) ||
        session->ctx == nullptr ||
        session->model == nullptr ||
        steady_now_ns() >= deadline_ns) {
        return make_empty_float_array(env);
    }

    ActiveScoreScope score_scope(*session, request_id, deadline_ns);
    if (!score_scope.active || session->is_score_aborted_or_timed_out()) {
        return make_empty_float_array(env);
    }

    const llama_vocab * vocab = llama_model_get_vocab(session->model);
    if (vocab == nullptr) {
        return make_empty_float_array(env);
    }
    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    if (n_vocab <= 0) {
        return make_empty_float_array(env);
    }

    // Tokenize raw candidates directly (bypassing ChatML and <think> templates).
    std::vector<std::vector<llama_token>> cand_tokens(num_candidates);
    int32_t max_single_cand_tokens = 1;
    for (size_t i = 0; i < num_candidates; ++i) {
        if (raw_candidates[i].empty()) continue;
        if (!tokenize_raw_text(vocab, raw_candidates[i], cand_tokens[i])) {
            cand_tokens[i].clear();
            continue;
        }
        if (static_cast<int32_t>(cand_tokens[i].size()) > kMaxScoreCandidateTokens) {
            cand_tokens[i].resize(static_cast<size_t>(kMaxScoreCandidateTokens));
        }
        max_single_cand_tokens = std::max<int32_t>(
                max_single_cand_tokens,
                static_cast<int32_t>(cand_tokens[i].size()));
    }

    // Tokenize raw prefix context directly; fall back to a single start anchor when prefix is empty.
    std::vector<llama_token> prefix_tokens;
    if (!raw_prefix.empty()) {
        tokenize_raw_text(vocab, raw_prefix, prefix_tokens);
    }
    if (prefix_tokens.empty()) {
        prefix_tokens.push_back(resolve_start_anchor_token(vocab));
    }

    // Keep trailing prefix tokens within budget so all candidates fit in n_ctx with unified KV.
    const int32_t max_cand_reserve = std::min<int32_t>(
            session->n_ctx / 2,
            std::max<int32_t>(max_single_cand_tokens * kMaxParallelScoreCandidates, max_single_cand_tokens + 16));
    const int32_t max_prefix_len = std::min<int32_t>(
            kMaxScorePrefixTokens,
            std::max<int32_t>(1, session->n_ctx - max_cand_reserve - 16));
    if (static_cast<int32_t>(prefix_tokens.size()) > max_prefix_len) {
        prefix_tokens.erase(
                prefix_tokens.begin(),
                prefix_tokens.end() - static_cast<ptrdiff_t>(max_prefix_len));
    }
    const int32_t prefix_len = static_cast<int32_t>(prefix_tokens.size());

    llama_batch batch = llama_batch_init(session->n_batch, 0, 1);
    struct BatchGuard {
        llama_batch & b;
        ~BatchGuard() { llama_batch_free(b); }
    } batch_guard{batch};

    // 1. Incrementally maintain seq_id = 0 prefix state + cached last-token logits.
    const int32_t rc_prefix = prepare_score_prefix_locked(*session, batch, prefix_tokens, n_vocab);
    if (rc_prefix != 0 || session->is_score_aborted_or_timed_out()) {
        return make_empty_float_array(env);
    }

    // 2. Score token 0 of every candidate in O(1) from cached prefix last logits; collect multi-token candidates.
    std::vector<float> scores(num_candidates, kEmptyCandidateScore);
    std::vector<double> sum_logp(num_candidates, 0.0);
    std::vector<size_t> multi_indices;
    multi_indices.reserve(num_candidates);

    for (size_t i = 0; i < num_candidates; ++i) {
        if (cand_tokens[i].empty()) {
            scores[i] = kEmptyCandidateScore;
            continue;
        }
        const llama_token tok0 = cand_tokens[i][0];
        const double logp0 = (tok0 >= 0 && tok0 < n_vocab)
                ? (static_cast<double>(session->score_prefix_last_logits[static_cast<size_t>(tok0)]) -
                   session->score_prefix_last_log_z)
                : static_cast<double>(kEmptyCandidateScore);
        sum_logp[i] = logp0;
        if (cand_tokens[i].size() == 1) {
            scores[i] = static_cast<float>(logp0);
        } else {
            multi_indices.push_back(i);
        }
    }

    // 3. Score multi-token candidates in parallel shared-prefix batches (seq_id = 1..6), or safe fallback.
    if (!multi_indices.empty()) {
        llama_memory_t mem = llama_get_memory(session->ctx);

        if (session->n_seq_max < 2) {
            if (!score_candidates_sequential_fallback_locked(
                        *session, batch, prefix_tokens, cand_tokens, multi_indices, n_vocab, scores)) {
                return make_empty_float_array(env);
            }
        } else {
            const int32_t max_wave_seqs = std::min<int32_t>(
                    kMaxParallelScoreCandidates,
                    session->n_seq_max - 1);
            const int32_t kv_headroom = std::max<int32_t>(1, session->n_ctx - prefix_len);
            const int32_t max_wave_tokens = std::max<int32_t>(
                    1,
                    std::min({session->n_batch, session->n_outputs_max, kv_headroom}));

            struct EvalSlot {
                size_t cand_idx;
                llama_token target_tok;
                int32_t batch_idx;
            };
            std::vector<EvalSlot> eval_slots;
            eval_slots.reserve(static_cast<size_t>(max_wave_tokens));

            size_t cursor = 0;
            while (cursor < multi_indices.size()) {
                if (session->is_score_aborted_or_timed_out()) {
                    llama_memory_seq_keep(mem, 0);
                    return make_empty_float_array(env);
                }

                // Pack up to max_wave_seqs (6) candidates into a single llama_decode batch.
                std::vector<size_t> wave;
                wave.reserve(static_cast<size_t>(max_wave_seqs));
                int32_t wave_tokens = 0;

                while (cursor < multi_indices.size() &&
                       static_cast<int32_t>(wave.size()) < max_wave_seqs) {
                    const size_t cand_idx = multi_indices[cursor];
                    const int32_t need = static_cast<int32_t>(cand_tokens[cand_idx].size()) - 1;
                    if (!wave.empty() && wave_tokens + need > max_wave_tokens) {
                        break;
                    }
                    if (need > max_wave_tokens) {
                        // Single candidate exceeds one-shot batch budget -> score via sequential fallback.
                        break;
                    }
                    wave.push_back(cand_idx);
                    wave_tokens += need;
                    ++cursor;
                }

                if (wave.empty()) {
                    // Single oversized candidate fallback.
                    std::vector<size_t> single{multi_indices[cursor++]};
                    if (!score_candidates_sequential_fallback_locked(
                                *session, batch, prefix_tokens, cand_tokens, single, n_vocab, scores)) {
                        return make_empty_float_array(env);
                    }
                    continue;
                }

                // Ensure seq_id = 0 prefix state is intact before copying to seq_id = 1..wave.size().
                if (!session->score_prefix_valid || llama_memory_seq_pos_max(mem, 0) != prefix_len - 1) {
                    if (prepare_score_prefix_locked(*session, batch, prefix_tokens, n_vocab) != 0) {
                        return make_empty_float_array(env);
                    }
                }
                llama_memory_seq_keep(mem, 0);
                for (size_t w = 0; w < wave.size(); ++w) {
                    const llama_seq_id sid = static_cast<llama_seq_id>(w + 1);
                    llama_memory_seq_cp(mem, 0, sid, 0, prefix_len);
                }

                batch.n_tokens = 0;
                eval_slots.clear();
                for (size_t w = 0; w < wave.size(); ++w) {
                    const size_t cand_idx = wave[w];
                    const auto & toks = cand_tokens[cand_idx];
                    const int32_t m = static_cast<int32_t>(toks.size());
                    const llama_seq_id sid = static_cast<llama_seq_id>(w + 1);
                    for (int32_t j = 0; j < m - 1; ++j) {
                        const int32_t b_idx = batch.n_tokens++;
                        batch.token[b_idx] = toks[static_cast<size_t>(j)];
                        batch.pos[b_idx] = prefix_len + j;
                        batch.n_seq_id[b_idx] = 1;
                        batch.seq_id[b_idx][0] = sid;
                        batch.logits[b_idx] = 1;
                        eval_slots.push_back(EvalSlot{cand_idx, toks[static_cast<size_t>(j + 1)], b_idx});
                    }
                }

                const int32_t rc = llama_decode(session->ctx, batch);
                if (rc == 2 || session->is_score_aborted_or_timed_out()) {
                    llama_memory_seq_keep(mem, 0);
                    if (llama_memory_seq_pos_max(mem, 0) != prefix_len - 1) {
                        llama_memory_clear(mem, true);
                        session->clear_score_prefix_state_locked();
                    }
                    return make_empty_float_array(env);
                }

                if (rc != 0) {
                    LOGW("nativeScoreCandidatesBatch: parallel decode failed (rc=%d, hybrid=%d); falling back to sequential snapshot scoring",
                         static_cast<int>(rc),
                         session->is_hybrid_or_recurrent ? 1 : 0);
                    llama_memory_seq_keep(mem, 0);
                    if (!score_candidates_sequential_fallback_locked(
                                *session, batch, prefix_tokens, cand_tokens, wave, n_vocab, scores)) {
                        return make_empty_float_array(env);
                    }
                    continue;
                }

                bool logits_ok = true;
                for (const EvalSlot & slot : eval_slots) {
                    if (session->is_score_aborted_or_timed_out()) {
                        llama_memory_seq_keep(mem, 0);
                        return make_empty_float_array(env);
                    }
                    const float * logits = llama_get_logits_ith(session->ctx, slot.batch_idx);
                    if (logits == nullptr) {
                        logits_ok = false;
                        break;
                    }
                    sum_logp[slot.cand_idx] += exact_log_softmax_at(logits, n_vocab, slot.target_tok);
                }

                // Release temporary candidate sequences while keeping incremental seq_id = 0 prefix intact.
                llama_memory_seq_keep(mem, 0);
                if (llama_memory_seq_pos_max(mem, 0) != prefix_len - 1) {
                    llama_memory_clear(mem, true);
                    session->clear_score_prefix_state_locked();
                }

                if (!logits_ok) {
                    return make_empty_float_array(env);
                }

                for (size_t cand_idx : wave) {
                    scores[cand_idx] = static_cast<float>(
                            sum_logp[cand_idx] / static_cast<double>(cand_tokens[cand_idx].size()));
                }
            }
        }
    }

    if (session->is_score_aborted_or_timed_out()) {
        return make_empty_float_array(env);
    }

    const int64_t elapsed_ms = (steady_now_ns() - start_ns) / 1'000'000LL;
    LOGI("nativeScoreCandidatesBatch: rid=%lld prefixToks=%d cands=%zu multi=%zu elapsedMs=%lld",
         static_cast<long long>(request_id),
         static_cast<int>(prefix_len),
         num_candidates,
         multi_indices.size(),
         static_cast<long long>(elapsed_ms));

    jfloatArray out = env->NewFloatArray(num_candidates_j);
    if (out == nullptr) {
        return make_empty_float_array(env);
    }
    env->SetFloatArrayRegion(out, 0, num_candidates_j, scores.data());
    return out;
}

JNIEXPORT void JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeCancelScoreRequest(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle,
        jlong request_id_j) {
    auto session = get_session(handle);
    if (session) {
        session->cancel_score_request(static_cast<int64_t>(request_id_j));
    }
}

JNIEXPORT void JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeAbort(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle) {
    auto session = get_session(handle);
    if (session) {
        session->abort_all_pending();
    }
}

JNIEXPORT void JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeClearKvCache(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle) {
    auto session = get_session(handle);
    if (!session) return;
    std::lock_guard<std::mutex> infer_lock(session->infer_mutex);
    if (session->ctx != nullptr) {
        llama_memory_clear(llama_get_memory(session->ctx), true);
    }
    session->clear_prefix_cache_locked();
    session->clear_score_prefix_state_locked();
}

JNIEXPORT void JNICALL
Java_com_typefree_pro_localai_LlamaNativeBridge_nativeUnloadModel(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle) {
    std::shared_ptr<SlmSession> session;
    {
        std::lock_guard<std::mutex> lock(g_sessions_mutex);
        auto it = g_sessions.find(handle);
        if (it == g_sessions.end()) return;
        session = std::move(it->second);
        g_sessions.erase(it);
    }
    if (session) {
        session->mark_closing();
        // Wait for any in-flight generation/scoring to exit before destroying llama resources.
        std::lock_guard<std::mutex> infer_lock(session->infer_mutex);
        session->release_llama_resources_locked();
        LOGI("nativeUnloadModel: handle=%lld unloaded", static_cast<long long>(handle));
    }
}

} // extern "C"
