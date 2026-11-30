"""Data-level Changes rules; directory IO and renderer geometry stay with hosts."""

from pathlib import PurePosixPath
from .presentation_diff import change_zones
from .presentation_state import skipped

VISIBLE_NEIGHBORS = 5


def display_path(path, root=""):
    if root and PurePosixPath(path).is_absolute():
        try:
            return str(PurePosixPath(path).relative_to(root))
        except ValueError:
            pass
    return path


def changed_directories(paths):
    return ({str(PurePosixPath(path).parent) for path in paths},
            {str(parent) for path in paths for parent in PurePosixPath(path).parents})


def bounded_children(children, required, limit=VISIBLE_NEIGHBORS):
    remaining = max(0, limit - len(required))
    visible = []
    for child in children:
        if child in required:
            visible.append(child)
        elif remaining:
            visible.append(child)
            remaining -= 1
    return visible


def change_scope(built, substep, zones, selected, path_label, project_zones=change_zones):
    parts = built.get("substeps", [])
    if 0 <= substep < len(parts):
        return parts[substep]["diffs"], zones, selected, {i: (substep, i) for i in range(1, len(zones) + 1)}
    targets, zones = {}, []
    changes = built.get("whole", {}).get("diffs", [])
    paths = {path_label(diff["path"]) for diff in changes}
    if built.get("whole", {}).get("complete"):
        for index, part in enumerate(parts):
            if not part["complete"] or skipped(part):
                continue
            for diff_index, zone in enumerate(project_zones(part["diffs"]), 1):
                if path_label(zone.path) in paths:
                    zones.append(zone)
                    targets[len(zones)] = (index, diff_index)
    return changes, zones, 0, targets
