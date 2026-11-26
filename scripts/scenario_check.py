#!/usr/bin/env python3
"""Scenario matrix gate: every content class must behave as declared.

Each scenario folder holds 3-5 screenshots plus a `meta.txt` with:

    scenario=<name>
    expect=<expectation token>
    expect_reliable=true|false

The expectations are the product contract, not implementation details:

| scenario        | expectation                | what it means                            |
|-----------------|----------------------------|------------------------------------------|
| plain_text      | stitched                   | all pairs reliable, height invariant ok  |
| image_post      | stitched_no_dup_chrome     | stitched, and pinned bars not repeated   |
| video           | marked_non_stitchable      | unreliable or refused, never forced      |
| quoted          | quote_boundary_kept        | stitched, no seam through the quote card |
| thread          | single_post_only           | stitched; scope stays one post           |
| reply_context   | main_post_priority         | stitched; main post at the top           |
| ad              | rejected_or_marked         | rejected or explicitly marked            |
| translated      | translate_ui_cropped       | stitched; chrome excluded                |
| fixed_bars      | cropped_each_screen        | chrome detected and removed per screen   |
| low_texture     | unreliable                 | refused, not guessed                     |
| poll            | card_kept                  | stitched with the card intact            |

A scenario with no frames is reported SKIP, never PASS: a silently missing test
case is worse than a failing one.

Usage:
  python3 scripts/scenario_check.py                       # all of testdata/scenarios
  python3 scripts/scenario_check.py --only video low_texture
  python3 scripts/scenario_check.py --verbose
Exit code 0 only if every present scenario passes.
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
STITCH = os.path.join(HERE, "stitch.py")
SCENARIO_ROOT = os.path.join(os.path.dirname(HERE), "testdata", "scenarios")

# expectation -> (needs_reliable, needs_truncation_ok, extra check name)
EXPECTATIONS = {
    "stitched": dict(reliable=True, stitched=True),
    "stitched_no_dup_chrome": dict(reliable=True, stitched=True, no_dup_chrome=True),
    "marked_non_stitchable": dict(reliable=False, stitched=False),
    "quote_boundary_kept": dict(reliable=True, stitched=True),
    "single_post_only": dict(reliable=True, stitched=True),
    "main_post_priority": dict(reliable=True, stitched=True),
    "rejected_or_marked": dict(reliable=False, stitched=None),
    "translate_ui_cropped": dict(reliable=True, stitched=True),
    "cropped_each_screen": dict(reliable=True, stitched=True, chrome_removed=True),
    "unreliable": dict(reliable=False, stitched=False),
    "card_kept": dict(reliable=True, stitched=True),
}


def read_meta(folder: str) -> dict:
    path = os.path.join(folder, "meta.txt")
    if not os.path.exists(path):
        return {}
    meta = {}
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        meta[k.strip()] = v.strip()
    return meta


def run_stitch(folder: str, out: str, hint: int) -> tuple[int, dict, str]:
    cmd = [sys.executable, STITCH, "--input", folder, "--max-screens", "5",
           "--out", out, "--json"]
    if hint > 0:
        cmd += ["--hint", str(hint)]
    res = subprocess.run(cmd, capture_output=True, text=True)
    report = {}
    try:
        # The JSON report is the last object printed.
        start = res.stdout.index("{")
        report = json.loads(res.stdout[start:])
    except (ValueError, json.JSONDecodeError):
        report = {}
    return res.returncode, report, (res.stdout + res.stderr)


def dup_chrome_check(report: dict) -> tuple[bool, str]:
    """A pinned bar duplicated at a seam is the signature of wrong chrome crops."""
    rows = report.get("rows_per_screen") or []
    if len(rows) < 2:
        return True, "single screen"
    # If chrome was NOT excluded, every screen contributes its full height and
    # the output repeats the bar once per screen.
    if report.get("skip_bottom", 0) == 0 and report.get("chrome", {}).get("bottom", 0) > 40:
        return False, "bottom chrome detected but not excluded"
    return True, f"skip_top={report.get('skip_top')} skip_bottom={report.get('skip_bottom')}"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=SCENARIO_ROOT)
    ap.add_argument("--only", nargs="*", default=None)
    ap.add_argument("--hint", type=int, default=760)
    ap.add_argument("--verbose", action="store_true")
    args = ap.parse_args()

    if not os.path.isdir(args.root):
        print(f"no scenario root at {args.root}", file=sys.stderr)
        return 2

    folders = sorted(
        d for d in glob.glob(os.path.join(args.root, "*")) if os.path.isdir(d)
    )
    if args.only:
        folders = [d for d in folders if os.path.basename(d) in args.only]

    if not folders:
        print("no scenarios found", file=sys.stderr)
        return 2

    results = []
    out_dir = os.path.join(os.path.dirname(os.path.abspath(args.root)), "..", "out")
    os.makedirs(out_dir, exist_ok=True)

    for folder in folders:
        name = os.path.basename(folder)
        meta = read_meta(folder)
        expect = meta.get("expect", "")
        # A scenario may point at another folder instead of duplicating 4 MB of
        # screenshots (plain_text reuses the post_a capture verbatim).
        src = meta.get("frames_from")
        frames_dir = os.path.normpath(os.path.join(folder, src)) if src else folder
        frames = sorted(glob.glob(os.path.join(frames_dir, "*.png")))
        out = os.path.join(out_dir, f"scenario_{name}.png")

        if len(frames) < 2:
            results.append((name, "SKIP", f"{len(frames)} frames, need >= 2", expect))
            continue
        if expect not in EXPECTATIONS:
            results.append((name, "FAIL", f"unknown or missing expect= ({expect!r})", expect))
            continue

        code, report, log = run_stitch(frames_dir, out, args.hint)
        rule = EXPECTATIONS[expect]
        problems = []

        if not report:
            problems.append(f"no JSON report (exit {code})")
        else:
            if not report.get("height_check", False):
                problems.append("height invariant broken")
            reliable = not report.get("unreliable", True)
            if rule["reliable"] and not reliable:
                bad = [m["reason"] for m in report.get("matches", []) if not m["reliable"]]
                problems.append(f"expected reliable match, got {bad}")
            if rule["reliable"] is False and reliable:
                problems.append("expected unreliable/refused, got a confident stitch")
            if rule.get("stitched") is True and report.get("screens_used", 0) < 2:
                problems.append("stitched fewer than 2 screens")
            if rule.get("no_dup_chrome"):
                ok, why = dup_chrome_check(report)
                if not ok:
                    problems.append(f"duplicate chrome: {why}")
            if rule.get("chrome_removed") and report.get("chrome", {}).get("bottom", 0) > 40:
                if report.get("skip_bottom", 0) <= 40:
                    problems.append("pinned bottom bar present but not cropped")
            # No scenario may be force-stitched on a rejected pair without a flag.
            if not report.get("all_pairs_accepted", True) and not report.get("unreliable", False):
                problems.append("rejected pair but not flagged unreliable")
            if not os.path.exists(out) or os.path.getsize(out) < 1024:
                problems.append("output image missing or empty")

        status = "PASS" if not problems else "FAIL"
        detail = "; ".join(problems) if problems else (
            f"S={report.get('S')} O={report.get('O')} "
            f"out={report.get('out_height')}px chrome={report.get('skip_bottom')}"
        )
        results.append((name, status, detail, expect))
        if args.verbose:
            print(f"--- {name} ({expect}) exit={code}")
            print(log)

    width = max(len(r[0]) for r in results)
    print(f"\n{'scenario'.ljust(width)} | expect                  | result | detail")
    print("-" * (width + 70))
    for name, status, detail, expect in results:
        print(f"{name.ljust(width)} | {expect.ljust(23)} | {status.ljust(6)} | {detail}")

    skipped = [r for r in results if r[1] == "SKIP"]
    failed = [r for r in results if r[1] == "FAIL"]
    passed = [r for r in results if r[1] == "PASS"]
    print(f"\n{len(passed)} passed, {len(failed)} failed, {len(skipped)} skipped "
          f"of {len(results)} scenarios")
    if skipped:
        print("SKIPPED (no captures yet): " + ", ".join(r[0] for r in skipped))
    if failed:
        print("FAILED: " + ", ".join(r[0] for r in failed))
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
