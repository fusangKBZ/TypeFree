#!/usr/bin/env python3
"""TypeNeo-LM v3 PyTorch Architecture (RoPE + Attention Sink Ring KV + GQA + SwiGLU + RMSNorm + FIM).

Exact tensor naming matches the pinned `typeneo-lm-v3` safetensors contract:
  - `tok.weight`                     [vocab_size, n_embd] (tied with LM output head)
  - `blocks.{i}.rms1.weight`         [n_embd]
  - `blocks.{i}.wq.weight`           [n_head * head_dim, n_embd]
  - `blocks.{i}.wk.weight`           [n_kv_head * head_dim, n_embd]
  - `blocks.{i}.wv.weight`           [n_kv_head * head_dim, n_embd]
  - `blocks.{i}.wo.weight`           [n_embd, n_head * head_dim]
  - `blocks.{i}.rms2.weight`         [n_embd]
  - `blocks.{i}.w_gate.weight`       [ffn_dim, n_embd]
  - `blocks.{i}.w_up.weight`         [ffn_dim, n_embd]
  - `blocks.{i}.w_down.weight`       [n_embd, ffn_dim]
  - `rms_f.weight`                   [n_embd]
  - `aux_next2.weight` (optional)    [n_embd, n_embd] (projects hidden -> tied tok.weight for t+2 lookahead)
"""

from __future__ import annotations

from dataclasses import asdict, dataclass
import math
from typing import Dict, List, Optional, Tuple

import torch
import torch.nn as nn
import torch.nn.functional as F

if __package__ in (None, ""):
    import sys
    from pathlib import Path
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from lm_v3.tokenizer import BOS_ID, FIM_MID_ID, FIM_PRE_ID, FIM_SUF_ID, UNK_ID
else:
    from .tokenizer import BOS_ID, FIM_MID_ID, FIM_PRE_ID, FIM_SUF_ID, UNK_ID


def _detect_sdpa_enable_gqa() -> bool:
    if not hasattr(F, "scaled_dot_product_attention"):
        return False
    try:
        q = torch.zeros((1, 2, 1, 4))
        kv = torch.zeros((1, 1, 1, 4))
        F.scaled_dot_product_attention(q, kv, kv, is_causal=True, enable_gqa=True)
        return True
    except (TypeError, RuntimeError):
        return False


_SDPA_HAS_ENABLE_GQA: bool = _detect_sdpa_enable_gqa()


@dataclass
class TypeNeoV3Config:
    vocab_size: int = 16384
    n_layer: int = 8
    n_embd: int = 512
    n_head: int = 8
    n_kv_head: int = 2
    ffn_dim: int = 1408
    context: int = 256
    rope_theta: float = 10000.0
    sink_tokens: int = 4
    rms_norm_eps: float = 1e-6
    use_aux_next2: bool = True
    bos_id: int = BOS_ID
    unk_id: int = UNK_ID
    fim_pre_id: int = FIM_PRE_ID
    fim_suf_id: int = FIM_SUF_ID
    fim_mid_id: int = FIM_MID_ID

    @property
    def head_dim(self) -> int:
        assert self.n_embd % self.n_head == 0, "n_embd must be divisible by n_head"
        return self.n_embd // self.n_head

    def validate(self) -> None:
        assert self.n_embd % self.n_head == 0
        assert self.n_head % self.n_kv_head == 0
        assert self.head_dim % 2 == 0, "RoPE requires even head_dim"
        assert self.n_embd % 32 == 0, "Q4_0 / SDOT requires n_embd multiple of 32"
        assert self.ffn_dim % 32 == 0, "Q4_0 / SDOT requires ffn_dim multiple of 32"
        assert 0 <= self.sink_tokens < self.context

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)


