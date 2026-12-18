// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace typeneo {

enum class TensorDType : uint8_t {
  kF32 = 0,
  kF16 = 1,
  kI8 = 2,
};

struct TensorView {
  const uint8_t* data = nullptr;
  TensorDType dtype = TensorDType::kF32;
  size_t rows = 0;
  size_t cols = 0;
  size_t byte_size = 0;
};

struct LinearLayer {
  TensorView weight;
  const float* scale = nullptr;  // per-row symmetric dequant scale for I8 weights (len = rows)
  const float* bias = nullptr;   // optional F32 bias (len = rows)
};

struct TransformerBlock {
  const float* ln1_w = nullptr;
  const float* ln1_b = nullptr;
  LinearLayer qkv;
  LinearLayer proj;
  const float* ln2_w = nullptr;
  const float* ln2_b = nullptr;
  LinearLayer fc;
  LinearLayer out;
};

struct NeuralModelConfig {
  int vocab = 0;
  int n_layer = 0;
  int n_head = 0;
  int n_embd = 0;
  int context = 256;
  int context_chars = 64;
  bool gelu_tanh = true;
  bool self_normalized = true;
};

struct BeamCandidateResult {
  std::string text;
  float mean_score = -1e6f;
};

/**
 * Zero-dependency C++17 + ARM64 NEON/SDOT character-level Transformer reranker for
 * `chinese-ime-lm` safetensors weights (e.g. `rerank-6x256.safetensors` 8.0 MB,
 * `rerank-8x448.safetensors` 24.5 MB).
 *
 * Key properties:
 * - Read-only `mmap` on Android/POSIX (zero Java heap footprint).
 * - Runtime ARMv8.2 ASIMDDP (`SDOT`) dispatch with exact baseline NEON fallback.
 * - Zero-allocation persistent lightweight thread pool (2-4 threads) for wide GEMM & vocab logZ.
 * - Cross-keystroke prefix KV-cache + prefix-sorted Trie 4-way batched candidate scoring.
 * - Optional per-step batched exact `logZ` in beam search to eliminate self-normalization drift.
 * - Dedicated mutex with `try_to_lock` on scoring path so UI keystrokes are never blocked.
 */
class NeuralReranker {
 public:
  NeuralReranker();
  ~NeuralReranker();

  NeuralReranker(const NeuralReranker&) = delete;
  NeuralReranker& operator=(const NeuralReranker&) = delete;

  static constexpr size_t kBmpVocabMaskBytes = 8192;
  static constexpr float kOovTokenPenalty = -11.5f;

  bool Load(const std::string& file_path, std::string* error_out = nullptr);
  void Unload();
  bool IsLoaded() const;
  std::vector<uint8_t> CopyBmpVocabMask() const;

  /**
   * Non-blocking batch scoring for candidate sentences given [preceding_context].
   * Returns mean per-character log-probability for each candidate, or empty vector if
   * no model is loaded or if the model lock is currently busy (e.g. loading/unloading).
   */
  std::vector<float> ScoreCandidatesTryLock(
      const std::string& preceding_context,
      const std::vector<std::string>& candidates,
      bool exact_logz = false);

  /**
   * Blocking variant used in unit tests / offline benchmarks.
   */
  std::vector<float> ScoreCandidates(
      const std::string& preceding_context,
      const std::vector<std::string>& candidates,
      bool exact_logz = false);

  /**
   * Non-blocking incremental character-level beam search over per-syllable candidate
   * character sets (e.g. 14-key Xiaohe Shuangpin slots).
   * Reuses cached prefix & per-level beam KV states across consecutive keystrokes and backspaces.
   * Returns empty vector when model is unloaded, inputs are invalid, or lock is busy.
   */
  std::vector<BeamCandidateResult> BeamDecodeSlotsTryLock(
      const std::string& preceding_context,
      const std::vector<std::string>& slot_char_lists,
      int early_beam = 20,
      int late_beam = 16,
      int early_steps = 3,
      int top_k = 6,
      const std::vector<std::vector<float>>* slot_priors = nullptr,
      bool exact_logz = true,
      const std::vector<std::string>* bridge_words = nullptr,
      bool step_exact_logz = true);

