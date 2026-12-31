"""Compare completed synthetic runs without reading prompts or contacting a provider."""

import json
import re
import statistics
import sys
from collections import defaultdict


LABELS = ("fixture", "case", "hardware", "permissions", "model", "state", "agent")
METRICS = ("elapsed_ms", "calls", "redundant", "interventions", "tokens", "locations")
FIELDS = set(LABELS + METRICS + ("outcome",))


def aggregate(lines):
    groups = defaultdict(list)
    for number, line in enumerate(lines, 1):
        row = json.loads(line)
        if not isinstance(row, dict) or row.keys() != FIELDS:
            raise ValueError(f"Unexpected fields on line {number}")
        if any(not isinstance(row[k], str) or not re.fullmatch(r"[A-Za-z0-9_.-]{1,60}", row[k]) for k in LABELS):
            raise ValueError(f"Invalid experiment label on line {number}")
        if row["outcome"] not in ("pass", "fail", "incomplete", "unsupported"):
            raise ValueError(f"Invalid outcome on line {number}")
        for metric in METRICS:
            value = row[metric]
            if value is not None and (type(value) is not int or value < 0):
                raise ValueError(f"Invalid {metric} on line {number}")
        if row["outcome"] == "pass" and not row["elapsed_ms"]:
            raise ValueError(f"Missing elapsed time on line {number}")
        if row["redundant"] is not None and (row["calls"] is None or row["redundant"] > row["calls"]):
            raise ValueError(f"Inconsistent call counts on line {number}")
        groups[tuple(row[k] for k in LABELS)].append(row)

    for cohort in sorted(groups):
        rows = groups[cohort]
        passed = [row for row in rows if row["outcome"] == "pass"]
        result = dict(zip(LABELS, cohort))
        for outcome in ("pass", "fail", "incomplete", "unsupported"):
            result[outcome] = sum(r["outcome"] == outcome for r in rows)
        for metric in METRICS:
            values = [row[metric] for row in passed if row[metric] is not None]
            result[metric + "_reported"] = len(values)
            result[metric + "_median"] = statistics.median(values) if values else None
        yield result


if __name__ == "__main__":
    for group in aggregate(sys.stdin):
        print(json.dumps(group))
