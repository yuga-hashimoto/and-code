#!/usr/bin/env python3
"""AndCode guest Android device control MCP server (stdlib only).

Exposes opt-in Android device control tools to agents running inside the embedded Linux guest:
- Phase 1: Standard Android APIs & Intents (device info, clipboard, app list/launch, URLs, share, local notifications)
- Phase 2: AccessibilityService & NotificationListener (compact UI hierarchy snapshot with password redaction,
  tap, swipe, text input, global navigation, active notification list/reply/dismiss)
- Phase 3: Wireless ADB dev/QA tools (capabilities status, logcat, screenshot capture, debug APK install)

Every call is routed through `/workspace/.and-code/android-bridge`. The AndCode host app enforces
the user-only `androidDeviceControlEnabled` master toggle (default OFF) before executing anything.
"""

import base64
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
# Most replies come within a second or two, so look often at first.
FAST_POLL_INTERVAL_S = 0.05
FAST_POLL_FOR_S = 5

IMAGE_TYPES = {".jpg": "image/jpeg", ".png": "image/png"}
# A larger picture is left at its path: agents reject tool results that are too big.
MAX_INLINE_IMAGE_BYTES = 1_500_000


class BridgeError(RuntimeError):
    pass


def _write_atomic(file: Path, payload: dict) -> None:
    file.parent.mkdir(parents=True, exist_ok=True)
    tmp = file.with_name(file.name + ".tmp")
    tmp.write_text(json.dumps(payload), encoding="utf-8")
    os.replace(tmp, file)


def _response_timeout_s(op: str, args: dict) -> float:
    if op in ("suExec", "termuxExec"):
        default_s = 60 if op == "termuxExec" else 30
        raw = args.get("timeoutSeconds") if isinstance(args, dict) else None
        try:
            requested = int(raw) if raw is not None else default_s
        except (TypeError, ValueError):
            requested = default_s
        requested = max(1, min(120, requested))
        # Up to 60 s for user confirmation + command runtime + bridge slack.
        return float(max(RESPONSE_TIMEOUT_S, requested + 75))
    return float(RESPONSE_TIMEOUT_S)


def _call(op: str, args: dict) -> str:
    """Writes a request for the AndCode app and waits for its reply."""
    PENDING_DIR.mkdir(parents=True, exist_ok=True)
    request_id = uuid.uuid4().hex
    _write_atomic(
        PENDING_DIR / f"{request_id}.json",
        {"op": op, "args": args or {}, "createdAtMs": int(time.time() * 1000)},
    )
    response_file = RESPONSES_DIR / f"{request_id}.json"
    timeout_s = _response_timeout_s(op, args)
    started = time.monotonic()
    deadline = started + timeout_s
    while time.monotonic() < deadline:
        if response_file.is_file():
            payload = json.loads(response_file.read_text(encoding="utf-8"))
            try:
                response_file.unlink()
            except OSError:
                pass
            if payload.get("ok"):
                return json.dumps(payload.get("data"), ensure_ascii=False, indent=2)
            error_code = payload.get("errorCode")
            if error_code or payload.get("data") is not None:
                structured = {
                    "errorCode": error_code,
                    "error": payload.get("error") or "the app rejected the request",
                }
                if payload.get("data") is not None:
                    structured["result"] = payload.get("data")
                raise BridgeError(json.dumps(structured, ensure_ascii=False, indent=2))
            raise BridgeError(payload.get("error") or "the app rejected the request")
        fast = time.monotonic() - started < FAST_POLL_FOR_S
        time.sleep(FAST_POLL_INTERVAL_S if fast else POLL_INTERVAL_S)
    raise BridgeError(f"no reply from the AndCode app within {int(timeout_s)} s")


