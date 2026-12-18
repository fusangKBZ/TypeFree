"""Schema definitions, JSONL I/O, and Flypy14KeyHelper-verified Xiaohe codec for eval_suite_v2."""

from __future__ import annotations

from collections import defaultdict
from dataclasses import asdict, dataclass, field
import json
from pathlib import Path
import re
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

AXIS_DAILY_CHAT = "1_daily_chat"
AXIS_FORMAL_WORK = "2_formal_work"
AXIS_TECH_MIXED = "3_tech_mixed"
AXIS_ENTITIES_HOTWORDS = "4_entities_hotwords"
AXIS_NOISY_FUZZY = "5_noisy_fuzzy"
AXIS_AFTER_CURSOR = "6_after_cursor"
AXIS_MULTI_TURN_REPLAY = "7_multi_turn_replay"

ALL_AXES: Tuple[str, ...] = (
    AXIS_DAILY_CHAT,
    AXIS_FORMAL_WORK,
    AXIS_TECH_MIXED,
    AXIS_ENTITIES_HOTWORDS,
    AXIS_NOISY_FUZZY,
    AXIS_AFTER_CURSOR,
    AXIS_MULTI_TURN_REPLAY,
)

AXIS_DESCRIPTIONS: Dict[str, str] = {
    AXIS_DAILY_CHAT: "Daily Chat / Colloquial / Slang & Spoken 2-Char Combos",
    AXIS_FORMAL_WORK: "Formal / News / Work & Long-Sentence Myopia Traps",
    AXIS_TECH_MIXED: "Tech / Mixed CN-EN / Alphanumeric & Zipf English",
    AXIS_ENTITIES_HOTWORDS: "Entities / POIs / Person Names / Trending Hotwords",
    AXIS_NOISY_FUZZY: "Noisy / Spatial-Edge Taps / Fuzzy Pinyin / Typos",
    AXIS_AFTER_CURSOR: "Mid-Sentence Editing with After-Cursor Context",
    AXIS_MULTI_TURN_REPLAY: "Multi-Turn Online Learning & Undo Replay",
}

REPO_ROOT = Path(__file__).resolve().parents[2]
HELPER_KT_PATH = REPO_ROOT / "app/src/main/java/com/typefree/ime/ime/engine/Flypy14KeyHelper.kt"
DICT_8105_PATH = REPO_ROOT / "app/src/main/assets/rime/cn_dicts/8105.dict.yaml"

# Exact 14-key layout adjacency map for realistic spatial-edge noise simulation (Axis 5)
# Row 1: Q E T U O
# Row 2: A D G J l
# Row 3: Z C B m
FLYPY14_ADJACENT: Dict[str, Tuple[str, ...]] = {
    "Q": ("E", "A"),
    "E": ("Q", "T", "D"),
    "T": ("E", "U", "G"),
    "U": ("T", "O", "J"),
    "O": ("U", "l"),
    "A": ("Q", "D", "Z"),
    "D": ("E", "A", "G", "C"),
    "G": ("T", "D", "J", "B"),
    "J": ("U", "G", "l", "m"),
    "l": ("O", "J", "m"),
    "Z": ("A", "C"),
    "C": ("D", "Z", "B"),
    "B": ("G", "C", "m"),
    "m": ("J", "l", "B"),
}


@dataclass
class EvalCase:
    case_id: str
    axis: str
    subtag: str
    gold: str
    pinyin: str
    code_26: str
    code_14: str
    prefix_context: str = ""
    suffix_context: str = ""
    noisy_code_14: Optional[str] = None
    noise_type: Optional[str] = None
    keystroke_coords: Optional[List[Dict[str, float]]] = None
    app_package: Optional[str] = None
    session_id: Optional[str] = None
    turn_index: int = 0
    is_repeat_entity: bool = False
    is_undo_turn: bool = False
    notes: str = ""

    def to_dict(self) -> Dict[str, object]:
        d = asdict(self)
        # Drop null optional fields for clean compact JSONL
        return {k: v for k, v in d.items() if v is not None and v != ""}

    @classmethod
    def from_dict(cls, data: Dict[str, object]) -> "EvalCase":
        return cls(
            case_id=str(data["case_id"]),
            axis=str(data["axis"]),
            subtag=str(data.get("subtag", "")),
            gold=str(data["gold"]),
            pinyin=str(data["pinyin"]),
            code_26=str(data["code_26"]),
            code_14=str(data["code_14"]),
            prefix_context=str(data.get("prefix_context", "")),
            suffix_context=str(data.get("suffix_context", "")),
            noisy_code_14=str(data["noisy_code_14"]) if data.get("noisy_code_14") is not None else None,
            noise_type=str(data["noise_type"]) if data.get("noise_type") is not None else None,
            keystroke_coords=data.get("keystroke_coords"),  # type: ignore[arg-type]
            app_package=str(data["app_package"]) if data.get("app_package") is not None else None,
            session_id=str(data["session_id"]) if data.get("session_id") is not None else None,
            turn_index=int(data.get("turn_index", 0)),
            is_repeat_entity=bool(data.get("is_repeat_entity", False)),
            is_undo_turn=bool(data.get("is_undo_turn", False)),
            notes=str(data.get("notes", "")),
        )


