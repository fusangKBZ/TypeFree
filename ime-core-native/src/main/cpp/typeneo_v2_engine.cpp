// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include "typeneo_v2_engine.h"

#include <cmath>
#include <utility>

namespace typeneo::v2 {

void TypeNeoV2Engine::SetLastError(const std::string& msg) const {
  std::lock_guard<std::mutex> lk(error_mutex_);
  last_error_ = msg;
}

std::string TypeNeoV2Engine::GetLastError() const {
  std::lock_guard<std::mutex> lk(error_mutex_);
  return last_error_;
}

ScoringWeights TypeNeoV2Engine::GetWeightsSnapshot() const {
  std::shared_lock<std::shared_mutex> lk(weights_mutex_);
  return weights_;
}

std::string TypeNeoV2Engine::BuildLatticeKey(const V2DecodeRequest& req) {
  std::string key;
  key.reserve(req.raw_code.size() + req.locked_prefix_pinyin.size() +
              req.preceding_context.size() + req.after_context.size() + 32);
  key.append(req.raw_code);
  key.push_back('\x1F');
  key.append(req.locked_prefix_pinyin);
  key.push_back('\x1F');
  key.append(req.preceding_context);
  key.push_back('\x1F');
  key.append(req.after_context);
  key.push_back('\x1F');
  key.append(std::to_string(req.app_domain_id));
  key.push_back(':');
  key.append(std::to_string(req.fuzzy_mask));
  key.push_back(':');
  key.push_back(req.enable_spatial ? '1' : '0');
  key.push_back(req.incognito ? '1' : '0');
  key.push_back(':');
  key.append(std::to_string(req.spatial_keys.size()));
  return key;
}

bool TypeNeoV2Engine::InitBaseLexicon(const std::string& base_tdat_path) {
  std::string err;
  if (!lexicon_.InitBase(base_tdat_path, &err)) {
    SetLastError(err);
    return false;
  }
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  SetLastError("");
  return true;
}

bool TypeNeoV2Engine::MountDeltaShard(
    const std::string& shard_id,
    const std::string& delta_tdat_path) {
  std::string err;
  if (!lexicon_.MountDeltaShard(shard_id, delta_tdat_path, &err)) {
    SetLastError(err);
    return false;
  }
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  SetLastError("");
  return true;
}

bool TypeNeoV2Engine::UnmountDeltaShard(const std::string& shard_id) {
  const bool ok = lexicon_.UnmountDeltaShard(shard_id);
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  return ok;
}

bool TypeNeoV2Engine::UpsertUserEntry(
    const std::string& canonical_pinyin,
    const std::string& text,
    float log_boost,
    int flags) {
  session_cache_.ClearUndoRejection(text);
  const bool ok = lexicon_.UpsertUserEntry(canonical_pinyin, text, log_boost, flags);
  if (ok) {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  return ok;
}

bool TypeNeoV2Engine::DeleteUserEntry(
    const std::string& canonical_pinyin,
    const std::string& text) {
  session_cache_.RecordUndoRejection(text);
  const bool ok = lexicon_.DeleteUserEntry(canonical_pinyin, text);
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  return ok;
}

bool TypeNeoV2Engine::SetPinOrBlock(
    const std::string& canonical_pinyin,
    const std::string& text,
    int state) {
  const bool ok = lexicon_.SetPinOrBlock(canonical_pinyin, text, state);
  if (ok) {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  return ok;
}

void TypeNeoV2Engine::ClearUserLayer() {
  lexicon_.ClearUserLayer();
  std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
  last_lattice_key_.clear();
  last_lattice_.reset();
}

void TypeNeoV2Engine::UpdateSessionCache(
    const std::string& before_ctx,
    const std::string& after_ctx,
    const std::string& chat_ctx,
    int32_t app_domain_id) {
  session_cache_.Update(before_ctx, after_ctx, chat_ctx, app_domain_id);
}

void TypeNeoV2Engine::RecordUndoRejection(const std::string& text) {
  session_cache_.RecordUndoRejection(text);
  std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
  last_lattice_key_.clear();
  last_lattice_.reset();
}

void TypeNeoV2Engine::ClearSessionCache() {
  session_cache_.Clear();
}

bool TypeNeoV2Engine::LoadNeuralModel(const std::string& safetensors_path) {
  std::string err;
  if (!neural_.Load(safetensors_path, &err)) {
    SetLastError(err);
    return false;
  }
  SetLastError("");
  return true;
}

void TypeNeoV2Engine::UnloadNeuralModel() {
  neural_.Unload();
}

bool TypeNeoV2Engine::IsNeuralLoaded() const noexcept {
  return neural_.IsLoaded();
}

void TypeNeoV2Engine::CancelPending(bool clear_prefix_cache) {
  neural_.CancelPending(clear_prefix_cache);
}

void TypeNeoV2Engine::SetScoringWeights(
    float w_sp,
    float w_nn,
    float w_lex,
    float w_pr,
    float w_cache,
    float w_user,
    float w_dom) {
  auto clean = [](float v, float fallback) -> float {
    return std::isfinite(v) ? v : fallback;
  };
  {
    std::unique_lock<std::shared_mutex> lk(weights_mutex_);
    weights_.w_sp = clean(w_sp, weights_.w_sp);
    weights_.w_nn = clean(w_nn, weights_.w_nn);
    weights_.w_lex = clean(w_lex, weights_.w_lex);
    weights_.w_pr = clean(w_pr, weights_.w_pr);
    weights_.w_cache = clean(w_cache, weights_.w_cache);
    weights_.w_user = clean(w_user, weights_.w_user);
    weights_.w_dom = clean(w_dom, weights_.w_dom);
  }
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_.clear();
    last_lattice_.reset();
  }
  neural_.ClearBeamCache();
}

std::vector<V2Candidate> TypeNeoV2Engine::DecodePass1(const V2DecodeRequest& req) {
  const ScoringWeights w = GetWeightsSnapshot();
  auto built = std::make_shared<LatticeBuildResult>(
      lattice_decoder_.DecodePass1(lexicon_, session_cache_, w, req));
  const std::string key = BuildLatticeKey(req);
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    last_lattice_key_ = key;
    last_lattice_ = built;
  }
  return built->pass1_candidates;
}

std::vector<V2Candidate> TypeNeoV2Engine::DecodeNeuralBeam(const V2DecodeRequest& req) {
  const ScoringWeights w = GetWeightsSnapshot();
  const std::string key = BuildLatticeKey(req);
  std::shared_ptr<const LatticeBuildResult> lattice;
  {
    std::lock_guard<std::mutex> lk(lattice_cache_mutex_);
    if (last_lattice_ && last_lattice_key_ == key && !req.enable_spatial) {
      lattice = last_lattice_;
    }
  }
  if (!lattice) {
    lattice = std::make_shared<LatticeBuildResult>(
        lattice_decoder_.DecodePass1(lexicon_, session_cache_, w, req));
  }
  return neural_.DecodeNeuralBeam(lexicon_, session_cache_, w, req, *lattice);
}

std::vector<V2Candidate> TypeNeoV2Engine::PredictNextPhrases(
    const std::string& preceding_context,
    int max_results,
    bool incognito) {
  return neural_.PredictNextPhrases(
      lexicon_, session_cache_, preceding_context, max_results, incognito);
}

std::string TypeNeoV2Engine::ConvertTraditional(
    const std::string& text,
    const std::string& opencc_dir,
    int mode) {
  return opencc_.Convert(text, opencc_dir, mode);
}

std::string TypeNeoV2Engine::MapPunctuation(int ascii_code, bool full_shape) {
  return punctuator_.Map(ascii_code, full_shape);
}

}  // namespace typeneo::v2
