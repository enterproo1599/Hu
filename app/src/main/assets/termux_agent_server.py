#!/usr/bin/env python3
"""
AI Company Termux HTTP Sidecar (R12, P7)
Runs on loopback 127.0.0.1:8643 inside Termux and executes shell/code/MCP-stdio jobs
with real process-group timeouts, stdout/stderr capture, and background job control.

Usage in Termux:
  python3 termux_agent_server.py --port 8643 --token YOUR_TOKEN
"""

import argparse
import json
import os
import secrets
import signal
import subprocess
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Dict, Any

JOBS: Dict[str, Dict[str, Any]] = {}
JOBS_LOCK = threading.Lock()
AUTH_TOKEN = os.environ.get("AI_COMPANY_SIDECAR_TOKEN", "")


def _read_pipe(pipe, target_list: list, limit_chars: int = 200_000):
    try:
        total = 0
        for chunk in iter(lambda: pipe.read(4096), ""):
            if not chunk:
                break
            if total < limit_chars:
                target_list.append(chunk[: limit_chars - total])
            total += len(chunk)
    except Exception:
        pass
    finally:
        try:
            pipe.close()
        except Exception:
            pass


def run_sync_command(command: str, workdir: str, timeout_sec: float, env_extra: dict) -> dict:
    started = time.time()
    env = os.environ.copy()
    if env_extra:
        for k, v in env_extra.items():
            env[str(k)] = str(v)
    cwd = workdir if workdir and os.path.isdir(workdir) else os.getcwd()

    proc = subprocess.Popen(
        ["sh", "-c", command],
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        preexec_fn=os.setsid if hasattr(os, "setsid") else None,
    )
    out_chunks = []
    err_chunks = []
    t_out = threading.Thread(target=_read_pipe, args=(proc.stdout, out_chunks), daemon=True)
    t_err = threading.Thread(target=_read_pipe, args=(proc.stderr, err_chunks), daemon=True)
    t_out.start()
    t_err.start()

    timed_out = False
    try:
        exit_code = proc.wait(timeout=max(1.0, min(timeout_sec, 600.0)))
    except subprocess.TimeoutExpired:
        timed_out = True
        try:
            if hasattr(os, "killpg"):
                os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
            else:
                proc.kill()
        except Exception:
            pass
        exit_code = -1

    t_out.join(timeout=1.0)
    t_err.join(timeout=1.0)
    duration_ms = int((time.time() - started) * 1000)
    return {
        "stdout": "".join(out_chunks),
        "stderr": "".join(err_chunks),
        "exitCode": exit_code,
        "timedOut": timed_out,
        "durationMs": duration_ms,
        "workdir": cwd,
    }


def start_bg_job(command: str, workdir: str, env_extra: dict) -> dict:
    job_id = "job_" + uuid.uuid4().hex[:10]
    env = os.environ.copy()
    if env_extra:
        for k, v in env_extra.items():
            env[str(k)] = str(v)
    cwd = workdir if workdir and os.path.isdir(workdir) else os.getcwd()

    proc = subprocess.Popen(
        ["sh", "-c", command],
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        preexec_fn=os.setsid if hasattr(os, "setsid") else None,
    )
    out_chunks = []
    err_chunks = []
    t_out = threading.Thread(target=_read_pipe, args=(proc.stdout, out_chunks), daemon=True)
    t_err = threading.Thread(target=_read_pipe, args=(proc.stderr, err_chunks), daemon=True)
    t_out.start()
    t_err.start()

    with JOBS_LOCK:
        JOBS[job_id] = {
            "jobId": job_id,
            "pid": proc.pid,
            "proc": proc,
            "out": out_chunks,
            "err": err_chunks,
            "startedAt": int(time.time() * 1000),
            "command": command,
        }
    return {"jobId": job_id, "pid": proc.pid, "status": "RUNNING"}