@dataclass
class EvalPrediction:
    case_id: str
    engine_id: str
    scheme: str = "flypy14"
    first_frame_candidates: List[str] = field(default_factory=list)
    final_candidates: List[str] = field(default_factory=list)
    visible_slot0_at_space: str = ""
    space_committed_text: str = ""
    keystroke_latencies_ms: List[float] = field(default_factory=list)
    final_latency_ms: float = 0.0
    first_screen_size: int = 6

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: Dict[str, object]) -> "EvalPrediction":
        ff = [str(x) for x in data.get("first_frame_candidates", [])]
        fin = [str(x) for x in data.get("final_candidates", [])]
        vis0 = str(data.get("visible_slot0_at_space", ff[0] if ff else (fin[0] if fin else "")))
        comm = str(data.get("space_committed_text", fin[0] if fin else vis0))
        lats = [float(x) for x in data.get("keystroke_latencies_ms", [])]
        flat = float(data.get("final_latency_ms", lats[-1] if lats else 0.0))
        return cls(
            case_id=str(data["case_id"]),
            engine_id=str(data.get("engine_id", "unknown")),
            scheme=str(data.get("scheme", "flypy14")),
            first_frame_candidates=ff,
            final_candidates=fin,
            visible_slot0_at_space=vis0,
            space_committed_text=comm,
            keystroke_latencies_ms=lats,
            final_latency_ms=flat,
            first_screen_size=int(data.get("first_screen_size", 6)),
        )


