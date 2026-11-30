"""Pure implementation presentation rules shared by terminal and browser hosts."""

UNNECESSARY_DESCRIPTION = "No longer necessary given the changes in previous steps."


def format_duration(milliseconds: int) -> str:
    seconds = max(0, milliseconds // 1000)
    if seconds < 60:
        return f"{seconds}s"
    minutes, seconds = divmod(seconds, 60)
    if minutes < 60:
        return f"{minutes}m {seconds:02d}s"
    hours, minutes = divmod(minutes, 60)
    return f"{hours}h {minutes:02d}m"


def performance_summary(part):
    if not part.get("complete") or part.get("duration_ms") is None:
        return ""
    summary = format_duration(part["duration_ms"])
    model = part.get("model_statistics", {})
    if model.get("output_tokens") is not None and model.get("duration_ms", 0) > 0:
        rate = f'{model["output_tokens"] * 1000 / model["duration_ms"]:.1f}'.removesuffix(".0")
        summary += f" | {rate} tok/s"
    return summary


def substep_progress(parts):
    return sum(bool(part.get("finalized") or part.get("unnecessary") or part["complete"]) for part in parts), len(parts)


def step_progress(built, running):
    done, total = substep_progress(built["substeps"])
    validation = built.get("validation", {})
    started = validation.get("started", False)
    if started or built["whole"]["complete"]:
        done = total
    validating = bool(started and running and not validation.get("complete", False) and not built["whole"]["complete"])
    return done, total, validating


def construction_state(plan, built):
    pending = built.get("pending_correction", "")
    request = pending or built.get("correction_request", "")
    if pending:
        empty = {"complete": False, "explanation": "", "activity": []}
        built = dict(built, whole=empty, substeps=[dict(empty) for _ in plan["substeps"]],
                     validation=dict(empty), preparing=True)
    return built, request


def skipped(part):
    return part.get("unnecessary", False) or (part["complete"] and not part["diffs"])


def conclusion_available(state):
    return bool(state and state["steps"] and all(step["whole"]["complete"] for step in state["steps"]))


def finished_review(state):
    return bool(state and state["status"] == "completed" and state["steps"]
                and all(step["whole"]["reviewed"] for step in state["steps"]))


def archived_version(index, count, closed=False):
    return closed or index < count - 1


def version_available(index, count, live_state, *, preparing=False, validating=False):
    return 0 <= index < count and not preparing and not validating and (live_state or {}).get("status") != "revising"


def version_selection(previous, target, selection):
    selected = selection[0] if selection else 0
    identity = previous["steps"][selected].get("identity") if previous and selection else None
    selected = next((i for i, step in enumerate(target["steps"]) if identity and step.get("identity") == identity),
                    min(selected, len(target["steps"]) - 1))
    return (selected, -1) if target["steps"] else None


def can_validate_step(state, step, archive=False):
    if not state or not 0 <= step < len(state["steps"]):
        return False
    first = next((s for s, built in enumerate(state["steps"]) if not built["whole"]["reviewed"]), None)
    return not archive and not state.get("proposed_rework") and state["status"] != "revising" and step == first and state["steps"][step]["whole"]["complete"]


def selected_item(state, selection):
    if not state or selection is None:
        return None
    step, substep = selection
    if substep < -1 or not 0 <= step < len(state["steps"]):
        return None
    built = state["steps"][step]
    return built["substeps"][substep] if 0 <= substep < len(built["substeps"]) else built["whole"]


def review_available(state, selection, *, archive=False, plan_visible=False, conclusion_visible=False):
    if archive or not state or selection is None or plan_visible or conclusion_visible:
        return False
    step, _ = selection
    return step == state["review_step"] and step < len(state["steps"]) and state["steps"][step]["whole"]["complete"]


def inspection_rows(state, expanded, archive=False):
    """Return (step, substep, disabled) without choosing widgets or text styles."""
    rows = []
    for step, built in enumerate(state["steps"]):
        rows.append((step, -1, False))
        if step not in expanded or not built["whole"]["complete"]:
            continue
        parts = built["substeps"] + ([] if built["whole"]["reviewed"] else [built["whole"]])
        for substep, part in enumerate(parts):
            human = substep == len(built["substeps"])
            if human and not can_validate_step(state, step, archive):
                continue
            if not human and part["complete"] and not part["diffs"] and not part.get("unnecessary"):
                continue
            disabled = not part["complete"] or (not human and skipped(part))
            rows.append((step, substep, disabled))
    return rows


def construction_action(state, step, archive=False):
    if archive or not state or step != state["work_step"] or not 0 <= step < len(state["steps"]):
        return None
    if state["steps"][step]["whole"]["complete"]:
        return None
    return "cancel" if state["status"] == "running" else "continue" if state["status"] in ("interrupted", "failed") else None


def diff_position_key(version, built, step, substep):
    return version, built.get("identity", step), built.get("display_revision", 0), substep


def resolve_diff_position(zones, position=None, explicit=None):
    index = explicit if explicit is not None else next(
        (i for i, zone in enumerate(zones, 1) if position and position[:2] == (zone.path, zone.hunk)),
        position[2] if position else 1)
    return max(1, min(index, len(zones))) if zones else 0
