// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "layered_dat_lexicon.h"
#include "unified_flypy14_lattice.h"

namespace typeneo::v2 {

enum class ModelFormat : uint8_t {
  kNone = 0,
  kV2Gpt = 1,      // "chinese-ime-lm" (pos emb, LayerNorm, MHA, GELU, I8/F16/F32)
  kV3TypeNeo = 2,  // "typeneo-lm-v3"  (RoPE, SinkRingKVCache, RMSNorm, GQA, SwiGLU, I8/Q4_0)
};

enum class WeightDType : uint8_t {
  kF32 = 0,
  kF16 = 1,
  kI8 = 2,
  kQ4_0 = 3,
};

struct TensorSlice {
  const uint8_t* data = nullptr;
  WeightDType dtype = WeightDType::kF32;
  size_t rows = 0;
  size_t cols = 0;  // logical columns (for Q4_0, raw U8 bytes per row = cols/2)
  size_t byte_size = 0;
};

struct LinearOp {
  TensorSlice weight;
  const float* scale = nullptr;  // [rows] for I8; [rows * (cols / 32)] for Q4_0; nullptr for F32/F16
  const float* bias = nullptr;   // optional [rows] F32 (used by v2; nullptr for v3)
};

struct V2BlockWeights {
  const float* ln1_w = nullptr;
  const float* ln1_b = nullptr;
  LinearOp qkv;
  LinearOp proj;
  const float* ln2_w = nullptr;
  const float* ln2_b = nullptr;
  LinearOp fc;
  LinearOp out;
};

struct V3BlockWeights {
  const float* rms1_w = nullptr;
  LinearOp wq;
  LinearOp wk;
  LinearOp wv;
  LinearOp wo;
  const float* rms2_w = nullptr;
  LinearOp w_gate;
  LinearOp w_up;
  LinearOp w_down;
};

struct NeuralCoreConfig {
  ModelFormat format = ModelFormat::kNone;
  int vocab_size = 0;
  int n_layer = 0;
  int n_embd = 0;
  int n_head = 0;
  int n_kv_head = 0;
  int ffn_dim = 0;
  int context = 0;
  int context_chars = 64;
  int head_dim = 0;
  int sink_tokens = 4;
  float rope_theta = 10000.0f;
  float rms_norm_eps = 1e-6f;
  bool gelu_tanh = true;
  bool self_normalized = true;
  int bos_id = 2;
  int unk_id = 1;
  int fim_pre_id = 3;
  int fim_suf_id = 4;
  int fim_mid_id = 5;
};

// Standalone ARMv8.2 Dual-Q8 SDOT + Q4_0 + persistent thread-pool Neural Engine for TypeNeo v2/v3.
// Supports BOTH `chinese-ime-lm` (v2) AND `typeneo-lm-v3` (RoPE + Attention Sink Ring KV + GQA +
// SwiGLU + RMSNorm + FIM + I8/Q4_0 + optional aux_next2).
class NeuralCoreV2 {
 public:
  NeuralCoreV2();
  ~NeuralCoreV2();

  NeuralCoreV2(const NeuralCoreV2&) = delete;
  NeuralCoreV2& operator=(const NeuralCoreV2&) = delete;

  bool Load(const std::string& safetensors_path, std::string* error_out = nullptr);
  void Unload();
  bool IsLoaded() const noexcept;
  ModelFormat LoadedFormat() const noexcept;
  const NeuralCoreConfig& Config() const noexcept { return cfg_; }

  // Non-blocking cancellation of any in-flight scoring or beam decoding.
  void CancelPending(bool clear_prefix_cache = false);
  // Invalidate incremental beam levels (e.g. after updating ScoringWeights) while keeping prefix KV warm.
  void ClearBeamCache();

  // Prefix-Trie 4-way batched exact log-prob scoring of candidate strings given preceding context
  // (plus optional after_context via FIM for v3 models).
  // Returns per-candidate total log-prob (exact per-step logZ normalized) in caller's index order.
  std::vector<float> ScoreCandidates(
      const std::string& preceding_context,
      const std::string& after_context,
      const std::vector<std::string>& candidates);

