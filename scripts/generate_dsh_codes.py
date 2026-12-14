#!/usr/bin/env python3
"""Generate the bundled DSH diagnostic-code catalog from the upstream docs.

Reads complete messages from ``Docs/diagnostics/codes.json`` (2.3+) of an
upstream DreamShader checkout and writes
``src/main/resources/messages/dreamshader-dsh-codes.json``.

The output is deterministic (rows sorted by code) so re-running the script
against the same upstream revision produces a stable diff. Hand-curated
Chinese summaries live in ``scripts/dsh-codes-zh.json`` and are merged in by
this script; entries missing from that file simply get no ``summary_zh``.

Usage (from the repository root, upstream checkout required):

    python scripts/generate_dsh_codes.py --upstream /tmp/dreamshader-ref
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

SCHEMA = "DreamShader.DshCodes"
SCHEMA_VERSION = 1

REPO_ROOT = Path(__file__).resolve().parent.parent
OUTPUT = REPO_ROOT / "src/main/resources/messages/dreamshader-dsh-codes.json"
ZH_OVERRIDES = REPO_ROOT / "scripts/dsh-codes-zh.json"


def parse_catalog(path: Path) -> list[dict]:
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if data.get("schema") != 1 or data.get("plugin") != "DreamShader":
        raise SystemExit("unsupported diagnostic catalog")
    codes: list[dict] = []
    seen: set[str] = set()
    for entry in data["codes"]:
        code = entry["code"]
        if not re.fullmatch(r"DSH\d{4}", code) or code in seen:
            raise SystemExit(f"invalid or duplicate code: {code}")
        seen.add(code)
        if entry["severity"] not in {"error", "warning", "info"} or not entry["title"].strip():
            raise SystemExit(f"invalid diagnostic: {code}")
        codes.append({
            "code": code,
            "severity": entry["severity"],
            "message": entry["title"].strip(),
            "docAnchor": f"{code[:4]}xxx.md#{code.lower()}",
        })
    return sorted(codes, key=lambda entry: entry["code"])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--upstream",
        default="/tmp/dreamshader-ref",
        help="path to the upstream DreamShader checkout (default: /tmp/dreamshader-ref)",
    )
    parser.add_argument(
        "--source",
        default="",
        help="provenance string stored in the output, e.g. 'DreamShader 2.3.0 @9456c0d'; "
        "omitted from the JSON when empty",
    )
    args = parser.parse_args()

    catalog = Path(args.upstream) / "Docs" / "diagnostics" / "codes.json"
    if not catalog.is_file():
        print(f"upstream diagnostic catalog not found: {catalog}", file=sys.stderr)
        return 1
    codes = parse_catalog(catalog)
    if not codes:
        print("no code rows parsed -- table format changed?", file=sys.stderr)
        return 1

    summary_zh: dict[str, str] = {}
    if ZH_OVERRIDES.is_file():
        summary_zh = json.loads(ZH_OVERRIDES.read_text(encoding="utf-8"))

    for entry in codes:
        zh = summary_zh.get(entry["code"])
        if zh:
            entry["summary_zh"] = zh

    payload = {
        "schema": SCHEMA,
        "version": SCHEMA_VERSION,
        "codes": codes,
    }
    if args.source:
        payload["source"] = args.source
    OUTPUT.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=False) + "\n",
        encoding="utf-8",
    )
    print(f"wrote {len(codes)} codes to {OUTPUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