class SidecarHandler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        return

    def _authorized(self) -> bool:
        if not AUTH_TOKEN:
            return True
        auth = self.headers.get("Authorization", "")
        return auth == f"Bearer {AUTH_TOKEN}"

    def _send_json(self, code: int, payload: dict):
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", "0") or 0)
        if length <= 0:
            return {}
        raw = self.rfile.read(min(length, 2_000_000)).decode("utf-8", errors="replace")
        return json.loads(raw) if raw.strip() else {}

    def do_GET(self):
        if not self._authorized():
            return self._send_json(401, {"error": "Unauthorized"})
        if self.path == "/health":
            with JOBS_LOCK:
                job_count = len(JOBS)
            return self._send_json(
                200,
                {
                    "ok": True,
                    "service": "ai-company-termux-sidecar",
                    "python": sys.version.split()[0],
                    "jobs": job_count,
                },
            )
        if self.path.startswith("/jobs/"):
            job_id = self.path[len("/jobs/") :].strip("/")
            with JOBS_LOCK:
                job = JOBS.get(job_id)
            if not job:
                return self._send_json(404, {"error": f"Unknown job {job_id}"})
            code = job["proc"].poll()
            return self._send_json(
                200,
                {
                    "jobId": job_id,
                    "running": code is None,
                    "exitCode": code,
                    "stdout": "".join(job["out"]),
                    "stderr": "".join(job["err"]),
                },
            )
        return self._send_json(404, {"error": "Not found"})

    def do_POST(self):
        if not self._authorized():
            return self._send_json(401, {"error": "Unauthorized"})
        try:
            body = self._read_json()
        except Exception as exc:
            return self._send_json(400, {"error": f"Invalid JSON: {exc}"})

        if self.path == "/exec":
            cmd = str(body.get("command", "")).strip()
            if not cmd:
                return self._send_json(400, {"error": "Missing command"})
            workdir = str(body.get("workdir", "") or "")
            timeout_sec = float(body.get("timeout_sec", 120))
            env_extra = body.get("env") if isinstance(body.get("env"), dict) else {}
            result = run_sync_command(cmd, workdir, timeout_sec, env_extra)
            return self._send_json(200, result)

        if self.path == "/jobs":
            cmd = str(body.get("command", "")).strip()
            if not cmd:
                return self._send_json(400, {"error": "Missing command"})
            workdir = str(body.get("workdir", "") or "")
            env_extra = body.get("env") if isinstance(body.get("env"), dict) else {}
            res = start_bg_job(cmd, workdir, env_extra)
            return self._send_json(200, res)

        return self._send_json(404, {"error": "Not found"})

    def do_DELETE(self):
        if not self._authorized():
            return self._send_json(401, {"error": "Unauthorized"})
        if self.path.startswith("/jobs/"):
            job_id = self.path[len("/jobs/") :].strip("/")
            with JOBS_LOCK:
                job = JOBS.pop(job_id, None)
            if not job:
                return self._send_json(404, {"error": f"Unknown job {job_id}"})
            proc = job["proc"]
            try:
                if proc.poll() is None:
                    if hasattr(os, "killpg"):
                        os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
                    else:
                        proc.kill()
            except Exception:
                pass
            return self._send_json(200, {"jobId": job_id, "killed": True})
        return self._send_json(404, {"error": "Not found"})


def main():
    global AUTH_TOKEN
    parser = argparse.ArgumentParser(description="AI Company Termux HTTP Sidecar")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=int(os.environ.get("AI_COMPANY_SIDECAR_PORT", "8643")))
    parser.add_argument("--token", default=AUTH_TOKEN)
    args = parser.parse_args()

    if not args.token:
        AUTH_TOKEN = secrets.token_urlsafe(24)
    else:
        AUTH_TOKEN = args.token

    server = ThreadingHTTPServer((args.host, args.port), SidecarHandler)
    print(f"AI Company Termux Sidecar listening on http://{args.host}:{args.port}")
    print(f"SIDECAR_TOKEN={AUTH_TOKEN}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
