# TypeNeo-LM v3 Binary Specification & Step B De-Rime Graduation Checklist

> **Status**: Wave 2 / Milestone 4–5 Frozen Contract (shared between `scripts/lm_v3/` PyTorch trainer/exporter, `ime-core-native` C++ `NeuralCoreV2`, and `scripts/eval_suite_v2/`).
> **References**: [AGENTS.md](../AGENTS.md) · [typeneo-v2-dat-and-eval-spec.md](typeneo-v2-dat-and-eval-spec.md) · [scripts/lm_v3/export_v3_safetensors.py](../scripts/lm_v3/export_v3_safetensors.py) · [scripts/eval_suite_v2/calibrate_weights.py](../scripts/eval_suite_v2/calibrate_weights.py)

---

## 1. `typeneo-lm-v3` Safetensors Binary Contract

`typeneo-lm-v3` eliminates the 64-character absolute-position sliding-window cliff of `chinese-ime-lm` v2 by combining **RoPE**, **Attention Sink Ring KV Cache**, **Grouped-Query Attention (GQA)**, **SwiGLU**, **RMSNorm**, **Fill-in-the-Middle (FIM)** bidirectional context, and a **~16,384-token hybrid CJK-char / English-subword vocabulary** within a **25–38 MB** mobile memory footprint.

### 1.1 Container Framing

Standard HuggingFace Safetensors little-endian binary framing, `mmap(PROT_READ, MAP_PRIVATE)` safe:

```text
+----------------------------------------------------------------------+ offset 0
| uint64_t header_len (LE)                                             |
+----------------------------------------------------------------------+ offset 8
| UTF-8 JSON header (space-padded to 8-byte boundary for aligned mmap) |
+----------------------------------------------------------------------+ offset 8 + header_len
| Contiguous raw tensor buffers (sorted by tensor name, little-endian) |
+----------------------------------------------------------------------+ EOF
```

### 1.2 Required `__metadata__` Keys (All Top-Level String Values)

| Key | Required | Example / Default | Semantics |
| :--- | :-: | :--- | :--- |
| `format` | Yes | `"typeneo-lm-v3"` | Format discriminator (`NeuralCoreV2` dispatches v2 vs v3 via this key) |
| `vocab` | Yes | JSON string array | Exact length `vocab_size`; indices 0..6 are fixed special tokens |
| `n_layer` | Yes | `"8"` / `"12"` | Number of Transformer decoder blocks |
| `n_embd` | Yes | `"512"` / `"640"` | Hidden dimension $d_{\text{model}}$ (must be multiple of 32 and `n_head`) |
| `n_head` | Yes | `"8"` / `"10"` | Number of query heads (`head_dim = n_embd / n_head`, even) |
| `n_kv_head` | Yes | `"2"` | Number of KV heads (`n_head % n_kv_head == 0`, GQA repeat = `n_head / n_kv_head`) |
| `ffn_dim` | Yes | `"1408"` / `"1728"` | SwiGLU intermediate dimension (multiple of 32 for Q4_0 / SDOT alignment) |
| `context` | Yes | `"256"` / `"512"` | Maximum Attention Sink ring KV window capacity |
| `rope_theta` | Yes | `"10000.0"` | RoPE base frequency $\theta$ |
| `sink_tokens` | Yes | `"4"` | Number of permanently anchored leading Attention Sink slots (`0 <= sink < context`) |
| `rms_norm_eps` | Yes | `"1e-6"` | RMSNorm stability epsilon $\varepsilon$ |
| `quant_type` | Yes | `"I8"` or `"Q4_0"` | Quantization scheme for all 2D linear / embedding matrices |
| `bos_id` | Yes | `"2"` | `<bos>` token ID |
| `unk_id` | Yes | `"1"` | `<unk>` token ID (receives controlled `-11.5f` OOV penalty during candidate scoring) |
| `fim_pre_id` | Yes | `"3"` | `<fim_pre>` token ID |
| `fim_suf_id` | Yes | `"4"` | `<fim_suf>` token ID |
| `fim_mid_id` | Yes | `"5"` | `<fim_mid>` token ID |

### 1.3 Fixed Special Token Layout & Hybrid Vocabulary (~16,384 tokens)