  /**
   * Blocking variant of [BeamDecodeSlotsTryLock] for offline parity checks and tests.
   */
  std::vector<BeamCandidateResult> BeamDecodeSlots(
      const std::string& preceding_context,
      const std::vector<std::string>& slot_char_lists,
      int early_beam = 20,
      int late_beam = 16,
      int early_steps = 3,
      int top_k = 6,
      const std::vector<std::vector<float>>* slot_priors = nullptr,
      bool exact_logz = true,
      const std::vector<std::string>* bridge_words = nullptr,
      bool step_exact_logz = true);

  void ClearBeamCache();
  void CancelPending(bool clear_prefix) noexcept;
  void SetPrefixReuseEnabled(bool enabled) noexcept;
  bool IsPrefixReuseEnabled() const noexcept;
  void SetStepExactLogZEnabled(bool enabled) noexcept;
  bool IsStepExactLogZEnabled() const noexcept;

 private:
  class MiniThreadPool;

  struct RequestSnapshot {
    uint64_t cancel_gen = 0;
    uint64_t session_gen = 0;
  };

  struct BeamNode {
    int32_t token_id = 0;
    int parent_idx = -1;
    double cum_score = 0.0;
    std::string text;
    bool kv_computed = false;
    bool log_z_computed = false;
    float cached_log_z = 0.0f;
    std::vector<float> hidden;  // len = n_embd (ln_f output after feeding token_id)
    std::vector<float> k_step;  // len = n_layer * n_embd
    std::vector<float> v_step;  // len = n_layer * n_embd
  };

  struct BeamLevel {
    std::string slot_chars;
    std::vector<float> slot_priors;
    std::string bridge_words;
    int beam_width = 0;
    bool step_exact_logz = false;
    size_t base_node_count = 0;
    std::vector<BeamNode> nodes;
  };

  void UnloadLocked();
  RequestSnapshot CaptureRequestSnapshot() const noexcept;
  bool IsRequestStale(const RequestSnapshot& snap) const noexcept;
  bool IsRequestStale(const RequestSnapshot* snap) const noexcept;
  void SyncSessionLocked();
  void InvalidateCandidateCacheLocked();
  void InvalidateDependentCachesLocked();
  void InvalidateAllCachesLocked();
  std::vector<int32_t> BuildPrefixIdsLocked(const std::string& preceding_context) const;
  std::vector<float> ScoreCandidatesLocked(
      const std::string& preceding_context,
      const std::vector<std::string>& candidates,
      bool exact_logz,
      const RequestSnapshot* snapshot = nullptr);
  std::vector<BeamCandidateResult> BeamDecodeSlotsLocked(
      const std::string& preceding_context,
      const std::vector<std::string>& slot_char_lists,
      int early_beam,
      int late_beam,
      int early_steps,
      int top_k,
      const std::vector<std::vector<float>>* slot_priors,
      bool exact_logz,
      const std::vector<std::string>* bridge_words,
      bool step_exact_logz,
      const RequestSnapshot* snapshot = nullptr);

  void EncodeUtf8ToIds(const std::string& text, std::vector<int32_t>& out_ids) const;
  bool EnsurePrefixCachedLocked(
      const std::vector<int32_t>& prefix_ids,
      const RequestSnapshot* snapshot = nullptr);
  bool StepTokenLocked(
      int32_t token_id,
      int pos,
      float* out_ln_f_hidden,
      const RequestSnapshot* snapshot = nullptr);
  bool MaterializeBeamLevelLocked(
      int level_idx,
      int prefix_len,
      const RequestSnapshot* snapshot = nullptr);
  bool StepTreeNodesBatchLocked(
      std::vector<BeamNode>* const* level_nodes,
      int level_idx,
      const int* node_indices,
      int count,
      int prefix_len,
      const RequestSnapshot* snapshot = nullptr);
  bool StepBeamBatchLocked(
      int level_idx,
      const int* node_indices,
      int count,
      int prefix_len,
      const RequestSnapshot* snapshot = nullptr);
  float ScoreTargetTokenLocked(const float* ln_f_hidden, int32_t target_id);
  float ComputeVocabLogZLocked(const float* ln_f_hidden) const;
  bool ComputeVocabLogZCancellableLocked(
      const float* ln_f_hidden,
      float* out_log_z,
      const RequestSnapshot* snapshot = nullptr) const;
  bool ComputeVocabLogZBatchPaddedLocked(
      const float* const* hiddens,
      int count,
      float* out_log_z,
      const RequestSnapshot* snapshot = nullptr) const;
  float RawTokenLogitLocked(const float* ln_f_hidden, int32_t safe_id) const;
  void DequantTokenRow(int32_t token_id, float* out_vec) const;
  void ApplyLinear(
      const LinearLayer& layer,
      const float* input,
      float* output,
      const RequestSnapshot* snapshot = nullptr) const;
  void ApplyLinearBatch(
      const LinearLayer& layer,
      const float* const* inputs,
      float* const* outputs,
      int batch,
      const RequestSnapshot* snapshot = nullptr) const;

