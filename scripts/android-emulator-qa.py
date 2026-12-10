#!/usr/bin/env python3
"""End-to-end smoke test for React IDE Mobile on an Android 15 emulator."""
from __future__ import annotations

import json
import os
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path
from xml.etree import ElementTree

PACKAGE = "space.manus.reactide.t151989929889717"
ARTIFACTS = Path(os.environ.get("QA_ARTIFACT_DIR", "android-qa-artifacts"))
ARTIFACTS.mkdir(parents=True, exist_ok=True)
ADB = os.environ.get("ADB", "adb")


def adb(*args: str, timeout: int = 30, check: bool = True) -> str:
    result = subprocess.run([ADB, *args], text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"adb {' '.join(args)} failed ({result.returncode}):\n{result.stdout}")
    return result.stdout


def ui_tree() -> ElementTree.Element:
    last_error = "no dump attempted"
    for attempt in range(5):
        dump_result = adb("shell", "uiautomator", "dump", "/sdcard/reactide-window.xml", timeout=30, check=False)
        raw = adb("exec-out", "cat", "/sdcard/reactide-window.xml", timeout=15, check=False)
        try:
            return ElementTree.fromstring(raw)
        except ElementTree.ParseError as error:
            last_error = f"{error}; dump={dump_result.strip()!r}; content={raw[:240]!r}"
            if attempt < 4:
                time.sleep(1)
    raise RuntimeError(f"UI Automator did not produce valid XML after 5 attempts: {last_error}")


def labels(root: ElementTree.Element | None = None) -> list[str]:
    root = root if root is not None else ui_tree()
    found: list[str] = []
    for node in root.iter("node"):
        for key in ("text", "content-desc", "hint"):
            value = node.attrib.get(key, "").strip()
            if value and value not in found:
                found.append(value)
    return found


def find_node(query: str, root: ElementTree.Element | None = None) -> ElementTree.Element | None:
    root = root if root is not None else ui_tree()
    nodes = list(root.iter("node"))
    for exact in (True, False):
        for node in nodes:
            values = [node.attrib.get(key, "").strip() for key in ("text", "content-desc", "hint")]
            if any((value == query if exact else query in value) for value in values if value):
                return node
    return None


def tap_node(node: ElementTree.Element, description: str) -> None:
    bounds = node.attrib.get("bounds", "")
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
    if not match:
        raise RuntimeError(f"No tappable bounds for {description}: {bounds!r}")
    x1, y1, x2, y2 = map(int, match.groups())
    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


def tap(query: str, timeout: int = 15) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        node = find_node(query)
        if node is not None:
            tap_node(node, query)
            print(f"Tapped UI element: {query}", flush=True)
            time.sleep(1)
            return
        time.sleep(1)
    raise RuntimeError(f"Could not find UI element {query!r}. Visible labels: {labels()}")


def wait_for(query: str, timeout: int, *, exact: bool = False) -> ElementTree.Element:
    deadline = time.time() + timeout
    last_note = 0.0
    while time.time() < deadline:
        root = ui_tree()
        node = find_node(query, root)
        if node is not None and (not exact or query in [node.attrib.get(k, "").strip() for k in ("text", "content-desc", "hint")]):
            print(f"Observed UI element: {query}", flush=True)
            return node
        if time.time() - last_note >= 15:
            print(f"Waiting for {query!r}; visible labels: {labels(root)[:18]}", flush=True)
            last_note = time.time()
        time.sleep(3)
    raise RuntimeError(f"Timed out waiting for {query!r}. Visible labels: {labels()}")


def dismiss_android_fullscreen_tip() -> None:
    """Dismiss Android's one-time immersive-mode education dialog if present."""
    root = ui_tree()
    button = find_node("Got it", root)
    if button is not None:
        tap_node(button, "Android fullscreen education dialog")
        print("Dismissed Android's initial fullscreen education dialog", flush=True)
        time.sleep(2)


