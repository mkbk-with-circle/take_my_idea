import argparse
import fcntl
import getpass
import hashlib
import hmac
import json
import logging
import math
import os
import re
import secrets
import sqlite3
import tempfile
import threading
import time
from collections import deque
from contextlib import closing
from datetime import date, datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit
from zoneinfo import ZoneInfo

from antigravity import Antigravity, BatchWorker, RemoteWorker, SESSION_ID, validate_batch
from organizer import MODEL, Worker, siliconflow, siliconflow_note, validate_note
from store import HistoryChanged, Store

SHANGHAI = ZoneInfo("Asia/Shanghai")
KINDS = ("question", "idea")
SESSION_DURATION = 30 * 86400
SESSION_PATTERN = re.compile(r"[A-Za-z0-9_-]{43}")
REQUEST_PATTERN = re.compile(r"[A-Za-z0-9_-]{16,64}")


class APIError(Exception):
    def __init__(self, status, message):
        self.status = status
        self.message = message


def password_hash(password, salt):
    return hashlib.scrypt(password.encode(), salt=salt, n=2**15, r=8, p=1, maxmem=64 * 1024**2).hex()


def session_hash(token):
    return hashlib.sha256(token.encode("ascii")).hexdigest()


def clean_text(value, label, maximum=None, allow_empty=False):
    if not isinstance(value, str):
        raise APIError(400, label + "格式不正确。")
    value = value.strip()
    if (maximum is not None and len(value) > maximum) or (not allow_empty and not value) or "\x00" in value:
        if maximum is not None:
            raise APIError(400, f"{label}长度不符合要求，上限为 {maximum} 字。")
        raise APIError(400, f"{label}不能为空或包含无效字符。")
    try:
        value.encode("utf-8")
    except UnicodeError:
        raise APIError(400, label + "包含无效字符。") from None
    return value


def list_filters(query):
    dates = {}
    filters = {}
    try:
        values = {key: val[-1] for key, val in parse_qs(query, max_num_fields=16).items()}
        for key in ("from", "to"):
            if key in values:
                dates[key] = date.fromisoformat(values[key])
        if "from" in dates:
            dates.setdefault("to", dates["from"])
            if dates["from"] > dates["to"]:
                raise ValueError
            filters["start"] = datetime.combine(dates["from"], datetime.min.time(), SHANGHAI).timestamp()
        if "to" in dates:
            end = dates["to"] + timedelta(days=1)
            filters["end"] = datetime.combine(end, datetime.min.time(), SHANGHAI).timestamp()
        before = None
        if "before" in values:
            stamp, item = values["before"].split(",")
            before = float(stamp), int(item)
            if not math.isfinite(before[0]) or not 0 < before[1] < 2**63:
                raise ValueError
    except (ValueError, OverflowError):
        raise APIError(400, "日期或分页格式不正确。") from None
    if "kind" in values:
        if values["kind"] not in KINDS:
            raise APIError(400, "类型无效。")
        filters["kind"] = values["kind"]
    if "resolved" in values:
        if values["resolved"] not in ("0", "1"):
            raise APIError(400, "解决状态无效。")
        filters["resolved"] = int(values["resolved"])
    if "q" in values:
        filters["q"] = clean_text(values["q"], "关键词", 200, allow_empty=True)
    return filters, before


def parse_since(query):
    try:
        values = parse_qs(query, max_num_fields=8)
        raw = values.get("since", ["0"])[-1]
        if not re.fullmatch(r"[0-9]{1,18}", raw):
            raise ValueError
        return int(raw)
    except ValueError:
        raise APIError(400, "同步版本号格式不正确。") from None


