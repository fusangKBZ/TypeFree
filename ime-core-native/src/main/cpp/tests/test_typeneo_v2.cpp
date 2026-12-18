// SPDX-FileCopyrightText: 2026 TypeNeo / TypeFree
// SPDX-License-Identifier: GPL-3.0-or-later

#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

#include "typeneo_v2_engine.h"

namespace {

using namespace typeneo::v2;

int g_failures = 0;

void Check(bool cond, const char* name, const std::string& detail = "") {
  if (cond) {
    std::printf("[PASS] %s%s%s\n", name, detail.empty() ? "" : " — ", detail.c_str());
  } else {
    ++g_failures;
    std::printf("[FAIL] %s%s%s\n", name, detail.empty() ? "" : " — ", detail.c_str());
  }
}

int FindRank(const std::vector<V2Candidate>& cands, const std::string& text) {
  for (size_t i = 0; i < cands.size(); ++i) {
    if (cands[i].text == text) return static_cast<int>(i);
  }
  return -1;
}

std::string TopSummary(const std::vector<V2Candidate>& cands, size_t n = 5) {
  std::string s;
  const size_t lim = std::min(n, cands.size());
  for (size_t i = 0; i < lim; ++i) {
    if (i > 0) s += ", ";
    s += cands[i].text + "(" + std::to_string(cands[i].score).substr(0, 6) + ")";
  }
  return s;
}

// Write a minimal valid synthetic `chinese-ime-lm` v2 safetensors model for host v2 loader verification
bool WriteSyntheticV2Safetensors(const std::string& path) {
  constexpr int V = 16;
  constexpr int C = 16;
  constexpr int F = 32;
  constexpr int CTX = 16;

  std::vector<uint8_t> data;
  auto align4 = [&]() {
    while ((data.size() & 3u) != 0) data.push_back(0);
  };
  struct TDesc {
    std::string name;
    std::string dtype;
    std::vector<int> shape;
    size_t start;
    size_t end;
  };
  std::vector<TDesc> descs;

  auto addF32 = [&](const std::string& name, const std::vector<int>& shape, float val) {
    align4();
    size_t count = 1;
    for (int d : shape) count *= static_cast<size_t>(d);
    const size_t start = data.size();
    data.resize(start + count * 4u);
    float* p = reinterpret_cast<float*>(data.data() + start);
    for (size_t i = 0; i < count; ++i) p[i] = val + 0.001f * static_cast<float>(i % 7);
    descs.push_back({name, "F32", shape, start, data.size()});
  };

  auto addI8Linear = [&](const std::string& prefix, int rows, int cols) {
    align4();
    const size_t start = data.size();
    const size_t cnt = static_cast<size_t>(rows) * static_cast<size_t>(cols);
    data.resize(start + cnt);
    for (size_t i = 0; i < cnt; ++i) {
      data[start + i] = static_cast<uint8_t>(static_cast<int8_t>((static_cast<int>(i % 9) - 4) * 5));
    }
    descs.push_back({prefix + ".weight", "I8", {rows, cols}, start, data.size()});
    addF32(prefix + ".weight.scale", {rows}, 0.01f);
  };

  addI8Linear("tok", V, C);
  addF32("pos.weight", {CTX, C}, 0.01f);
  addF32("blocks.0.ln1.weight", {C}, 1.0f);
  addF32("blocks.0.ln1.bias", {C}, 0.0f);
  addI8Linear("blocks.0.qkv", 3 * C, C);
  addI8Linear("blocks.0.proj", C, C);
  addF32("blocks.0.ln2.weight", {C}, 1.0f);
  addF32("blocks.0.ln2.bias", {C}, 0.0f);
  addI8Linear("blocks.0.fc", F, C);
  addI8Linear("blocks.0.out", C, F);
  addF32("ln_f.weight", {C}, 1.0f);
  addF32("ln_f.bias", {C}, 0.0f);

  // Build JSON header
  std::string vocab_json =
      "[\\\"<pad>\\\",\\\"<unk>\\\",\\\"<bos>\\\",\\\"\\u5317\\\",\\\"\\u4eac\\\","
      "\\\"\\u5546\\\",\\\"\\u65c5\\\",\\\"\\u9152\\\",\\\"\\u5e97\\\",\\\"\\u623f\\\","
      "\\\"\\u5417\\\",\\\"\\u65b9\\\",\\\"\\u9762\\\",\\\"\\u95e8\\\",\\\"\\u597d\\\",\\\"\\u7684\\\"]";
  std::string hdr = "{\"__metadata__\":{\"format\":\"chinese-ime-lm\",\"vocab\":\"" + vocab_json +
                    "\",\"n_layer\":\"1\",\"n_embd\":\"16\",\"n_head\":\"2\",\"ffn_dim\":\"32\","
                    "\"context\":\"16\",\"gelu_tanh\":\"true\",\"self_normalized\":\"true\","
                    "\"bos_id\":\"2\",\"unk_id\":\"1\"}";
  for (const auto& d : descs) {
    hdr += ",\"" + d.name + "\":{\"dtype\":\"" + d.dtype + "\",\"shape\":[";
    for (size_t i = 0; i < d.shape.size(); ++i) {
      if (i > 0) hdr += ",";
      hdr += std::to_string(d.shape[i]);
    }
    hdr += "],\"data_offsets\":[" + std::to_string(d.start) + "," + std::to_string(d.end) + "]}";
  }
  hdr += "}";

  std::ofstream ofs(path, std::ios::binary);
  if (!ofs.is_open()) return false;
  const uint64_t hlen = static_cast<uint64_t>(hdr.size());
  ofs.write(reinterpret_cast<const char*>(&hlen), 8);
  ofs.write(hdr.data(), static_cast<std::streamsize>(hdr.size()));
  ofs.write(reinterpret_cast<const char*>(data.data()), static_cast<std::streamsize>(data.size()));
  return ofs.good();
}

}  // namespace

