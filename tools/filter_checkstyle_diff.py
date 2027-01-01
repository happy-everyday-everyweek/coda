#!/usr/bin/env python3
"""Keep only Checkstyle findings on lines added by a unified diff.

The PR lint workflow normally lets reviewdog ask GitHub for the pull-request
patch.  GitHub refuses to generate very large patches, however, so this module
provides a local, deterministic alternative: parse the checkout's own diff and
filter the Checkstyle XML before sending it to reviewdog's annotations reporter.
"""

from __future__ import annotations

import argparse
import ast
import copy
import posixpath
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Dict, Iterable, Optional, Set, Tuple, Union


_HUNK_RE = re.compile(
    r"^@@ -(?P<old_start>\d+)(?:,(?P<old_count>\d+))? "
    r"\+(?P<new_start>\d+)(?:,(?P<new_count>\d+))? @@"
)


PathLines = Dict[str, Set[int]]
XmlInput = Union[str, bytes]


def _decode_diff_path(value: str) -> str:
    """Decode the path portion of a git ``---``/``+++`` header."""
    value = value.rstrip("\r\n")
    # Git quotes paths containing whitespace/control characters when
    # core.quotePath is enabled.  literal_eval handles git's C-style escapes
    # (including octal escapes) without treating an unquoted path as Python.
    if len(value) >= 2 and value[0] == '"' and value[-1] == '"':
        try:
            decoded = ast.literal_eval(value)
            if isinstance(decoded, str):
                return decoded
        except (SyntaxError, ValueError):
            pass
    # Unified diff headers produced by git have no timestamps.  A tab can be
    # present when another diff producer adds one, and is not part of the path.
    return value.split("\t", 1)[0]


def _normalise_path(value: str) -> str:
    """Normalise a Checkstyle or unified-diff path for comparison."""
    value = value.strip().replace("\\", "/")
    if value.startswith("file://"):
        value = value[7:]
    if value == "/dev/null":
        return value
    # Diff headers identify paths with a/ and b/ prefixes.  Strip only one
    # prefix so a real directory named ``a`` remains representable.
    if value.startswith("a/") or value.startswith("b/"):
        value = value[2:]
    value = posixpath.normpath(value)
    if value == ".":
        return ""
    return value


def _is_absolute(path: str) -> bool:
    return path.startswith("/") or bool(re.match(r"^[A-Za-z]:/", path))


def _path_matches(report_name: str, diff_name: str) -> bool:
    """Match relative and absolute report paths without basename collisions."""
    report = _normalise_path(report_name)
    diff = _normalise_path(diff_name)
    if not report or not diff or diff == "/dev/null":
        return False
    if report == diff:
        return True

    # Checkstyle commonly emits an absolute source path while git emits a
    # repository-relative path.  A component boundary prevents ``src/Foo.kt``
    # from accidentally matching ``other-src/Foo.kt``.
    if _is_absolute(report) and not _is_absolute(diff):
        return report.endswith("/" + diff)
    if _is_absolute(diff) and not _is_absolute(report):
        return diff.endswith("/" + report)
    return False


def parse_unified_diff(diff: str) -> PathLines:
    """Return ``path -> added new-line numbers`` from a unified diff.

    Only additions are selected.  In a normal unified diff a modification is a
    deletion followed by an addition, so this is precisely the set of current
    file lines to which a lint finding can be attached.  Deleted files and pure
    renames naturally have no selected lines.
    """
    added: PathLines = {}
    current_path: Optional[str] = None
    in_hunk = False
    new_line: Optional[int] = None
    old_remaining = 0
    new_remaining = 0

    for raw_line in diff.splitlines():
        line = raw_line.rstrip("\r")
        if line.startswith("diff --git "):
            # A new file header follows.  Reset hunk state so an added source
            # line beginning with ``+++ `` cannot be mistaken for that header.
            current_path = None
            in_hunk = False
            new_line = None
            continue
        if line.startswith("+++ ") and not in_hunk:
            path = _decode_diff_path(line[4:])
            current_path = None if path == "/dev/null" else path
            new_line = None
            continue
        hunk = _HUNK_RE.match(line)
        if hunk:
            in_hunk = True
            new_line = int(hunk.group("new_start"))
            old_remaining = int(hunk.group("old_count") or "1")
            new_remaining = int(hunk.group("new_count") or "1")
            if current_path is not None:
                added.setdefault(_normalise_path(current_path), set())
            if old_remaining == 0 and new_remaining == 0:
                in_hunk = False
            continue
        if not in_hunk or new_line is None:
            continue
        if line.startswith("\\"):
            # ``\ No newline at end of file`` carries no source line number.
            continue
        if line.startswith("+"):
            if current_path is not None:
                added.setdefault(_normalise_path(current_path), set()).add(new_line)
            new_line += 1
            new_remaining -= 1
        elif line.startswith("-"):
            # A deleted old line does not advance the new-file line number.
            old_remaining -= 1
        elif line.startswith(" "):
            new_line += 1
            old_remaining -= 1
            new_remaining -= 1
        else:
            # Be conservative around malformed/non-unified input.  Do not
            # infer line numbers from metadata or binary-diff markers.
            in_hunk = False
            continue
        if old_remaining <= 0 and new_remaining <= 0:
            in_hunk = False

    return {path: lines for path, lines in added.items() if path and lines}


