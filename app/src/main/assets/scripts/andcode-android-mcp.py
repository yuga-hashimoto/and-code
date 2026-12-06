#!/usr/bin/env python3
"""AndCode guest Android device control MCP server (stdlib only).

Exposes opt-in Android device control tools to agents running inside the embedded Linux guest.
Every call is routed through a request/response file bridge under the workspace
(``/workspace/.and-code/android-bridge``). The AndCode host app polls ``pending/``, checks that
the user-only ``androidDeviceControlEnabled`` setting is ON (default OFF), executes the requested
operation on the Android host, and writes the reply into ``responses/``.

Speaks MCP over stdio (newline-delimited JSON-RPC) with no third-party deps so it runs on the
bare runtime rootfs python3.
"""

import json
import os
import sys
import time
import uuid
from pathlib import Path

BRIDGE_ROOT = Path("/workspace/.and-code/android-bridge")
PENDING_DIR = BRIDGE_ROOT / "pending"
RESPONSES_DIR = BRIDGE_ROOT / "responses"

# Keep in step with AndroidControlBridge.REQUEST_EXPIRES_AFTER_MILLIS on the app side.
RESPONSE_TIMEOUT_S = 90
POLL_INTERVAL_S = 0.3


class BridgeError(RuntimeError):
    pass


def _write_atomic(file: Path, payload: dict) -> None:
    file.parent.mkdir(parents=True, exist_ok=True)
    tmp = file.with_name(file.name + ".tmp")
    tmp.write_text(json.dumps(payload), encoding="utf-8")
    os.replace(tmp, file)


def _call(op: str, args: dict) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    PENDING_DIR.mkdir(parents=True, exist_ok=True)
    request_id = uuid.uuid4().hex
    _write_atomic(
        PENDING_DIR / f"{request_id}.json",
        {"op": op, "args": args or {}, "createdAtMs": int(time.time() * 1000)},
    )
    response_file = RESPONSES_DIR / f"{request_id}.json"
    deadline = time.monotonic() + RESPONSE_TIMEOUT_S
    while time.monotonic() < deadline:
        if response_file.is_file():
            payload = json.loads(response_file.read_text(encoding="utf-8"))
            try:
                response_file.unlink()
            except OSError:
                pass
            if payload.get("ok"):
                return json.dumps(payload.get("data"), ensure_ascii=False, indent=2)
            raise BridgeError(payload.get("error") or "the app rejected the request")
        time.sleep(POLL_INTERVAL_S)
    raise BridgeError(f"no reply from the AndCode app within {RESPONSE_TIMEOUT_S} s")


def _tool(
    name: str,
    description: str,
    properties: dict,
    required: list = None,
    read_only: bool = False,
    destructive: bool = False,
) -> dict:
    schema = {"type": "object", "properties": properties}
    if required:
        schema["required"] = required
    return {
        "name": name,
        "description": description,
        "inputSchema": schema,
        "annotations": {
            "readOnlyHint": read_only,
            "destructiveHint": destructive,
        },
    }


TOOL_TABLE = {
    "android_device_info": (
        "deviceInfo",
        _tool(
            "android_device_info",
            "Read basic Android device status: OS version, model, battery percentage/charging, "
            "network transport, and screen interactive state. Requires Android device control to be enabled in Settings.",
            {},
            read_only=True,
        ),
    ),
    "android_clipboard_get": (
        "clipboardGet",
        _tool(
            "android_clipboard_get",
            "Read the current plain-text content from the Android system clipboard.",
            {},
            read_only=True,
        ),
    ),
    "android_clipboard_set": (
        "clipboardSet",
        _tool(
            "android_clipboard_set",
            "Write plain text to the Android system clipboard.",
            {
                "text": {"type": "string", "description": "Text to copy to the clipboard."},
                "label": {"type": "string", "description": "Optional user-visible clipboard label."},
            },
            ["text"],
        ),
    ),
    "android_list_apps": (
        "listApps",
        _tool(
            "android_list_apps",
            "List launchable apps installed on this Android device, optionally filtered by a search query.",
            {
                "query": {"type": "string", "description": "Optional case-insensitive filter on label or package name."},
                "limit": {"type": "integer", "description": "Max number of apps to return (default 50, max 200)."},
            },
            read_only=True,
        ),
    ),
    "android_launch_app": (
        "launchApp",
        _tool(
            "android_launch_app",
            "Launch an installed Android app by its package name (use android_list_apps to discover package names).",
            {
                "packageName": {"type": "string", "description": "Android application package name, e.g. com.android.settings."},
            },
            ["packageName"],
        ),
    ),
    "android_open_url": (
        "openUrl",
        _tool(
            "android_open_url",
            "Open an http(s) URL or deep link on the Android device via ACTION_VIEW.",
            {
                "url": {"type": "string", "description": "URL to open (http:// or https://)."},
            },
            ["url"],
        ),
    ),
    "android_share_text": (
        "shareText",
        _tool(
            "android_share_text",
            "Open the Android system share sheet with plain text and an optional subject.",
            {
                "text": {"type": "string", "description": "Text payload to share."},
                "subject": {"type": "string", "description": "Optional share subject line."},
            },
            ["text"],
        ),
    ),
    "android_post_notification": (
        "postNotification",
        _tool(
            "android_post_notification",
            "Post a local Android notification from AndCode.",
            {
                "title": {"type": "string", "description": "Notification title."},
                "body": {"type": "string", "description": "Notification body text."},
            },
            ["title", "body"],
        ),
    ),
}

TOOLS = [definition for _, definition in TOOL_TABLE.values()]
HANDLERS = {name: (lambda args, op=op: _call(op, args)) for name, (op, _) in TOOL_TABLE.items()}


def respond(obj: dict) -> None:
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            continue
        method = msg.get("method")
        mid = msg.get("id")
        if method == "initialize":
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "result": {
                        "protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "and-code-android", "version": "1.0.0"},
                    },
                }
            )
        elif method in ("notifications/initialized", "initialized"):
            continue
        elif method == "tools/list":
            respond({"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}})
        elif method == "tools/call":
            params = msg.get("params", {})
            name = params.get("name")
            args = params.get("arguments", {}) or {}
            handler = HANDLERS.get(name)
            if handler is None:
                respond(
                    {
                        "jsonrpc": "2.0",
                        "id": mid,
                        "result": {
                            "content": [{"type": "text", "text": f"unknown tool: {name}"}],
                            "isError": True,
                        },
                    }
                )
            else:
                try:
                    text = handler(args)
                    respond(
                        {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}}
                    )
                except Exception as exc:  # noqa: BLE001 - report any failure to the agent
                    respond(
                        {
                            "jsonrpc": "2.0",
                            "id": mid,
                            "result": {
                                "content": [{"type": "text", "text": f"{type(exc).__name__}: {exc}"}],
                                "isError": True,
                            },
                        }
                    )
        elif mid is not None:
            respond(
                {
                    "jsonrpc": "2.0",
                    "id": mid,
                    "error": {"code": -32601, "message": f"method not found: {method}"},
                }
            )


if __name__ == "__main__":
    main()
