#!/usr/bin/env python3
"""Keeps labels.tsv in step with the latest corpus run.

    scripts/corpus/label-template.py

- Every finding in results/raw/*.json gets a row; new ones have an empty label for a human
  to mark TP, FP or unsure.
- A label follows its finding when kotachi changes a fingerprint (the key format changed)
  but the rule, repository and location are the same.
- Rows for findings the latest run no longer produces (a fixed false positive, a removed
  repository) move to labels-retired.tsv, so precision.py measures the current kotachi only
  and the history is kept.

Columns: fingerprint, rule, repo, location, label (TP|FP|unsure), note.
"""
import csv
import json
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
LABELS = HERE / "labels.tsv"
RETIRED = HERE / "labels-retired.tsv"
FIELDS = ["fingerprint", "rule", "repo", "location", "label", "note"]


def read(path):
    if not path.exists():
        return []
    with open(path, newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def write(path, rows):
    rows.sort(key=lambda r: (r["rule"], r["repo"], r["location"], r["fingerprint"]))
    with open(path, "w", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=FIELDS, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def current_findings():
    found = {}
    for path in sorted((HERE / "results" / "raw").glob("*.json")):
        if path.name.endswith(".meta.json") or not path.read_text().strip():
            continue
        repo = path.stem
        for finding in json.loads(path.read_text())["findings"]:
            loc = finding["location"]
            found[(repo, finding["fingerprint"])] = {
                "fingerprint": finding["fingerprint"],
                "rule": finding["rule"],
                "repo": repo,
                "location": f"{loc['file']}:{loc['line']}:{loc['column']}",
                "label": "",
                "note": finding["message"],
            }
    return found


def main():
    rows = read(LABELS)
    retired = {(r["repo"], r["fingerprint"]): r for r in read(RETIRED)}
    found = current_findings()
    by_fingerprint = {(r["repo"], r["fingerprint"]): r for r in rows}
    # Labeled rows whose finding the latest run no longer produces under that fingerprint.
    stale = defaultdict(list)
    for row in rows:
        if row["label"] and (row["repo"], row["fingerprint"]) not in found:
            stale[(row["repo"], row["rule"], row["location"])].append(row)
    kept, added, moved = [], 0, 0
    for key, finding in sorted(found.items()):
        row = by_fingerprint.get(key)
        if row is None or not row["label"]:
            candidates = stale.get((finding["repo"], finding["rule"], finding["location"]))
            if candidates:
                old = candidates.pop(0)
                row = dict(old, fingerprint=finding["fingerprint"])
                moved += 1
            elif row is None:
                row = finding
                added += 1
        kept.append(row)
    for remaining in stale.values():
        for row in remaining:
            retired[(row["repo"], row["fingerprint"])] = row
    retired_rows = list(retired.values())
    write(LABELS, kept)
    write(RETIRED, retired_rows)
    print(f"{added} new findings to label, {moved} labels carried to new fingerprints, {len(retired_rows)} retired rows in {RETIRED.name}")


if __name__ == "__main__":
    main()