| ID | Token | Role |
| :-: | :--- | :--- |
| `0` | `<pad>` | Training batch padding |
| `1` | `<unk>` | Out-of-vocabulary fallback |
| `2` | `<bos>` | Beginning of sequence (always Attention Sink slot 0) |
| `3` | `<fim_pre>` | Marks start of before-cursor context in FIM prompts |
| `4` | `<fim_suf>` | Marks start of after-cursor context (up to 32 chars) in FIM prompts |
| `5` | `<fim_mid>` | Marks start of target middle insertion being decoded |
| `6` | `<eos>` | End of sequence |
| `7..` | Printable ASCII + CN punct + ~8,500 BMP 8105 CJK single chars + ~7,500 Zipf English & tech subwords | Guarantees strict **1 token = 1 Hanzi** slot alignment for neural beam search while natively encoding mixed CN-EN (`DeepSeek`, `Qwen3.5`, `Cursor`, `GitHub`) |

### 1.4 Exact Tensor Inventory & Quantization Encodings

All linear layers have **no bias**. Output logits use **tied weights** with `tok.weight`.

| Tensor Name | Logical Shape | Norm Dtype | `I8` Weight / Scale Shapes & Dtypes | `Q4_0` Weight / Scale Shapes & Dtypes |
| :--- | :--- | :--- | :--- | :--- |
| `tok.weight` | `[V, C]` | — | `I8 [V, C]` + `tok.weight.scale` `F32 [V]` | `U8 [V, C/2]` + `tok.weight.scale` `F32 [V, C/32]` |
| `blocks.{i}.rms1.weight` | `[C]` | `F32 [C]` | `F32 [C]` (no `.scale`) | `F32 [C]` (no `.scale`) |
| `blocks.{i}.wq.weight` | `[H*D, C]` | — | `I8 [H*D, C]` + `.scale F32 [H*D]` | `U8 [H*D, C/2]` + `.scale F32 [H*D, C/32]` |
| `blocks.{i}.wk.weight` | `[H_kv*D, C]` | — | `I8 [H_kv*D, C]` + `.scale F32 [H_kv*D]` | `U8 [H_kv*D, C/2]` + `.scale F32 [H_kv*D, C/32]` |
| `blocks.{i}.wv.weight` | `[H_kv*D, C]` | — | `I8 [H_kv*D, C]` + `.scale F32 [H_kv*D]` | `U8 [H_kv*D, C/2]` + `.scale F32 [H_kv*D, C/32]` |
| `blocks.{i}.wo.weight` | `[C, H*D]` | — | `I8 [C, H*D]` + `.scale F32 [C]` | `U8 [C, H*D/2]` + `.scale F32 [C, H*D/32]` |
| `blocks.{i}.rms2.weight` | `[C]` | `F32 [C]` | `F32 [C]` (no `.scale`) | `F32 [C]` (no `.scale`) |
| `blocks.{i}.w_gate.weight` | `[F, C]` | — | `I8 [F, C]` + `.scale F32 [F]` | `U8 [F, C/2]` + `.scale F32 [F, C/32]` |
| `blocks.{i}.w_up.weight` | `[F, C]` | — | `I8 [F, C]` + `.scale F32 [F]` | `U8 [F, C/2]` + `.scale F32 [F, C/32]` |
| `blocks.{i}.w_down.weight` | `[C, F]` | — | `I8 [C, F]` + `.scale F32 [C]` | `U8 [C, F/2]` + `.scale F32 [C, F/32]` |
| `rms_f.weight` | `[C]` | `F32 [C]` | `F32 [C]` (no `.scale`) | `F32 [C]` (no `.scale`) |
| `aux_next2.weight` *(optional)* | `[C, C]` | — | `I8 [C, C]` + `.scale F32 [C]` | `U8 [C, C/2]` + `.scale F32 [C, C/32]` |

*(Legend: $V=\text{vocab\_size}$, $C=\text{n\_embd}$, $H=\text{n\_head}$, $H_{kv}=\text{n\_kv\_head}$, $D=C/H$, $F=\text{ffn\_dim}$.)*

