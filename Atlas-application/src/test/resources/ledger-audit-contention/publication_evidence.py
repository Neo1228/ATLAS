"""실제 원장 점검 레지스트리 스크레이프만 OpenMetrics로 변환한다."""

import argparse
import json
import re
from collections import defaultdict
from decimal import Decimal
from pathlib import Path

from analysis import decode, require, vector_oracle

PREFIX = "settlement_ledger_audit_"
VIOLATION = 'violations{check="CAPTURE_SPLIT_MISMATCH"}'
FIELD = {
    PREFIX + "generation": "generation",
    PREFIX + "lastrunepochseconds": "last",
    PREFIX + "refreshfailures_total": "failures",
    PREFIX + VIOLATION: "violations",
}
PHASE = ("정상 게시", "게시 실패", "재실행 게시")


def read_jsonl(path):
    return [decode(line) for line in path.read_text(encoding="utf-8").splitlines()]


def convert(root):
    rounds = read_jsonl(root / "rounds.jsonl")
    records = read_jsonl(root / "scrapes.jsonl")
    require([row["phase"] for row in rounds] == list(PHASE), "게시 단계 누락")
    require([row["phase"] for row in records] == [p for p in PHASE for _ in range(3)], "단계별 표본 누락")
    events = [row["event"] for row in rounds]
    require([event["generation"] for event in events] == [1, 1, 2], "성공 세대 오류")
    require([event["failures"] for event in events] == [0, 1, 1], "실패 계수기 오류")
    require([event["failed"] for event in events] == [False, True, False], "게시 결과 오류")
    require(0 < events[0]["last"] == events[1]["last"] < events[2]["last"], "마지막 성공 시각 오류")

    oracle = vector_oracle()
    for i, event in enumerate(events):
        require(event["stable"] and len(event["queries"]) == 18, "불완전한 조회")
        require(all(q["state"] == "00000" for q in event["queries"]), "원본 조회 실패")
        expected = oracle["committed" if i == 2 else "clean"]
        require(event["vector"] == expected, "이전 또는 새 게시 결과 불일치")

    series = defaultdict(list)
    timestamps = []
    for i, record in enumerate(records):
        sample = record["sample"]
        epoch_ms = sample["atMs"]
        require((not timestamps or epoch_ms > timestamps[-1]) and epoch_ms <= sample["endMs"], "수집 시각 역전")
        timestamps.append(epoch_ms)
        emitted = {}
        for line in sample["metrics"].splitlines():
            if not line or line.startswith("#"):
                continue
            fields = line.split()
            if fields[0] not in FIELD:
                continue
            require(len(fields) == 2 and fields[0] not in emitted, "측정 시계열 중복 또는 예상 밖 샘플")
            require(re.fullmatch(r"\d+(?:\.\d+)?(?:[eE]\+?\d+)?", fields[1]), "유효하지 않은 지표 값")
            emitted[fields[0]] = fields[1]

        event = events[i // 3]
        for name, kind in FIELD.items():
            expected = event["vector"]["CAPTURE_SPLIT_MISMATCH"] if kind == "violations" else event[kind]
            raw = emitted.get(name)
            if raw is None:
                require(kind == "failures" and expected == 0, "측정 시계열 누락")
                continue
            require(Decimal(raw) == expected, "지표와 확인 결과 불일치")
            series[name].append(f"{name} {raw} {Decimal(epoch_ms) / 1000:.3f}")

    counts = {FIELD[name]: len(rows) for name, rows in series.items()}
    require(counts == {"generation": 9, "last": 9, "violations": 9, "failures": 6}, "유효 표본 수 오류")
    lines = []
    for name, rows in series.items():
        family = name.split("{", 1)[0].removesuffix("_total")
        metric_type = "counter" if name.endswith("_total") else "gauge"
        lines.extend([f"# TYPE {family} {metric_type}", *rows])
    (root / "validated.openmetrics").write_text("\n".join([*lines, "# EOF", ""]), encoding="utf-8")
    (root / "range.txt").write_text(f"{timestamps[0]} {timestamps[-1]}\n", encoding="ascii")
    return {"fromMs": timestamps[0], "toMs": timestamps[-1], "counts": counts}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(convert(args.root)))
    except (ValueError, KeyError, OSError) as error:
        parser.exit(1, str(error) + "\n")