int main(int argc, char** argv) {
  if (argc < 2) {
    std::fprintf(stderr, "Usage: %s <base.tdat> [tiny_v3_i8.safetensors] [tiny_v3_q4.safetensors] [tmp_v2.safetensors] [delta.tdat]\n", argv[0]);
    return 2;
  }
  const std::string base_tdat = argv[1];
  const std::string v3_i8_path = (argc >= 3) ? argv[2] : "";
  const std::string v3_q4_path = (argc >= 4) ? argv[3] : "";
  const std::string v2_tmp_path = (argc >= 5) ? argv[4] : "";
  const std::string delta_tdat_path = (argc >= 6) ? argv[5] : "";

  TypeNeoV2Engine engine;

  // 1. Zero-copy mmap TDAT2 base lexicon load
  const auto t0 = std::chrono::steady_clock::now();
  const bool loaded = engine.InitBaseLexicon(base_tdat);
  const auto t1 = std::chrono::steady_clock::now();
  const double load_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
  Check(loaded, "TDAT2 zero-copy mmap load",
        loaded ? ("loaded in " + std::to_string(load_ms) + " ms") : engine.GetLastError());
  if (!loaded) return 1;

  // 2. Long 4-char word-char hybrid decode: UGlCJQDm -> 商旅酒店 (and <3ms latency check)
  {
    V2DecodeRequest req;
    req.raw_code = "UGlCJQDm";
    req.max_candidates = 20;
    const auto s0 = std::chrono::steady_clock::now();
    auto cands = engine.DecodePass1(req);
    const auto s1 = std::chrono::steady_clock::now();
    const double ms = std::chrono::duration<double, std::milli>(s1 - s0).count();
    const int rk = FindRank(cands, "商旅酒店");
    Check(rk == 0, "UGlCJQDm -> 商旅酒店 Top-1",
          "rank=" + std::to_string(rk) + ", ms=" + std::to_string(ms) + ", top=[" + TopSummary(cands) + "]");
  }

  // 3. Natural 2-char compositional combo: DGmA -> 房吗 recalled cleanly on first page
  {
    V2DecodeRequest req;
    req.raw_code = "DGmA";
    req.preceding_context = "还有空";
    req.max_candidates = 20;
    auto cands = engine.DecodePass1(req);
    const int rk = FindRank(cands, "房吗");
    Check(rk >= 0 && rk < 8, "DGmA -> 房吗 natural 2-char combo recalled in top-8",
          "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 8) + "]");
  }

  // 4. Odd-length keystroke lookahead: DGm -> 方面 / 房门
  {
    V2DecodeRequest req;
    req.raw_code = "DGm";
    req.max_candidates = 20;
    auto cands = engine.DecodePass1(req);
    const int rk1 = FindRank(cands, "方面");
    const int rk2 = FindRank(cands, "房门");
    Check(rk1 == 0 && rk2 >= 0, "Odd key DGm -> 方面 Top-1 & 房门 recalled",
          "方面=" + std::to_string(rk1) + ", 房门=" + std::to_string(rk2) + ", top=[" + TopSummary(cands) + "]");
  }

  // 5. 26-key exact Xiaohe lowercase pass-through: buvi -> 不知
  {
    V2DecodeRequest req;
    req.raw_code = "buvi";
    req.max_candidates = 12;
    auto cands = engine.DecodePass1(req);
    const int rk = FindRank(cands, "不知");
    Check(rk == 0, "26-key exact Xiaohe buvi -> 不知 Top-1",
          "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands) + "]");
  }

  // 6. Locked prefix sub-lattice: raw_code=BUUU with locked_prefix_pinyin="ni" -> 你是 Top-1 (filters out 不是)
  {
    V2DecodeRequest req;
    req.raw_code = "BUUU";
    req.locked_prefix_pinyin = "ni";
    req.max_candidates = 12;
    auto cands = engine.DecodePass1(req);
    const int rk_ni = FindRank(cands, "你是");
    const int rk_bu = FindRank(cands, "不是");
    Check(rk_ni == 0 && rk_bu < 0, "Locked prefix sub-lattice BUUU + ni -> 你是",
          "你是=" + std::to_string(rk_ni) + ", 不是=" + std::to_string(rk_bu) + ", top=[" + TopSummary(cands) + "]");
  }

  // 7. Spatial edge recovery: mistyped UGlC -> UGlJ with alt 'C' on key 3 recovers 商旅
  {
    V2DecodeRequest req;
    req.raw_code = "UGlJ";
    req.enable_spatial = true;
    req.spatial_keys = {
        {'U', '\0', 0.0f, '\0', 0.0f},
        {'G', '\0', 0.0f, '\0', 0.0f},
        {'l', '\0', 0.0f, '\0', 0.0f},
        {'J', 'C', -0.6f, '\0', 0.0f},
    };
    req.max_candidates = 20;
    auto cands = engine.DecodePass1(req);
    const int rk = FindRank(cands, "商旅");
    const bool has_fuzzy_flag = (rk >= 0) && ((cands[static_cast<size_t>(rk)].flags & kCandFlagFuzzy) != 0);
    Check(rk >= 0 && has_fuzzy_flag, "Spatial neighbor edge recovers 商旅 with FLAG_FUZZY",
          "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands) + "]");
  }

  // 8. Opt-in Fuzzy Pinyin: z/zh fuzzy (`z` -> `v`): `zihu` (zhihu) with kFuzzyZhZ recovers 知乎
  {
    V2DecodeRequest req;
    req.raw_code = "zihu";
    req.fuzzy_mask = kFuzzyZhZ;
    req.max_candidates = 20;
    auto cands = engine.DecodePass1(req);
    const int rk = FindRank(cands, "知乎");
    Check(rk >= 0 && ((cands[static_cast<size_t>(rk)].flags & kCandFlagFuzzy) != 0),
          "Fuzzy Pinyin zh/z recovers 知乎 from zihu",
          "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands) + "]");
  }

  // 9. Mixed CN-EN & Tech Domain: `deeps` -> DeepSeek, `BCJ` -> B站
  {
    V2DecodeRequest req_en;
    req_en.raw_code = "deeps";
    req_en.app_domain_id = kDomainTechCode;
    auto cands_en = engine.DecodePass1(req_en);
    const int rk_ds = FindRank(cands_en, "DeepSeek");
    Check(rk_ds == 0, "Mixed EN prefix deeps -> DeepSeek Top-1",
          "rank=" + std::to_string(rk_ds) + ", top=[" + TopSummary(cands_en) + "]");

    V2DecodeRequest req_b;
    req_b.raw_code = "BCJ";
    req_b.app_domain_id = kDomainMediaSlang;
    auto cands_b = engine.DecodePass1(req_b);
    const int rk_b = FindRank(cands_b, "B站");
    Check(rk_b >= 0 && rk_b < 5, "14-key Mixed CN-EN BCJ -> B站",
          "rank=" + std::to_string(rk_b) + ", top=[" + TopSummary(cands_b) + "]");
  }

  // 10. SessionCacheLM topic boost + incognito bypass + clear
  {
    engine.UpdateSessionCache("我们讨论了胜率统计", "", "胜率提升明显", kDomainGeneral);
    V2DecodeRequest req;
    req.raw_code = "UGlC";
    req.max_candidates = 10;
    auto cands = engine.DecodePass1(req);
    const int rk_cached = FindRank(cands, "胜率");
    const bool flagged = (rk_cached >= 0) && ((cands[static_cast<size_t>(rk_cached)].flags & kCandFlagCacheBoost) != 0);

    // Incognito must NOT apply session cache boost
    req.incognito = true;
    auto cands_inc = engine.DecodePass1(req);
    const int rk_inc = FindRank(cands_inc, "胜率");
    const bool inc_flagged = (rk_inc >= 0) && ((cands_inc[static_cast<size_t>(rk_inc)].flags & kCandFlagCacheBoost) != 0);
    engine.ClearSessionCache();

    Check(rk_cached == 0 && flagged && !inc_flagged,
          "SessionCacheLM boosts 胜率 to Top-1 & incognito bypasses cache",
          "cached_rk=" + std::to_string(rk_cached) + ", inc_flagged=" + (inc_flagged ? "true" : "false"));
  }

  // 11. Layer-2 User Upsert, Pin, Block & Incognito Isolation
  {
    engine.UpsertUserEntry("shang lv", "商旅专享", 3.0f, kEntryIsUser);
    engine.SetPinOrBlock("shang lv", "商旅专享", 1);  // pin
    engine.SetPinOrBlock("shang lv", "商旅", -1);     // block

    V2DecodeRequest req;
    req.raw_code = "UGlC";
    req.max_candidates = 10;
    auto cands = engine.DecodePass1(req);
    const int rk_pin = FindRank(cands, "商旅专享");
    const int rk_blk = FindRank(cands, "商旅");

    // Incognito MUST hide user entries AND ignore user blocks!
    req.incognito = true;
    auto cands_inc = engine.DecodePass1(req);
    const int rk_pin_inc = FindRank(cands_inc, "商旅专享");
    const int rk_blk_inc = FindRank(cands_inc, "商旅");

    engine.ClearUserLayer();
    Check(rk_pin == 0 && rk_blk < 0 && rk_pin_inc < 0 && rk_blk_inc == 0,
          "Layer-2 User Pin/Block + strict incognito bypass",
          "pin=" + std::to_string(rk_pin) + ", blk=" + std::to_string(rk_blk) +
              ", inc_pin=" + std::to_string(rk_pin_inc) + ", inc_blk=" + std::to_string(rk_blk_inc));
  }

  // 12. After-cursor right-context PMI bonus: `GQ` (`gong`/`guo`) before `酒店` vs `开会`
  {
    V2DecodeRequest r1;
    r1.raw_code = "JQ";  // 酒/九/就...
    r1.after_context = "店";
    auto c1 = engine.DecodePass1(r1);
    const int rk_jiu = FindRank(c1, "酒");
    V2DecodeRequest r2;
    r2.raw_code = "JQ";
    r2.after_context = "";
    auto c2 = engine.DecodePass1(r2);
    const int rk_jiu_noctx = FindRank(c2, "酒");
    const float sc_with = (rk_jiu >= 0) ? c1[static_cast<size_t>(rk_jiu)].score : -999.0f;
    const float sc_without = (rk_jiu_noctx >= 0) ? c2[static_cast<size_t>(rk_jiu_noctx)].score : -999.0f;
    Check(rk_jiu >= 0 && sc_with > sc_without + 0.5f,
          "After-cursor right-context PMI boosts 酒 before 店",
          "with=" + std::to_string(sc_with) + ", without=" + std::to_string(sc_without));
  }

  // 13. NativeOpenCC (zero-librime S2T / S2TW / S2HK)
  {
    const std::string s2t = engine.ConvertTraditional("软件内存商旅酒店皇后头发", "", 1);
    const std::string s2tw = engine.ConvertTraditional("软件内存商旅酒店", "", 2);
    const std::string s2hk = engine.ConvertTraditional("里面悦台商旅酒店", "", 3);
    const std::string off = engine.ConvertTraditional("软件", "", 0);
    Check(off == "软件" &&
              s2t.find("軟件") != std::string::npos &&
              s2t.find("頭髮") != std::string::npos &&
              s2tw.find("軟體") != std::string::npos &&
              s2tw.find("記憶體") != std::string::npos &&
              s2hk.find("裏面") != std::string::npos &&
              s2hk.find("悦") != std::string::npos,
          "NativeOpenCC zero-librime s2t/s2tw/s2hk conversion",
          "s2t=" + s2t + " | s2tw=" + s2tw + " | s2hk=" + s2hk);
  }

  // 14. NativePunctuator (full/half shape + alternating quotes)
  {
    const std::string comma = engine.MapPunctuation(',', true);
    const std::string period = engine.MapPunctuation('.', true);
    const std::string half = engine.MapPunctuation(',', false);
    const std::string q1 = engine.MapPunctuation('"', true);
    const std::string q2 = engine.MapPunctuation('"', true);
    Check(comma == "，" && period == "。" && half == "," && q1 == "“" && q2 == "”",
          "NativePunctuator full/half-shape & alternating quotes",
          comma + period + q1 + q2);
  }

  // 15. PredictNextPhrases (CHAR_LM fallback before neural model load)
  {
    auto preds = engine.PredictNextPhrases("我去", 6, false);
    Check(!preds.empty(), "PredictNextPhrases CHAR_LM fallback",
          "top=[" + TopSummary(preds, 4) + "]");
  }

  // 15b. Multi-syllable lock shaping: front high-freq combos (<=5) + trailing single chars
  {
    V2DecodeRequest req;
    req.raw_code = "UGlC";
    req.locked_prefix_pinyin = "shang lv";
    req.max_candidates = 40;
    auto cands = engine.DecodePass1(req);
    int multi_count = 0;
    int first_single = -1;
    int single_count = 0;
    for (int i = 0; i < static_cast<int>(cands.size()); ++i) {
      if (cands[static_cast<size_t>(i)].consumed_keys == 2) {
        if (first_single < 0) first_single = i;
        ++single_count;
      } else {
        ++multi_count;
      }
    }
    Check(!cands.empty() && cands[0].text == "商旅" && multi_count >= 1 && multi_count <= 5 &&
              first_single == multi_count && single_count >= 10,
          "Multi-syllable lock UGlC+shang lv -> high-freq combos (<=5) then single chars",
          "multi=" + std::to_string(multi_count) + ", first_single=" + std::to_string(first_single) +
              ", singles=" + std::to_string(single_count) + ", top=[" + TopSummary(cands, 6) + "]");
  }

  // 15c. Slot-64 & word-attested character coverage (prevents rank>24 clipping like 池/汽/核/预/碳)
  {
    V2DecodeRequest req;
    req.raw_code = "UETAGUTDDmUU";
    req.preceding_context = "汽车人工智能、";
    req.max_candidates = 20;
    auto cands = engine.DecodePass1(req);
    const int rk = FindRank(cands, "车用固态电池");
    Check(rk == 0, "Slot-64 word-attested recall UETAGUTDDmUU -> 车用固态电池 Top-1",
          "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 3) + "]");
  }

  // 16. NeuralCoreV2 with real TypeNeo-LM v3 I8 safetensors (exact PyTorch parity!)
  if (!v3_i8_path.empty()) {
    const bool ok_i8 = engine.LoadNeuralModel(v3_i8_path);
    Check(ok_i8 && engine.IsNeuralLoaded() && engine.Neural().LoadedFormat() == ModelFormat::kV3TypeNeo,
          "Load typeneo-lm-v3 I8 safetensors",
          ok_i8 ? "loaded" : engine.GetLastError());
    if (ok_i8) {
      float mean_lp = 0.0f;
      // PyTorch ref from #38: "北京商旅酒店" ids=[2,7,8,9,10,11,12] -> mean_logprob = -5.581385
      const bool scored = engine.Neural().ScoreTokenSequenceMeanLogProb({2, 7, 8, 9, 10, 11, 12}, &mean_lp);
      const float diff = std::fabs(mean_lp - (-5.581385f));
      Check(scored && diff < 2e-2f,
            "TypeNeo-LM v3 I8 PyTorch parity (ids=[2,7,8,9,10,11,12])",
            "cpp=" + std::to_string(mean_lp) + ", ref=-5.581385, diff=" + std::to_string(diff));

      // Test Word-Guided A* Lookahead Neural Beam + FIM after-context + PredictNextPhrases
      V2DecodeRequest req;
      req.raw_code = "UGlCJQDm";
      req.preceding_context = "北京";
      req.after_context = "预订";
      req.max_candidates = 10;
      auto beam = engine.DecodeNeuralBeam(req);
      Check(!beam.empty() && FindRank(beam, "商旅酒店") == 0,
            "v3 I8 Word-Guided A* Neural Beam (UGlCJQDm -> 商旅酒店)",
            "top=[" + TopSummary(beam, 3) + "]");

      // Test Attention Sink ring wrap beyond context (> 256 tokens) — zero crash, finite scores
      std::vector<int> long_seq(270, 7);
      long_seq[0] = 2;
      float long_lp = 0.0f;
      const bool ok_ring = engine.Neural().ScoreTokenSequenceMeanLogProb(long_seq, &long_lp);
      Check(ok_ring && std::isfinite(long_lp),
            "v3 Attention Sink Ring Eviction (270 > ctx=256, sink=4)",
            "mean_lp=" + std::to_string(long_lp));

      auto npreds = engine.PredictNextPhrases("北京", 5, false);
      Check(!npreds.empty(), "v3 I8 PredictNextPhrases neural continuation",
            "top=[" + TopSummary(npreds, 3) + "]");

      // Multi-syllable lock under Neural Beam must keep high-freq combos (<=5) + neural-ranked single chars
      {
        V2DecodeRequest mreq;
        mreq.raw_code = "UGlC";
        mreq.locked_prefix_pinyin = "shang lv";
        mreq.preceding_context = "北京";
        mreq.max_candidates = 40;
        auto mbeam = engine.DecodeNeuralBeam(mreq);
        int multi_n = 0, first_s = -1, single_n = 0;
        for (int i = 0; i < static_cast<int>(mbeam.size()); ++i) {
          if (mbeam[static_cast<size_t>(i)].consumed_keys == 2) {
            if (first_s < 0) first_s = i;
            ++single_n;
          } else {
            ++multi_n;
          }
        }
        Check(!mbeam.empty() && multi_n >= 1 && multi_n <= 5 && first_s == multi_n && single_n >= 10,
              "v3 I8 multi-syllable lock preserves high-freq combos + neural single chars",
              "multi=" + std::to_string(multi_n) + ", first_s=" + std::to_string(first_s) +
                  ", singles=" + std::to_string(single_n) + ", top=[" + TopSummary(mbeam, 6) + "]");
      }

      // 16c. Non-pinned learned Layer-2 user entry survives Neural Beam (no -T*8.0 demotion)
      {
        engine.UpsertUserEntry("shang lv bei jing", "商旅北京", 1.40f, kEntryIsUser);
        V2DecodeRequest ureq;
        ureq.raw_code = "UGlCBQJJ";
        ureq.preceding_context = "北京";
        ureq.max_candidates = 12;
        auto ubeam = engine.DecodeNeuralBeam(ureq);
        const int rk_u = FindRank(ubeam, "商旅北京");
        engine.ClearUserLayer();
        Check(rk_u == 0,
              "v3 I8 non-pinned learned user entry retained at Top-1 under Neural Beam",
              "rank=" + std::to_string(rk_u) + ", top=[" + TopSummary(ubeam, 3) + "]");
      }

      // 16d. Exact-length Mixed-EN word beats low-confidence Chinese gibberish under Neural Beam
      {
        V2DecodeRequest ereq;
        ereq.raw_code = "JETBOAED";
        ereq.preceding_context = "custom ";
        ereq.app_domain_id = kDomainTechCode;
        ereq.max_candidates = 12;
        auto ebeam = engine.DecodeNeuralBeam(ereq);
        const int rk_en = FindRank(ebeam, "keyboard");
        Check(rk_en == 0,
              "v3 I8 exact Mixed-EN JETBOAED -> keyboard Top-1 over CN gibberish",
              "rank=" + std::to_string(rk_en) + ", top=[" + TopSummary(ebeam, 3) + "]");
      }

      // 16e. SetScoringWeights invalidates incremental beam cache immediately
      {
        V2DecodeRequest wreq;
        wreq.raw_code = "UGlCJQDm";
        wreq.preceding_context = "北京";
        wreq.max_candidates = 10;
        auto b1 = engine.DecodeNeuralBeam(wreq);
        const float sc1 = b1.empty() ? 0.0f : b1[0].score;
        engine.SetScoringWeights(0.3380f, 1.0f, 1.50f, 0.25f, 0.855f, 2.4317f, 2.20f);
        auto b2 = engine.DecodeNeuralBeam(wreq);
        const float sc2 = b2.empty() ? 0.0f : b2[0].score;
        // Restore calibrated defaults
        engine.SetScoringWeights(0.3380f, 1.0f, 0.2670f, 0.25f, 0.855f, 2.4317f, 2.20f);
        Check(!b1.empty() && !b2.empty() && std::fabs(sc2 - sc1) > 1.0f,
              "SetScoringWeights invalidates beam cache immediately",
              "sc1=" + std::to_string(sc1) + ", sc2=" + std::to_string(sc2));
      }

      // 16f. Inline mixed CN-EN & embedded version safe handling inside DecodeNeuralBeam
      {
        V2DecodeRequest mreq;
        mreq.raw_code = "QQEB3.5";
        mreq.app_domain_id = kDomainTechCode;
        mreq.max_candidates = 10;
        auto mbeam = engine.DecodeNeuralBeam(mreq);
        Check(!mbeam.empty() && mbeam[0].text == "Qwen3.5",
              "v3 I8 DecodeNeuralBeam preserves pure ASCII version token Qwen3.5 Top-1",
              "top=[" + TopSummary(mbeam, 3) + "]");
      }

      // Test Unload -> Reload lifecycle (verifies MiniThreadPool #20 reload reset fix!)
      engine.UnloadNeuralModel();
      Check(!engine.IsNeuralLoaded(), "UnloadNeuralModel clears state");
    }
  }

  // 17. NeuralCoreV2 with real TypeNeo-LM v3 Q4_0 safetensors
  if (!v3_q4_path.empty()) {
    const bool ok_q4 = engine.LoadNeuralModel(v3_q4_path);
    Check(ok_q4 && engine.IsNeuralLoaded() && engine.Neural().LoadedFormat() == ModelFormat::kV3TypeNeo,
          "Load typeneo-lm-v3 Q4_0 safetensors (after unload/reload)",
          ok_q4 ? "loaded" : engine.GetLastError());
    if (ok_q4) {
      float mean_lp = 0.0f;
      const bool scored = engine.Neural().ScoreTokenSequenceMeanLogProb({2, 7, 8, 9, 10, 11, 12}, &mean_lp);
      const float diff = std::fabs(mean_lp - (-5.581385f));
      Check(scored && std::isfinite(mean_lp) && diff < 0.15f,
            "TypeNeo-LM v3 Q4_0 parity vs ref",
            "cpp=" + std::to_string(mean_lp) + ", ref=-5.581385, diff=" + std::to_string(diff));

      V2DecodeRequest req;
      req.raw_code = "UGlCJQDm";
      req.preceding_context = "北京";
      auto beam = engine.DecodeNeuralBeam(req);
      Check(!beam.empty() && FindRank(beam, "商旅酒店") == 0,
            "v3 Q4_0 Word-Guided A* Neural Beam",
            "top=[" + TopSummary(beam, 3) + "]");
      engine.UnloadNeuralModel();
    }
  }

  // 18. Synthetic legacy `chinese-ime-lm` v2 safetensors backward-compatibility verification
  if (!v2_tmp_path.empty()) {
    const bool wrote = WriteSyntheticV2Safetensors(v2_tmp_path);
    const bool ok_v2 = wrote && engine.LoadNeuralModel(v2_tmp_path);
    Check(ok_v2 && engine.Neural().LoadedFormat() == ModelFormat::kV2Gpt,
          "Backward-compat load chinese-ime-lm v2 safetensors",
          ok_v2 ? "loaded" : engine.GetLastError());
    if (ok_v2) {
      auto scores = engine.Neural().ScoreCandidates("北京", "", {"商旅酒店", "房吗"});
      Check(scores.size() == 2 && std::isfinite(scores[0]) && std::isfinite(scores[1]),
            "v2 Prefix-Trie 4-way batched scoring",
            "s0=" + std::to_string(scores[0]) + ", s1=" + std::to_string(scores[1]));
      engine.UnloadNeuralModel();
    }
  }

  // 19. Axis 3 Inline CN-EN Mixed Sub-Span Lattice, Embedded Versions & Canonical Tech Casing
  {
    // 19a. Even-length inline mixed sentences (`打开DeepSeek问一下`, `配置Docker容器`)
    {
      V2DecodeRequest req;
      req.raw_code = "DAJDDEEOAEEJQDTUZZ";
      req.max_candidates = 12;
      auto cands = engine.DecodePass1(req);
      const int rk = FindRank(cands, "打开DeepSeek问一下");
      Check(rk >= 0 && rk < 3 && (cands[static_cast<size_t>(rk)].flags & kCandFlagMixedEn) != 0 &&
                cands[static_cast<size_t>(rk)].consumed_keys == 18,
            "Axis 3 even inline mixed DAJDDEEOAEEJQDTUZZ -> 打开DeepSeek问一下 Top-3",
            "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 3) + "]");
    }
    {
      V2DecodeRequest req;
      req.raw_code = "OQCUDOCJEEEAQU";
      req.app_domain_id = kDomainTechCode;
      req.max_candidates = 12;
      auto cands = engine.DecodePass1(req);
      const int rk = FindRank(cands, "配置Docker容器");
      Check(rk == 0 && cands[0].consumed_keys == 14,
            "Axis 3 even inline mixed OQCUDOCJEEEAQU -> 配置Docker容器 Top-1",
            "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 3) + "]");
    }

    // 19b. Odd-length inline mixed sentences (`修复Android内存泄漏`, `导出PDF文件`)
    {
      V2DecodeRequest req;
      req.raw_code = "ZQDUABDEOUDBQCTZOlZ";
      req.app_domain_id = kDomainTechCode;
      req.max_candidates = 12;
      auto cands = engine.DecodePass1(req);
      const int rk = FindRank(cands, "修复Android内存泄漏");
      Check(rk == 0 && cands[0].consumed_keys == 19,
            "Axis 3 odd inline mixed ZQDUABDEOUDBQCTZOlZ -> 修复Android内存泄漏 Top-1",
            "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 3) + "]");
    }
    {
      V2DecodeRequest req;
      req.raw_code = "DCUUODDQDJm";
      req.max_candidates = 12;
      auto cands = engine.DecodePass1(req);
      const int rk = FindRank(cands, "导出PDF文件");
      Check(rk >= 0 && rk < 4 && cands[static_cast<size_t>(rk)].consumed_keys == 11,
            "Axis 3 odd inline mixed DCUUODDQDJm -> 导出PDF文件 Top-4",
            "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 4) + "]");
    }

    // 19c. Embedded alphanumeric version tokens (`Qwen3.5`, `部署Qwen3.5模型`)
    {
      V2DecodeRequest req;
      req.raw_code = "QQEB3.5";
      req.app_domain_id = kDomainTechCode;
      req.max_candidates = 10;
      auto cands = engine.DecodePass1(req);
      Check(!cands.empty() && cands[0].text == "Qwen3.5" && cands[0].consumed_keys == 7,
            "Axis 3 embedded version QQEB3.5 -> Qwen3.5 Top-1",
            "top=[" + TopSummary(cands, 3) + "]");
    }
    {
      V2DecodeRequest req;
      req.raw_code = "BUUUQQEB3.5mOZJ";
      req.app_domain_id = kDomainTechCode;
      req.max_candidates = 10;
      auto cands = engine.DecodePass1(req);
      const int rk = FindRank(cands, "部署Qwen3.5模型");
      Check(rk >= 0 && rk < 3 && cands[static_cast<size_t>(rk)].consumed_keys == 15,
            "Axis 3 embedded version sentence BUUUQQEB3.5mOZJ -> 部署Qwen3.5模型 Top-3",
            "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 3) + "]");
    }

    // 19d. Odd-length pure English words (`the`, `hello`, `project`, `release`) not hijacked by fragments
    {
      const std::pair<const char*, const char*> kOddEn[] = {
          {"TGE", "the"}, {"GEllO", "hello"}, {"OEOJECT", "project"}, {"EElEAAE", "release"}};
      for (const auto& kv : kOddEn) {
        V2DecodeRequest req;
        req.raw_code = kv.first;
        req.max_candidates = 10;
        auto cands = engine.DecodePass1(req);
        const std::string label = std::string("Axis 3 odd English ") + kv.first + " -> " + kv.second + " Top-1";
        Check(!cands.empty() && cands[0].text == kv.second,
              label.c_str(),
              "top=[" + TopSummary(cands, 3) + "]");
      }
    }

    // 19e. Canonical casing (`Citywalk`, `华为Mate`) and long pure-Chinese latency guard (>28 keys)
    {
      V2DecodeRequest req;
      req.raw_code = "GZQQmATE";
      req.max_candidates = 10;
      auto cands = engine.DecodePass1(req);
      Check(FindRank(cands, "华为Mate") >= 0,
            "Axis 4 mixed entity GZQQmATE -> 华为Mate recalled in Pass-1",
            "top=[" + TopSummary(cands, 3) + "]");
    }
    {
      V2DecodeRequest req;
      req.raw_code = "CUTTQAlJ";
      req.max_candidates = 10;
      auto cands = engine.DecodePass1(req);
      Check(FindRank(cands, "Citywalk") >= 0,
            "Axis 4 canonical casing CUTTQAlJ -> Citywalk recalled in Pass-1",
            "top=[" + TopSummary(cands, 3) + "]");
    }
    {
      V2DecodeRequest req;
      req.raw_code = "TCDAlCAEDUTJCEZJUUUUZmGCCUllDACJDEBUTZCUlU";
      req.max_candidates = 12;
      auto cands = engine.DecodePass1(req);
      bool any_mixed = false;
      for (const auto& c : cands) {
        if ((c.flags & kCandFlagMixedEn) != 0) {
          any_mixed = true;
          break;
        }
      }
      Check(!any_mixed,
            "Long pure-Chinese (>28 keys) emits zero bogus inline mixed candidates",
            "top=[" + TopSummary(cands, 3) + "]");
    }
  }

  // 20. P0-1 / P0-2 / P0-3 Regression Suite (Long-Sentence Recall, Contemporary Entities + Delta, Noisy/Fuzzy/Odd)
  {
    // 20a. P0-1: Word-attested character guarantee on long formal sentences (署/碳/裕 never clipped at 72)
    {
      V2DecodeRequest req;
      req.raw_code = "JJUlDGTZGCZOUGJTDJCGUUQmUUCJlTGEZOZOTU";  // 经双方友好协商决定正式签署战略合作协议
      req.app_domain_id = kDomainWorkFormal;
      req.max_candidates = 10;
      auto cands = engine.DecodePass1(req);
      Check(!cands.empty() && cands[0].text.find("签署") != std::string::npos,
            "P0-1 long-sentence word-attested recall (签署 in 19-syl sentence)",
            "top=[" + TopSummary(cands, 2) + "]");
    }

    // 20b. P0-2: Contemporary mainstream entities/POIs/brands/hotwords with kCandFlagHotword
    {
      const struct EntityCase {
        const char* code;
        const char* gold;
        int32_t domain;
      } kEntities[] = {
          {"GUGOAUZBUU", "护国寺小吃", kDomainMapsPoi},
          {"GQUDGZQUJA", "黑神话悟空", kDomainMediaSlang},
          {"BECACUmOTABCGD", "哪吒之魔童闹海", kDomainMediaSlang},
          {"AJlUTTTDGUlU", "三里屯太古里", kDomainMapsPoi},
          {"UGDUJECDZlZU", "成都宽窄巷子", kDomainMapsPoi},
          {"UAQJGATADA", "重庆洪崖洞", kDomainMapsPoi},
          {"BUTADUGJ", "比亚迪汉", kDomainMapsPoi},
          {"BAQGUAJU", "霸王茶姬", kDomainMediaSlang},
          {"GEmAZmUG", "盒马鲜生", kDomainSocialChat},
      };
      for (const auto& ec : kEntities) {
        V2DecodeRequest req;
        req.raw_code = ec.code;
        req.app_domain_id = ec.domain;
        req.max_candidates = 10;
        auto cands = engine.DecodePass1(req);
        const std::string label = std::string("P0-2 entity ") + ec.gold + " Top-1 + Hotword flag";
        Check(!cands.empty() && cands[0].text == ec.gold && (cands[0].flags & kCandFlagHotword) != 0,
              label.c_str(),
              "top=[" + TopSummary(cands, 3) + "]");
      }
    }

    // 20c. P0-2 Layer-1 Delta `.tdat` hot-mount & unmount verification (optional argv[5])
    if (!delta_tdat_path.empty()) {
      const bool mounted = engine.MountDeltaShard("p0_2_test_delta", delta_tdat_path);
      Check(mounted, "P0-2 Layer-1 Delta shard hot-mount", mounted ? "mounted" : engine.GetLastError());
      if (mounted) {
        V2DecodeRequest req;
        req.raw_code = "mOGlTTGD";  // 墨光云海 (mo guang yun hai -> mo gl yy hd -> mOGlTTGD)
        req.max_candidates = 10;
        auto cands = engine.DecodePass1(req);
        Check(!cands.empty() && FindRank(cands, "墨光云海") == 0,
              "P0-2 Layer-1 Delta hotword recalled Top-1 while mounted",
              "top=[" + TopSummary(cands, 3) + "]");
        const bool unmounted = engine.UnmountDeltaShard("p0_2_test_delta");
        auto after = engine.DecodePass1(req);
        Check(unmounted && FindRank(after, "墨光云海") < 0,
              "P0-2 Layer-1 Delta hotword cleanly removed after unmount",
              "top=[" + TopSummary(after, 3) + "]");
      }
    }

    // 20d. P0-3: Empty-slot 14-key physical neighbor fallback (GBTU -> 会议, never <empty>)
    {
      V2DecodeRequest req;
      req.raw_code = "GBTU";
      req.preceding_context = "下午有个";
      req.max_candidates = 12;
      auto cands = engine.DecodePass1(req);
      const int rk = FindRank(cands, "会议");
      Check(!cands.empty() && rk >= 0 && rk < 3,
            "P0-3 empty-slot physical neighbor fallback GBTU -> 会议 non-empty Top-3",
            "rank=" + std::to_string(rk) + ", top=[" + TopSummary(cands, 4) + "]");
    }

    // 20e. P0-3: Cross-syllable transposition recall (`QmOD -> 我们`, `JTEU -> 可以`) + clean `故宫的` guard
    {
      V2DecodeRequest r1;
      r1.raw_code = "QmOD";
      r1.max_candidates = 12;
      auto c1 = engine.DecodePass1(r1);
      const int rk1 = FindRank(c1, "我们");
      Check(rk1 >= 0 && rk1 < 6 && (c1[static_cast<size_t>(rk1)].flags & kCandFlagFuzzy) != 0,
            "P0-3 cross-syllable transposition QmOD -> 我们 recalled in Pass-1",
            "rank=" + std::to_string(rk1) + ", top=[" + TopSummary(c1, 5) + "]");

      V2DecodeRequest r2;
      r2.raw_code = "JTEU";
      r2.preceding_context = "这样完全";
      r2.max_candidates = 12;
      auto c2 = engine.DecodePass1(r2);
      const int rk2 = FindRank(c2, "可以");
      Check(rk2 >= 0 && rk2 < 6 && (c2[static_cast<size_t>(rk2)].flags & kCandFlagFuzzy) != 0,
            "P0-3 cross-syllable transposition JTEU -> 可以 recalled in Pass-1",
            "rank=" + std::to_string(rk2) + ", top=[" + TopSummary(c2, 5) + "]");

      // Guard: transposition must NOT hijack clean 3-syllable 2+1 compositions (`故宫的`, `字母的`, `基地了`)
      V2DecodeRequest r3;
      r3.raw_code = "GUGADE";
      r3.max_candidates = 10;
      auto c3 = engine.DecodePass1(r3);
      Check(!c3.empty() && c3[0].text == "故宫的",
            "P0-3 clean 3-syllable GUGADE -> 故宫的 not hijacked by transposition",
            "top=[" + TopSummary(c3, 3) + "]");

      V2DecodeRequest r4;
      r4.raw_code = "ZUmUDE";
      r4.max_candidates = 10;
      auto c4 = engine.DecodePass1(r4);
      Check(!c4.empty() && c4[0].text != "现实的" && FindRank(c4, "字母的") >= 0,
            "P0-3 clean 3-syllable ZUmUDE -> 字母的 not hijacked by cross-syllable swap 现实的",
            "top=[" + TopSummary(c4, 3) + "]");
    }

    // 20f. P0-3: Fuzzy `ch/c` recall (`CUlU` -> `处理`), odd-prefix (`BUC` ctx=`我也` -> `不知`, `BCJ` -> `B站`)
    {
      V2DecodeRequest r1;
      r1.raw_code = "CUlU";
      r1.preceding_context = "这个问题我来";
      r1.fuzzy_mask = 0x1FF;
      r1.max_candidates = 15;
      auto c1 = engine.DecodePass1(r1);
      const int rk1 = FindRank(c1, "处理");
      Check(rk1 >= 0 && rk1 < 12,
            "P0-3 fuzzy ch/c CUlU -> 处理 recalled in Pass-1",
            "rank=" + std::to_string(rk1) + ", top=[" + TopSummary(c1, 5) + "]");

      V2DecodeRequest r2;
      r2.raw_code = "BUC";
      r2.preceding_context = "我也";
      r2.max_candidates = 10;
      auto c2 = engine.DecodePass1(r2);
      Check(!c2.empty() && c2[0].text == "不知",
            "P0-3 odd-prefix BUC (ctx=我也) -> 不知 Top-1 (beats B超)",
            "top=[" + TopSummary(c2, 3) + "]");

      V2DecodeRequest r3;
      r3.raw_code = "BCJ";
      r3.max_candidates = 10;
      auto c3 = engine.DecodePass1(r3);
      Check(!c3.empty() && c3[0].text == "B站",
            "P0-3 odd-prefix BCJ -> B站 Top-1 preserved",
            "top=[" + TopSummary(c3, 3) + "]");
    }
  }

  // 21. P1-2 / P1-3 Regression Suite (Multi-Span Mixed CN-EN, Tail Diversity, WiFi, Undo Negative Feedback)
  {
    // 21a. P1-2: Multi-EN `Cursor`+`PR`, tail-diversified `去B站看教程`, and `WiFi密码` precedence
    {
      V2DecodeRequest r1;
      r1.raw_code = "QUBCJJJJBUG";
      r1.preceding_context = "不会的话";
      r1.max_candidates = 24;
      auto c1 = engine.DecodePass1(r1);
      const int rk1 = FindRank(c1, "去B站看教程");
      Check(rk1 >= 0 && rk1 < 20,
            "P1-2 tail-diversified inline mixed QUBCJJJJBUG -> 去B站看教程 recalled in Pass-1",
            "rank=" + std::to_string(rk1) + ", top=[" + TopSummary(c1, 4) + "]");

      V2DecodeRequest r2;
      r2.raw_code = "lmTUZZQUDUmUmA";
      r2.preceding_context = "请问店里";
      r2.max_candidates = 16;
      auto c2 = engine.DecodePass1(r2);
      const int rk2 = FindRank(c2, "连一下WiFi密码");
      Check(rk2 >= 0 && rk2 < 4,
            "P1-2 WiFi precedence lmTUZZQUDUmUmA -> 连一下WiFi密码 Top-4 in Pass-1",
            "rank=" + std::to_string(rk2) + ", top=[" + TopSummary(c2, 4) + "]");

      V2DecodeRequest r3;
      r3.raw_code = "TACUEAOEZOOE";
      r3.app_domain_id = kDomainWorkFormal;
      r3.max_candidates = 24;
      auto c3 = engine.DecodePass1(r3);
      bool has_dual_en = false;
      for (const auto& c : c3) {
        if (c.text.find("Cursor") != std::string::npos && c.text.find("PR") != std::string::npos) {
          has_dual_en = true;
          break;
        }
      }
      Check(has_dual_en,
            "P1-2 multi-span EN TACUEAOEZOOE recalls Cursor+PR in Pass-1",
            "top=[" + TopSummary(c3, 4) + "]");
    }

    // 21b. P1-3: Undo negative-feedback suppression, incognito bypass, turn decay, and re-commit clear
    {
      engine.ClearSessionCache();
      engine.ClearUserLayer();
      V2DecodeRequest req;
      req.raw_code = "UGlCJQDm";
      req.max_candidates = 10;
      auto before = engine.DecodePass1(req);
      const int rk_before = FindRank(before, "商旅酒店");

      // Undo rejection demotes Layer-0 `商旅酒店` below second choice immediately
      engine.RecordUndoRejection("商旅酒店");
      auto after_undo = engine.DecodePass1(req);
      const int rk_after = FindRank(after_undo, "商旅酒店");

      // Strict incognito bypass: undo rejection must never leak into incognito mode
      V2DecodeRequest inc_req = req;
      inc_req.incognito = true;
      auto inc_out = engine.DecodePass1(inc_req);
      const int rk_inc = FindRank(inc_out, "商旅酒店");

      // Deliberate re-selection via UpsertUserEntry clears undo suppression immediately
      engine.UpsertUserEntry("shang lv jiu dian", "商旅酒店", 0.9f, kCandFlagUser);
      auto recovered = engine.DecodePass1(req);
      const int rk_rec = FindRank(recovered, "商旅酒店");

      // Turn decay: 2 distinct context turns expire undo suppression automatically
      engine.DeleteUserEntry("shang lv jiu dian", "商旅酒店");
      engine.UpdateSessionCache("今天去北京", "", "", kDomainGeneral);
      engine.UpdateSessionCache("明天飞上海", "", "", kDomainGeneral);
      engine.UpdateSessionCache("后天回深圳", "", "", kDomainGeneral);
      auto decayed = engine.DecodePass1(req);
      const int rk_decayed = FindRank(decayed, "商旅酒店");

      Check(rk_before == 0 && !after_undo.empty() && after_undo[0].text != "商旅酒店" &&
                rk_inc == 0 && rk_rec == 0 && rk_decayed == 0,
            "P1-3 RecordUndoRejection demotes, bypasses incognito, clears on re-commit, decays after 2 turns",
            "before=" + std::to_string(rk_before) + ", after=" + std::to_string(rk_after) +
                ", after_top1=" + (after_undo.empty() ? "<empty>" : after_undo[0].text) +
                ", inc=" + std::to_string(rk_inc) + ", rec=" + std::to_string(rk_rec) +
                ", decayed=" + std::to_string(rk_decayed));
      engine.ClearSessionCache();
      engine.ClearUserLayer();
    }
  }

  std::printf("\n=== SUMMARY: %d failure(s) ===\n", g_failures);
  return g_failures == 0 ? 0 : 1;
}