**Exact Quantization Formulas**:
1. **`I8` (per-row symmetric, compatible with ARMv8.2 Dual-Q8 `SDOT`)**:
   - $\text{scale}[r] = \max(|W[r, :]|) / 127.0$ (or `1.0` if row is identically zero)
   - $q[r, c] = \text{clamp}(\text{round}(W[r, c] / \text{scale}[r]), -127, 127) \in \text{int8}$
   - $\hat{W}[r, c] = \text{float}(q[r, c]) \cdot \text{scale}[r]$
2. **`Q4_0` (group-32 symmetric packed unsigned nibbles)**:
   - Requires $\text{cols} \equiv 0 \pmod{32}$, $G = \text{cols} / 32$.
   - $\text{scale}[r, g] = \max(|W[r, 32g : 32g+32]|) / 7.0$ (or `1.0` if zero)
   - $q[r, c] = \text{clamp}(\text{round}(W[r, c] / \text{scale}[r, \lfloor c/32 \rfloor]), -8, 7)$
   - Packed byte at `[r, j]` (`j = 0 .. cols/2 - 1`):
     $$\text{byte}[r, j] = \big((q[r, 2j] + 8) \mathbin{\&} \text{0x0F}\big) \;\big|\; \Big(\big((q[r, 2j+1] + 8) \mathbin{\&} \text{0x0F}\big) \ll 4\Big)$$
   - Dequantization in C++:
     ```cpp
     int8_t q_even = static_cast<int8_t>(b & 0x0F) - 8;
     int8_t q_odd  = static_cast<int8_t>((b >> 4) & 0x0F) - 8;
     float w_even  = static_cast<float>(q_even) * scale[r * G + (2 * j) / 32];
     float w_odd   = static_cast<float>(q_odd)  * scale[r * G + (2 * j + 1) / 32];
     ```

### 1.5 Exact Forward-Pass Mathematics (PyTorch ↔ C++ Bit-Level Alignment)

1. **RMSNorm**: $\text{RMSNorm}(x) = \frac{x}{\sqrt{\frac{1}{C}\sum_{j=0}^{C-1} x_j^2 + \varepsilon}} \odot w_{\text{rms}}$.
2. **NeoX Half-Split RoPE** (`half = head_dim / 2`, `inv_freq[i] = rope_theta^(-2i / head_dim)` for `i in [0, half)`):
   $$y_i = x_i \cos(p \cdot f_i) - x_{i+\text{half}} \sin(p \cdot f_i), \quad y_{i+\text{half}} = x_{i+\text{half}} \cos(p \cdot f_i) + x_i \sin(p \cdot f_i)$$
3. **Attention Sink Ring KV Cache (`sink_tokens = 4`, capacity = `context`)**:
   - Cache stores **pre-RoPE** keys $K_{\text{raw}}$ and values $V$.
   - When appending a token at `cache_len == context`, retain `[0 .. sink_tokens-1]` and evict slot `sink_tokens`, keeping the newest `context - sink_tokens` tokens.
   - Apply contiguous relative RoPE positions `0 .. S-1` to $K_{\text{cat}}$ and `S-T .. S-1` to $Q$. This completely eliminates the 64-char absolute-position cliff while maintaining constant $O(1)$ per-token incremental latency!
4. **GQA Attention**: Each KV head $k \in [0, H_{kv})$ serves `n_head / n_kv_head` consecutive query heads (`q_head / kv_repeat == kv_head`).
5. **SwiGLU FFN**: $\text{FFN}(h) = W_{\text{down}}\big(\text{SiLU}(W_{\text{gate}} h) \odot (W_{\text{up}} h)\big)$, where $\text{SiLU}(z) = z \cdot \sigma(z)$.
6. **Output Logits & Optional Next-2 Auxiliary Head**:
   - Main logits: $z_t = \text{RMSNorm}_f(x_t) W_{\text{tok}}^T$.
   - Auxiliary `t+2` lookahead logits (if `aux_next2.weight` present): $z_t^{(+2)} = \big(\text{RMSNorm}_f(x_t) W_{\text{aux}}^T\big) W_{\text{tok}}^T$.
