#!/usr/bin/env python3
"""Pull-based Antigravity (`agy`) CLI worker that runs on a remote Mac/host (e.g. my_air).

Polls Thought Todo's public HTTPS server (`TODO_ORGANIZER=remote`) for queued text captures,
runs local `agy` ONLY when new confirmed text is available, and posts structured items back.
"""
import argparse
import json
import logging
import os
import signal
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

from antigravity import Antigravity
from organizer import NoRedirect, OrganizerError

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s",
    datefmt="%Y-%m-%d %H:%M:%S",
)


def api_post(opener, origin, path, token, payload=None, timeout=20, retries=1):
    data = json.dumps({} if payload is None else payload, ensure_ascii=False).encode("utf-8")
    last_exc = None
    for attempt in range(retries):
        req = urllib.request.Request(
            origin.rstrip("/") + path,
            data=data,
            headers={
                "Authorization": "Bearer " + token,
                "Content-Type": "application/json",
                "User-Agent": "ThoughtTodoRemoteWorker/1.0",
            },
            method="POST",
        )
        try:
            with opener.open(req, timeout=timeout) as resp:
                raw = resp.read(2 * 1024 * 1024)
                return resp.status, json.loads(raw.decode("utf-8"))
        except (OSError, urllib.error.URLError) as exc:
            last_exc = exc
            if attempt + 1 < retries:
                time.sleep(2 * (attempt + 1))
                continue
            raise
        except urllib.error.HTTPError as exc:
            last_exc = exc
            if 500 <= exc.code < 600 and attempt + 1 < retries:
                time.sleep(2 * (attempt + 1))
                continue
            raise
    raise last_exc


def process_once(opener, origin, token, cli):
    _, claimed = api_post(opener, origin, "/api/worker/claim", token, {})
    batch = claimed.get("batch")
    if not batch:
        return False

    run_id = batch["run_id"]
    claims = batch["claims"]
    candidates = batch.get("candidates") or []
    conversation = batch.get("conversation")
    mode = batch.get("mode") or (claims[0].get("mode", "todo") if claims else "todo")
    claim_ids = [row["id"] for row in claims]
    logging.info("认领批次 #%s（mode=%s，%d 条待整理记录）", run_id, mode, len(claims))

    try:
        if mode == "note":
            tokens, output, backoff = cli.run_note(claims[0])
            session = None
        else:
            tokens, session, output, backoff = cli.run_batch(claims, candidates, conversation)
    except OrganizerError as exc:
        logging.warning("批次 #%s 整理失败：%s", run_id, exc)
        api_post(opener, origin, "/api/worker/fail", token, {
            "run_id": run_id,
            "claim_ids": claim_ids,
            "error": str(exc),
            "tokens": 0,
            "backoff": 0,
        }, retries=3)
        return True
    except Exception:
        logging.exception("批次 #%s 发生未预期错误", run_id)
        api_post(opener, origin, "/api/worker/fail", token, {
            "run_id": run_id,
            "claim_ids": claim_ids,
            "error": "远端整理节点异常，原文已保留，可重试。",
            "tokens": 0,
            "backoff": 0,
        }, retries=3)
        return True

    if backoff > 0:
        logging.warning("批次 #%s 触发退避 %ss（tokens=%d）", run_id, backoff, tokens)
        api_post(opener, origin, "/api/worker/fail", token, {
            "run_id": run_id,
            "claim_ids": claim_ids,
            "error": "Gemini 暂不可用，等待自动重试。",
            "tokens": tokens,
            "backoff": int(backoff),
        }, retries=3)
        return True

    complete_payload = {
        "mode": mode,
        "run_id": run_id,
        "claims": claims,
        "candidates": candidates,
        "output": output if isinstance(output, dict) else {},
        "tokens": tokens,
        "conversation": session,
    }
    api_post(opener, origin, "/api/worker/complete", token, complete_payload, retries=3)
    logging.info("批次 #%s 已完成回写（mode=%s，%d 条，%d tokens）", run_id, mode, len(claims), tokens)
    return True


def main():
    parser = argparse.ArgumentParser(description="Thought Todo remote Antigravity CLI worker")
    parser.add_argument("--once", action="store_true", help="Poll once and exit")
    args = parser.parse_args()

    origin = os.environ.get("TODO_SERVER_ORIGIN", "").strip().rstrip("/")
    token = (os.environ.get("TODO_WORKER_KEY") or os.environ.get("TODO_API_KEY") or "").strip()
    model = os.environ.get("TODO_AGY_MODEL", "").strip()
    agy_bin = os.environ.get("TODO_AGY_BIN", str(Path.home() / ".local" / "bin" / "agy")).strip()
    agy_home = os.environ.get(
        "TODO_AGY_HOME",
        str(Path.home() / "Library" / "Application Support" / "ThoughtTodoWorker" / "agy-home"),
    ).strip()
    effort = os.environ.get("TODO_AGY_EFFORT", "low").strip()
    poll_interval = max(3, int(os.environ.get("TODO_POLL_INTERVAL", "15")))

    if not origin or not token:
        parser.error("请配置 TODO_SERVER_ORIGIN 与 TODO_WORKER_KEY（或 TODO_API_KEY）")
    if not model:
        parser.error("请配置 TODO_AGY_MODEL（例如轻量 Flash 模型），避免默认高消耗模型")

    cli = Antigravity(agy_bin, model, agy_home, effort=effort)
    cli.prepare()
    opener = urllib.request.build_opener(NoRedirect())

    stopping = False

    def handle_signal(_sig, _frame):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGTERM, handle_signal)
    signal.signal(signal.SIGINT, handle_signal)

    logging.info("远端 Gemini Worker 启动，轮询 %s（模型：%s，间隔：%ss）", origin, model, poll_interval)
    while not stopping:
        try:
            did_work = process_once(opener, origin, token, cli)
            if args.once:
                return
            if did_work:
                continue
        except urllib.error.HTTPError as exc:
            logging.warning("服务端返回 HTTP %s", exc.code)
            if args.once:
                sys.exit(1)
        except (OSError, urllib.error.URLError, ValueError) as exc:
            logging.warning("轮询连接失败：%s", exc)
            if args.once:
                sys.exit(1)
        for _ in range(poll_interval * 2):
            if stopping:
                break
            time.sleep(0.5)


if __name__ == "__main__":
    main()