  mutable std::mutex mutex_;
  mutable std::unique_ptr<MiniThreadPool> thread_pool_;
  std::atomic<bool> loaded_{false};
  std::atomic<bool> prefix_reuse_enabled_{true};
  std::atomic<bool> step_exact_logz_enabled_{true};
  std::atomic<uint64_t> cancel_gen_{0};
  std::atomic<uint64_t> session_gen_{0};
  uint64_t applied_session_gen_ = 0;
  std::string loaded_path_;

  // Backing file mapping (mmap on POSIX, heap buffer fallback on Windows)
  const uint8_t* mapped_ptr_ = nullptr;
  size_t mapped_size_ = 0;
  int mapped_fd_ = -1;
  std::vector<uint8_t> fallback_buf_;

  NeuralModelConfig cfg_{};
  int head_dim_ = 0;
  int ffn_dim_ = 0;
  int32_t bos_id_ = 2;
  int32_t unk_id_ = 1;
  std::unordered_map<uint32_t, int32_t> cp_to_id_;
  std::vector<std::string> id_to_utf8_;
  std::vector<uint8_t> bmp_vocab_mask_;

  // Model weights (non-owning pointers into mapped_ptr_)
  TensorView tok_w_{};
  const float* tok_scale_ = nullptr;
  TensorView pos_w_{};
  const float* ln_f_w_ = nullptr;
  const float* ln_f_b_ = nullptr;
  std::vector<TransformerBlock> blocks_;

  // Pre-allocated KV-cache & scratch buffers (zero heap alloc per keystroke)
  // Layout: k_cache_[layer][pos * n_embd + dim]
  std::vector<std::vector<float>> k_cache_;
  std::vector<std::vector<float>> v_cache_;

  std::vector<int32_t> cached_prefix_ids_;
  std::vector<float> cached_prefix_hidden_;
  bool cached_prefix_log_z_valid_ = false;
  float cached_prefix_log_z_ = 0.0f;

  // Prefix-Trie candidate rerank KV cache (isolated from beam_levels_)
  std::vector<int32_t> cand_trie_prefix_ids_;
  std::vector<std::vector<BeamNode>> cand_trie_levels_;
  size_t cand_trie_node_count_ = 0;

  // Incremental per-syllable beam decoder cache (isolated from candidate rerank Trie cache)
  std::vector<int32_t> beam_cache_prefix_ids_;
  std::vector<BeamLevel> beam_levels_;

  std::vector<float> scratch_x_;
  std::vector<float> scratch_y_;
  std::vector<float> scratch_qkv_;
  std::vector<float> scratch_attn_;
  std::vector<float> scratch_att_scores_;
  std::vector<float> scratch_ffn_;
  std::vector<float> scratch_tok_row_;

  // Reusable 4-way batch scratch buffers for memory-bandwidth-optimal beam & Trie materialization
  std::vector<float> batch_x_[4];
  std::vector<float> batch_y_[4];
  std::vector<float> batch_qkv_[4];
  std::vector<float> batch_attn_[4];
  std::vector<float> batch_ffn_[4];

  // Reusable dynamic Dual-Q8 activation quantization scratch buffers (for ARMv8.2 SDOT)
  mutable std::vector<int8_t> q8_hi_[4];
  mutable std::vector<int8_t> q8_lo_[4];
};

}  // namespace typeneo