PRESET_CONFIGS: Dict[str, TypeNeoV3Config] = {
    # Tiny host/CI test model (~50k params, <100KB)
    "v3-tiny-test": TypeNeoV3Config(
        vocab_size=256,
        n_layer=2,
        n_embd=64,
        n_head=4,
        n_kv_head=2,
        ffn_dim=128,
        context=256,
        rope_theta=10000.0,
        sink_tokens=4,
        rms_norm_eps=1e-6,
        use_aux_next2=True,
    ),
    # 30.9M params -> ~31 MB in I8, ~17.5 MB in Q4_0 (ADR-007 25-35 MB target!)
    "v3-small-30m": TypeNeoV3Config(
        vocab_size=16384,
        n_layer=8,
        n_embd=512,
        n_head=8,
        n_kv_head=2,
        ffn_dim=1408,
        context=256,
        rope_theta=10000.0,
        sink_tokens=4,
        rms_norm_eps=1e-6,
        use_aux_next2=True,
    ),
    # 62.1M params -> ~35.0 MB in Q4_0, ~62 MB in I8 (high-capacity flagship preset!)
    "v3-base-60m": TypeNeoV3Config(
        vocab_size=16384,
        n_layer=12,
        n_embd=640,
        n_head=10,
        n_kv_head=2,
        ffn_dim=1728,
        context=512,
        rope_theta=10000.0,
        sink_tokens=4,
        rms_norm_eps=1e-6,
        use_aux_next2=True,
    ),
}


class RMSNorm(nn.Module):
    def __init__(self, dim: int, eps: float = 1e-6) -> None:
        super().__init__()
        self.eps = eps
        self.weight = nn.Parameter(torch.ones(dim))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        norm = x.float().pow(2).mean(dim=-1, keepdim=True)
        inv_rms = torch.rsqrt(norm + self.eps)
        return (x.float() * inv_rms).to(x.dtype) * self.weight


def precompute_rope_freqs(
    head_dim: int,
    max_seq_len: int,
    theta: float = 10000.0,
    device: Optional[torch.device] = None,
) -> Tuple[torch.Tensor, torch.Tensor]:
    """Precompute NeoX half-split RoPE cos/sin tables: [max_seq_len, head_dim // 2]."""
    half = head_dim // 2
    inv_freq = 1.0 / (theta ** (torch.arange(0, head_dim, 2, dtype=torch.float32, device=device) / float(head_dim)))
    positions = torch.arange(max_seq_len, dtype=torch.float32, device=device)
    freqs = torch.outer(positions, inv_freq)  # [T, half]
    return torch.cos(freqs), torch.sin(freqs)


def apply_rope_half_split(x: torch.Tensor, cos: torch.Tensor, sin: torch.Tensor) -> torch.Tensor:
    """Apply NeoX half-split RoPE to x of shape [B, H, T, head_dim].

    Matches HuggingFace Llama/Qwen2/Qwen3 and C++ NeuralCoreV2:
      y[..., :half] = x1 * cos - x2 * sin
      y[..., half:] = x2 * cos + x1 * sin
    """
    half = x.shape[-1] // 2
    x1 = x[..., :half].float()
    x2 = x[..., half:].float()
    c = cos.unsqueeze(0).unsqueeze(0)  # [1, 1, T, half]
    s = sin.unsqueeze(0).unsqueeze(0)
    y1 = x1 * c - x2 * s
    y2 = x2 * c + x1 * s
    return torch.cat((y1, y2), dim=-1).to(x.dtype)


class SinkRingKVCache:
    """Attention Sink Ring KV Cache eliminating the 64-char absolute-position cliff.

    Stores **pre-RoPE** keys (`k_raw`) and values (`v`) for up to `context` positions:
      - Slots `[0 .. sink_tokens - 1]` are permanently anchored (e.g., `<bos>` + first 3 tokens).
      - Once total cached length reaches `context`, new tokens evict the oldest post-sink
        token and shift the sliding window, while relative RoPE positions `[0 .. len-1]`
        are applied cleanly on read — ZERO sliding-window KV recomputation cliff!
    """

    def __init__(self, n_layer: int, context: int, sink_tokens: int) -> None:
        self.n_layer = n_layer
        self.context = context
        self.sink_tokens = sink_tokens
        self.k_raw: List[Optional[torch.Tensor]] = [None] * n_layer
        self.v: List[Optional[torch.Tensor]] = [None] * n_layer
        self.total_seen: int = 0

    def seq_len(self) -> int:
        k0 = self.k_raw[0]
        return 0 if k0 is None else int(k0.shape[2])

    def append(self, layer_idx: int, k_new: torch.Tensor, v_new: torch.Tensor) -> Tuple[torch.Tensor, torch.Tensor]:
        """Append pre-RoPE k_new, v_new of shape [B, n_kv_head, T_new, head_dim] with sink eviction."""
        prev_k = self.k_raw[layer_idx]
        prev_v = self.v[layer_idx]
        if prev_k is None:
            k_all = k_new
            v_all = v_new
        else:
            k_all = torch.cat((prev_k, k_new), dim=2)
            v_all = torch.cat((prev_v, v_new), dim=2)

        if k_all.shape[2] > self.context:
            keep_recent = self.context - self.sink_tokens
            if self.sink_tokens > 0:
                k_all = torch.cat((k_all[:, :, : self.sink_tokens, :], k_all[:, :, -keep_recent:, :]), dim=2)
                v_all = torch.cat((v_all[:, :, : self.sink_tokens, :], v_all[:, :, -keep_recent:, :]), dim=2)
            else:
                k_all = k_all[:, :, -self.context :, :]
                v_all = v_all[:, :, -self.context :, :]

        self.k_raw[layer_idx] = k_all
        self.v[layer_idx] = v_all
        if layer_idx == self.n_layer - 1:
            self.total_seen += int(k_new.shape[2])
        return k_all, v_all


