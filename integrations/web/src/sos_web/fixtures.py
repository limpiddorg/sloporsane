"""Deterministic display data, never commands to execute or files to open."""

from copy import deepcopy
from dataclasses import dataclass, field
from difflib import unified_diff

from .view_state import SessionView


def message(id, role, text):
    return {"id": id, "role": role, "content": [{"type": "text", "text": text}]}


def activity(id, entries):
    kinds = list(dict.fromkeys("reasoning" if item["kind"] == "reasoning" else "tools" for item in entries))
    return {"id": id, "role": "activity", "content": [], "kinds": kinds,
            "count": len(entries), "activities": entries}


@dataclass
class SessionFixture:
    id: str
    title: str
    status: str = "Idle"
    messages: list[dict] = field(default_factory=list)
    objective: dict | None = None
    implementation: dict | None = None
    directories: dict[str, list[dict]] = field(default_factory=dict)
    mode: str = "sane"
    implementation_plan: dict | None = None
    review: list[dict] = field(default_factory=list)
    versions: list[dict] = field(default_factory=list)
    view: SessionView = field(default_factory=SessionView)

    @property
    def branch_id(self):
        return f"{self.id}-implementation" if self.implementation or self.implementation_plan else ""

    def info(self):
        return {"model": "Preview model", "reasoning": "medium",
                "last_turn_used_context": 4200, "total_context": 128000,
                "discussion_id": self.id, "objective_plans": [self.objective] if self.objective else [],
                "objective_plan_turns": [{"message_id": f"{self.id}-answer", "objective_id": self.objective["id"],
                                          "updated": True}] if self.objective else [],
                "implementation_branches": [{"id": self.branch_id, "objective_id": self.objective["id"]}]
                    if self.branch_id and self.objective else [],
                "active_implementation_id": self.branch_id,
                "implementation_execution": self.implementation is not None,
                "implementation_plan": self.implementation_plan,
                "implementation_plan_ready": bool(self.implementation or self.implementation_plan)}

    def history(self):
        # History widgets may cache details in their records. Do not mutate the fixtures.
        return {"session": {"id": self.id, "mode": self.mode},
                "page": {"hasOlder": False, "hasNewer": False}, "messages": deepcopy(self.messages)}


def implementation_sample():
    before = '''DEFAULT_LIMIT = 10


def normalize_query(query):
    return query.lower()


def matches(item, query):
    return query in item.lower()


def search(items, query, limit=DEFAULT_LIMIT):
    query = normalize_query(query)
    results = [item for item in items if matches(item, query)]
    return results
'''
    after = before.replace("query.lower()", "query.strip().lower()").replace("return results\n", "return results[:limit]\n")
    patch = "".join(unified_diff(before.splitlines(True), after.splitlines(True),
                                 fromfile="a/src/search.py", tofile="b/src/search.py", n=2))
    diff = {"path": "src/search.py", "patch": patch, "after": after,
            "hunk_explanations": ["Normalize surrounding whitespace before matching.",
                                  "Respect the requested limit without changing result order."]}
    part = {"complete": True, "finalized": True, "reviewed": False,
            "explanation": "Normalize the search text and bound the returned results.",
            "diffs": [diff], "duration_ms": 32000,
            "activity": [{"role": "assistant", "content": [{"type": "reasoning",
                "text": "Keep matching deterministic and return a bounded list."}]}]}
    test_source = 'from search import search\n\n\ndef test_limit():\n    assert search(["alpha", "alpine"], "al", 1) == ["alpha"]\n'
    test_diff = {"path": "tests/test_search.py", "after": test_source,
                 "patch": "".join(unified_diff([], test_source.splitlines(True),
                     fromfile="/dev/null", tofile="b/tests/test_search.py")),
                 "hunk_explanations": ["Capture the requested result limit in a focused test."]}
    second = dict(deepcopy(part), explanation="Add a focused limit example.", diffs=[test_diff])
    pending = {"complete": False, "reviewed": False, "started": True, "explanation": "",
               "diffs": [], "activity": [{"role": "assistant", "content": [{"type": "text",
                   "text": "Checking the remaining input cases. This is a sample running state."}]}]}
    return {"status": "running", "pace": "everything", "work_step": 1, "work_substep": 0,
            "review_step": 0, "review_substep": 0, "error": "", "active_duration_ms": 12000,
            "accepted_plan_markdown": "# Implementation Plan\n\n1. Bound search results.\n2. Check input cases.",
            "plan": {"steps": [
                {"title": "Bound search results", "objective": "Keep search input and output predictable.",
                 "substeps": [{"title": "Normalize and limit"}, {"title": "Capture a limit example"}],
                 "validation": ["Run the focused search tests."]},
                {"title": "Check input cases", "objective": "Exercise empty and mixed-case queries.",
                 "substeps": [{"title": "Check query cases"}], "validation": ["Inspect the examples."]}]},
            "steps": [
                {"identity": "search", "repository_root": "/preview/search", "repository_tree": "sample-tree",
                 "whole": dict(deepcopy(part), diffs=[diff, test_diff]), "substeps": [part, second],
                 "validation": {"started": True, "complete": True, "duration_ms": 1000, "activity": []}},
                {"identity": "cases", "repository_root": "/preview/search", "repository_tree": "sample-tree",
                 "whole": deepcopy(pending), "substeps": [pending]}]}


