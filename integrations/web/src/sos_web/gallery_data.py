"""Bounded build-time gallery examples using the production fixture projection."""

import json

from .controller import PreviewController
from .syntax import syntax_lines


def examples():
    controller = PreviewController()
    result = []
    for session in ("overview", "attention", "slop-long", "sane-planning"):
        state, _ = controller.dispatch("select_session", {"session": session})
        if session == "slop-long":
            state["messages"] = state["messages"][:3] + [record for record in state["messages"] if record["kind"] == "compaction"]
        details = {record["detail"]["id"]: controller.detail(record["detail"]["id"])
                   for record in state["messages"] if "detail" in record}
        result.append({"state": state, "details": details})
    controller.close()
    return result


def implementation_examples():
    controller = PreviewController()
    result = []
    for title, fragment in (
        ('Construction', '#session=building&tab=implement&step=2'),
        ('Technical validation', '#session=sane-validation&tab=implement'),
        ('Review proposal', '#session=sane-review&tab=implement&step=1&substep=1&review=1'),
        ('Correction version 1', '#session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2'),
        ('Correction version 2', '#session=sane-corrections&tab=implement&version=2&step=1&substep=1&diff=2'),
        ('Interrupted', '#session=sane-interrupted&tab=implement&step=2'),
        ('Conclusion', '#session=sane-completed&tab=implement&panel=conclusion'),
    ):
        state, _ = controller.dispatch('navigate', {'fragment': fragment})
        implementation = state['implementation']
        parts = [part for step in implementation['steps'] for part in [step['whole'], *step['substeps'], step['validation']]]
        details = {part['activity']['id']: controller.detail(part['activity']['id']) for part in parts if part['activity']['count']}
        snapshot = implementation['changes']['snapshot']
        directories = {f'{path}/{str(all).lower()}': controller.directory(snapshot, path, all)
                       for path in controller.fixture.directories for all in (False, True)} if snapshot else {}
        diff = implementation['diff']
        syntax = {diff['syntax']: syntax_lines(*controller.syntax_source(diff['syntax']))} if diff else {}
        result.append({'title': title, 'state': state, 'details': details, 'directories': directories, 'syntax': syntax})
    controller.close()
    return result


if __name__ == "__main__":
    print(json.dumps({'discussion': examples(), 'implementation': implementation_examples()}, ensure_ascii=False))
