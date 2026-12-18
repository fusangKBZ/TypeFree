// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <memory>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <vector>

#include "layered_dat_lexicon.h"
#include "native_opencc.h"
#include "native_punctuator.h"
#include "neural_core_v2.h"
#include "unified_flypy14_lattice.h"

namespace typeneo::v2 {

// Thread-safe top-level engine facade owned as a process-wide singleton by typeneo_v2_jni.cpp
// (and directly testable from host C++ tests without JVM or Android runtime).
class TypeNeoV2Engine {
 public:
  TypeNeoV2Engine() = default;
  ~TypeNeoV2Engine() = default;

  TypeNeoV2Engine(const TypeNeoV2Engine&) = delete;
  TypeNeoV2Engine& operator=(const TypeNeoV2Engine&) = delete;

  bool InitBaseLexicon(const std::string& base_tdat_path);
  bool MountDeltaShard(const std::string& shard_id, const std::string& delta_tdat_path);
  bool UnmountDeltaShard(const std::string& shard_id);

  bool UpsertUserEntry(
      const std::string& canonical_pinyin,
      const std::string& text,
      float log_boost,
      int flags);
  bool DeleteUserEntry(const std::string& canonical_pinyin, const std::string& text);
  bool SetPinOrBlock(const std::string& canonical_pinyin, const std::string& text, int state);
  void ClearUserLayer();

  void UpdateSessionCache(
      const std::string& before_ctx,
      const std::string& after_ctx,
      const std::string& chat_ctx,
      int32_t app_domain_id);
  void RecordUndoRejection(const std::string& text);
  void ClearSessionCache();

  bool LoadNeuralModel(const std::string& safetensors_path);
  void UnloadNeuralModel();
  bool IsNeuralLoaded() const noexcept;
  void CancelPending(bool clear_prefix_cache = false);

  void SetScoringWeights(
      float w_sp,
      float w_nn,
      float w_lex,
      float w_pr,
      float w_cache,
      float w_user,
      float w_dom);

  std::vector<V2Candidate> DecodePass1(const V2DecodeRequest& req);
  std::vector<V2Candidate> DecodeNeuralBeam(const V2DecodeRequest& req);
  std::vector<V2Candidate> PredictNextPhrases(
      const std::string& preceding_context,
      int max_results,
      bool incognito);

  std::string ConvertTraditional(const std::string& text, const std::string& opencc_dir, int mode);
  std::string MapPunctuation(int ascii_code, bool full_shape);

  std::string GetLastError() const;

  // Accessors for host unit tests
  const LayeredDatLexicon& Lexicon() const noexcept { return lexicon_; }
  NeuralCoreV2& Neural() noexcept { return neural_; }

 private:
  void SetLastError(const std::string& msg) const;
  ScoringWeights GetWeightsSnapshot() const;
  static std::string BuildLatticeKey(const V2DecodeRequest& req);

  LayeredDatLexicon lexicon_;
  SessionCacheLM session_cache_;
  UnifiedFlypy14Lattice lattice_decoder_;
  NeuralCoreV2 neural_;
  NativeOpenCC opencc_;
  NativePunctuator punctuator_;

  mutable std::shared_mutex weights_mutex_;
  ScoringWeights weights_;

  // Cache the latest Pass-1 LatticeBuildResult (with h*(s)) so immediate DecodeNeuralBeam
  // on the same request reuses it with zero duplicate lexicon lookups!
  mutable std::mutex lattice_cache_mutex_;
  std::string last_lattice_key_;
  std::shared_ptr<const LatticeBuildResult> last_lattice_;

  mutable std::mutex error_mutex_;
  mutable std::string last_error_;
};

}  // namespace typeneo::v2