def wait_for_app_launch(timeout: int) -> None:
    """Wait for the app while allowing Android to recover from a transient launcher ANR."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        root = ui_tree()
        if find_node("React IDE", root) is not None:
            print("Observed React IDE after Android launch", flush=True)
            return
        if find_node("Pixel Launcher isn't responding", root) is not None:
            button = find_node("Wait", root)
            if button is not None:
                tap_node(button, "Android launcher ANR wait")
                print("Asked Android to keep waiting for its launcher", flush=True)
                time.sleep(5)
                continue
        time.sleep(2)
    raise RuntimeError(f"Timed out launching React IDE. Visible labels: {labels()}")


def screenshot(name: str) -> None:
    remote = f"/sdcard/{name}"
    adb("shell", "screencap", "-p", remote)
    adb("pull", remote, str(ARTIFACTS / name))
    print(f"Saved screenshot: {ARTIFACTS / name}", flush=True)


def make_project_bundle(path: Path) -> None:
    files = [
        {
            "name": "App.jsx",
            "content": "import React from 'react';\nimport Card from './Card';\nimport { message } from './message';\nimport './theme.css';\nexport default function App(){return <main className=\"app\"><Card text={message}/><p id=\"proof\">ALL_FILES_PREVIEW_OK</p></main>}\n",
            "updatedAt": 1765286400000,
        },
        {
            "name": "Card.jsx",
            "content": "import React from 'react';\nexport default function Card({text}){return <h1>{text}</h1>}\n",
            "updatedAt": 1765286400000,
        },
        {
            "name": "message.js",
            "content": "export const message = 'MULTI_FILE_COMPONENT_OK';\n",
            "updatedAt": 1765286400000,
        },
        {
            "name": "theme.css",
            "content": "html,body,#root{min-height:100%;margin:0;background:#0b0f16;color:#e7eef8;font-family:system-ui,sans-serif}.app{min-height:100vh;display:grid;place-content:center;gap:18px;padding:24px}h1{color:#61dafb;font-size:28px}#proof{padding:14px;border:1px solid #31516d;border-radius:12px;color:#53c68c;font-weight:800}\n",
            "updatedAt": 1765286400000,
        },
        {
            "name": "README.md",
            "content": "Android QA fixture: React entry + local component + JS module + CSS.\n",
            "updatedAt": 1765286400000,
        },
    ]
    project = {
        "id": "android-emulator-qa",
        "name": "Android Emulator QA",
        "files": files,
        "activeFile": "App.jsx",
        "sourceUrl": "",
        "sourceType": "local",
        "updatedAt": 1765286400000,
    }
    path.write_text(json.dumps({"format": "reactide-project", "version": 1, "project": project}, ensure_ascii=False), encoding="utf-8")


def import_project(bundle: Path) -> None:
    adb("shell", "mkdir", "-p", "/sdcard/Download")
    adb("push", str(bundle), "/sdcard/Download/reactide-qa.reactide.json", timeout=60)
    adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", "file:///sdcard/Download/reactide-qa.reactide.json", check=False)
    tap("الملفات")
    wait_for("ملفات المشروع", 20)
    tap("استيراد ملف أو مشروع")
    try:
        wait_for("reactide-qa.reactide.json", 45)
    except RuntimeError:
        drawer = find_node("Show roots") or find_node("Show navigation drawer")
        if drawer is not None:
            tap_node(drawer, "file picker navigation")
        wait_for("Downloads", 30)
        tap("Downloads")
        wait_for("reactide-qa.reactide.json", 45)
    tap("reactide-qa.reactide.json")
    wait_for("Card.jsx", 30)
    wait_for("message.js", 30)
    print("Imported project bundle with App.jsx, Card.jsx, message.js, and theme.css", flush=True)


def run_terminal_command(command: str, expected: str, timeout: int = 30) -> None:
    if command in {"pwd", "ls -la"}:
        tap(command)
    else:
        root = ui_tree()
        target = next((node for node in root.iter("node") if "اكتب أمر Termux" in node.attrib.get("hint", "")), None)
        if target is None:
            target = next((node for node in root.iter("node") if node.attrib.get("class", "").endswith("EditText")), None)
        if target is None:
            raise RuntimeError(f"Could not locate Termux command input. Visible labels: {labels(root)}")
        tap_node(target, "Termux command input")
        encoded = shlex.quote(command.replace(" ", "%s"))
        adb("shell", "input", "text", encoded)
        adb("shell", "input", "keyevent", "66")
    if command in {"pwd", "ls -la"}:
        tap("تشغيل")
    wait_for(expected, timeout)
    print(f"Termux PTY command produced expected output: {command}", flush=True)


def main() -> int:
    wait_for_app_launch(180)
    screenshot("01-app-start.png")

    bundle = ARTIFACTS / "reactide-qa.reactide.json"
    make_project_bundle(bundle)
    import_project(bundle)
    screenshot("02-imported-files.png")

    tap("المعاينة")
    dismiss_android_fullscreen_tip()
    wait_for("معاينة المشروع", 30)
    try:
        wait_for("ALL_FILES_PREVIEW_OK", 120)
    except RuntimeError:
        screenshot("03-preview-failure.png")
        raise
    preview_labels = labels()
    if any(label in {"المحرر", "الملفات", "طرفية"} for label in preview_labels):
        raise RuntimeError(f"Preview did not hide the IDE navigation: {preview_labels}")
    screenshot("03-fullscreen-preview.png")
    print("Fullscreen multi-file preview rendered the React app and local dependencies", flush=True)

    tap("تحرير")
    tap("طرفية")
    wait_for("Termux · متصل", 1200)
    run_terminal_command("pwd", "termux-runtime/workspace", 45)
    run_terminal_command("ls -la", "Card.jsx", 45)
    run_terminal_command("pkg list-installed", "termux-exec", 60)
    run_terminal_command(
        "pkg update -y && pkg install -y termux-exec && echo TERMUX_PACKAGE_REPOSITORY_OK",
        "TERMUX_PACKAGE_REPOSITORY_OK",
        300,
    )
    screenshot("04-termux-pty.png")

    print("ANDROID_EMULATOR_QA=PASS", flush=True)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"ANDROID_EMULATOR_QA=FAIL: {error}", file=sys.stderr, flush=True)
        try:
            screenshot("qa-failure.png")
            (ARTIFACTS / "failure-ui.txt").write_text("\n".join(labels()), encoding="utf-8")
        except Exception as diagnostic_error:
            print(f"Could not save final UI diagnostics: {diagnostic_error}", file=sys.stderr, flush=True)
        raise