  // Score an exact sequence of token IDs (used by host tests to verify bit-level PyTorch parity).
  // Computes mean_logprob over target tokens [1..ids.size()-1].
  bool ScoreTokenSequenceMeanLogProb(const std::vector<int>& token_ids, float* out_mean_logprob);

  // Word-Guided A* Lookahead Neural Beam Decoder:
  //   priority = g_neural + w_lex * g_lex + alpha * h*(s)
  // Combines Pass-1 lattice word macro-edges, slot single chars, exact per-step batched logZ,
  // SessionCacheLM, after_context (FIM for v3 + PMI fallback), and domain priors.
  std::vector<V2Candidate> DecodeNeuralBeam(
      const LayeredDatLexicon& lexicon,
      const SessionCacheLM& session_cache,
      const ScoringWeights& weights,
      const V2DecodeRequest& req,
      const LatticeBuildResult& lattice);

  // 2..4-char lexicon-constrained neural next-phrase continuation predictor.
  // Gracefully falls back to CHAR_LM bigram/trigram continuation when no neural model is loaded.
  std::vector<V2Candidate> PredictNextPhrases(
      const LayeredDatLexicon& lexicon,
      const SessionCacheLM& session_cache,
      const std::string& preceding_context,
      int max_results,
      bool incognito);

  std::string GetLastError() const;

 private:
  class MiniThreadPool;

  struct KvState {
    // Packed contiguous KV storage:
    //   [layer][pos][kv_dim] where kv_dim = n_kv_head * head_dim (for v2: n_embd).
    // For v3, stores PRE-RoPE K so Attention Sink ring eviction works with zero cliff.
    std::vector<float> k;
    std::vector<float> v;
    int len = 0;         // current active cached tokens (<= cfg_.context)
    int total_seen = 0;  // total tokens ever fed into this stream
  };

  void UnloadLocked();
  void SetLastError(const std::string& msg) const;
  bool IsCancelled(uint64_t gen) const noexcept {
    return cancel_gen_.load(std::memory_order_acquire) != gen;
  }

  // Tokenization helpers (v2: single char; v3: greedy longest-match hybrid CJK + English subword)
  void TokenizeTextLocked(std::string_view text, std::vector<int>& out_ids) const;
  void BuildContextTokensLocked(
      std::string_view preceding_context,
      std::string_view after_context,
      std::vector<int>& out_ids) const;

  // Embedding & linear primitives (with ARMv8.2 Dual-Q8 SDOT + Q4_0 + MiniThreadPool)
  void LookupEmbeddingLocked(int token_id, int pos_for_v2, float* out_vec) const;
  void ApplyLinearLocked(const LinearOp& layer, const float* input, float* output) const;
  void ApplyLinearBatchLocked(
      const LinearOp& layer,
      const float* const* inputs,
      float* const* outputs,
      int batch) const;

  // Compute exact logZ = log(sum_v exp(logit_v)) for a single hidden state or batch of up to 4
  float ComputeExactLogZLocked(const float* hidden_norm) const;
  void ComputeExactLogZBatchLocked(
      const float* const* hidden_norms,
      int batch,
      float* out_logz) const;

  // Score specific target token logit from final normalized hidden vector
  float ComputeTokenLogitLocked(const float* hidden_norm, int token_id) const;
  void ComputeAllVocabLogitsLocked(const float* hidden_norm, float* out_logits) const;

  // Single-step and 4-way batched forward pass returning final normalized hidden vector(s)
  bool ForwardStepLocked(int token_id, KvState& kv, float* out_hidden_norm, uint64_t gen);
  bool ForwardStepBatchLocked(
      const int* token_ids,
      KvState** kvs,
      float* const* out_hidden_norms,
      int batch,
      uint64_t gen);

  // Prefix KV cache management with LCP reuse across consecutive keystrokes
  bool EnsurePrefixReadyLocked(const std::vector<int>& ctx_tokens, uint64_t gen);
  bool EnsureContextKvLocked(
      const std::vector<int>& ctx_tokens,
      KvState& out_kv,
      std::vector<float>& out_last_hidden,
      uint64_t gen);