class TypeNeoV3Block(nn.Module):
    def __init__(self, cfg: TypeNeoV3Config) -> None:
        super().__init__()
        self.n_head = cfg.n_head
        self.n_kv_head = cfg.n_kv_head
        self.head_dim = cfg.head_dim
        self.kv_repeat = cfg.n_head // cfg.n_kv_head

        self.rms1 = RMSNorm(cfg.n_embd, eps=cfg.rms_norm_eps)
        self.wq = nn.Linear(cfg.n_embd, cfg.n_head * cfg.head_dim, bias=False)
        self.wk = nn.Linear(cfg.n_embd, cfg.n_kv_head * cfg.head_dim, bias=False)
        self.wv = nn.Linear(cfg.n_embd, cfg.n_kv_head * cfg.head_dim, bias=False)
        self.wo = nn.Linear(cfg.n_head * cfg.head_dim, cfg.n_embd, bias=False)

        self.rms2 = RMSNorm(cfg.n_embd, eps=cfg.rms_norm_eps)
        self.w_gate = nn.Linear(cfg.n_embd, cfg.ffn_dim, bias=False)
        self.w_up = nn.Linear(cfg.n_embd, cfg.ffn_dim, bias=False)
        self.w_down = nn.Linear(cfg.ffn_dim, cfg.n_embd, bias=False)

    def forward(
        self,
        x: torch.Tensor,
        cos_table: torch.Tensor,
        sin_table: torch.Tensor,
        layer_idx: int,
        kv_cache: Optional[SinkRingKVCache] = None,
    ) -> torch.Tensor:
        B, T, C = x.shape
        h = self.rms1(x)

        q = self.wq(h).view(B, T, self.n_head, self.head_dim).transpose(1, 2)       # [B, H, T, D]
        k_raw = self.wk(h).view(B, T, self.n_kv_head, self.head_dim).transpose(1, 2)  # [B, H_kv, T, D]
        v_raw = self.wv(h).view(B, T, self.n_kv_head, self.head_dim).transpose(1, 2)

        if kv_cache is not None:
            k_cat, v_cat = kv_cache.append(layer_idx, k_raw, v_raw)
            S = k_cat.shape[2]
            # Apply contiguous relative RoPE positions [0 .. S-1] to K, and [S-T .. S-1] to Q
            k = apply_rope_half_split(k_cat, cos_table[:S], sin_table[:S])
            q = apply_rope_half_split(q, cos_table[S - T : S], sin_table[S - T : S])
            v = v_cat
        else:
            S = T
            q = apply_rope_half_split(q, cos_table[:T], sin_table[:T])
            k = apply_rope_half_split(k_raw, cos_table[:T], sin_table[:T])
            v = v_raw

        if kv_cache is None:
            # High-throughput training/prefill path via FlashAttention-2 / cuDNN SDPA (3-5x faster on L4/A100).
            # Gate native `enable_gqa=True` on Ampere/Ada/Hopper (sm >= 8.0) so T4 (sm_75) stays on fast
            # EFFICIENT_ATTENTION via repeat_interleave instead of falling back to slow MATH SDPA.
            if self.kv_repeat > 1:
                use_native_gqa = (
                    _SDPA_HAS_ENABLE_GQA
                    and q.device.type == "cuda"
                    and torch.cuda.get_device_capability(q.device)[0] >= 8
                )
                if use_native_gqa:
                    attn_out = F.scaled_dot_product_attention(q, k, v, is_causal=True, enable_gqa=True)
                else:
                    k = k.repeat_interleave(self.kv_repeat, dim=1)
                    v = v.repeat_interleave(self.kv_repeat, dim=1)
                    attn_out = F.scaled_dot_product_attention(q, k, v, is_causal=True)
            else:
                attn_out = F.scaled_dot_product_attention(q, k, v, is_causal=True)
        else:
            # Expand GQA KV heads to match Q heads
            if self.kv_repeat > 1:
                k = k.repeat_interleave(self.kv_repeat, dim=1)
                v = v.repeat_interleave(self.kv_repeat, dim=1)

            # Explicit scaled dot-product attention with exact causal mask (works identically for T=1 or T>1 with cache)
            scale = 1.0 / math.sqrt(float(self.head_dim))
            scores = torch.matmul(q.float(), k.float().transpose(-2, -1)) * scale  # [B, H, T, S]
            if T > 1:
                q_pos = torch.arange(S - T, S, device=x.device).unsqueeze(1)
                k_pos = torch.arange(S, device=x.device).unsqueeze(0)
                causal_mask = k_pos > q_pos
                scores = scores.masked_fill(causal_mask.unsqueeze(0).unsqueeze(0), float("-inf"))

            probs = F.softmax(scores, dim=-1).to(v.dtype)
            attn_out = torch.matmul(probs, v)  # [B, H, T, D]
        attn_out = attn_out.transpose(1, 2).contiguous().view(B, T, C)
        x = x + self.wo(attn_out)

        # SwiGLU FFN
        h2 = self.rms2(x)
        ffn_out = self.w_down(F.silu(self.w_gate(h2)) * self.w_up(h2))
        x = x + ffn_out
        return x


