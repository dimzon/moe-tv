#!/usr/bin/env python3
"""Decode a mailed МОЁ ТВ report compressed by MailReportCodec.

Usage:
    python tools/decode-report.py report.txt [decoded.txt]

A report whose diagnostics block (or whole body when there is no diagnostics block) was compressed
by `MailReportCodec` carries a header such as:

    --- live diagnostics (zlib9+base64url, newest 111 of 111 lines) ---
    <URL-safe base64, wrapped at 76 columns>

or `--- report (zlib9+base64url, N chars) ---`. The payload is zlib level 9, URL-safe base64, and
may contain line breaks/spaces inserted by a mail client; decode strips all whitespace first.
Reports under the transport cap are plain text and pass through unchanged.
"""
from __future__ import annotations

import base64
import re
import sys
import zlib
from pathlib import Path

DIAGNOSTICS_HEADER = re.compile(
    r"^--- live diagnostics \(zlib9\+base64url, newest (\d+) of (\d+) lines\) ---\n",
    re.MULTILINE,
)
WHOLE_HEADER = re.compile(
    r"^--- report \(zlib9\+base64url, (\d+) chars\) ---\n",
    re.MULTILINE,
)


def decode_payload(payload: str) -> str:
    compact = re.sub(r"\s+", "", payload)
    compact += "=" * (-len(compact) % 4)
    return zlib.decompress(base64.urlsafe_b64decode(compact.encode("ascii"))).decode("utf-8")


def decode_report(text: str) -> str:
    whole = WHOLE_HEADER.search(text)
    if whole:
        return decode_payload(text[whole.end():])

    diagnostics = list(DIAGNOSTICS_HEADER.finditer(text))
    if not diagnostics:
        return text
    match = diagnostics[-1]
    keep, total = match.group(1), match.group(2)
    head = text[:match.start()]
    decoded = decode_payload(text[match.end():])
    header = f"--- live diagnostics (decoded newest {keep} of {total} lines) ---\n"
    return head + header + decoded + "\n"


def main(argv: list[str]) -> int:
    if len(argv) not in (2, 3):
        print(__doc__.strip(), file=sys.stderr)
        return 2
    source = Path(argv[1])
    decoded = decode_report(source.read_text(encoding="utf-8"))
    if len(argv) == 3:
        Path(argv[2]).write_text(decoded, encoding="utf-8", newline="\n")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stdout.write(decoded)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
