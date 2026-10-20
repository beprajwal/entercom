#!/usr/bin/env python3
"""Summarize operator-labeled Android wake probes; absent evidence never becomes a pass."""
import argparse
import csv
import json
import math

FIELDS = "time_ms condition event expected actual latency_ms said_to_chirp_ms battery_percent timing_quality".split()

def validate(rows):
    previous = -math.inf
    for row in rows:
        if set(FIELDS) - row.keys():
            raise ValueError("Missing CSV columns: " + ", ".join(sorted(set(FIELDS) - row.keys())))
        current = float(row["time_ms"])
        if not math.isfinite(current) or current < previous:
            raise ValueError("time_ms must be finite and monotonic")
        previous = current
        for key in ("latency_ms", "said_to_chirp_ms", "battery_percent"):
            if row[key]:
                value = float(row[key])
                if not math.isfinite(value) or value < 0 or (key == "battery_percent" and value > 100):
                    raise ValueError("Invalid " + key)

def metric(value=None, numerator=0, denominator=0, status="NOT MEASURED"):
    return dict(value=value, numerator=numerator, denominator=denominator, status=status)

def lower_status(value, good, marginal, inclusive=True):
    if value <= good if inclusive else value < good:
        return "PASS"
    return "MARGINAL" if value <= marginal else "FAIL"

def summarize(rows):
    validate(rows)
    result = {}
    exposure_ms = 0
    started = None
    false_count = 0
    for row in rows:
        if row["condition"].upper() != "CONVERSATION":
            continue
        if row["event"] == "start":
            started = float(row["time_ms"])
        elif row["event"] == "stop" and started is not None:
            exposure_ms += float(row["time_ms"]) - started
            started = None
        elif row["event"] == "false":
            false_count += 1
    hours = exposure_ms / 3600000
    result["false_wakes_per_hour"] = metric()
    if hours > 0:
        value = false_count / hours
        result["false_wakes_per_hour"] = metric(value, false_count, hours, lower_status(value, 1, 3, False))
    for condition in ("REST", "WALK", "CYCLE", "WIND"):
        trials = [r for r in rows if r["condition"].upper() == condition and r["event"] in ("wake", "missed")]
        misses = sum(r["event"] == "missed" for r in trials)
        result["miss_percent_" + condition] = metric()
        if trials:
            value = misses * 100 / len(trials)
            result["miss_percent_" + condition] = metric(value, misses, len(trials), lower_status(value, 15, 30, False))
    keys = [r for r in rows if r["event"] == "command" and r["expected"]]
    result["key_accuracy_percent"] = metric()
    if keys:
        correct = sum(r["expected"].strip().casefold() == r["actual"].strip().casefold() for r in keys)
        value = correct * 100 / len(keys)
        result["key_accuracy_percent"] = metric(value, correct, len(keys), "PASS" if value >= 90 else "MARGINAL" if value >= 75 else "FAIL")
    measured = sorted(float(r["said_to_chirp_ms"]) for r in rows
        if r["event"] == "wake" and r["said_to_chirp_ms"] and r["timing_quality"].casefold() == "measured")
    result["said_to_chirp_p95_ms"] = metric()
    if measured:
        p95 = measured[max(0, math.ceil(len(measured) * .95) - 1)]
        result["said_to_chirp_p95_ms"] = metric(p95, len(measured), len(measured), lower_status(p95, 700, 1200))
    battery = [r for r in rows if r["event"] == "battery" and r["battery_percent"]]
    result["battery_percent_per_hour"] = metric()
    if len(battery) >= 2:
        duration = (float(battery[-1]["time_ms"]) - float(battery[0]["time_ms"])) / 3600000
        percentages = [float(r["battery_percent"]) for r in battery]
        invalid = any(b > a for a, b in zip(percentages, percentages[1:])) or any(r["actual"].casefold() == "charging" for r in battery)
        if invalid:
            result["battery_percent_per_hour"] = metric(status="INVALID")
        elif duration > 0:
            drain = percentages[0] - percentages[-1]
            value = drain / duration
            result["battery_percent_per_hour"] = metric(value, drain, duration, lower_status(value, 6, 12))
    return result

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv")
    args = parser.parse_args()
    with open(args.csv, newline="", encoding="utf-8") as stream:
        rows = list(csv.DictReader(stream))
    print(json.dumps(summarize(rows), indent=2, sort_keys=True))

if __name__ == "__main__":
    main()
