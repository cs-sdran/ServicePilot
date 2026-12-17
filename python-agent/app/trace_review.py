import argparse
import json
import re
import sys
from collections import defaultdict
from decimal import Decimal, InvalidOperation
from pathlib import Path


def read_trace(trace_id: str, paths: list[Path]) -> list[dict]:
    if not re.fullmatch(r"[0-9a-f]{32}", trace_id) or trace_id == "0" * 32:
        raise ValueError("Invalid Trace ID")
    found = {}
    for path in paths:
        with path.open(encoding="utf-8") as file:
            for line in file:
                if trace_id not in line:
                    continue
                row = json.loads(line)
                if row.get("traceId") == trace_id:
                    found[row["spanId"]] = row
    return sorted(found.values(), key=lambda row: (row["startUnixNanos"], row["spanId"]))


def summarize(spans: list[dict], pricing: dict[str, tuple[Decimal, Decimal]]) -> dict:
    by_model = defaultdict(lambda: {"calls": 0, "callsWithUsage": 0, "inputTokens": 0, "outputTokens": 0})
    for span in spans:
        if span["name"] != "llm.classify":
            continue
        attributes = span["attributes"]
        name = attributes.get("gen_ai.request.model", "unknown")
        row = by_model[name]
        row["calls"] += 1
        input_tokens = attributes.get("gen_ai.usage.input_tokens")
        output_tokens = attributes.get("gen_ai.usage.output_tokens")
        if type(input_tokens) is int and type(output_tokens) is int and min(input_tokens, output_tokens) >= 0:
            row["callsWithUsage"] += 1
            row["inputTokens"] += input_tokens
            row["outputTokens"] += output_tokens
    for model, usage in by_model.items():
        usage["estimatedUsd"] = None
        if model in pricing and usage["callsWithUsage"] == usage["calls"]:
            input_rate, output_rate = pricing[model]
            estimate = (usage["inputTokens"] * input_rate + usage["outputTokens"] * output_rate) / Decimal(1_000_000)
            usage["estimatedUsd"] = str(estimate)
    ids = {span["spanId"] for span in spans}
    return {
        "traceId": spans[0]["traceId"] if spans else None,
        "services": sorted({span["service"] for span in spans}),
        "parentLinksFound": sum(span["parentSpanId"] in ids for span in spans),
        "models": dict(by_model),
        "spans": spans,
    }


def parse_rates(rates: list[list[str]]) -> dict[str, tuple[Decimal, Decimal]]:
    result = {}
    for model, input_price, output_price in rates:
        pair = Decimal(input_price), Decimal(output_price)
        if model in result or any(not rate.is_finite() or rate < 0 for rate in pair):
            raise ValueError("Prices must be finite, nonnegative and unique per model")
        result[model] = pair
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Combine ServicePilot JSONL spans by Trace ID.")
    parser.add_argument("trace_id")
    parser.add_argument("paths", type=Path, nargs="+")
    parser.add_argument("--rate", action="append", nargs=3, metavar=("MODEL", "INPUT_USD_PER_M", "OUTPUT_USD_PER_M"), default=[])
    args = parser.parse_args()
    try:
        spans = read_trace(args.trace_id, args.paths)
        report = summarize(spans, parse_rates(args.rate))
    except (OSError, ValueError, KeyError, InvalidOperation):
        print("TRACE_REVIEW_INVALID_INPUT", file=sys.stderr)
        return 2
    if not spans:
        print("TRACE_NOT_FOUND", file=sys.stderr)
        return 1
    print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
