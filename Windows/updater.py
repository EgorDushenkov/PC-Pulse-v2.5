import json
import locale
import os
import platform
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
import webbrowser

APP_VERSION = "2.6.0"
VERSION_CODE = 260

PRIMARY_API_URL = "https://pulse-api.elay.site/api/v1/check"
FALLBACK_URL = "https://egordushenkov.github.io/PC-Pulse-v2.5/update.json"
DEFAULT_GRACE_DAYS = 7
SECONDS_PER_DAY = 86400
REQUEST_TIMEOUT_SEC = 7


def get_default_state_path() -> str:
    appdata = os.environ.get("APPDATA")
    if appdata:
        base_dir = os.path.join(appdata, "PCPulse")
    else:
        base_dir = os.path.join(os.path.expanduser("~"), ".config", "PCPulse")
    return os.path.join(base_dir, "update_state.json")


def load_state(state_path: str | None = None, now_sec: int | None = None) -> dict:
    path = state_path or get_default_state_path()
    now = int(now_sec if now_sec is not None else time.time())
    state = {}
    if os.path.exists(path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                loaded = json.load(f)
                if isinstance(loaded, dict):
                    state = loaded
        except Exception:
            state = {}

    changed = False
    if not state.get("device_id"):
        state["device_id"] = str(uuid.uuid4())
        changed = True
    if not state.get("first_run_at"):
        state["first_run_at"] = now
        changed = True
    if "last_verified_at" not in state:
        state["last_verified_at"] = 0
        changed = True
    if "grace_days" not in state:
        state["grace_days"] = DEFAULT_GRACE_DAYS
        changed = True

    if changed:
        save_state(state, path)
    return state


def save_state(state: dict, state_path: str | None = None) -> None:
    path = state_path or get_default_state_path()
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp_path = path + ".tmp"
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(state, f, ensure_ascii=False, indent=2)
        os.replace(tmp_path, path)
    except Exception:
        pass


def _get_locale_tag() -> str:
    try:
        loc = locale.getlocale()[0]
        if loc:
            return loc.replace("_", "-")
    except Exception:
        pass
    return "en-US"


def _get_os_version() -> str:
    try:
        return f"{platform.system()} {platform.release()} ({platform.version()})"
    except Exception:
        return "Windows"


def _get_device_model() -> str:
    try:
        return socket.gethostname() or platform.node() or "Windows-PC"
    except Exception:
        return "Windows-PC"


def fetch_primary(
    device_id: str,
    app_version: str = APP_VERSION,
    version_code: int = VERSION_CODE,
    api_url: str = PRIMARY_API_URL,
    timeout: int = REQUEST_TIMEOUT_SEC,
) -> dict | None:
    payload = {
        "device_id": device_id,
        "platform": "windows",
        "app_version": app_version,
        "version_code": version_code,
        "os_version": _get_os_version(),
        "device_model": _get_device_model(),
        "locale": _get_locale_tag(),
    }
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        api_url,
        data=data,
        headers={
            "Content-Type": "application/json",
            "User-Agent": f"PCPulse-Windows/{app_version}",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw)
            return parsed if isinstance(parsed, dict) else None
    except Exception:
        return None


def parse_fallback_json(raw_json: str, platform_key: str = "windows") -> dict | None:
    try:
        root = json.loads(raw_json)
        if not isinstance(root, dict):
            return None
        block = root.get(platform_key)
        return block if isinstance(block, dict) else None
    except Exception:
        return None


def fetch_fallback(
    fallback_url: str = FALLBACK_URL,
    timeout: int = REQUEST_TIMEOUT_SEC,
) -> dict | None:
    req = urllib.request.Request(
        fallback_url,
        headers={"User-Agent": f"PCPulse-Windows/{APP_VERSION}"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                return None
            raw = resp.read().decode("utf-8")
            return parse_fallback_json(raw, "windows")
    except Exception:
        return None


def update_state_from_response(state: dict, resp: dict, now_sec: int | None = None) -> dict:
    now = int(now_sec if now_sec is not None else time.time())
    flags = resp.get("flags") if isinstance(resp.get("flags"), dict) else {}
    grace_days = resp.get("grace_days")
    if not isinstance(grace_days, int) or grace_days <= 0:
        grace_days = DEFAULT_GRACE_DAYS

    state["last_verified_at"] = now
    state["grace_days"] = grace_days
    state["min_supported_code"] = int(resp.get("min_supported_code") or 0)
    state["min_supported_version"] = str(resp.get("min_supported_version") or "")
    state["latest_code"] = int(resp.get("latest_code") or 0)
    state["latest_version"] = str(resp.get("latest_version") or "")
    state["download_url"] = str(resp.get("download_url") or "")
    state["changelog"] = str(resp.get("changelog") or "")
    state["notice"] = str(resp.get("notice") or "")
    state["kill_switch"] = bool(flags.get("kill_switch", False))
    state["kill_message"] = str(flags.get("kill_message") or "")
    return state


def evaluate_online(current_code: int, resp: dict) -> tuple[str, dict]:
    flags = resp.get("flags") if isinstance(resp.get("flags"), dict) else {}
    if flags.get("kill_switch") is True:
        return ("kill_switch", {"message": str(flags.get("kill_message") or "")})

    min_code = int(resp.get("min_supported_code") or 0)
    if resp.get("force_update") is True or (min_code > 0 and current_code < min_code):
        return (
            "force_update",
            {
                "latest_version": str(resp.get("latest_version") or resp.get("min_supported_version") or ""),
                "min_supported_version": str(resp.get("min_supported_version") or ""),
                "changelog": str(resp.get("changelog") or ""),
                "download_url": str(resp.get("download_url") or ""),
            },
        )

    latest_code = int(resp.get("latest_code") or 0)
    if (latest_code > 0 and current_code < latest_code) or resp.get("update_available") is True:
        return (
            "soft_update",
            {
                "latest_version": str(resp.get("latest_version") or ""),
                "changelog": str(resp.get("changelog") or ""),
                "notice": str(resp.get("notice") or ""),
                "download_url": str(resp.get("download_url") or ""),
            },
        )

    return ("ok", {})


def evaluate_offline(current_code: int, now_sec: int, state: dict) -> tuple[str, dict]:
    if state.get("kill_switch") is True:
        return ("kill_switch", {"message": str(state.get("kill_message") or "")})

    min_code = int(state.get("min_supported_code") or 0)
    if min_code > 0 and current_code < min_code:
        return (
            "force_update",
            {
                "latest_version": str(state.get("latest_version") or state.get("min_supported_version") or ""),
                "min_supported_version": str(state.get("min_supported_version") or ""),
                "changelog": str(state.get("changelog") or ""),
                "download_url": str(state.get("download_url") or ""),
            },
        )

    grace_days = int(state.get("grace_days") or DEFAULT_GRACE_DAYS)
    if grace_days <= 0:
        grace_days = DEFAULT_GRACE_DAYS
    anchor = max(int(state.get("last_verified_at") or 0), int(state.get("first_run_at") or 0))
    if anchor > 0 and (now_sec - anchor) > grace_days * SECONDS_PER_DAY:
        return ("offline_expired", {"grace_days": grace_days})

    return ("ok", {})


def check_update_status(
    state_path: str | None = None,
    current_code: int = VERSION_CODE,
    app_version: str = APP_VERSION,
    now_sec: int | None = None,
) -> tuple[str, dict]:
    now = int(now_sec if now_sec is not None else time.time())
    state = load_state(state_path=state_path, now_sec=now)
    resp = fetch_primary(
        device_id=state["device_id"],
        app_version=app_version,
        version_code=current_code,
    )
    if resp is None:
        resp = fetch_fallback()

    if resp is not None:
        update_state_from_response(state, resp, now_sec=now)
        save_state(state, state_path=state_path)
        return evaluate_online(current_code, resp)

    return evaluate_offline(current_code, now, state)


def build_self_update_bat(pid: int, new_exe_path: str, current_exe_path: str) -> str:
    return (
        "@echo off\r\n"
        "chcp 65001 >nul\r\n"
        f'set "PID={pid}"\r\n'
        f'set "NEW_EXE={new_exe_path}"\r\n'
        f'set "CUR_EXE={current_exe_path}"\r\n'
        ":wait_loop\r\n"
        'tasklist /FI "PID eq %PID%" 2>nul | find "%PID%" >nul\r\n'
        "if not errorlevel 1 (\r\n"
        "    timeout /t 1 /nobreak >nul\r\n"
        "    goto wait_loop\r\n"
        ")\r\n"
        "timeout /t 1 /nobreak >nul\r\n"
        'move /Y "%NEW_EXE%" "%CUR_EXE%" >nul\r\n'
        "if errorlevel 1 (\r\n"
        '    copy /Y "%NEW_EXE%" "%CUR_EXE%" >nul\r\n'
        '    del /F /Q "%NEW_EXE%" >nul 2>&1\r\n'
        ")\r\n"
        'start "" "%CUR_EXE%"\r\n'
        'del "%~f0"\r\n'
    )


def _download_file(url: str, dest_path: str, progress_cb=None) -> None:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": f"PCPulse-Windows/{APP_VERSION}"},
        method="GET",
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        if resp.status != 200:
            raise RuntimeError(f"HTTP {resp.status}")
        total = int(resp.headers.get("Content-Length") or 0)
        downloaded = 0
        with open(dest_path, "wb") as out:
            while True:
                chunk = resp.read(65536)
                if not chunk:
                    break
                out.write(chunk)
                downloaded += len(chunk)
                if progress_cb:
                    progress_cb(downloaded, total)


def _perform_self_update_ui(download_url: str, hard_required: bool) -> bool:
    """
    Downloads the new EXE with a tkinter progress window and launches a self-update .bat script.
    Returns True if app should exit (self-update launched), False if user should continue or retry.
    """
    if not download_url:
        return False

    # Non-frozen (.py script mode): just open download URL in browser
    if not getattr(sys, "frozen", False):
        webbrowser.open(download_url)
        return hard_required

    current_exe = os.path.abspath(sys.executable)
    exe_dir = os.path.dirname(current_exe)
    new_exe = os.path.join(exe_dir, "PC_Pulse_new.exe")

    import tkinter as tk
    from tkinter import messagebox, ttk

    root = tk.Tk()
    root.title("PC Pulse — Обновление")
    root.configure(bg="#080a10")
    root.geometry("420x160")
    root.resizable(False, False)
    root.eval("tk::PlaceWindow . center")

    status_var = tk.StringVar(value="Загрузка новой версии PC Pulse...")
    lbl = tk.Label(
        root,
        textvariable=status_var,
        bg="#080a10",
        fg="#f1f5f9",
        font=("Segoe UI", 10),
        wraplength=380,
    )
    lbl.pack(pady=(22, 12), padx=20)

    pb = ttk.Progressbar(root, orient="horizontal", length=360, mode="determinate", maximum=100)
    pb.pack(pady=(0, 14), padx=20)

    result = {"launched": False, "error": None}

    def on_progress(done: int, total: int):
        mb_done = done / (1024 * 1024)
        if total > 0:
            pct = min(100, int(done * 100 / total))
            mb_total = total / (1024 * 1024)
            text = f"Загружено: {pct}% ({mb_done:.1f} / {mb_total:.1f} МБ)"
            root.after(0, lambda p=pct, t=text: (pb.configure(value=p), status_var.set(t)))
        else:
            text = f"Загружено: {mb_done:.1f} МБ..."
            root.after(0, lambda t=text: status_var.set(t))

    def worker():
        try:
            if os.path.exists(new_exe):
                os.remove(new_exe)
            _download_file(download_url, new_exe, progress_cb=on_progress)

            bat_path = os.path.join(tempfile.gettempdir(), f"pcpulse_selfupdate_{os.getpid()}.bat")
            bat_content = build_self_update_bat(os.getpid(), new_exe, current_exe)
            with open(bat_path, "w", encoding="utf-8", newline="") as f:
                f.write(bat_content)

            subprocess.Popen(
                ["cmd.exe", "/c", bat_path],
                creationflags=0x08000000,
                close_fds=True,
            )
            result["launched"] = True
            root.after(0, root.destroy)
        except Exception as exc:
            result["error"] = str(exc)
            root.after(0, root.destroy)

    root.protocol("WM_DELETE_WINDOW", lambda: None)
    threading.Thread(target=worker, daemon=True).start()
    root.mainloop()

    if result["launched"]:
        os._exit(0)

    if result["error"]:
        try:
            err_root = tk.Tk()
            err_root.withdraw()
            messagebox.showwarning(
                "PC Pulse — Ошибка загрузки",
                f"Не удалось скачать обновление автоматически ({result['error']}).\n"
                "Откроется страница скачивания в браузере.",
            )
            err_root.destroy()
        except Exception:
            pass
        webbrowser.open(download_url)

    return hard_required


def _show_update_dialog(decision: str, info: dict) -> str:
    """
    Shows a dark-themed tkinter dialog for soft_update, force_update, kill_switch, or offline_expired.
    Returns one of: 'update', 'later', 'retry', 'exit'.
    """
    import tkinter as tk

    action = {"choice": "exit" if decision != "soft_update" else "later"}

    root = tk.Tk()
    root.configure(bg="#080a10")
    root.resizable(False, False)

    ver = info.get("latest_version") or ""
    ver_suffix = f" v{ver}" if ver else ""

    if decision == "soft_update":
        title = f"Доступно обновление{ver_suffix}"
        body = info.get("changelog") or "Вышла новая версия PC Pulse."
        if info.get("notice"):
            body = f"{body}\n\n{info['notice']}"
    elif decision == "force_update":
        title = f"Требуется обновление{ver_suffix}"
        body = "Текущая версия PC Pulse больше не поддерживается. Обновите приложение, чтобы продолжить работу."
        if info.get("changelog"):
            body = f"{body}\n\n{info['changelog']}"
    elif decision == "kill_switch":
        title = "Приложение временно недоступно"
        body = info.get("message") or "Работа этой версии приложения приостановлена. Попробуйте позже."
    else:  # offline_expired
        title = "Требуется подключение к интернету"
        body = "Требуется подключение к интернету для проверки актуальности версии."

    root.title(f"PC Pulse — {title}")
    root.geometry("460x260")
    root.eval("tk::PlaceWindow . center")

    tk.Label(
        root,
        text=title,
        bg="#080a10",
        fg="#f8fafc",
        font=("Segoe UI", 12, "bold"),
        anchor="w",
        justify="left",
    ).pack(fill="x", padx=22, pady=(20, 10))

    tk.Label(
        root,
        text=body,
        bg="#080a10",
        fg="#cbd5e1",
        font=("Segoe UI", 9.5),
        anchor="nw",
        justify="left",
        wraplength=416,
    ).pack(fill="both", expand=True, padx=22, pady=(0, 14))

    btn_frame = tk.Frame(root, bg="#080a10")
    btn_frame.pack(fill="x", padx=22, pady=(0, 18))

    def choose(val: str):
        action["choice"] = val
        root.destroy()

    def make_btn(parent, text, cmd, primary=False):
        bg = "#0f766e" if primary else "#1e293b"
        fg = "#ffffff"
        return tk.Button(
            parent,
            text=text,
            command=cmd,
            bg=bg,
            fg=fg,
            activebackground="#115e59" if primary else "#334155",
            activeforeground="#ffffff",
            relief="flat",
            font=("Segoe UI", 9.5, "bold" if primary else "normal"),
            padx=16,
            pady=7,
            cursor="hand2",
        )

    if decision == "soft_update":
        make_btn(btn_frame, "Позже", lambda: choose("later"), primary=False).pack(side="right", padx=(8, 0))
        make_btn(btn_frame, "Обновить сейчас", lambda: choose("update"), primary=True).pack(side="right")
    elif decision == "force_update":
        make_btn(btn_frame, "Выход", lambda: choose("exit"), primary=False).pack(side="right", padx=(8, 0))
        make_btn(btn_frame, "Обновить", lambda: choose("update"), primary=True).pack(side="right")
    else:  # kill_switch / offline_expired
        make_btn(btn_frame, "Выход", lambda: choose("exit"), primary=False).pack(side="right", padx=(8, 0))
        make_btn(btn_frame, "Повторить", lambda: choose("retry"), primary=True).pack(side="right")

    root.protocol("WM_DELETE_WINDOW", lambda: choose("later" if decision == "soft_update" else "exit"))
    root.mainloop()
    return action["choice"]


def check_and_handle_updates(is_autostart: bool = False) -> bool:
    """
    Runs update check on startup and handles UI/self-update.
    Returns True if launcher may proceed to start the server/GUI, False if launch must be blocked.
    """
    while True:
        decision, info = check_update_status()

        if decision == "ok":
            return True

        if decision == "soft_update":
            if is_autostart:
                return True
            choice = _show_update_dialog(decision, info)
            if choice == "update":
                _perform_self_update_ui(info.get("download_url") or "", hard_required=False)
            return True

        if decision == "force_update":
            choice = _show_update_dialog(decision, info)
            if choice == "update":
                _perform_self_update_ui(info.get("download_url") or "", hard_required=True)
            return False

        # kill_switch or offline_expired
        choice = _show_update_dialog(decision, info)
        if choice == "retry":
            continue
        return False