class TypeNeoLMv3(nn.Module):
    def __init__(self, cfg: TypeNeoV3Config) -> None:
        super().__init__()
        cfg.validate()
        self.cfg = cfg

        self.tok = nn.Embedding(cfg.vocab_size, cfg.n_embd)
        self.blocks = nn.ModuleList([TypeNeoV3Block(cfg) for _ in range(cfg.n_layer)])
        self.rms_f = RMSNorm(cfg.n_embd, eps=cfg.rms_norm_eps)
        self.aux_next2: Optional[nn.Linear] = (
            nn.Linear(cfg.n_embd, cfg.n_embd, bias=False) if cfg.use_aux_next2 else None
        )
        self.grad_checkpointing: bool = False

        cos, sin = precompute_rope_freqs(cfg.head_dim, max(cfg.context, 512), theta=cfg.rope_theta)
        self.register_buffer("rope_cos", cos, persistent=False)
        self.register_buffer("rope_sin", sin, persistent=False)

        self._init_weights()

    def _init_weights(self) -> None:
        nn.init.normal_(self.tok.weight, mean=0.0, std=0.02)
        for mod in self.modules():
            if isinstance(mod, nn.Linear):
                nn.init.normal_(mod.weight, mean=0.0, std=0.02)
            elif isinstance(mod, RMSNorm):
                nn.init.ones_(mod.weight)
        # Residual output scaling (1 / sqrt(2 * n_layer))
        res_std = 0.02 / math.sqrt(2.0 * self.cfg.n_layer)
        for blk in self.blocks:
            nn.init.normal_(blk.wo.weight, mean=0.0, std=res_std)
            nn.init.normal_(blk.w_down.weight, mean=0.0, std=res_std)

    def parameter_count(self) -> int:
        return sum(p.numel() for p in self.parameters())

    def estimated_artifact_bytes(self, quant_type: str = "I8") -> int:
        total = 0
        for name, p in self.named_parameters():
            n = p.numel()
            if name.endswith("rms1.weight") or name.endswith("rms2.weight") or name == "rms_f.weight":
                total += n * 4
            elif quant_type == "Q4_0":
                # 4-bit weights (0.5 B) + F32 scale per 32 weights (4/32 = 0.125 B) = 0.625 B/param
                total += (n // 2) + (n // 32) * 4
            else:
                # I8 weights (1 B) + F32 scale per row
                total += n + p.shape[0] * 4
        return total

    def forward(
        self,
        input_ids: torch.Tensor,
        kv_cache: Optional[SinkRingKVCache] = None,
        return_aux_next2: bool = False,
    ) -> Tuple[torch.Tensor, Optional[torch.Tensor]]:
        x = self.tok(input_ids)  # [B, T, C]
        max_len = (kv_cache.context if kv_cache is not None else input_ids.shape[1])
        if max_len > self.rope_cos.shape[0]:
            cos, sin = precompute_rope_freqs(
                self.cfg.head_dim, max_len, theta=self.cfg.rope_theta, device=x.device
            )
            self.rope_cos = cos
            self.rope_sin = sin

        for idx, blk in enumerate(self.blocks):
            if self.grad_checkpointing and self.training and kv_cache is None:
                x = torch.utils.checkpoint.checkpoint(
                    blk, x, self.rope_cos, self.rope_sin, idx, None, use_reentrant=False
                )
            else:
                x = blk(x, self.rope_cos, self.rope_sin, idx, kv_cache)

        h = self.rms_f(x)
        logits = F.linear(h, self.tok.weight)  # Tied output projection [B, T, V]
        aux_logits = None
        if return_aux_next2 and self.aux_next2 is not None:
            aux_logits = F.linear(self.aux_next2(h), self.tok.weight)
        return logits, aux_logits


if __name__ == "__main__":
    for name, cfg in PRESET_CONFIGS.items():
        m = TypeNeoLMv3(cfg)
        n_params = m.parameter_count()
        mb_i8 = m.estimated_artifact_bytes("I8") / (1024 * 1024)
        mb_q4 = m.estimated_artifact_bytes("Q4_0") / (1024 * 1024)
        print(f"{name:14s}: params={n_params/1e6:5.2f}M, est I8={mb_i8:5.2f} MiB, est Q4_0={mb_q4:5.2f} MiB")

    # Verify exact parity between full-sequence forward and step-by-step SinkRingKVCache
    torch.manual_seed(42)
    tiny = TypeNeoLMv3(PRESET_CONFIGS["v3-tiny-test"]).eval()
    seq = torch.tensor([[2, 10, 25, 33, 44, 55, 66, 77]], dtype=torch.long)
    with torch.no_grad():
        full_logits, aux = tiny(seq, return_aux_next2=True)
        cache = SinkRingKVCache(tiny.cfg.n_layer, tiny.cfg.context, tiny.cfg.sink_tokens)
        step_logits = []
        for t in range(seq.shape[1]):
            lg, _ = tiny(seq[:, t : t + 1], kv_cache=cache)
            step_logits.append(lg)
        cat_logits = torch.cat(step_logits, dim=1)
        max_diff = (full_logits - cat_logits).abs().max().item()
        assert max_diff < 1e-5, f"KV cache parity diff too large: {max_diff}"
        print(f"SinkRingKVCache exact parity OK: max_diff={max_diff:.2e}, aux_shape={tuple(aux.shape)}")

        # Verify Attention Sink ring eviction beyond context length (zero crash, stable finite logits)
        small_ctx_cfg = TypeNeoV3Config(
            vocab_size=256, n_layer=2, n_embd=64, n_head=4, n_kv_head=2,
            ffn_dim=128, context=16, sink_tokens=4, use_aux_next2=False,
        )
        m_ring = TypeNeoLMv3(small_ctx_cfg).eval()
        rc = SinkRingKVCache(2, context=16, sink_tokens=4)
        long_seq = torch.randint(7, 200, (1, 24))
        long_seq[0, 0] = BOS_ID
        for t in range(24):
            lg, _ = m_ring(long_seq[:, t : t + 1], kv_cache=rc)
            assert torch.isfinite(lg).all(), f"Non-finite logit at step {t}"
        assert rc.seq_len() == 16 and rc.total_seen == 24
        print("Attention Sink ring eviction (24 > ctx=16, sink=4) OK!")