class AppServer(ThreadingHTTPServer):
    request_queue_size = 32

    def __init__(self, address, store, origin, password, organize, api_key="", worker=None, worker_key="", organize_note=None):
        super().__init__(address, Handler)
        self.store = store
        self.origin = origin
        self.api_key = (api_key or "").strip()
        if self.api_key and not SESSION_PATTERN.fullmatch(self.api_key):
            raise ValueError("TODO_API_KEY 格式不正确")
        self.worker_key = (worker_key or "").strip()
        if self.worker_key and not SESSION_PATTERN.fullmatch(self.worker_key):
            raise ValueError("TODO_WORKER_KEY 格式不正确")
        if password:
            self.salt, digest = password.split("$", 1)
            self.salt = bytes.fromhex(self.salt)
            if len(self.salt) != 16 or not re.fullmatch(r"[0-9a-f]{128}", digest):
                raise ValueError("TODO_PASSWORD_HASH 格式不正确")
            self.digest = digest
        else:
            if not self.api_key:
                raise ValueError("请配置 TODO_API_KEY 或 TODO_PASSWORD_HASH")
            self.salt = None
            self.digest = None
        self.login_attempts = deque()
        self.login_lock = threading.Lock()
        self.worker = worker if worker is not None else Worker(store, organize, organize_note=organize_note)

    def get_request(self):
        connection, address = super().get_request()
        connection.settimeout(12)
        return connection, address

    def service_actions(self):
        if not self.worker.is_alive():
            raise RuntimeError("整理任务线程已退出，服务需要重启")

    def login(self, password, channel="android"):
        if self.salt is None or self.digest is None:
            raise APIError(404, "页面不存在。")
        with self.login_lock:
            now = time.monotonic()
            while self.login_attempts and now - self.login_attempts[0] > 60:
                self.login_attempts.popleft()
            if len(self.login_attempts) >= 12:
                raise APIError(429, "尝试次数过多，请一分钟后再试。")
            if not hmac.compare_digest(password_hash(password, self.salt), self.digest):
                self.login_attempts.append(now)
                raise APIError(401, "密码有误。")
        token = secrets.token_urlsafe(32)
        self.store.save_session(session_hash(token), channel, int(time.time()) + SESSION_DURATION)
        return token