def _content(name: str, text: str) -> list:
    """The reply's content blocks. A screenshot carries the picture too, which saves the agent opening the file."""
    content = [{"type": "text", "text": text}]
    if name == "android_adb_screenshot":
        picture = Path(json.loads(text)["path"])
        mime_type = IMAGE_TYPES.get(picture.suffix)
        try:
            if mime_type and picture.stat().st_size <= MAX_INLINE_IMAGE_BYTES:
                data = base64.b64encode(picture.read_bytes()).decode("ascii")
                content.append({"type": "image", "data": data, "mimeType": mime_type})
        except OSError:
            pass  # The agent still has the path.
    return content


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
    "android_capabilities_status": (
        "capabilitiesStatus",
        _tool(
            "android_capabilities_status",
            "Check which Android control capabilities are currently ready (Accessibility Service, "
            "Notification Access, and Wireless Debugging ADB connection).",
            {},
            read_only=True,
        ),
    ),
    "android_device_info": (
        "deviceInfo",
        _tool(
            "android_device_info",
            "Read basic Android device status: OS version, model, battery percentage/charging, "
            "network transport, and screen interactive state.",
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
            "Launch an installed Android app by its package name (use android_list_apps to discover package names)."
            " When background mode is on, this acts on the agent's invisible display: the app opens there, and if it is already "
            "open in the background it moves to the agent display. An app that is open on the user's screen is refused.",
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
            "Open an http(s) URL on the Android device via ACTION_VIEW."
            " When background mode is on, this acts on the agent's invisible display.",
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
    "android_ui_snapshot": (
        "uiSnapshot",
        _tool(
            "android_ui_snapshot",
            "Capture a compact structured UI hierarchy snapshot of the active screen via Accessibility Service. "
            "Password fields are redacted and password managers/lock screens are blocked."
            " Sent together with a tap or another action, this and android_adb_screenshot wait up to about two seconds for the screen to change."
            " When background mode is on, this acts on the agent's invisible display.",
            {
                "maxNodes": {"type": "integer", "description": "Max UI elements to include (default 120, max 300)."},
            },
            read_only=True,
        ),
    ),
    "android_ui_tap": (
        "uiTap",
        _tool(
            "android_ui_tap",
            "Tap a UI element via Accessibility Service by (x, y) coordinates OR by text / contentDescription / resourceId."
            " When background mode is on, this acts on the agent's invisible display.",
            {
                "x": {"type": "number", "description": "Screen X coordinate in pixels."},
                "y": {"type": "number", "description": "Screen Y coordinate in pixels."},
                "text": {"type": "string", "description": "Case-insensitive text substring to match."},
                "contentDescription": {"type": "string", "description": "Case-insensitive contentDescription substring to match."},
                "resourceId": {"type": "string", "description": "View resource ID suffix to match."},
            },
            destructive=True,
        ),
    ),
    "android_ui_swipe": (
        "uiSwipe",
        _tool(
            "android_ui_swipe",
            "Perform a swipe gesture on screen via Accessibility Service."
            " When background mode is on, this acts on the agent's invisible display.",
            {
                "startX": {"type": "number", "description": "Start X coordinate in pixels."},
                "startY": {"type": "number", "description": "Start Y coordinate in pixels."},
                "endX": {"type": "number", "description": "End X coordinate in pixels."},
                "endY": {"type": "number", "description": "End Y coordinate in pixels."},
                "durationMs": {"type": "integer", "description": "Gesture duration in milliseconds (default 300)."},
            },
            ["startX", "startY", "endX", "endY"],
            destructive=True,
        ),
    ),
    "android_ui_input_text": (
        "uiInputText",
        _tool(
            "android_ui_input_text",
            "Set text on the currently focused editable field (or one matching resourceId/targetText) via Accessibility Service. "
            "Refuses password fields."
            " When background mode is on, this acts on the agent's invisible display.",
            {
                "text": {"type": "string", "description": "Text to enter."},
                "resourceId": {"type": "string", "description": "Optional target view resource ID suffix."},
                "targetText": {"type": "string", "description": "Optional target view text/description substring."},
            },
            ["text"],
            destructive=True,
        ),
    ),
    "android_ui_global_action": (
        "uiGlobalAction",
        _tool(
            "android_ui_global_action",
            "Perform an Android global navigation action via Accessibility Service."
            " When background mode is on, this acts on the agent's invisible display. Only back works there (there is no home screen).",
            {
                "action": {
                    "type": "string",
                    "enum": ["back", "home", "recents", "notifications", "quick_settings"],
                    "description": "Global action to trigger.",
                },
            },
            ["action"],
            destructive=True,
        ),
    ),
    "android_notifications_list": (
        "listNotifications",
        _tool(
            "android_notifications_list",
            "List active status bar notifications (requires Notification Access granted in Android Settings). "
            "One-time codes are masked and notifications marked secret are left out.",
            {
                "limit": {"type": "integer", "description": "Max notifications to return (default 30, max 100)."},
            },
            read_only=True,
        ),
    ),
    "android_notification_reply": (
        "replyNotification",
        _tool(
            "android_notification_reply",
            "Send an inline RemoteInput reply to an active messaging notification by key.",
            {
                "key": {"type": "string", "description": "Notification key from android_notifications_list."},
                "text": {"type": "string", "description": "Reply text to send."},
            },
            ["key", "text"],
            destructive=True,
        ),
    ),
    "android_notification_dismiss": (
        "dismissNotification",
        _tool(
            "android_notification_dismiss",
            "Dismiss an active notification by key.",
            {
                "key": {"type": "string", "description": "Notification key from android_notifications_list."},
            },
            ["key"],
            destructive=True,
        ),
    ),
    "android_adb_logcat": (
        "adbLogcat",
        _tool(
            "android_adb_logcat",
            "Read recent Android logcat lines over AndCode's paired Wireless Debugging ADB connection.",
            {
                "lines": {"type": "integer", "description": "Number of recent lines (default 100, max 500)."},
                "filter": {"type": "string", "description": "Optional logcat filter spec, e.g. MyTag:D."},
            },
            read_only=True,
        ),
    ),
    "android_adb_screenshot": (
        "adbScreenshot",
        _tool(
            "android_adb_screenshot",
            "Capture a screenshot of the Android device and return the picture, plus the path it is saved at under "
            "/workspace/.and-code/android-bridge/screenshots/ (a full-resolution JPEG, or a PNG when it had to be taken over ADB). "
            "Open the file only if no picture is attached. Needs the Wireless Debugging ADB connection. When background mode is on, this captures the agent's invisible display.",
            {},
            read_only=True,
        ),
    ),
    "android_adb_install_apk": (
        "adbInstallApk",
        _tool(
            "android_adb_install_apk",
            "Install a debug APK located under /workspace/ onto this device via Wireless Debugging ADB (adb install -r). "
            "Requires the user to turn on \"Allow APK install\" in AndCode Settings.",
            {
                "apkPath": {"type": "string", "description": "Path to a .apk file under /workspace/."},
            },
            ["apkPath"],
            destructive=True,
        ),
    ),
    "android_root_status": (
        "rootStatus",
        _tool(
            "android_root_status",
            "Inspect native root readiness without executing su: reports whether /system/bin/su exists and is executable, "
            "whether the device has a lock screen configured (deviceSecure), and the current user-only rootExecMode "
            "setting (disabled or ask). Requires Android device control enabled.",
            {},
            read_only=True,
        ),
    ),
    "android_su_exec": (
        "suExec",
        _tool(
            "android_su_exec",
            "Execute a one-shot shell command as root natively in the AndCode host process via /system/bin/su -c "
            "(outside PRoot, with cwd set to the app workspace and no stdin). Requires Android device control enabled, "
            "rootExecMode=ask in Settings, a configured device screen lock, and explicit per-call user approval in "
            "AndCode verified by biometric/device credential (never auto-accepted) plus root manager (ReSukiSU) approval. "
            "A static catastrophic-pattern check acts only as a basic speed bump; the per-call confirmation dialog "
            "showing the exact command is the real control. "
            "After a timeout, AndCode stops waiting and signals only the app-owned su client process; the root child "
            "command it started cannot be killed by the app and may continue running. "
            "Returns {source, exitCode, stdout, stderr, timedOut, truncated, durationMs} or coded errors "
            "(ROOT_DISABLED, ROOT_DENIED, POLICY_DENIED, DEVICE_NOT_SECURE, TIMEOUT).",
            {
                "command": {"type": "string", "description": "Shell command to execute via /system/bin/su -c."},
                "timeoutSeconds": {
                    "type": "integer",
                    "description": "Execution timeout in seconds (default 30, max 120).",
                },
            },
            ["command"],
            destructive=True,
        ),
    ),
    "android_termux_status": (
        "termuxStatus",
        _tool(
            "android_termux_status",
            "Inspect Termux RunCommand availability: reports whether com.termux is installed, its version, "
            "whether RunCommandService resolves, whether com.termux.permission.RUN_COMMAND is granted, "
            "whether the device has a lock screen configured (deviceSecure), and the current user-only termuxExecMode "
            "setting (disabled or ask). Requires Android device control enabled.",
            {},
            read_only=True,
        ),
    ),
    "android_termux_exec": (
        "termuxExec",
        _tool(
            "android_termux_exec",
            "Delegate a one-shot shell command to the installed Termux app (com.termux) via its official RunCommand API "
            "(bash -c <command>). Requires Android device control enabled, termuxExecMode=ask in AndCode Settings, "
            "a configured device screen lock, explicit per-call user approval in AndCode verified by biometric/device "
            "credential (never auto-accepted), and manual allow-external-apps=true in Termux ~/.termux/termux.properties. "
            "Commands invoking su/sudo/tsu also require rootExecMode=ask and ReSukiSU approval for com.termux. The per-call "
            "confirmation dialog showing the exact command is the real security control (static pattern checks are only a "
            "basic speed bump). "
            "IMPORTANT: The Termux process CANNOT see AndCode's private /workspace directory; place shared files in shared "
            "storage (/storage/emulated/0/... after running termux-setup-storage) and do not assume /workspace exists in Termux. "
            "After an AndCode-side timeout, the command inside Termux may continue running. "
            "Returns {source='termux', exitCode, stdout, stderr, timedOut, truncated, durationMs} or coded errors "
            "(TERMUX_DISABLED, TERMUX_DENIED, TERMUX_NOT_INSTALLED, TERMUX_EXTERNAL_DISABLED, TERMUX_PERMISSION_DENIED, "
            "ROOT_DISABLED, ROOT_DENIED, POLICY_DENIED, DEVICE_NOT_SECURE, TIMEOUT).",
            {
                "command": {"type": "string", "description": "Shell command to execute via Termux bash -c."},
                "workingDirectory": {
                    "type": "string",
                    "description": (
                        "Optional working directory inside Termux. Only /data/data/com.termux/files/home (default) "
                        "and /storage/emulated/0/... are allowed; /workspace and all other paths are rejected."
                    ),
                },
                "timeoutSeconds": {
                    "type": "integer",
                    "description": "AndCode-side wait timeout in seconds (default 60, max 120).",
                },
            },
            ["command"],
            destructive=True,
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
                    respond({"jsonrpc": "2.0", "id": mid, "result": {"content": _content(name, text)}})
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