def sample_sessions():
    overview = SessionFixture("overview", "Plan the search experience")
    overview.objective = dict(message("overview-plan", "assistant",
        "## Goal\nMake search results predictable.\n\n- Normalize input.\n- Keep result order stable.\n- Bound the result count."),
        objective_plan=True, objective_stack="Python · Existing search module")
    overview.messages = [message("overview-user", "user", "How should we improve the search experience?"),
        activity("overview-activity", [
            {"kind": "reasoning", "text": "Start with the existing behavior and keep the change focused."},
            {"kind": "tool", "callId": "sample-grep", "toolName": "grep", "arguments": {"pattern": "def search", "path": "src"},
             "result": {"output": "src/search.py:12: def search(items, query, limit=DEFAULT_LIMIT):", "isError": False}}]),
        message("overview-answer", "assistant", "The plan keeps the existing search structure. Open **Activity** to inspect the sample analysis, or the **Objective plan** below.")]

    building = SessionFixture("building", "Improve search results", "Running",
        implementation=implementation_sample(), directories={
            "": [{"name": "src", "directory": True}, {"name": "tests", "directory": True}, {"name": "README.md", "directory": False}],
            "src": [{"name": "search.py", "directory": False}, {"name": "application.py", "directory": False}],
            "tests": [{"name": "test_search.py", "directory": False}]})
    building.objective = dict(deepcopy(overview.objective), id="building-plan")
    building.messages = [message("building-user", "user", "Implement the focused search improvements."),
        message("building-answer", "assistant", "The first step is ready for inspection; the next step is shown as running. Open **Implement** to browse the plan, steps, and historical diffs.")]

    checks = SessionFixture("checks", "Check keyboard navigation", "Running", [
        message("checks-user", "user", "Check navigation without changing the current draft."),
        activity("checks-activity", [{"kind": "reasoning", "text": "Inspect focus transitions between the sidebar and the workspace."}]),
        message("checks-answer", "assistant", "This sample remains **Running** when another session is selected. No test process is actually running.")])

    attention = SessionFixture("attention", "Review a refused action", "Needs attention", [
        message("attention-user", "user", "Show me the proposed verification command."),
        activity("attention-activity", [{"kind": "tool", "callId": "sample-refused", "toolName": "bash",
            "arguments": {"command": "python -m unittest", "mainCommand": "python"},
            "result": {"output": "Sample refusal: no command was executed.", "isError": True,
                "metadata": {"refused_message_id": "preview-refusal", "permissions": [{"decision": "ai_refused", "confidence": 0.7}]}}}]),
        message("attention-answer", "assistant", "Expand **Activity**, then **Refused tools**, to inspect the sample decision. Approval is unavailable in this visual preview.")])
    return [overview, building, checks, attention, long_slop_session(), *sane_stages(overview, building)]