7. **FIM Prompt Format (Axis 6 After-Cursor Disambiguation)**:
   `[<bos>, <fim_pre>, ...before_cursor_tokens..., <fim_suf>, ...after_cursor_tokens(<=32)..., <fim_mid>, ...candidate_tokens...]`

### 1.6 Presets & Target Footprint

| Preset | `V` | `L` | `C` | `H / H_kv` | `F` | `ctx` | Params | Est. `I8` Size | Est. `Q4_0` Size | Target Role |
| :--- | ---: | ---: | ---: | :---: | ---: | ---: | ---: | ---: | ---: | :--- |
| `v3-tiny-test` | 256 | 2 | 64 | `4 / 2` | 128 | 256 | 0.09M | 0.10 MiB | 0.06 MiB | Host C++ & CI parity fixture |
| `v3-small-30m` | 16,384 | 8 | 512 | `8 / 2` | 1,408 | 256 | 31.20M | **29.99 MiB** | **18.63 MiB** | Primary mobile L1 (`I8` SDOT flagship) |
| `v3-base-60m` | 16,384 | 12 | 640 | `10 / 2` | 1,728 | 512 | 62.52M | 59.99 MiB | **37.32 MiB** | High-capacity flagship (`Q4_0`) |

### 1.7 Failure-Driven Distillation & Weight Calibration Loop

```text
LocalReplayCollector (on-device sanitized JSONL)
  + Public CJK/Chat/Tech/Mixed corpora + Qwen3-8B/14B Top-K teacher logits
       |
       v
scripts/lm_v3/distill_train.py      (--fim-prob 0.20, --replay-oversample 3.5, --aux-next2-weight 0.15)
       |
       v
scripts/lm_v3/export_v3_safetensors.py (--quant I8 | Q4_0 -> typeneo_v3.safetensors)
       |
       v
scripts/eval_suite_v2/calibrate_weights.py (Powell + exact 1D MERT -> v2_scoring_weights.json)
       |
       v
scripts/eval_suite_v2/run_eval.py --compare p65.jsonl v2.jsonl
```

---

## 2. Step B De-Rime Graduation Checklist (ADR-002 & Milestone 4)

Under **ADR-002**, TypeNeo runs Step A (parallel Classic P6.5 `librime` + Native Engine v2 `libtypeneo_v2.so` behind the Settings A/B toggle) until **every single gate below passes unconditionally**. Only after all 3 gate categories are signed off may Step B execute to retire `librime`, `boost`, `librime-lua`, `librime-octagram`, `librime-predict`, and `snappy`.

### 2.1 Quantitative 7-Axis Eval Suite v2 Superiority Gates (`Engine v2` vs `Classic P6.5`)

Run on full scaled corpus (`>= 5,000` cases combining `seed_cases.jsonl` + public `sentences-ctx-v1` + anonymized replay holdout) via `scripts/eval_suite_v2/run_eval.py --compare p65.jsonl v2.jsonl`:

| # | Gate Metric | Required Pass Threshold | Blocking? |
| :-: | :--- | :--- | :-: |
| G1 | **Overall Final Top-1** (`flypy14`) | `v2 >= P6.5 + 6.0pp` AND absolute `>= 87.0%` (M2) / `>= 92.0%` (M5 with `v3`) | Hard Blocker |
| G2 | **Zero Per-Axis Regression** (Axes 1–7) | `v2 Final Top-1 >= P6.5 Final Top-1` on **every single axis** (no axis drops `> 0.5pp`) | Hard Blocker |
| G3 | **Axis 1 Spoken 2-Char Combo Recall** | Missed 2-char combos (`房吗/您我/的挺/进一/的地/恭王` etc.) `<= 2` (down from 19) | Hard Blocker |
| G4 | **First-Frame Top-1 & Candidate Jump Rate** | `Jump Rate < 5.0%` (M2/M4; down from 45.4%) AND `First-Frame Top-1 >= Final Top-1 - 3.0pp` | Hard Blocker |
| G5 | **Space WYSIWYG Mismatch Rate** | `< 1.0%` overall, **`0.00%`** when `slot0Pinned == true` (ADR-009) | Hard Blocker |
| G6 | **Axis 3 Mixed CN-EN & Zipf English Top-1** | `v2 >= P6.5 + 10.0pp` (`DeepSeek`, `Qwen3.5`, `B站`, `the`, `hello` Top-1) | Hard Blocker |
| G7 | **Axis 5 Odd-Key Stability & Fuzzy/Spatial** | Zero odd-key candidate oscillation; fuzzy/spatial opt-in improves Axis 5 by `>= +15pp` without hurting clean Axis 1/2 by `> 0.3pp` | Hard Blocker |
| G8 | **Axis 6 After-Cursor Disambiguation** | With 32-char right context enabled, `>= +4.0pp` over zero-suffix baseline | Hard Blocker |
| G9 | **Axis 7 Multi-Turn Online Learning** | Turn-2+ Repeat Entity Top-1 **`>= 95.0%`**; post-undo regression rate **`< 2.0%`** | Hard Blocker |
| G10 | **26-Key Exact Xiaohe Pass-Through** | `flypy26` Final Top-1 `>= flypy14` on every axis and `>= P6.5 26-key` | Hard Blocker |

