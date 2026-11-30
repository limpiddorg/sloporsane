"""Versioned native preview envelopes with strict, bounded request validation."""

from dataclasses import dataclass
import json
from typing import Literal, TypedDict

from .controller import validate_action

VERSION = 1
MAX_REQUEST_BYTES = 8192
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
MAX_REQUEST_ID = 2**31 - 1


class StateEnvelope(TypedDict):
    v: Literal[1]
    type: Literal["state"]
    id: int | None
    revision: int
    state: dict
    feedback: str


class DetailEnvelope(TypedDict):
    v: Literal[1]
    type: Literal["detail"]
    id: int
    revision: int
    detail: str
    records: list[dict]


class DirectoryEnvelope(TypedDict):
    v: Literal[1]
    type: Literal["directory"]
    id: int
    revision: int
    directory: dict


class ErrorEnvelope(TypedDict):
    v: Literal[1]
    type: Literal["error"]
    id: int | None
    revision: int
    error: str


class SyntaxEnvelope(TypedDict):
    v: Literal[1]
    type: Literal['syntax']
    id: int
    revision: int
    syntax: str
    lines: list[list[dict]]


ServerEnvelope = StateEnvelope | DetailEnvelope | DirectoryEnvelope | SyntaxEnvelope | ErrorEnvelope


@dataclass(frozen=True)
class Request:
    id: int
    type: Literal["action", "detail", "directory", "syntax"]
    data: dict
    action: str = ""


def request_id(value):
    candidate = value.get("id") if isinstance(value, dict) else None
    return candidate if type(candidate) is int and 0 <= candidate <= MAX_REQUEST_ID else None


def _object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Repeated request fields are not allowed.")
        result[key] = value
    return result


def _constant(value):
    raise ValueError("Non-finite JSON values are not allowed.")


def decode_request(text):
    if len(text.encode("utf-8")) > MAX_REQUEST_BYTES:
        raise ValueError("Preview request is too large.")
    return json.loads(text, object_pairs_hook=_object, parse_constant=_constant)


def parse_request(value):
    if not isinstance(value, dict) or type(value.get("v")) is not int or value["v"] != VERSION or request_id(value) is None:
        raise ValueError("Invalid native preview envelope.")
    kind = value.get("type")
    if kind == "action":
        if value.keys() != {"v", "id", "type", "action", "data"}:
            raise ValueError("Invalid action envelope fields.")
        validate_action(value["action"], value["data"])
        return Request(value["id"], kind, value["data"], value["action"])
    if kind in ("detail", "syntax"):
        if value.keys() != {"v", "id", "type", kind} or not isinstance(value[kind], str) or not 1 <= len(value[kind]) <= 256:
            raise ValueError("Invalid detail request.")
        return Request(value["id"], kind, {kind: value[kind]})
    if kind == "directory":
        if value.keys() != {"v", "id", "type", "snapshot", "path", "show_all"}:
            raise ValueError("Invalid directory request fields.")
        snapshot, path = value["snapshot"], value["path"]
        if (not isinstance(snapshot, str) or not 1 <= len(snapshot) <= 256 or not isinstance(path, str) or len(path) > 1024
                or "\\" in path or "\0" in path or (path and any(part in ("", ".", "..") for part in path.split("/")))
                or type(value["show_all"]) is not bool):
            raise ValueError("Invalid historical directory request.")
        return Request(value["id"], kind, {"snapshot": snapshot, "path": path, "show_all": value["show_all"]})
    raise ValueError("Unknown native preview request type.")


def state_envelope(state, number=None, revision=0, feedback="") -> StateEnvelope:
    return {"v": VERSION, "type": "state", "id": number, "revision": revision, "state": state, "feedback": feedback}