def long_slop_session():
    """A sizeable synthetic conversation, not a copy of a user's saved history."""
    topics = [
        ("shared rendering", "Reuse the terminal widgets rather than maintain a second interface.",
         "Keep the browser host small and import the presentation from the TUI package."),
        ("session navigation", "Tasks should stay running while I inspect another session.",
         "Separate the selected view from the task status and preserve each draft independently."),
        ("sidebar density", "Make the left bar tighter without hiding which session needs attention.",
         "Use one cropped title line and one status line, with no empty row between sessions."),
        ("long conversations", "Give me enough history to evaluate scrolling and selection.",
         "Include varied message lengths, Markdown tables, code, and collapsed tool details."),
        ("keyboard focus", "I should be able to keep typing after opening an Activity drawer.",
         "Keep presentation toggles from stealing the composer focus or moving its cursor."),
        ("historical diffs", "The file being inspected should come from its historical snapshot.",
         "Keep the complete historical document with each sample instead of reading the checkout."),
        ("browser resizing", "Try a narrower window while the diff and its explanation are open.",
         "Reflow the existing widgets without changing the selected step or recreating the session."),
        ("draft preservation", "Do not lose multiline text when I switch between conversations.",
         "Keep the expanded draft in local session view state and restore it without submitting."),
        ("activity details", "Show reasoning, commands, results, and errors in realistic proportions.",
         "Build the details when their drawer opens, while retaining lightweight closed summaries."),
        ("responsiveness", "Now let's compare the heavy screens before optimizing anything.",
         "Measure session selection, scrolling, resizing, and typing rather than only initial startup."),
    ]
    session = SessionFixture("slop-long", "Slop · Long conversation", mode="slop",
                             view=SessionView(draft="Let's make the long conversation more responsive.\nKeep the shared TUI behavior."))
    for turn in range(1, 41):
        topic, request, answer = topics[(turn - 1) % len(topics)]
        prefix = f"slop-{turn}"
        user = message(prefix + "-user", "user", f"Round {turn:02d}: {request}\n\nKeep this visual-only while we refine {topic}.")
        user["metadata"] = {"mode": "slop"}
        entries = [
            {"kind": "reasoning", "text": f"Inspect {topic} in the shared workspace. {answer}\n\n"
             "The fixture must exercise real rendering, but it must not call a model, touch project files, or contact a daemon."},
            {"kind": "tool", "callId": prefix + "-read", "toolName": "read",
             "arguments": {"filePath": "/preview/integrations/tui/src/sos_tui/app.py"},
             "result": {"output": "Synthetic source inspection; no file was opened.", "isError": False}},
            {"kind": "tool", "callId": prefix + "-grep", "toolName": "grep",
             "arguments": {"pattern": topic.split()[0], "path": "integrations/tui"},
             "result": {"output": "\n".join(f"src/sos_tui/view_{n}.py:{turn + n}: sample {topic} handler" for n in range(12)),
                        "isError": False}},
            {"kind": "tool", "callId": prefix + "-test", "toolName": "bash",
             "arguments": {"command": "python -m unittest", "mainCommand": "python"},
             "result": {"output": "Sample output only\n" + "\n".join(f"test_{topic.replace(' ', '_')}_{n} ... ok" for n in range(16))
                        + "\nRan 16 sample tests. No command was executed.", "isError": False}},
        ]
        response = message(prefix + "-answer", "assistant", f"## Round {turn:02d}: {topic.capitalize()}\n\n{answer}\n\n"
            "The important distinction is between **what the user is looking at** and **what the application is doing**. "
            "A navigation action should change the former without silently restarting work, submitting a draft, or discarding a reading position. "
            "The browser preview uses the same rendering components so layout costs remain visible.\n\n"
            "- Keep interaction local and explicit.\n- Preserve content and selection while the layout changes.\n"
            "- Inspect the open and collapsed versions of the same content.\n\n"
            f"```python\n# Illustrative code, never executed by the preview.\nview = sessions['sample-{turn}']\n"
            "draft = view.draft\nselect_session(view.id)\nassert view.draft == draft\n```\n\n"
            "| Surface | What to inspect |\n| --- | --- |\n| Conversation | Scrolling, selection, code wrapping |\n"
            "| Sidebar | Cropped title, status, selected row |\n| Composer | Multiline draft, focus, paste |\n\n"
            "> This is synthetic display data. Tool output and validation results are not evidence of real execution.\n\n"
            "Next, compare the same interaction with another session selected, then return here and resize the browser. "
            "Keep the changes focused on an observed delay rather than adding a second rendering architecture.")
        response["metadata"] = {"model": "Preview model", "reasoning": "medium", "duration_ms": 12000 + turn * 100}
        session.messages.extend([user, activity(prefix + "-activity", entries), response])
        if turn == 20:
            session.messages.append(dict(message("slop-compaction", "assistant",
                "## Conversation checkpoint\n\nPreserve shared rendering, independent session drafts, and historical diff data. "
                "The next rounds focus on browser resizing, dense navigation, and input responsiveness. "
                "Earlier messages remain available above this sample checkpoint."), compaction={"mode": "slop"}))
    return session


