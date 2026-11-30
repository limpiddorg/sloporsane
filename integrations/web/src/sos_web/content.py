"""Safe browser content projected from immutable fixture records, never ANSI."""

from copy import deepcopy
from functools import lru_cache
from html import escape
import json
from urllib.parse import urlsplit

from markdown_it import MarkdownIt
from sos_tui.presentation_state import format_duration


def safe_link(url):
    try:
        parsed = urlsplit(url)
        return parsed.scheme in ("http", "https") and bool(parsed.hostname) and not parsed.username and not parsed.password
    except ValueError:
        return False


_markdown = MarkdownIt("commonmark", {"html": False}).enable(["table", "strikethrough"])
_markdown.validateLink = safe_link


def _link(tokens, index, options, env):
    tokens[index].attrSet("target", "_blank")
    tokens[index].attrSet("rel", "noopener noreferrer")
    return _markdown.renderer.renderToken(tokens, index, options, env)


def _image(tokens, index, options, env):
    # Even remote raster images would leak a request. Attachments have their own local-only path.
    return escape(f"[Image: {tokens[index].content}]")


_markdown.renderer.rules["link_open"] = _link
_markdown.renderer.rules["image"] = _image


@lru_cache(maxsize=256)
def render_markdown(text):
    return _markdown.render(text)


def text_content(record):
    return "\n\n".join(part.get("text", "") for part in record.get("content", []) if part.get("type") in ("text", "reasoning"))


def project_plan(record, *, updated=False, branch=""):
    return {"id": record["id"], "title": "Objective plan · updated" if updated else "Objective plan",
            "html": render_markdown(text_content(record)), "stack": record.get("objective_stack", ""), "branch": branch}


def project_messages(records, info):
    plans = {record["id"]: record for record in info["objective_plans"]}
    turns = {turn["message_id"]: turn for turn in info["objective_plan_turns"]}
    branches = {branch["objective_id"]: branch["id"] for branch in info["implementation_branches"]}
    result = []
    for record in records:
        item = deepcopy(record)
        item["kind"] = "activity" if record["role"] == "activity" else "compaction" if record.get("compaction") else "message"
        text = text_content(record)
        item["html"] = "" if item["kind"] == "activity" else (
            "<p>" + escape(text).replace("\n", "<br>\n") + "</p>" if record["role"] == "user" else render_markdown(text))
        metadata = record.get("metadata", {})
        footer = []
        if metadata.get("model"):
            footer.append(metadata["model"])
        if metadata.get("reasoning"):
            footer.append("No reasoning" if metadata["reasoning"] == "none" else metadata["reasoning"])
        if metadata.get("duration_ms") is not None:
            footer.append(format_duration(metadata["duration_ms"]))
        item["footer"] = " · ".join(footer)
        turn = turns.get(record.get("id"))
        item["objective"] = None
        if record["role"] == "assistant" and turn and turn["objective_id"] in plans:
            item["objective"] = project_plan(plans[turn["objective_id"]], updated=turn["updated"], branch=branches.get(turn["objective_id"], ""))
        result.append(item)
    return result


def project_activity(records):
    """Normalize fixture Activity entries and construction call/result records."""
    entries, tools = [], {}
    for index, record in enumerate(records):
        if "kind" in record:
            entries.append(record)
            continue
        if record.get("compaction"):
            entries.append({"kind": "compaction", "text": text_content(record)})
            continue
        for part in record.get("content", []):
            if part["type"] in ("text", "reasoning") and part.get("text", "").strip():
                entries.append({"kind": "reasoning", "text": part["text"]})
            elif part["type"] == "tool_call" and part["toolName"] not in ("report_implementation_progress", "complete_implementation_step"):
                tool = {"kind": "tool", "callId": part["callId"], "toolName": part["toolName"], "arguments": part["arguments"]}
                tools[part["callId"]] = tool
                entries.append(tool)
            elif part["type"] == "tool_result" and part["callId"] in tools:
                tools[part["callId"]]["result"] = part
    result = []
    for index, entry in enumerate(entries):
        if entry["kind"] in ("reasoning", "compaction"):
            result.append({"kind": entry["kind"], "id": f"text-{index}", "html": render_markdown(entry.get("text", ""))})
            continue
        output = entry.get("result")
        metadata = (output or {}).get("metadata", {})
        refused = bool(metadata.get("refused_message_id"))
        decision = next((item for item in metadata.get("permissions", []) if item.get("decision") == "ai_refused"), {})
        confidence = decision.get("confidence")
        arguments = entry.get("arguments", {})
        result.append({"kind": "tool", "id": entry["callId"], "name": entry["toolName"],
            "label": arguments.get("mainCommand", arguments.get("pattern", arguments.get("filePath", ""))),
            "arguments": json.dumps(arguments, indent=2, ensure_ascii=False),
            "output": str((output or {}).get("output", "No result in this synthetic snapshot.")),
            "status": "Refused" if refused else "Running" if output is None else "Error" if output.get("isError") else "Complete",
            "refused": refused, "confidence": f"Confidence {confidence * 100:g}%" if isinstance(confidence, (int, float)) else "Confidence unavailable"})
    return result
