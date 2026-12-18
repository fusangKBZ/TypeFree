"""Compile the pinned rime-ice 2026.06.30 base lexicon for exact and merged Xiaohe keys."""
from collections import defaultdict
import hashlib
import math
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1] / 'app/src/main'
HELPER = ROOT / "java/com/typefree/ime/ime/engine/Flypy14KeyHelper.kt"
SOURCE = "5a10ef44d5939071c026d954e181c5ebea2b96468da84da391966866d12cbe9f"

def build(path):
    raw = Path(path).read_bytes()
    if hashlib.sha256(raw).hexdigest() != SOURCE:
        raise ValueError("Expected iDvel/rime-ice tag 2026.06.30 cn_dicts/base.dict.yaml")
    helper = HELPER.read_text(encoding='utf8').split('val XIAOHE_CODE_TO_PINYIN:')[1].split('\n    )')[0]
    pairs = re.findall(r'"([a-z]{2})" to "([a-z]+)"', helper)
    lookup = {p: c for c, p in reversed(pairs)}
    tokens = {c: pair[0].upper() for pair in 'qw er ty ui op as df gh jk zx cv bn'.split() for c in pair}
    groups = defaultdict(dict)
    for line in raw.decode('utf8').splitlines():
        fields = line.split('\t')
        if len(fields) != 3 or not fields[2].isdigit():
            continue
        word, pinyin, weight = fields
        weight = int(weight)
        if weight < 500 or not re.fullmatch('[\u3400-\u9fff]{2,7}', word):
            continue
        readings = pinyin.split()
        if len(readings) != len(word) or any(p not in lookup for p in readings):
            continue
        exact = ''.join(lookup[p] for p in readings)
        code = ''.join(tokens.get(x, x) for x in exact)
        # Preserve the precise reading even for polyphones and mixed swipes.
        cost = min(99, max(48, round(60 - 5 * math.log(weight/100000))))
        entry = exact + word
        groups[code][entry] = min(cost, groups[code].get(entry, 99))
    dest = ROOT / 'assets/predict/flypy14_words.tsv'
    with dest.open('w', encoding='utf8', newline='\n') as out:
        out.write('# TypeNeo reduced and rescored iDvel/rime-ice 2026.06.30 base.dict.yaml, GPL-3.0-only\n')
        out.write('# https://github.com/iDvel/rime-ice/tree/2026.06.30/cn_dicts\n')
        out.write(str(len(groups))+'\n')
        for code in sorted(groups, key=lambda k:(len(k),k)):
            row = sorted(groups[code].items(), key=lambda item:(item[1],item[0]))
            out.write(code+'\t'+''.join('%s%02d'%(k,v) for k,v in row[:16])+'\n')
    print(dest, len(groups), sum(min(16,len(g)) for g in groups.values()), dest.stat().st_size)

if __name__ == '__main__':
    build(sys.argv[1])