class XiaoheCodec:
    """Programmatic Xiaohe 26-key & 14-key encoder/verifier backed by Flypy14KeyHelper.kt."""

    def __init__(
        self,
        helper_path: Path = HELPER_KT_PATH,
        dict_8105_path: Path = DICT_8105_PATH,
    ) -> None:
        if not helper_path.is_file():
            raise FileNotFoundError(f"Flypy14KeyHelper.kt not found: {helper_path}")
        src = helper_path.read_text(encoding="utf-8")
        # 1. Parse XIAOHE_CODE_TO_PINYIN
        block = src.split("val XIAOHE_CODE_TO_PINYIN:")[1].split("\n    )")[0]
        pairs = re.findall(r'"([a-z]{2})" to "([a-z]+)"', block)
        self.xh_to_py: Dict[str, str] = {c: p for c, p in pairs}
        # Match build_flypy14_words.py / Flypy14KeyHelper preference (`ju` over `jv`, etc.)
        self.py_to_xh: Dict[str, str] = {p: c for c, p in reversed(pairs)}

        # 2. Parse TOKEN_TO_LETTERS directly from Flypy14KeyHelper.kt
        tblock = src.split("TOKEN_TO_LETTERS:")[1].split("\n    )")[0]
        self.token_to_letters: Dict[str, Tuple[str, ...]] = {}
        self.letter_to_token: Dict[str, str] = {}
        for tok, a, b in re.findall(r"'([A-Z])' to listOf\('([a-z])', '([a-z])'\)", tblock):
            self.token_to_letters[tok] = (a, b)
            self.letter_to_token[a] = tok
            self.letter_to_token[b] = tok
        self.token_to_letters["l"] = ("l",)
        self.token_to_letters["m"] = ("m",)
        self.letter_to_token["l"] = "l"
        self.letter_to_token["m"] = "m"
        assert len(self.letter_to_token) == 26, f"Expected 26 letters, got {len(self.letter_to_token)}"

        # 3. Load 8105.dict.yaml readings for Hanzi pronunciation validation
        self.char_readings: Dict[str, Set[str]] = defaultdict(set)
        if dict_8105_path.is_file():
            in_body = False
            for line in dict_8105_path.read_text(encoding="utf-8-sig").splitlines():
                s = line.strip()
                if not in_body:
                    if s == "...":
                        in_body = True
                    continue
                if not s or s.startswith("#"):
                    continue
                parts = s.split("\t")
                if len(parts) >= 2 and len(parts[0]) == 1:
                    self.char_readings[parts[0]].add(parts[1].strip())

    def encode_26_and_14(self, gold: str, pinyin_tokens: str, verify_8105: bool = True) -> Tuple[str, str]:
        """Encode (gold, pinyin) into verified (code_26, code_14).

        For pure Chinese: `pinyin_tokens` is space-separated Mandarin syllables aligned 1:1 with Hanzi.
        For mixed CN-EN / pure English: ASCII segments (e.g. `DeepSeek`, `Qwen3.5`, `B`, `Wi-Fi`, `the`)
        are written as lowercase ASCII tokens in `pinyin_tokens` (e.g. `da kai deepseek wen yi xia`).
        """
        tokens = [t.strip().lower() for t in pinyin_tokens.strip().split() if t.strip()]
        # Segment `gold` into runs of (Hanzi char) OR (contiguous ASCII/digit/hyphen/dot run)
        gold_units: List[Tuple[str, bool]] = []  # (unit_text, is_hanzi)
        i = 0
        while i < len(gold):
            ch = gold[i]
            if "\u3400" <= ch <= "\u9fff":
                gold_units.append((ch, True))
                i += 1
            elif ch.isascii() and (ch.isalnum() or ch in "-.+"):
                j = i
                while j < len(gold) and gold[j].isascii() and (gold[j].isalnum() or gold[j] in "-.+"):
                    j += 1
                gold_units.append((gold[i:j], False))
                i = j
            elif ch in " ，。？！、；：":
                i += 1
            else:
                gold_units.append((ch, False))
                i += 1

        if len(gold_units) != len(tokens):
            raise ValueError(
                f"Unit/token count mismatch for gold={gold!r} (units={[u[0] for u in gold_units]}) "
                f"vs pinyin={pinyin_tokens!r} (tokens={tokens})"
            )

        c26_parts: List[str] = []
        c14_parts: List[str] = []
        for (unit, is_hz), tok in zip(gold_units, tokens):
            if is_hz:
                if tok not in self.py_to_xh:
                    raise ValueError(f"Unknown Mandarin syllable {tok!r} for char {unit!r} in {gold!r}")
                if verify_8105 and self.char_readings and unit in self.char_readings:
                    if tok not in self.char_readings[unit]:
                        raise ValueError(
                            f"Syllable {tok!r} not in 8105 readings {sorted(self.char_readings[unit])} for {unit!r} in {gold!r}"
                        )
                xh = self.py_to_xh[tok]
                # Round-trip check against XIAOHE_CODE_TO_PINYIN
                if self.xh_to_py.get(xh) != tok:
                    raise ValueError(f"Xiaohe round-trip mismatch: {tok} -> {xh} -> {self.xh_to_py.get(xh)}")
                c26_parts.append(xh)
                c14_parts.append(self.letter_to_token[xh[0]] + self.letter_to_token[xh[1]])
            else:
                # English / mixed alphanumeric segment: keep lowercase code_26, project letters to 14-key tokens
                clean = tok.lower()
                c26_parts.append(clean)
                c14_parts.append("".join(self.letter_to_token.get(c, c) for c in clean))

        return "".join(c26_parts), "".join(c14_parts)

    def verify_case(self, case: EvalCase) -> List[str]:
        """Validate an EvalCase against Flypy14KeyHelper.kt & schema rules. Returns list of errors."""
        errors: List[str] = []
        if case.axis not in ALL_AXES:
            errors.append(f"{case.case_id}: invalid axis {case.axis!r}")
        if not case.gold.strip():
            errors.append(f"{case.case_id}: empty gold")
        try:
            exp26, exp14 = self.encode_26_and_14(case.gold, case.pinyin, verify_8105=True)
            if case.code_26 != exp26:
                errors.append(f"{case.case_id}: code_26 mismatch got={case.code_26!r} expected={exp26!r}")
            if case.code_14 != exp14:
                errors.append(f"{case.case_id}: code_14 mismatch got={case.code_14!r} expected={exp14!r}")
        except ValueError as exc:
            errors.append(f"{case.case_id}: {exc}")
        if case.axis == AXIS_AFTER_CURSOR and not case.suffix_context:
            errors.append(f"{case.case_id}: axis 6_after_cursor requires non-empty suffix_context")
        if case.axis == AXIS_NOISY_FUZZY and not case.noisy_code_14:
            errors.append(f"{case.case_id}: axis 5_noisy_fuzzy requires noisy_code_14")
        if case.axis == AXIS_MULTI_TURN_REPLAY and not case.session_id:
            errors.append(f"{case.case_id}: axis 7_multi_turn_replay requires session_id")
        return errors


def save_cases_jsonl(cases: Sequence[EvalCase], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as out:
        for c in cases:
            out.write(json.dumps(c.to_dict(), ensure_ascii=False) + "\n")


def load_cases_jsonl(path: Path) -> List[EvalCase]:
    cases: List[EvalCase] = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        cases.append(EvalCase.from_dict(json.loads(s)))
    return cases


def save_predictions_jsonl(preds: Sequence[EvalPrediction], path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as out:
        for p in preds:
            out.write(json.dumps(p.to_dict(), ensure_ascii=False) + "\n")


def load_predictions_jsonl(path: Path) -> List[EvalPrediction]:
    preds: List[EvalPrediction] = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        preds.append(EvalPrediction.from_dict(json.loads(s)))
    return preds
