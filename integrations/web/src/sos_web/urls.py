"""Bounded preview fragments and atomic fixture lookup shared by both hosts."""

import re
from dataclasses import dataclass
from urllib.parse import parse_qsl

from sos_tui.presentation_diff import change_zones
from sos_tui.presentation_state import conclusion_available, review_available
from .fixtures import SessionFixture


def parse_view(fragment):
    if not isinstance(fragment, str) or len(fragment) > 2048:
        raise ValueError("Invalid preview URL.")
    pairs = parse_qsl(fragment.removeprefix("#"), keep_blank_values=True, max_num_fields=12)
    fields = dict(pairs)
    if len(fields) != len(pairs) or fields.keys() - {"session", "tab", "version", "step", "substep", "diff", "panel", "review"}:
        raise ValueError("Unknown or repeated preview URL fields.")
    if fields.get("tab", "discussion") not in ("discussion", "implement"):
        raise ValueError("Unknown preview tab.")
    if fields.get("panel", "step") not in ("step", "plan", "conclusion") or fields.get("review", "0") not in ("0", "1"):
        raise ValueError("Unknown preview panel.")
    for key in ("version", "step", "substep", "diff"):
        if key in fields:
            if not re.fullmatch(r"[1-9][0-9]{0,3}", fields[key]):
                raise ValueError("Invalid preview position.")
            fields[key] = int(fields[key])
    return fields


@dataclass(frozen=True)
class ResolvedView:
    fixture: SessionFixture
    new_number: int | None
    tab: str
    state: dict | None
    version: int
    step: int
    substep: int
    panel: str
    review: bool
    diff: int


def resolve_view(fields, sessions):
    session = fields.get("session", next(iter(sessions), ""))
    fixture = sessions.get(session)
    fresh = re.fullmatch(r"preview-new-([1-9][0-9]{0,3})", session)
    if fixture is None and fresh:
        fixture = SessionFixture(session, f"New session {fresh[1]}")
    if fixture is None:
        raise ValueError("This preview session is unavailable.")
    tab, state = fields.get("tab", "discussion"), None
    version = fields.get("version", len(fixture.versions) + 1) - 1
    step, substep = fields.get("step", 1) - 1, fields.get("substep", 0) - 1
    panel = fields.get("panel", "step")
    if tab == "implement":
        if not fixture.branch_id:
            raise ValueError("This session has no implementation.")
        if fixture.implementation:
            versions = [*fixture.versions, fixture.implementation]
            if not 0 <= version < len(versions):
                raise ValueError("This implementation version is unavailable.")
            state = versions[version]
            if not 0 <= step < len(state["steps"]):
                raise ValueError("This implementation step is unavailable.")
            built = state["steps"][step]
            if substep > len(built["substeps"]) or (substep >= 0 and not built["whole"]["complete"]):
                raise ValueError("This substep is not ready for inspection.")
            if "diff" in fields:
                diffs = built["substeps"][substep]["diffs"] if 0 <= substep < len(built["substeps"]) else []
                if fields["diff"] > len(change_zones(diffs)):
                    raise ValueError("This historical diff is unavailable.")
            if panel == "conclusion" and not conclusion_available(state):
                raise ValueError("The conclusion is not ready.")
    review = fields.get("review") == "1" and review_available(state, (step, substep),
        archive=version < len(fixture.versions), plan_visible=panel == "plan", conclusion_visible=panel == "conclusion")
    return ResolvedView(fixture, int(fresh[1]) if fresh else None, tab, state, version,
                        step, substep, panel, bool(review), fields.get("diff", 1))
