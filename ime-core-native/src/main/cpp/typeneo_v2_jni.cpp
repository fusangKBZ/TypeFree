// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "typeneo_v2_engine.h"

namespace {

typeneo::v2::TypeNeoV2Engine& GetEngine() {
  static typeneo::v2::TypeNeoV2Engine engine;
  return engine;
}

std::string BytesToString(JNIEnv* env, jbyteArray arr) {
  if (!arr) return {};
  const jsize len = env->GetArrayLength(arr);
  if (len <= 0) return {};
  std::string out(static_cast<size_t>(len), '\0');
  env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
  return out;
}

jbyteArray StringToBytes(JNIEnv* env, const std::string& s) {
  const jsize len = static_cast<jsize>(s.size());
  jbyteArray arr = env->NewByteArray(len);
  if (!arr) return nullptr;
  if (len > 0) {
    env->SetByteArrayRegion(arr, 0, len, reinterpret_cast<const jbyte*>(s.data()));
  }
  return arr;
}

void UnpackSpatialKeys(JNIEnv* env, jbyteArray packed, std::vector<typeneo::v2::V2SpatialKey>& out) {
  out.clear();
  if (!packed) return;
  const jsize len = env->GetArrayLength(packed);
  if (len < 12) return;
  std::vector<uint8_t> buf(static_cast<size_t>(len));
  env->GetByteArrayRegion(packed, 0, len, reinterpret_cast<jbyte*>(buf.data()));
  const size_t count = static_cast<size_t>(len) / 12u;
  out.reserve(count);
  for (size_t i = 0; i < count; ++i) {
    const uint8_t* p = buf.data() + i * 12u;
    typeneo::v2::V2SpatialKey sk;
    sk.key_char = static_cast<char>(p[0]);
    sk.alt_key1 = static_cast<char>(p[1]);
    sk.alt_key2 = static_cast<char>(p[2]);
    std::memcpy(&sk.alt_penalty1, p + 4, sizeof(float));
    std::memcpy(&sk.alt_penalty2, p + 8, sizeof(float));
    out.push_back(sk);
  }
}

void AppendLeU32(std::vector<uint8_t>& buf, uint32_t v) {
  buf.push_back(static_cast<uint8_t>(v & 0xFFu));
  buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
  buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
  buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

void AppendLeI32(std::vector<uint8_t>& buf, int32_t v) {
  uint32_t u = 0;
  std::memcpy(&u, &v, sizeof(u));
  AppendLeU32(buf, u);
}

void AppendLeF32(std::vector<uint8_t>& buf, float v) {
  uint32_t u = 0;
  std::memcpy(&u, &v, sizeof(u));
  AppendLeU32(buf, u);
}

void AppendLeU16(std::vector<uint8_t>& buf, uint16_t v) {
  buf.push_back(static_cast<uint8_t>(v & 0xFFu));
  buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
}

// Matches TypeNeoV2Bridge.unpackCandidates() exact little-endian binary wire layout:
//   int32 count
//   repeat count times:
//     f32 score, f32 wordLogProb, f32 neuralLogProb, i32 flags, i32 consumedKeys,
//     u16 textLen, u16 readingLen, byte[textLen] textUtf8, byte[readingLen] readingUtf8
jbyteArray PackCandidates(JNIEnv* env, const std::vector<typeneo::v2::V2Candidate>& cands) {
  std::vector<uint8_t> buf;
  buf.reserve(4u + cands.size() * 48u);
  AppendLeI32(buf, static_cast<int32_t>(cands.size()));
  for (const auto& c : cands) {
    const uint16_t tlen = static_cast<uint16_t>(std::min<size_t>(65535u, c.text.size()));
    const uint16_t rlen = static_cast<uint16_t>(std::min<size_t>(65535u, c.reading.size()));
    AppendLeF32(buf, c.score);
    AppendLeF32(buf, c.word_log_prob);
    AppendLeF32(buf, c.neural_log_prob);
    AppendLeI32(buf, c.flags);
    AppendLeI32(buf, c.consumed_keys);
    AppendLeU16(buf, tlen);
    AppendLeU16(buf, rlen);
    buf.insert(buf.end(),
               reinterpret_cast<const uint8_t*>(c.text.data()),
               reinterpret_cast<const uint8_t*>(c.text.data()) + tlen);
    buf.insert(buf.end(),
               reinterpret_cast<const uint8_t*>(c.reading.data()),
               reinterpret_cast<const uint8_t*>(c.reading.data()) + rlen);
  }
  const jsize total = static_cast<jsize>(buf.size());
  jbyteArray arr = env->NewByteArray(total);
  if (!arr) return nullptr;
  if (total > 0) {
    env->SetByteArrayRegion(arr, 0, total, reinterpret_cast<const jbyte*>(buf.data()));
  }
  return arr;
}

typeneo::v2::V2DecodeRequest BuildDecodeRequest(
    JNIEnv* env,
    jbyteArray raw_code,
    jbyteArray locked_prefix,
    jbyteArray preceding_ctx,
    jbyteArray after_ctx,
    jint app_domain_id,
    jint max_candidates,
    jint fuzzy_mask,
    jboolean enable_spatial,
    jboolean incognito,
    jbyteArray spatial_keys_packed) {
  typeneo::v2::V2DecodeRequest req;
  req.raw_code = BytesToString(env, raw_code);
  req.locked_prefix_pinyin = BytesToString(env, locked_prefix);
  req.preceding_context = BytesToString(env, preceding_ctx);
  req.after_context = BytesToString(env, after_ctx);
  req.app_domain_id = static_cast<int32_t>(app_domain_id);
  req.max_candidates = static_cast<int32_t>(max_candidates);
  req.fuzzy_mask = static_cast<int32_t>(fuzzy_mask);
  req.enable_spatial = (enable_spatial == JNI_TRUE);
  req.incognito = (incognito == JNI_TRUE);
  UnpackSpatialKeys(env, spatial_keys_packed, req.spatial_keys);
  return req;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeInitBaseLexicon(
    JNIEnv* env, jobject /*thiz*/, jbyteArray base_tdat_path_utf8) {
  return GetEngine().InitBaseLexicon(BytesToString(env, base_tdat_path_utf8))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeMountDeltaShard(
    JNIEnv* env, jobject /*thiz*/, jbyteArray shard_id_utf8, jbyteArray delta_tdat_path_utf8) {
  return GetEngine().MountDeltaShard(
             BytesToString(env, shard_id_utf8),
             BytesToString(env, delta_tdat_path_utf8))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeUnmountDeltaShard(
    JNIEnv* env, jobject /*thiz*/, jbyteArray shard_id_utf8) {
  return GetEngine().UnmountDeltaShard(BytesToString(env, shard_id_utf8))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeUpsertUserEntry(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray canonical_pinyin_utf8,
    jbyteArray text_utf8,
    jfloat log_boost,
    jint flags) {
  return GetEngine().UpsertUserEntry(
             BytesToString(env, canonical_pinyin_utf8),
             BytesToString(env, text_utf8),
             static_cast<float>(log_boost),
             static_cast<int>(flags))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeDeleteUserEntry(
    JNIEnv* env, jobject /*thiz*/, jbyteArray canonical_pinyin_utf8, jbyteArray text_utf8) {
  return GetEngine().DeleteUserEntry(
             BytesToString(env, canonical_pinyin_utf8),
             BytesToString(env, text_utf8))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeSetPinOrBlock(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray canonical_pinyin_utf8,
    jbyteArray text_utf8,
    jint state) {
  return GetEngine().SetPinOrBlock(
             BytesToString(env, canonical_pinyin_utf8),
             BytesToString(env, text_utf8),
             static_cast<int>(state))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeClearUserLayer(
    JNIEnv* /*env*/, jobject /*thiz*/) {
  GetEngine().ClearUserLayer();
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeUpdateSessionCache(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray before_ctx_utf8,
    jbyteArray after_ctx_utf8,
    jbyteArray chat_ctx_utf8,
    jint app_domain_id) {
  GetEngine().UpdateSessionCache(
      BytesToString(env, before_ctx_utf8),
      BytesToString(env, after_ctx_utf8),
      BytesToString(env, chat_ctx_utf8),
      static_cast<int32_t>(app_domain_id));
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeRecordUndoRejection(
    JNIEnv* env, jobject /*thiz*/, jbyteArray text_utf8) {
  GetEngine().RecordUndoRejection(BytesToString(env, text_utf8));
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeClearSessionCache(
    JNIEnv* /*env*/, jobject /*thiz*/) {
  GetEngine().ClearSessionCache();
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeLoadNeuralModel(
    JNIEnv* env, jobject /*thiz*/, jbyteArray safetensors_path_utf8) {
  return GetEngine().LoadNeuralModel(BytesToString(env, safetensors_path_utf8))
             ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeUnloadNeuralModel(
    JNIEnv* /*env*/, jobject /*thiz*/) {
  GetEngine().UnloadNeuralModel();
}

JNIEXPORT jboolean JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeIsNeuralLoaded(
    JNIEnv* /*env*/, jobject /*thiz*/) {
  return GetEngine().IsNeuralLoaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeCancelPending(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean clear_prefix_cache) {
  GetEngine().CancelPending(clear_prefix_cache == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeSetScoringWeights(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jfloat w_sp,
    jfloat w_nn,
    jfloat w_lex,
    jfloat w_pr,
    jfloat w_cache,
    jfloat w_user,
    jfloat w_dom) {
  GetEngine().SetScoringWeights(w_sp, w_nn, w_lex, w_pr, w_cache, w_user, w_dom);
}

JNIEXPORT jbyteArray JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeDecodePass1(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray raw_code_utf8,
    jbyteArray locked_prefix_utf8,
    jbyteArray preceding_ctx_utf8,
    jbyteArray after_ctx_utf8,
    jint app_domain_id,
    jint max_candidates,
    jint fuzzy_mask,
    jboolean enable_spatial,
    jboolean incognito,
    jbyteArray spatial_keys_packed) {
  auto req = BuildDecodeRequest(
      env, raw_code_utf8, locked_prefix_utf8, preceding_ctx_utf8, after_ctx_utf8,
      app_domain_id, max_candidates, fuzzy_mask, enable_spatial, incognito, spatial_keys_packed);
  auto cands = GetEngine().DecodePass1(req);
  return PackCandidates(env, cands);
}

JNIEXPORT jbyteArray JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeDecodeNeuralBeam(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray raw_code_utf8,
    jbyteArray locked_prefix_utf8,
    jbyteArray preceding_ctx_utf8,
    jbyteArray after_ctx_utf8,
    jint app_domain_id,
    jint max_candidates,
    jint fuzzy_mask,
    jboolean enable_spatial,
    jboolean incognito,
    jbyteArray spatial_keys_packed) {
  auto req = BuildDecodeRequest(
      env, raw_code_utf8, locked_prefix_utf8, preceding_ctx_utf8, after_ctx_utf8,
      app_domain_id, max_candidates, fuzzy_mask, enable_spatial, incognito, spatial_keys_packed);
  auto cands = GetEngine().DecodeNeuralBeam(req);
  return PackCandidates(env, cands);
}

JNIEXPORT jbyteArray JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativePredictNextPhrases(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray preceding_ctx_utf8,
    jint max_results,
    jboolean incognito) {
  auto cands = GetEngine().PredictNextPhrases(
      BytesToString(env, preceding_ctx_utf8),
      static_cast<int>(max_results),
      incognito == JNI_TRUE);
  return PackCandidates(env, cands);
}

JNIEXPORT jbyteArray JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeConvertTraditional(
    JNIEnv* env,
    jobject /*thiz*/,
    jbyteArray text_utf8,
    jbyteArray opencc_dir_utf8,
    jint mode) {
  const std::string res = GetEngine().ConvertTraditional(
      BytesToString(env, text_utf8),
      BytesToString(env, opencc_dir_utf8),
      static_cast<int>(mode));
  return StringToBytes(env, res);
}

JNIEXPORT jbyteArray JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeMapPunctuation(
    JNIEnv* env, jobject /*thiz*/, jint ascii_code, jboolean full_shape) {
  const std::string res = GetEngine().MapPunctuation(
      static_cast<int>(ascii_code), full_shape == JNI_TRUE);
  return StringToBytes(env, res);
}

JNIEXPORT jbyteArray JNICALL
Java_com_typefree_imecore_TypeNeoV2Bridge_nativeGetLastError(
    JNIEnv* env, jobject /*thiz*/) {
  return StringToBytes(env, GetEngine().GetLastError());
}

}  // extern "C"