class Handler(BaseHTTPRequestHandler):
    server_version = "ThoughtTodo"

    def log_message(self, format, *args):
        pass  # Do not log queries, credentials, or note content.

    def respond(self, status, value, content_type="application/json; charset=utf-8"):
        data = value if isinstance(value, bytes) else json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Robots-Tag", "noindex, nofollow")
        self.end_headers()
        self.wfile.write(data)

    def body(self):
        if self.headers.get_content_type() != "application/json":
            raise APIError(415, "请求必须使用 JSON。")
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 1 <= length <= 52428800:
                raise APIError(413, "请求大小超限。")
            value = json.loads(self.rfile.read(length))
            if not isinstance(value, dict):
                raise ValueError
            return value
        except (ValueError, UnicodeError, RecursionError):
            raise APIError(400, "请求格式不正确。") from None

    def dispatch(self):
        try:
            self.route()
        except APIError as exc:
            self.respond(exc.status, {"error": exc.message})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except Exception:
            logging.exception("处理应用请求失败")
            self.respond(500, {"error": "服务器暂时无法处理请求。"})

    do_GET = dispatch
    do_POST = dispatch
    do_PATCH = dispatch
    do_DELETE = dispatch

    def reject_browser_origin(self):
        if self.headers.get("Origin") is not None:
            raise APIError(403, "请求来源无效。")

    def authenticate(self):
        self.reject_browser_origin()
        header = self.headers.get("Authorization")
        if header is None or not header.startswith("Bearer "):
            raise APIError(401, "未授权请求。")
        token = header.removeprefix("Bearer ")
        if not SESSION_PATTERN.fullmatch(token):
            raise APIError(401, "未授权请求。")
        if self.server.api_key and hmac.compare_digest(token, self.server.api_key):
            return None
        digest = session_hash(token)
        if not self.server.store.has_session(digest, "android"):
            raise APIError(401, "凭证无效或已过期。")
        return digest

    def _parse_edits(self, body):
        edits = {}
        for key, label, limit in (("title", "标题", 120), ("details", "说明", 3000)):
            if key in body:
                edits[key] = clean_text(body[key], label, limit, allow_empty=key == "details")
        if "kind" in body:
            if body["kind"] not in KINDS:
                raise APIError(400, "类型无效。")
            edits["kind"] = body["kind"]
        if "resolved" in body:
            if type(body["resolved"]) is not bool:
                raise APIError(400, "解决状态无效。")
            edits["resolved"] = int(body["resolved"])
        if not edits:
            raise APIError(400, "没有可保存的修改。")
        return edits

    def authenticate_worker(self):
        self.reject_browser_origin()
        expected = self.server.worker_key or self.server.api_key
        if not expected:
            raise APIError(403, "未配置远端整理密钥。")
        header = self.headers.get("Authorization")
        if header is None or not header.startswith("Bearer "):
            raise APIError(401, "未授权请求。")
        token = header.removeprefix("Bearer ")
        if not SESSION_PATTERN.fullmatch(token) or not hmac.compare_digest(token, expected):
            raise APIError(401, "未授权请求。")

    def _is_batch_mode(self):
        return isinstance(self.server.worker, (BatchWorker, RemoteWorker))

    def _handle_worker_route(self, path, method):
        if not isinstance(self.server.worker, RemoteWorker):
            raise APIError(404, "页面不存在。")
        self.authenticate_worker()
        store = self.server.store
        worker = self.server.worker
        if path == "/api/worker/claim" and method == "POST":
            worker.touch()
            now = time.time()
            day_start = datetime.fromtimestamp(now, SHANGHAI).replace(
                hour=0, minute=0, second=0, microsecond=0,
            ).timestamp()
            batch = store.claim_batch(
                now, day_start, worker.interval, worker.daily_calls, worker.daily_tokens,
                stale_after=worker.stale_after,
            )
            if batch is None:
                return self.respond(200, {"batch": None})
            claims, conversation, run_id = batch
            mode = claims[0].get("mode", "todo") if claims else "todo"
            candidates = [] if mode == "note" else store.context("\n".join(row["text"] for row in claims), 8, 3)
            return self.respond(200, {
                "batch": {
                    "mode": mode,
                    "run_id": run_id,
                    "claims": claims,
                    "candidates": candidates,
                    "conversation": None if mode == "note" else conversation,
                }
            })
        if path == "/api/worker/complete" and method == "POST":
            body = self.body()
            mode = body.get("mode", "todo")
            run_id = body.get("run_id")
            claims = body.get("claims")
            candidates = body.get("candidates") or []
            output = body.get("output")
            tokens = body.get("tokens", 0)
            conversation = body.get("conversation")
            if (type(run_id) is not int or run_id <= 0 or not isinstance(claims, list) or not claims
                    or not isinstance(candidates, list) or not isinstance(output, dict)
                    or type(tokens) is not int or tokens < 0):
                raise APIError(400, "整理结果格式不正确。")
            if conversation is not None and (not isinstance(conversation, str) or not SESSION_ID.fullmatch(conversation)):
                raise APIError(400, "会话编号格式不正确。")
            store.record_agy_usage(run_id, tokens, conversation if mode == "todo" else None)
            if mode == "note":
                claim = claims[0]
                ts = datetime.fromtimestamp(claim["received_at"], SHANGHAI).strftime("%Y-%m-%d %H:%M")
                try:
                    note = validate_note(output, claim.get("time_range") or ts)
                    store.complete_note(claim["id"], note)
                except (TypeError, AttributeError, ValueError, KeyError, IndexError):
                    store.fail(claim["id"], "Gemini 未返回有效纪要，原文已保留，可重试。")
                    raise APIError(400, "纪要校验失败。") from None
                return self.respond(200, {"ok": True, "completed": 1})
            try:
                results = validate_batch(output, claims, candidates)
                store.complete_batch(results, candidates)
            except HistoryChanged:
                for row in claims:
                    store.fail(row["id"], "相关待办刚刚有修改，原文已保留，可重试。")
                raise APIError(409, "相关待办已变化。") from None
            except (TypeError, AttributeError, ValueError, KeyError, IndexError):
                for row in claims:
                    store.fail(row["id"], "Gemini 未返回有效清单，原文已保留，可重试。")
                raise APIError(400, "清单校验失败。") from None
            return self.respond(200, {"ok": True, "completed": len(claims)})
        if path == "/api/worker/fail" and method == "POST":
            body = self.body()
            run_id = body.get("run_id", 0)
            claim_ids = body.get("claim_ids")
            tokens = body.get("tokens", 0)
            backoff = body.get("backoff", 0)
            message = clean_text(body.get("error", "远端整理失败，原文已保留，可重试。"), "错误信息", 200)
            if (type(run_id) is not int or run_id < 0 or not isinstance(claim_ids, list)
                    or not all(type(i) is int and i > 0 for i in claim_ids)
                    or type(tokens) is not int or tokens < 0
                    or type(backoff) is not int or backoff < 0):
                raise APIError(400, "失败回执格式不正确。")
            if run_id > 0:
                store.record_agy_usage(run_id, tokens)
            if backoff > 0:
                store.defer_batch(claim_ids, time.time() + backoff, message)
            elif worker.enqueue_fallback(claim_ids):
                logging.warning("远端批次 #%s 失败（%s），已转入备用通道自动兜底", run_id, message)
            else:
                for cid in claim_ids:
                    store.fail(cid, message)
            return self.respond(200, {"ok": True})
        raise APIError(404, "页面不存在。")

    def route(self):
        url = urlsplit(self.path)
        path, method = url.path, self.command
        store = self.server.store
        if method == "GET" and path == "/healthz":
            try:
                store.probe()
                ok = self.server.worker.is_alive()
            except sqlite3.Error:
                ok = False
            info = {"ok": ok}
            if isinstance(self.server.worker, RemoteWorker):
                now = time.time()
                info["mode"] = "remote"
                info["remote_worker_online"] = self.server.worker.worker_online(now)
                if self.server.worker.last_poll_at > 0:
                    info["remote_worker_age_s"] = int(max(0, now - self.server.worker.last_poll_at))
                info["fallback_enabled"] = self.server.worker.organize is not None
            return self.respond(200 if ok else 503, info)
        if path.startswith("/api/worker/"):
            return self._handle_worker_route(path, method)
        if path == "/api/android/login" and method == "POST":
            self.reject_browser_origin()
            password = clean_text(self.body().get("password"), "密码", 256)
            token = self.server.login(password, "android")
            return self.respond(200, {"token": token})
        if not path.startswith("/api/"):
            raise APIError(404, "页面不存在。")
        session = self.authenticate()
        if path == "/api/session" and method == "GET":
            return self.respond(200, {"ok": True})
        if path == "/api/logout" and method == "POST":
            if session is not None:
                store.revoke_session(session)
            return self.respond(200, {"ok": True})
        if path == "/api/sync" and method == "GET":
            since = parse_since(url.query)
            return self.respond(200, dict(store.sync(since), batch_organizer=self._is_batch_mode()))
        if path == "/api/notes" and method == "GET":
            return self.respond(200, store.list_notes())
        if path == "/api/notes/organize" and method == "POST":
            body = self.body()
            text = clean_text(body.get("text"), "听写原文", None)
            request_id = body.get("request_id")
            if not isinstance(request_id, str) or not REQUEST_PATTERN.fullmatch(request_id):
                raise APIError(400, "请求编号无效。")
            time_range = clean_text(body.get("time_range", ""), "时间范围", 120, allow_empty=True)
            row = store.capture(request_id, text, mode="note", time_range=time_range)
            if row["text"] != text or row.get("mode", "todo") != "note":
                raise APIError(409, "请求编号已用于另一段文字。")
            self.server.worker.wake.set()
            return self.respond(202, store.capture_status(row["id"]))
        note_match = re.fullmatch(r"/api/notes/([1-9][0-9]{0,17})(/delete|/source)", path)
        if note_match:
            note_id = int(note_match[1])
            if method == "POST" and note_match[2] == "/delete":
                if not store.delete_note(note_id):
                    raise APIError(404, "该纪要不存在。")
                return self.respond(200, {"ok": True, "id": note_id})
            if method == "GET" and note_match[2] == "/source":
                src = store.note_source(note_id)
                if src is None:
                    raise APIError(404, "该纪要不存在。")
                return self.respond(200, src)
        if path == "/api/captures" and method == "POST":
            body = self.body()
            text = clean_text(body.get("text"), "原文", 4000)
            request_id = body.get("request_id")
            if not isinstance(request_id, str) or not REQUEST_PATTERN.fullmatch(request_id):
                raise APIError(400, "请求编号无效。")
            row = store.capture(request_id, text)
            if row["text"] != text:
                raise APIError(409, "请求编号已用于另一段文字。")
            self.server.worker.wake.set()
            return self.respond(202, store.capture_status(row["id"]))
        if path == "/api/captures" and method == "GET":
            return self.respond(200, store.outstanding())
        capture = re.fullmatch(r"/api/captures/([1-9][0-9]{0,17})(/retry|/organize|/delete)?", path)
        if capture:
            capture_id = int(capture[1])
            status = store.capture_status(capture_id)
            if not status:
                raise APIError(404, "这条录入不存在。")
            if method == "GET" and not capture[2]:
                return self.respond(200, status)
            if method == "POST" and capture[2] == "/organize" and self._is_batch_mode():
                if not store.prioritize(capture_id) and status["state"] != "processing":
                    raise APIError(409, "这条录入已离开等待队列，请刷新。")
                self.server.worker.wake.set()
                return self.respond(202, store.capture_status(capture_id))
            if method == "POST" and capture[2] == "/retry":
                if not store.retry(capture_id, priority=self._is_batch_mode()):
                    raise APIError(409, "只有整理失败的录入可以重试。")
                self.server.worker.wake.set()
                return self.respond(202, store.capture_status(capture_id))
            if (method == "POST" and capture[2] == "/delete") or (method == "DELETE" and not capture[2]):
                if not store.delete_capture(capture_id):
                    raise APIError(409, "只有整理失败的录入可以删除。")
                return self.respond(200, {"ok": True, "id": capture_id})
        if path == "/api/items" and method == "GET":
            filters, before = list_filters(url.query)
            rows = store.items(filters, before)
            last = rows[49] if len(rows) > 50 else None
            next_page = f'{last["received_at"]},{last["id"]}' if last else None
            return self.respond(200, {"items": rows[:50], "next": next_page})
        if path == "/api/items" and method == "POST":
            body = self.body()
            kind = body.get("kind", "idea")
            if kind not in KINDS:
                raise APIError(400, "类型无效。")
            title = clean_text(body.get("title"), "标题", 120)
            details = clean_text(body.get("details", ""), "说明", 3000, allow_empty=True)
            item, sync_version = store.create_item(kind, title, details)
            return self.respond(201, {"ok": True, "item": item, "sync_version": sync_version})
        source = re.fullmatch(r"/api/items/([1-9][0-9]{0,17})/sources", path)
        if source and method == "GET":
            try:
                value = parse_qs(url.query, max_num_fields=4).get("before", [""])[-1]
                if value and not re.fullmatch(r"[1-9][0-9]{0,17}", value):
                    raise ValueError
                before = int(value) if value else None
            except ValueError:
                raise APIError(400, "分页格式不正确。") from None
            entries = store.sources(int(source[1]), before)
            if entries is None:
                raise APIError(404, "该条目不存在。")
            return self.respond(200, {"sources": entries[:20], "next": entries[19]["id"] if len(entries) > 20 else None})
        item_update = re.fullmatch(r"/api/items/([1-9][0-9]{0,17})(/update)?", path)
        if item_update and ((method == "PATCH" and not item_update[2]) or (method == "POST" and item_update[2])):
            edits = self._parse_edits(self.body())
            updated, sync_version = store.update(int(item_update[1]), edits)
            if updated is None:
                raise APIError(404, "该条目不存在。")
            return self.respond(200, {"ok": True, "item": updated, "sync_version": sync_version})
        item_delete = re.fullmatch(r"/api/items/([1-9][0-9]{0,17})(/delete)?", path)
        if item_delete and ((method == "DELETE" and not item_delete[2]) or (method == "POST" and item_delete[2])):
            item_id = int(item_delete[1])
            sync_version = store.delete(item_id)
            if sync_version is None:
                raise APIError(404, "该条目不存在。")
            return self.respond(200, {"ok": True, "id": item_id, "sync_version": sync_version})
        raise APIError(404, "页面不存在。")


