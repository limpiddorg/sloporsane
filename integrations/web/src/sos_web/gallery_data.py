"""Bounded build-time gallery examples using the production fixture projection."""

import json

from .controller import PreviewController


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


if __name__ == "__main__":
    print(json.dumps(examples(), ensure_ascii=False))
