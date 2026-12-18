"""Prepare fixed, public all-tap cases, or score one or more emulator outputs. See docs/flypy14.md."""
import argparse
import collections
import hashlib
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parents[1]
HELPER = ROOT / "app/src/main/java/com/typefree/ime/ime/engine/Flypy14KeyHelper.kt"
ASSETS = ROOT / "app/src/main/assets/rime/cn_dicts"

def fixtures(directory, offset=0):
    src = (directory / 'pool.jsonl').read_bytes()
    assert hashlib.sha1(b"blob %d\0" % len(src) + src).hexdigest() == "260229799cd6412b12d0647d8f2a9466c1297d69"
    helper = HELPER.read_text(encoding="utf8").split('val XIAOHE_CODE_TO_PINYIN:')[1].split('\n    )')[0]
    pairs = re.findall(r'"([a-z]{2})" to "([a-z]+)"', helper)
    lookup = {p: c for c, p in reversed(pairs)}
    token = {c: pair[0].upper() for pair in 'qw er ty ui op as df gh jk zx cv bn'.split() for c in pair}
    readings = collections.defaultdict(set)
    for row in (ASSETS / '8105.dict.yaml').read_text(encoding='utf8').splitlines():
        parts = row.split('\t')
        if len(parts) >= 2 and len(parts[0]) == 1:
            readings[parts[0]].add(parts[1])
    def encode(gold, py):
        # Resolve boundaries with the source pronunciation and the single-character reading list.
        starts = {0: ''}
        for char in gold:
            starts = {j + len(s): head + lookup[s] for j, head in starts.items()
                      for s in sorted(readings[char]) if s in lookup and py.startswith(s, j)}
        return ''.join(token.get(x, x) for x in starts.get(len(py), ''))
    groups = collections.defaultdict(list)
    for line in src.splitlines():
        r = json.loads(line)
        if r['style'] != 'full' or len(r['gold']) < 2:
            continue
        code = encode(r['gold'], r['input'])
        if not code:
            continue
        group = r['level'] + ('-formal' if r['source'] == 'gov' else '-dialog')
        context = r['context'].strip().splitlines()
        context = (context[-1] if context else '').replace('\t', ' ')[-32:]
        groups[group].append((r['id'], code, context, group, r['gold']))
    rows = []
    for group, cases in sorted(groups.items()):
        cases.sort(key=lambda x: hashlib.sha256(x[0].encode()).digest())
        print(group, len(cases))
        assert len(cases) >= offset + 160
        rows.extend(cases[offset:offset+160])
    rows.sort(key=lambda x: hashlib.sha256(('order'+x[0]).encode()).digest())
    assert len({r[0] for r in rows}) == len(rows)
    return rows

def score(rows, path):
    results = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        key, times, results_text = line.split('\t')
        results[key] = (list(map(int, times.split(','))), results_text.split())
    assert len(results) == len(rows), (len(results),len(rows))
    groups = collections.defaultdict(list)
    costs = []
    for key, code, _, group, gold in rows:
        times, words = results[key]
        assert len(times) == len(code), key
        rank = 1 + words.index(gold) if gold in words else 99
        for g in (group,group.split('-')[0],'total'):
            groups[g].append(rank)
        costs.extend(times)
    print(path.name)
    for g in sorted(groups):
        ranks = groups[g]
        print(g, len(ranks), [sum(r<=limit for r in ranks) for limit in (1, 5, 10)])
    costs.sort()
    print("keystrokes",len(costs),"p50/p95/p99 us",[costs[int(len(costs)*q)] for q in (.5,.95,.99)])

def run_emulator(serial, casefile, output):
    """Use an isolated, preconfigured debug emulator without touching its preferences."""
    if not re.fullmatch(r'emulator-\d+', serial):
        raise ValueError('Use a disposable local Android emulator')
    def shell(*args, data=None):
        return subprocess.run(['adb', '-s', serial, 'shell', '-T', *args], input=data, check=True,
                              stdout=subprocess.PIPE, timeout=240).stdout
    if shell('getprop', 'ro.kernel.qemu').strip() != b'1':
        raise RuntimeError('Target must be an Android emulator')
    package = 'com.typeneo.ime'
    shell('run-as', package, 'tee', 'files/bench14.tsv', data=casefile.read_bytes())
    result = shell('am', 'instrument', '-w', package+'.test/com.typefree.ime.bench.Flypy14Benchmark')
    if b'INSTRUMENTATION_CODE: -1' not in result or b'count=640' not in result:
        raise RuntimeError(result.decode('utf8', 'replace'))
    output.write_bytes(shell('run-as', package, 'cat', 'files/out14.tsv'))

if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('directory',type=Path)
    p.add_argument('outputs',type=Path,nargs='*')
    p.add_argument('--offset',type=int,default=0)
    p.add_argument('--serial', help='Run on a preconfigured emulator with both debug APKs installed')
    args = p.parse_args()
    if args.offset < 0:
        p.error("offset must be nonnegative")
    cases = fixtures(args.directory, args.offset)
    (args.directory / 'bench14.tsv').write_text(''.join('\t'.join(r[:3])+'\n' for r in cases),encoding='utf8')
    if args.serial:
        output = args.directory / ('result-%d.tsv' % args.offset)
        run_emulator(args.serial, args.directory / 'bench14.tsv', output)
        args.outputs.append(output)
    for output in args.outputs:
        score(cases, output)
