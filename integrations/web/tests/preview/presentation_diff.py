"""Immutable diff projections mirrored from the TUI. Inputs are saved snapshots, never checkout paths."""

import re
from dataclasses import dataclass

HEADER = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


def patch_rows(patch):
    rows = []
    for line in patch:
        kind = "added" if line.startswith("+") and not line.startswith("+++") else "removed" if line.startswith("-") and not line.startswith("---") else "context"
        rows.append((None, line[1:] if kind != "context" else line, kind))
    return rows


def change_signs(diff):
    patch = diff["patch"]
    added = any(line.startswith("+") and not line.startswith("+++") for line in patch.splitlines()) or "new file mode" in patch
    removed = any(line.startswith("-") and not line.startswith("---") for line in patch.splitlines()) or "deleted file mode" in patch
    if patch and not added and not removed:
        added = removed = True
    return added, removed


@dataclass
class ChangeZone:
    path: str
    rows: list
    center: int
    label: str
    hunk: int = 0
    order: int | None = None
    end: int | None = None
    explanation: str = ""


def change_zones(diffs):
    result = []
    for diff in diffs:
        orders = diff.get("hunk_order", [])
        explanations = diff.get("hunk_explanations", [])
        patch = diff["patch"].splitlines()
        headers = [(i, HEADER.match(line)) for i, line in enumerate(patch) if HEADER.match(line)]
        if not headers or "after" not in diff:
            result.append(ChangeZone(diff["path"], patch_rows(patch), 0, diff["path"], order=min(orders) if orders else None,
                                     end=len(patch), explanation="\n".join(explanations)))
            continue
        source = diff["after"].splitlines()
        # Older snapshots may contain a patch without the complete historical file.
        if any(int(match[3]) - (1 if match[4] != "0" else 0) + (int(match[4]) if match[4] is not None else 1) > len(source)
               for _, match in headers):
            result.append(ChangeZone(diff["path"], patch_rows(patch), 0, diff["path"], order=min(orders) if orders else None,
                                     end=len(patch), explanation="\n".join(explanations)))
            continue
        rows, cursor, centers, ends = [], 0, [], []
        for position, (offset, match) in enumerate(headers):
            start = int(match[3])
            count = int(match[4]) if match[4] is not None else 1
            start = start - 1 if count else start
            while cursor < start:
                rows.append((cursor + 1, source[cursor], "context")); cursor += 1
            centers.append(len(rows))
            end = headers[position + 1][0] if position + 1 < len(headers) else len(patch)
            for line in patch[offset + 1:end]:
                if line.startswith("-"):
                    rows.append((None, line[1:], "removed"))
                elif line.startswith(("+", " ")):
                    rows.append((cursor + 1, line[1:], "added" if line.startswith("+") else "context"))
                    cursor += 1
            ends.append(len(rows))
        while cursor < len(source):
            rows.append((cursor + 1, source[cursor], "context")); cursor += 1
        for position, center in enumerate(centers):
            match = headers[position][1]
            result.append(ChangeZone(diff["path"], rows, center, f'{diff["path"]}:{match[3]}', position,
                                      orders[position] if position < len(orders) else None, ends[position],
                                      explanations[position] if position < len(explanations) else ""))
    return sorted(result, key=lambda zone: (zone.order is None, zone.order or 0))