### 2.2 Real-Device ARM64 Operational, Privacy & Stability Gates

Verified over **>= 14 consecutive days** of real-device daily driving on ARM64 (8GB–16GB Android 13–16) with Engine v2 enabled as default:

| # | Operational Gate | Required Threshold | Verification Method |
| :-: | :--- | :--- | :--- |
| O1 | **Main IME Process Resident Memory (PSS)** | Strictly **`< 80 MB`** under sustained typing (Base `.tdat` + L1 model + UserMemory) | `adb shell dumpsys meminfo com.typeneo.ime` |
| O2 | **Pass-1 Synchronous Decode Latency** | P50 `< 1.5 ms`, P95 `< 3.0 ms` | On-device `TypeNeoV2Bridge` timing trace |
| O3 | **L1 Neural Decode Latency (`8x448` / `v3-small`)** | P50 **`<= 15 ms`**, P95 `<= 25 ms`, P99 `<= 40 ms` | ARM64 `SDOT` + 2–4 thread benchmark |
| O4 | **Layer-1 Delta Hot-Swap Latency** | `< 50 ms` mount/unmount with zero UI jank or Rime recompile | Live hotword / `.scel` import trace |
| O5 | **`:local_ai` L2 Memory Safety** | Idle unload triggers strictly at **`180 s`**; `onTrimMemory(RUNNING_LOW)` frees GGUF immediately | `dumpsys meminfo com.typeneo.ime:local_ai` |
| O6 | **Incognito & Password Hard-Isolation** | **100% zero read, zero write, zero cache, zero replay, zero cloud** across automated security tests | Unit + instrumented incognito audit |
| O7 | **Stability & Crash/ANR Rate** | `0` native SIGSEGV/SIGABRT crashes, `0` IME ANRs over 14-day dogfood (`>= 99.9%` crash-free) | `logcat` tombstone audit + Play/CI smoke |
| O8 | **`AGENTS.md` Architecture Redlines** | `KeyboardScreen.kt <= 650` lines, `TopBarSlotPolicy` legacy signatures intact, zero forbidden binaries in Git, APK signing cert SHA-256 verified | CI `hygiene-and-core` + `apksigner verify` |

### 2.3 Exact Step B Repository Removal Inventory

Once Gates **G1–G10** and **O1–O8** are 100% green and confirmed via explicit user/release sign-off, execute Step B by removing the following legacy Rime components (verified against current `TypeFree/` workspace layout):

#### A. Native Module & Third-Party C++ Libraries to Delete Completely
- `TypeFree/rime/` (entire Gradle module — remove `include(":rime")` from `settings.gradle.kts` and `implementation(project(":rime"))` from `app/build.gradle.kts`), which removes:
  - `rime/build.gradle.kts`, `rime/src/main/AndroidManifest.xml`
  - `rime/src/main/cpp/CMakeLists.txt`, `fetch_librime_deps.sh`, `rime_jni.cpp`, `neural_reranker.h`, `neural_reranker.cpp` *(superseded by `ime-core-native` `NeuralCoreV2`)*
  - `rime/src/main/cpp/librime/`
  - `rime/src/main/cpp/boost/`
  - `rime/src/main/cpp/librime-lua/` & `rime/src/main/cpp/librime-lua-deps/`
  - `rime/src/main/cpp/librime-octagram/`
  - `rime/src/main/cpp/librime-predict/`
  - `rime/src/main/cpp/snappy/`
  - `rime/src/main/cpp/cmake/`
  - `rime/src/main/java/com/typefree/rime/RimeBridge.kt` & `NeuralRerankerBridge.kt`