def sane_stages(overview, building):
    """Independent snapshots of the workflow, not a simulated execution engine."""
    discussion = SessionFixture("sane-discussion", "Sane · Discussion", messages=[
        message("sane-discussion-user", "user", "Before implementing, explain how search should handle empty queries and limits."),
        message("sane-discussion-answer", "assistant",
                "We can normalize whitespace and case, preserve result order, and cap the returned list.\n\n"
                "An empty query and a negative limit need explicit behavior. This discussion has no Objective Plan yet.")])

    planning = SessionFixture("sane-planning", "Sane · Plan draft", objective=deepcopy(overview.objective),
        implementation_plan=message("sane-planning-plan", "assistant",
            "## 1. Bound search results\n\nNormalize input and enforce the requested limit in the existing search module.\n\n"
            "### Substeps\n- Normalize whitespace and case.\n- Bound the returned result list.\n\n"
            "### Validation\nCheck empty input, stable ordering, and zero or negative limits.\n\n"
            "## 2. Check input cases\n\nAdd focused examples without replacing the existing matching strategy.\n\n"
            "### Validation\nRun the focused search tests and inspect the resulting diff."),
        view=SessionView(tab="implement", draft="Should a negative limit return an empty list?"))
    planning.messages = [message("sane-planning-user", "user", "Break the objective into small implementation steps."),
        message("sane-planning-answer", "assistant", "The proposed plan is on the right. Discuss it here before starting construction. "
                "The Implement action is disabled in this preview.")]

    def stage(id, title, status, state, view):
        return SessionFixture(id, title, status,
            messages=[message(id + "-user", "user", "Implement the agreed search behavior in understandable steps."),
                      message(id + "-answer", "assistant", f"This snapshot shows **{title}**. Open Implement to inspect it; no task is executing.")],
            objective=deepcopy(overview.objective), implementation=state,
            directories=deepcopy(building.directories), view=view)

    validation_state = implementation_sample()
    validation_state.update(work_step=0, work_substep=2)
    validation_state["steps"][0]["whole"].update(complete=False, finalized=False)
    for part in [validation_state["steps"][1]["whole"], *validation_state["steps"][1]["substeps"]]:
        part.update(started=False, activity=[])
    validation_state["steps"][0]["validation"] = {"started": True, "complete": False, "duration_ms": 4000,
        "activity": [message("validation-reasoning", "assistant", "Checking whitespace, result order, and the requested limit."),
            {"role": "assistant", "content": [{"type": "tool_call", "callId": "sample-validation", "toolName": "bash",
                "arguments": {"command": "python -m unittest tests.test_search", "mainCommand": "python"}}]}]}
    validation = stage("sane-validation", "Sane · Validation", "Running", validation_state,
                       SessionView(tab="implement", selection=(0, -1)))

    review_state = implementation_sample()
    review_state.update(status="waiting", pace="step_by_step", revision=1)
    for part in [review_state["steps"][1]["whole"], *review_state["steps"][1]["substeps"]]:
        part.update(started=False, activity=[])
    review = stage("sane-review", "Sane · Human review", "Needs attention", review_state,
                   SessionView(tab="implement", selection=(0, 0), expanded={0}, chat_open=True,
                               review_draft="Explain the limit behavior before I validate this step."))
    review.review = [message("review-user", "user", "What happens when the limit is negative?"),
        message("review-answer", "assistant", "Python slices would drop trailing results instead of returning none. "
                "I propose clamping the limit to zero. The original result order and whitespace normalization stay unchanged.")]
    review_state.update(status="revision_pending", proposed_rework="Clamp negative limits to zero and add a focused example. "
                        "Keep the existing normalization and stable ordering.")

    corrected_state = deepcopy(review_state)
    corrected_state.update(status="waiting", proposed_rework="", revision=2, version_count=2)
    corrected = corrected_state["steps"][0]
    corrected.update(display_revision=2, correction_request="Clamp negative limits without changing the other search behavior.")
    for part in [corrected["whole"], *corrected["substeps"]]:
        # Whole-step and substep snapshots initially share diffs; revise each from its original baseline.
        part["diffs"] = deepcopy(part["diffs"])
        for diff in part["diffs"]:
            if diff["path"] != "src/search.py":
                continue
            original = diff["after"].replace("query.strip().lower()", "query.lower()").replace("return results[:limit]", "return results")
            diff["after"] = diff["after"].replace("results[:limit]", "results[:max(0, limit)]")
            diff["patch"] = "".join(unified_diff(original.splitlines(True), diff["after"].splitlines(True),
                                               fromfile="a/src/search.py", tofile="b/src/search.py", n=2))
            diff["hunk_explanations"][1] = "Clamp negative limits to zero while preserving result order."
    corrections = stage("sane-corrections", "Sane · Corrections", "Needs attention", corrected_state,
                        SessionView(tab="implement", selection=(0, 0), expanded={0}, diff_index=2))
    corrections.versions = [dict(deepcopy(review_state), proposed_rework="", status="waiting")]
    corrections.directories['src'].extend([
        {'name': name, 'directory': False} for name in ('config.py', 'formatting.py', 'ranking.py', 'result.py', 'types.py')])
    corrections.directories['src'].append({'name': 'support', 'directory': True})
    corrections.directories['src/support'] = [{'name': 'helpers', 'directory': True}]
    corrections.directories['src/support/helpers'] = [{'name': 'labels.py', 'directory': False}]

    interrupted_state = implementation_sample()
    interrupted_state.update(status="interrupted", error="Sample interruption: construction is paused; the captured changes remain inspectable.")
    interrupted = stage("sane-interrupted", "Sane · Interrupted", "Needs attention", interrupted_state,
                        SessionView(tab="implement", selection=(1, -1)))

    completed_state = deepcopy(corrected_state)
    completed_state.update(status="completed", work_step=2, review_step=2, version_count=1,
        conclusion="## Search behavior\n\nWhitespace and case are normalized, result order stays stable, "
        "and negative limits return an empty list.\n\n## Verification\n\nThe sample shows completed construction, "
        "technical checks, and human validation for both steps. These are fixture states, not checks run by this preview.\n\n"
        "Browse either step to inspect its historical content. Close is preview-only and cannot change a real session.")
    test_before = completed_state["steps"][0]["substeps"][1]["diffs"][0]["after"]
    case_source = test_before + '\n\ndef test_negative_limit():\n    assert search(["alpha"], "al", -1) == []\n'
    case_diff = {"path": "tests/test_search.py", "after": case_source,
                 "patch": "".join(unified_diff(test_before.splitlines(True), case_source.splitlines(True),
                                              fromfile="a/tests/test_search.py", tofile="b/tests/test_search.py")),
                 "hunk_explanations": ["Keep negative limits covered by a focused example."]}
    for step in completed_state["steps"]:
        for part in [step["whole"], *step["substeps"]]:
            part.update(complete=True, finalized=True, reviewed=True)
        step["validation"] = {"started": True, "complete": True, "activity": [], "duration_ms": 1000}
    for part in [completed_state["steps"][1]["whole"], *completed_state["steps"][1]["substeps"]]:
        part.update(diffs=[case_diff], explanation="A negative limit returns no results.", duration_ms=18000)
    completed = stage("sane-completed", "Sane · Completed", "Idle", completed_state,
                      SessionView(tab="implement", conclusion_visible=True))
    return [discussion, planning, validation, review, corrections, interrupted, completed]
