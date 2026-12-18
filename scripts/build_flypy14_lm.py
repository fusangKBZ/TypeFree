"""Build a sparse, local next-character table from the Apache-2.0 Chinese IME LM.
The export depends only on the pinned teacher and built-in dictionaries, never on test cases.
Run with Python 3, numpy and torch. See docs/flypy14.md.
"""
from pathlib import Path
import hashlib
import json
import math
import struct
import sys

import numpy as np
import torch
import torch.nn.functional as F

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/main/assets"
WEIGHTS = "6582643f0aa6f28d07717d752b20adf09f92ae240c6813bc48e35c016df64dfe"
torch.set_num_threads(4)

class Teacher:
    def __init__(self, model):
        raw = Path(model).read_bytes()
        if hashlib.sha256(raw).hexdigest() != WEIGHTS:
            raise ValueError("Expected rerank-6x256.safetensors v2")
        end = struct.unpack_from("<Q", raw)[0] + 8
        header = json.loads(raw[8:end])
        self.meta = header.pop("__metadata__")
        self.vocab = json.loads(self.meta["vocab"])
        self.ids = {c:i for i,c in enumerate(self.vocab)}
        self.w = {}
        for key, item in header.items():
            start, stop = item["data_offsets"]
            data = np.frombuffer(raw[end+start:end+stop], dtype={"I8":"i1","F32":"<f4"}[item["dtype"]])
            self.w[key] = torch.from_numpy(data.copy().reshape(item["shape"])).float()
        for key in tuple(self.w):
            if key.endswith(".scale"):
                self.w[key[:-6]] *= self.w[key][:,None]

    @torch.inference_mode()
    def predict(self, prefixes):
        w = self.w
        ids = torch.tensor([[2] + [self.ids[c] for c in s] for s in prefixes])
        b,t = ids.shape
        x = w['tok.weight'][ids] + w['pos.weight'][:t]
        def norm(x, key):
            return F.layer_norm(x, (256,), w[key+'.weight'], w[key+'.bias'])
        def linear(x, key):
            return F.linear(x, w[key+'.weight'], w[key+'.bias'])
        for i in range(6):
            k = 'blocks.%d.' % i
            q,kx,v = linear(norm(x,k+'ln1'),k+'qkv').view(b,t,3,4,64).permute(2,0,3,1,4)
            attn = F.scaled_dot_product_attention(q,kx,v,is_causal=True)
            x = x + linear(attn.transpose(1,2).reshape(b,t,256), k+'proj')
            x = x + linear(F.gelu(linear(norm(x,k+'ln2'),k+'fc'),approximate='tanh'),k+'out')
        return F.linear(norm(x[:,-1], 'ln_f'),w['tok.weight']).softmax(-1)

def build(model):
    m = Teacher(model)
    chars = {r[0] for r in (ASSETS/'rime/cn_dicts/8105.dict.yaml').read_text(encoding='utf8').splitlines()
             if r[1:2]=='\t' and '\u3400' <= r[0] <= '\u9fff' and r[0] in m.ids}
    chars = sorted(chars, key=m.ids.get)
    ids = torch.tensor([m.ids[c] for c in chars])
    # A mixture of beginning-of-sentence and in-clause predictions.
    start = (.35*m.predict(['']) + .65*m.predict(['，']))[0,ids]
    unigram = torch.tensor([1.0 / (m.ids[c]+25)**1.07 for c in chars])
    unigram /= unigram.sum()
    init = (.72*start + .28*unigram).log()
    pair_priority = {}
    path = ASSETS/'predict/flypy14_lm.tsv'
    with path.open('w',encoding='utf8',newline='\n') as out:
        out.write('# TypeNeo Flypy14 sparse LM v1. Derived predictions, not original weights.\n')
        out.write('# metasequoiaime/chinese-ime-lm rerank-v2-safetensors 6x256, Apache-2.0. See chinese-ime-lm-LICENSE.txt\n')
        out.write('# '+m.meta['attribution']+'\n')
        def emit(prefix,entries):
            # Integer units of 1/6 nat. Entries ordered by Unicode scalar for binary search.
            out.write(prefix+'\t'+''.join(c+chr(33+min(93,max(0,round(-s*6)))) for c,s in sorted(entries))+'\n')
        emit('^',zip(chars,init.tolist()))
        emit('*',zip(chars,unigram.log().tolist()))
        for idx in range(0,len(chars),192):
            cs = chars[idx:idx+192]
            probs = (.42*m.predict(cs)+.58*m.predict(['，'+c for c in cs]))[:,ids]
            scores, tokens = probs.topk(104)
            for j,(s,tt) in enumerate(zip(scores.log().tolist(),tokens.tolist())):
                c = cs[j]
                items = [(chars[t],v) for t,v in zip(tt,s) if v>-11.7]
                emit(c,items)
                for d,score in items[:50]:
                    pair_priority[c+d] = score + .85*unigram[idx+j].log().item()
        # Allocate suffix rows to both conversational continuations and frequent lexical units.
        for row in (ASSETS/'rime/cn_dicts/base.dict.yaml').read_text(encoding='utf8').splitlines():
            parts = row.split('\t')
            if len(parts) != 3 or len(parts[0]) != 2 or not parts[2].isdigit(): continue
            pair = parts[0]
            if not all(c in m.ids for c in pair): continue
            prior = math.log(max(1,int(parts[2]))/500000.)*.7 - 10.6
            pair_priority[pair] = max(prior, pair_priority.get(pair,-100.))
        pairs = sorted(pair_priority,key=lambda p:(-pair_priority[p],p))[:40000]
        for idx in range(0,len(pairs),256):
            chunk = pairs[idx:idx+256]
            scores,tokens = m.predict(['，'+p for p in chunk])[:,ids].topk(24)
            for p,s,tt in zip(chunk,scores.log().tolist(),tokens.tolist()):
                emit(p,[(chars[t],v) for t,v in zip(tt,s) if v>-10.8])
    print(path, len(chars), len(pairs), path.stat().st_size)

if __name__ == '__main__':
    build(sys.argv[1])