#### B. Legacy Kotlin Engine / Rime Orchestration Files to Retire or Replace
- `app/src/main/java/com/typefree/ime/ime/engine/RimeInputEngine.kt` *(4,395 lines)*
- `app/src/main/java/com/typefree/ime/ime/engine/EngineRouter.kt` *(collapse directly to `Flypy14NativeEngineV2`)*
- `app/src/main/java/com/typefree/ime/ime/engine/Flypy14Decoder.kt`, `Flypy14Words.kt`, `Flypy14CandidateGraph.kt`, `Flypy14GraphIndex.kt`, `Flypy14CandidateFusion.kt`, `Flypy14PairwiseRanker.kt`, `Flypy14PersonalLexicon.kt`, `Flypy14SlotCharIndex.kt`, `CandidateContextReranker.kt`, `SelectionHistory.kt` *(all superseded by `libtypeneo_v2.so` + `UnifiedUserMemory` — keep only a lightweight one-time TSV importer if upgrading old installs)*
- `app/src/main/java/com/typefree/ime/ime/engine/RimeDataManager.kt` & `UserRimeLexiconManager.kt` *(replace with lean `TypeNeoLexiconManager` managing `.tdat` Layer-1 delta shards)*
- Legacy Rime-only unit tests (e.g. `RimeBridgeNonBlockingTest.kt`, `RimeInputEngine*Test.kt`) — replaced by `Flypy14NativeEngineV2IntegrationTest.kt`, `EngineV2SubsystemsTest.kt`, and host C++ `test_typeneo_v2`.

#### C. Legacy Bundled Assets to Retire vs. **Explicitly Keep**
- **DELETE** (superseded by generated `base_v2.tdat` ~5.7 MiB):
  - `app/src/main/assets/rime/default.yaml`, `rime_ice.schema.yaml`, `rime_ice.dict.yaml`, `melt_eng.dict.yaml`, `double_pinyin_flypy.schema.yaml`, `double_pinyin_flypy_14.schema.yaml`, `t9.schema.yaml`
  - `app/src/main/assets/predict/flypy14_words.tsv` *(6.18 MB)*, `app/src/main/assets/predict/flypy14_lm.tsv` *(7.18 MB)*, `app/src/main/assets/predict/zh_bigrams_compact.tsv`
- **KEEP** (required either at runtime by `NativeOpenCC` or at build-time to regenerate `base_v2.tdat` cleanly without tracking binary `.tdat` in Git):
  - `app/src/main/assets/rime/opencc/**` *(relocate to `app/src/main/assets/opencc/` — read directly by `NativeOpenCC` in `libtypeneo_v2.so`)*
  - Source text dictionaries (`8105.dict.yaml`, `base.dict.yaml`, `oral_guard.dict.yaml`, `en.dict.yaml`, `en_ext.dict.yaml`, `cn_en_flypy.txt`) moved to a build-time source folder (e.g. `data/lexicon_src/`) so Gradle generates `base_v2.tdat` cleanly without bundling redundant raw text files inside the APK!
  - `app/src/main/assets/predict/chinese-ime-lm-LICENSE.txt` *(retain attribution/license compliance)*
  - `app/src/main/assets/predict/strokes.tsv` *(retain if stroke lookup remains enabled)*

#### D. Expected Step B Wins
- **APK size reduction**: **~15–22 MB** smaller (drops `librime.so`, `librime_jni.so`, `libboost*`, Lua/Octagram/Snappy, and ~14 MB redundant text assets).
- **Clean CI build time**: **50%–65% faster** (no Boost/librime/Lua/Snappy NDK compilation or `fetch_librime_deps.sh`).
- **Codebase complexity**: Deletes **>10,000 lines** of fragmented Kotlin patch glue + all Boost/Rime C++ glue while preserving 100% native performance and zero-compile hotword swaps.