def _empty_report() -> ET.Element:
    return ET.Element("checkstyle", {"version": "8.0"})


def _local_name(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def _parse_report(xml: XmlInput) -> Optional[ET.Element]:
    try:
        root = ET.fromstring(xml)
    except (ET.ParseError, UnicodeDecodeError, ValueError, TypeError):
        return None
    if _local_name(root.tag) != "checkstyle":
        return None
    return root


def filter_checkstyle_report(xml: XmlInput, diff: str) -> Tuple[str, bool]:
    """Filter Checkstyle XML and return ``(xml_text, malformed_input)``.

    Malformed reports are converted to a valid empty Checkstyle report rather
    than being passed through or crashing the publishing step.  This avoids
    historical-warning spam while keeping reviewdog's input format intact.
    """
    added = parse_unified_diff(diff)
    root = _parse_report(xml)
    malformed = root is None
    if malformed:
        root = _empty_report()
    else:
        filtered = ET.Element(root.tag, dict(root.attrib))
        for file_node in root:
            if _local_name(file_node.tag) != "file":
                continue
            name = file_node.attrib.get("name", "")
            matching_lines: Set[int] = set()
            for error in file_node:
                if _local_name(error.tag) != "error":
                    continue
                try:
                    line = int(error.attrib.get("line", ""))
                except (TypeError, ValueError):
                    continue
                if any(
                    _path_matches(name, diff_name) and line in lines
                    for diff_name, lines in added.items()
                ):
                    matching_lines.add(line)
            if not matching_lines:
                continue
            out_file = ET.Element(file_node.tag, dict(file_node.attrib))
            for error in file_node:
                if _local_name(error.tag) != "error":
                    continue
                try:
                    line = int(error.attrib.get("line", ""))
                except (TypeError, ValueError):
                    continue
                if line in matching_lines and any(
                    _path_matches(name, diff_name) and line in lines
                    for diff_name, lines in added.items()
                ):
                    out_file.append(copy.deepcopy(error))
            if len(out_file):
                filtered.append(out_file)
        root = filtered

    rendered = ET.tostring(root, encoding="utf-8", xml_declaration=True).decode("utf-8")
    return rendered, malformed


def _read(path: str) -> bytes:
    return sys.stdin.buffer.read() if path == "-" else Path(path).read_bytes()


def main(argv: Optional[Iterable[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--diff", required=True, help="local unified diff, or - for stdin")
    parser.add_argument("--input", required=True, help="Checkstyle XML report, or - for stdin")
    parser.add_argument("--output", required=True, help="filtered Checkstyle XML output")
    args = parser.parse_args(argv)

    if args.diff == "-" and args.input == "-":
        parser.error("--diff and --input cannot both be -")
    try:
        diff = _read(args.diff).decode("utf-8", errors="replace")
        report = _read(args.input)
    except OSError as exc:
        print("filter_checkstyle_diff: unable to read input: %s" % exc, file=sys.stderr)
        return 2

    rendered, malformed = filter_checkstyle_report(report, diff)
    if malformed:
        print(
            "filter_checkstyle_diff: malformed Checkstyle XML; using an empty report",
            file=sys.stderr,
        )
    try:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(rendered, encoding="utf-8")
    except OSError as exc:
        print("filter_checkstyle_diff: unable to write output: %s" % exc, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