def backup_database(source, destination):
    destination = Path(destination).absolute()
    handle, name = tempfile.mkstemp(prefix=".thought-todo-", dir=destination.parent)
    os.close(handle)
    temporary = Path(name)
    try:
        with closing(sqlite3.connect(source.as_uri() + "?mode=ro", uri=True)) as original:
            with closing(sqlite3.connect(temporary)) as snapshot:
                original.backup(snapshot)
                if snapshot.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                    raise RuntimeError("备份完整性检查失败")
        # Publish only a complete snapshot and preserve any previous backup.
        os.link(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)


def run():
    parser = argparse.ArgumentParser()
    commands = parser.add_mutually_exclusive_group()
    commands.add_argument("--hash-password", action="store_true")
    commands.add_argument("--backup", metavar="PATH")
    args = parser.parse_args()
    if args.hash_password:
        password = getpass.getpass("设置个人密码：").strip()
        if not 12 <= len(password) <= 256:
            parser.error("密码需为 12–256 个字符")
        if password != getpass.getpass("再次输入密码：").strip():
            parser.error("两次输入的密码不同")
        salt = secrets.token_bytes(16)
        print(salt.hex() + "$" + password_hash(password, salt))
        return

    path = Path(os.environ.get("TODO_DB", "private/todo.sqlite3")).resolve()
    if args.backup:
        try:
            backup_database(path, args.backup)
        except (OSError, sqlite3.Error, RuntimeError) as exc:
            parser.exit(1, f"无法备份数据库：{exc}\n")
        return

    origin = os.environ.get("TODO_ORIGIN", "http://127.0.0.1:8767").rstrip("/")
    url = urlsplit(origin)
    if url.path or url.query or url.fragment or url.username or not url.hostname:
        parser.error("TODO_ORIGIN 必须是完整网站来源，不能带路径")
    if url.scheme != "https" and not (url.scheme == "http" and url.hostname in {"127.0.0.1", "localhost"}):
        parser.error("公网入口须使用 HTTPS")
    password = os.environ.get("TODO_PASSWORD_HASH", "").strip()
    api_key = os.environ.get("TODO_API_KEY", "").strip()
    if not password and not api_key:
        parser.error("请配置 TODO_API_KEY 或 TODO_PASSWORD_HASH")
    os.umask(0o077)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with path.with_suffix(path.suffix + ".lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            parser.error("此数据库已经由另一服务实例使用")
        store = Store(path)
        provider = os.environ.get("TODO_ORGANIZER", "siliconflow")
        if provider == "agy":
            model = os.environ.get("TODO_AGY_MODEL", "").strip()
            if not model:
                parser.error("请配置 TODO_AGY_MODEL，避免自动选择高消耗模型")
            cli = Antigravity(
                os.environ.get("TODO_AGY_BIN", "agy"), model,
                os.environ.get("TODO_AGY_HOME", str(path.parent / "agy-home")),
                os.environ.get("TODO_AGY_EFFORT", "low"),
            )
            try:
                interval = int(os.environ.get("TODO_AGY_BATCH_INTERVAL", "43200"))
                daily_calls = int(os.environ.get("TODO_AGY_DAILY_CALLS", "4"))
                daily_tokens = int(os.environ.get("TODO_AGY_DAILY_TOKENS", "120000"))
                if min(interval, daily_calls, daily_tokens) < 1:
                    raise ValueError("整理间隔、次数和 token 上限都必须是正整数")
                cli.prepare()
            except (OSError, ValueError, TypeError, AttributeError) as exc:
                parser.error(f"Antigravity CLI 配置无效：{exc}")
            worker = BatchWorker(store, cli, interval, daily_calls, daily_tokens)
            organize = None
            organize_note = None
        elif provider == "remote":
            try:
                interval = int(os.environ.get("TODO_AGY_BATCH_INTERVAL", "1"))
                daily_calls = int(os.environ.get("TODO_AGY_DAILY_CALLS", "12"))
                daily_tokens = int(os.environ.get("TODO_AGY_DAILY_TOKENS", "180000"))
                stale_after = int(os.environ.get("TODO_WORKER_STALE_SECONDS", "300"))
                fallback_after = int(os.environ.get("TODO_FALLBACK_AFTER_SECONDS", "180"))
                if min(interval, daily_calls, daily_tokens, stale_after) < 1 or fallback_after < 0:
                    raise ValueError("整理间隔、次数、token 上限和超时阈值必须有效")
            except ValueError as exc:
                parser.error(f"远端整理模式配置无效：{exc}")
            sf_key = os.environ.get("SILICONFLOW_API_KEY", "").strip()
            fallback_organize = None
            fallback_note = None
            if sf_key and fallback_after > 0:
                base_url = os.environ.get("SILICONFLOW_BASE_URL", "https://api.siliconflow.cn/v1").rstrip("/")
                sf_model = os.environ.get("SILICONFLOW_MODEL", MODEL)
                fallback_organize = siliconflow(sf_key, base_url, sf_model)
                fallback_note = siliconflow_note(sf_key, base_url, sf_model)
            fallback_on_error = os.environ.get("TODO_FALLBACK_ON_ERROR", "1").strip() not in ("0", "false", "False")
            worker = RemoteWorker(
                store, interval, daily_calls, daily_tokens,
                stale_after=stale_after,
                fallback_organize=fallback_organize,
                fallback_after=fallback_after,
                fallback_on_error=fallback_on_error,
                fallback_note=fallback_note,
            )
            organize = None
            organize_note = None
        elif provider == "siliconflow":
            key = os.environ.get("SILICONFLOW_API_KEY")
            base_url = os.environ.get("SILICONFLOW_BASE_URL", "https://api.siliconflow.cn/v1").rstrip("/")
            sf_model = os.environ.get("SILICONFLOW_MODEL", MODEL)
            organize = siliconflow(key, base_url, sf_model)
            organize_note = siliconflow_note(key, base_url, sf_model)
            worker = None
        else:
            parser.error("TODO_ORGANIZER 只能是 agy、remote 或 siliconflow")
        worker_key = os.environ.get("TODO_WORKER_KEY", "").strip()
        with AppServer(("127.0.0.1", int(os.environ.get("TODO_PORT", "8767"))),
                       store, origin, password, organize, api_key=api_key, worker=worker,
                       worker_key=worker_key, organize_note=organize_note) as server:
            server.worker.start()
            logging.warning("随手待办服务已启动，监听 127.0.0.1:%s", server.server_port)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
            finally:
                server.worker.stop()
                server.worker.join(timeout=70 if worker else 50)


if __name__ == "__main__":
    run()