  struct IncBeamNode {
    int parent_idx = -1;
    int token_id = 0;
    float g_neural = 0.0f;
    float g_lex = 0.0f;
    float f_sp = 0.0f;
    float f_lex = 0.0f;
    float f_pr = 0.0f;
    float f_cache = 0.0f;
    float f_user = 0.0f;
    float f_dom = 0.0f;
    float word_lp = 0.0f;
    float f_priority = 0.0f;
    int32_t flags = 0;
    std::string text;
    std::string xiaohe;
    std::vector<uint32_t> cps;
    bool materialized = false;
    bool has_logz = false;
    float cached_logz = 0.0f;
    std::vector<float> hidden;
    std::vector<float> k_step;  // [n_layer * kv_dim]
    std::vector<float> v_step;  // [n_layer * kv_dim]
  };

  struct IncBeamLevel {
    std::string slot_key;
    int beam_width = 8;
    std::vector<IncBeamNode> nodes;
  };

  bool ForwardBeamBatchLocked(
      int level,
      const int* node_indices,
      int batch,
      uint64_t gen);
  bool MaterializeBeamLevelLocked(int level, uint64_t gen);
  bool ScoreCandidatesWithPrefixLocked(
      const std::vector<std::string>& candidates,
      std::vector<float>& out_scores,
      uint64_t gen);

  void EnsureKvAllocatedLocked(KvState& kv) const;
  void AppendKvWithSinkLocked(
      KvState& kv,
      int layer,
      const float* k_new,
      const float* v_new) const;

  mutable std::mutex mutex_;
  mutable std::mutex error_mutex_;
  mutable std::string last_error_;

  std::atomic<bool> loaded_{false};
  std::atomic<uint64_t> cancel_gen_{0};
  std::atomic<bool> clear_cache_flag_{false};

  // Mapped safetensors backing memory
  const uint8_t* mmap_base_ = nullptr;
  size_t mmap_size_ = 0;
#if defined(_WIN32)
  void* win_file_ = nullptr;
  void* win_mapping_ = nullptr;
#else
  int posix_fd_ = -1;
#endif
  std::vector<uint8_t> owned_buf_;

  NeuralCoreConfig cfg_;
  [[maybe_unused]] bool use_sdot_ = false;
  std::unique_ptr<MiniThreadPool> pool_;

  // Vocabulary & fast tokenizer index
  std::vector<std::string> id_to_token_;
  std::unordered_map<uint32_t, int> cp_to_id_;
  std::unordered_map<std::string, int> str_to_id_;
  size_t max_subword_bytes_ = 1;

  // Shared token embedding (tied LM head)
  LinearOp tok_emb_;

  // v2-specific weights
  TensorSlice pos_emb_;
  std::vector<V2BlockWeights> v2_blocks_;
  const float* ln_f_w_ = nullptr;
  const float* ln_f_b_ = nullptr;

  // v3-specific weights
  std::vector<V3BlockWeights> v3_blocks_;
  const float* rms_f_w_ = nullptr;
  bool has_aux_next2_ = false;
  LinearOp aux_next2_;
  std::vector<float> rope_cos_;  // [max_rope_pos * (head_dim / 2)]
  std::vector<float> rope_sin_;

  // Persistent prefix KV cache for LCP reuse
  std::vector<int> cached_prefix_tokens_;
  KvState cached_prefix_kv_;
  std::vector<float> cached_prefix_last_hidden_;
  float cached_prefix_logz_ = 0.0f;
  bool has_cached_prefix_logz_ = false;
  bool has_cached_prefix_ = false;

  // Cross-keystroke ancestor-linked incremental beam cache (28 KB/node, zero 7MB KV copies)
  std::vector<int> beam_cache_ctx_tokens_;
  std::vector<IncBeamLevel> beam_levels_;

  // Reusable scratch buffers (cleared in UnloadLocked)
  std::vector<float> scratch_logits_;
  mutable std::vector<float> scratch_batch_logits_;
};

}  // namespace typeneo::v2
