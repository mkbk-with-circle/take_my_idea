"""Socket-free integration check of headless API, incremental sync, persistent queue and item editing."""
import io
import json
import sqlite3
import tempfile
import time
import unittest
from contextlib import closing
from datetime import datetime
from pathlib import Path
from unittest.mock import patch

from antigravity import Antigravity, BatchWorker, RemoteWorker
from main import AppServer, Handler, SHANGHAI, backup_database, password_hash
from organizer import MODEL, OrganizerError, siliconflow, validate_items
from store import HistoryChanged, Store

PASSWORD = "test-password-only"
ORIGIN = "https://todo.example.test"


class MemoryConnection:
    def __init__(self, request):
        self.request = io.BytesIO(request)
        self.response = bytearray()

    def makefile(self, *args):
        return self.request

    def sendall(self, value):
        self.response.extend(value)


def mock_organizer(text, received_at=None, candidates=()):
    if text == "失败样例":
        raise OrganizerError("测试失败")
    return [
        {"kind": "question", "title": "如何按日期查找？", "details": "按北京时间。"},
        {"kind": "idea", "title": "做一个记录工具", "details": "用语音记下原始想法。"},
    ]


class FlowTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.db_path = Path(directory.name) / "test.sqlite3"
        salt = bytes(16)
        with patch("socketserver.TCPServer.server_bind"), patch("socketserver.TCPServer.server_activate"):
            self.server = AppServer(
                ("127.0.0.1", 0), Store(self.db_path), ORIGIN,
                salt.hex() + "$" + password_hash(PASSWORD, salt), mock_organizer,
            )
        self.server.worker.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.worker.join, 5)
        self.addCleanup(self.server.worker.stop)

    def request(self, method, path, body=None, **headers):
        message = f"{method} {path} HTTP/1.0\r\n"
        if body is not None:
            content = body if isinstance(body, bytes) else json.dumps(body).encode()
            headers.setdefault("Content-Type", "audio/wav" if isinstance(body, bytes) else "application/json")
            message += f"Content-Length: {len(content)}\r\n"
        else:
            content = b""
        message += "".join(f"{key}: {value}\r\n" for key, value in headers.items()) + "\r\n"
        connection = MemoryConnection(message.encode() + content)
        Handler(connection, ("127.0.0.1", 0), self.server)
        head, payload = bytes(connection.response).split(b"\r\n\r\n", 1)
        response_headers = dict(line.split(": ", 1) for line in head.decode("latin1").splitlines()[1:])
        return int(head.split()[1]), response_headers, json.loads(payload) if "application/json" in response_headers["Content-Type"] else payload

    def wait_for(self, capture_id, auth, state):
        for _ in range(100):
            result = self.request("GET", f"/api/captures/{capture_id}", **auth)[2]
            if result.get("state") == state:
                return result
            time.sleep(.025)
        self.fail(f"capture did not reach {state}")

    def android_session(self):
        status, _, body = self.request("POST", "/api/android/login", {"password": PASSWORD})
        self.assertEqual(status, 200)
        return {"Authorization": "Bearer " + body["token"]}

    def test_no_public_web_pages_and_origin_rejected(self):
        for path in ("/", "/index.html", "/app.js", "/styles.css"):
            self.assertEqual(self.request("GET", path)[0], 404)
        self.assertEqual(self.request("POST", "/api/login", {"password": PASSWORD}, Origin=ORIGIN)[0], 403)
        self.assertEqual(self.request("POST", "/api/android/login", {"password": PASSWORD}, Origin=ORIGIN)[0], 403)
        self.assertEqual(self.request("GET", "/healthz")[2], {"ok": True})
        self.assertEqual(self.request("GET", "/api/items")[0], 401)
        self.assertEqual(self.request("GET", "/api/sync")[0], 401)
        mobile = self.android_session()
        self.assertEqual(self.request("GET", "/api/sync", Origin=ORIGIN, **mobile)[0], 403)
        self.assertEqual(self.request("GET", "/api/session", **mobile)[0], 200)

    def test_capture_sync_edit_and_delete(self):
        mobile = self.android_session()
        raw = {"text": "如何按日期查找？想做一个记录工具。", "request_id": "example-request-001"}
        status, _, capture = self.request("POST", "/api/captures", raw, **mobile)
        self.assertEqual(status, 202)
        self.assertEqual(self.request("POST", "/api/captures", raw, **mobile)[2]["id"], capture["id"])
        self.assertEqual(self.request("POST", "/api/captures", dict(raw, text="changed"), **mobile)[0], 409)
        self.assertEqual(self.wait_for(capture["id"], mobile, "done")["count"], 2)

        # Full sync from since=0
        status, _, full = self.request("GET", "/api/sync?since=0", **mobile)
        self.assertEqual(status, 200)
        self.assertTrue(full["full"])
        self.assertEqual(full["sync_version"], 2)
        self.assertEqual(full["pending_captures"], [])
        notes = full["items"]
        self.assertEqual([row["kind"] for row in notes], ["question", "idea"])
        self.assertEqual([row["resolved"] for row in notes], [0, 0])
        self.assertEqual([row["source_count"] for row in notes], [1, 1])

        # Incremental sync with no changes
        _, _, empty_delta = self.request("GET", f"/api/sync?since={full['sync_version']}", **mobile)
        self.assertFalse(empty_delta["full"])
        self.assertEqual(empty_delta["items"], [])

        # Query filters still work via /api/items
        today = datetime.fromtimestamp(notes[0]["received_at"], SHANGHAI).date().isoformat()
        self.assertEqual(len(self.request("GET", f"/api/items?from={today}&kind=question&q=%E6%97%A5", **mobile)[2]["items"]), 1)
        self.assertEqual(self.request("GET", "/api/items?from=2000-01-01", **mobile)[2]["items"], [])

        # Update via Android-compatible POST /api/items/{id}/update
        edits = {"title": "更新标题", "details": "补充说明", "kind": "idea", "resolved": True}
        status, _, updated_resp = self.request("POST", f"/api/items/{notes[0]['id']}/update", edits, **mobile)
        self.assertEqual(status, 200)
        self.assertEqual(updated_resp["item"]["title"], "更新标题")
        self.assertEqual(updated_resp["item"]["resolved"], 1)
        self.assertEqual(updated_resp["sync_version"], 3)

        # Incremental sync picks up the edit
        _, _, delta = self.request("GET", "/api/sync?since=2", **mobile)
        self.assertFalse(delta["full"])
        self.assertEqual(len(delta["items"]), 1)
        self.assertEqual(delta["items"][0]["title"], "更新标题")

        # Manual direct creation
        status, _, created = self.request(
            "POST", "/api/items", {"kind": "question", "title": "手动条目", "details": "本地直建"}, **mobile
        )
        self.assertEqual(status, 201)
        manual_id = created["item"]["id"]
        self.assertEqual(created["sync_version"], 4)

        # Soft-delete via Android-compatible POST /api/items/{id}/delete
        status, _, deleted = self.request("POST", f"/api/items/{manual_id}/delete", **mobile)
        self.assertEqual(status, 200)
        self.assertEqual(deleted["sync_version"], 5)

        # Incremental sync delivers tombstone; full sync omits deleted item
        _, _, del_delta = self.request("GET", "/api/sync?since=4", **mobile)
        self.assertEqual([(r["id"], r["deleted"]) for r in del_delta["items"]], [(manual_id, 1)])
        _, _, fresh_full = self.request("GET", "/api/sync?since=0", **mobile)
        self.assertNotIn(manual_id, [r["id"] for r in fresh_full["items"]])
        self.assertEqual(self.request("GET", f"/api/items/{manual_id}/sources", **mobile)[0], 404)

        # Logout revokes Bearer token
        self.assertEqual(self.request("POST", "/api/logout", **mobile)[0], 200)
        self.assertEqual(self.request("GET", "/api/sync", **mobile)[0], 401)

    def test_failure_keeps_text_for_retry_and_surfaces_in_sync(self):
        mobile = self.android_session()
        raw = {"text": "失败样例", "request_id": "example-request-002"}
        capture = self.request("POST", "/api/captures", raw, **mobile)[2]
        self.wait_for(capture["id"], mobile, "failed")
        synced = self.request("GET", "/api/sync?since=0", **mobile)[2]
        self.assertEqual(synced["pending_captures"][0]["text"], raw["text"])
        self.assertEqual(synced["pending_captures"][0]["state"], "failed")
        self.server.worker.organize = lambda *_: mock_organizer("successful retry")
        self.assertEqual(self.request("POST", f"/api/captures/{capture['id']}/retry", **mobile)[0], 202)
        self.wait_for(capture["id"], mobile, "done")
        synced = self.request("GET", "/api/sync?since=0", **mobile)[2]
        self.assertEqual(synced["pending_captures"], [])
        self.assertEqual(len(synced["items"]), 2)

    def test_sqlite_recovery_and_order(self):
        store = Store(Path(tempfile.mkdtemp(dir=self.db_path.parent)) / "restart.sqlite3")
        notes = [store.capture("test-request-" + str(i), "record") for i in range(52)]
        for n in notes[:51]:
            self.assertEqual(store.claim()["id"], n["id"])
            store.complete(n["id"], [{"kind": "question", "title": f"记录 {n['id']}", "details": ""}])
        self.assertEqual(store.claim()["id"], notes[-1]["id"])
        reopened = Store(store.path)
        self.assertEqual(reopened.claim()["id"], notes[-1]["id"])
        reopened.complete(notes[-1]["id"], mock_organizer("last"))
        page = reopened.items({})
        cursor = page[49]["received_at"], page[49]["id"]
        following = reopened.items({}, cursor)
        self.assertEqual(len(following), 3)
        self.assertTrue({item["id"] for item in page[:50]}.isdisjoint(item["id"] for item in following))
        self.assertEqual([item["kind"] for item in page[:2]], ["question", "idea"])

    def test_automatic_retry_is_bounded_and_creates_items_once(self):
        mobile = self.android_session()
        counts = {"短暂故障": 0, "持续故障": 0}

        def temporarily_unavailable(text, received_at, candidates):
            counts[text] += 1
            if text == "持续故障" or counts[text] < 3:
                raise OrganizerError("暂时不可用", transient=True)
            return mock_organizer("ok")

        self.server.worker.organize = temporarily_unavailable
        self.server.worker.retry_delays = (0, 0)
        for index, (text, ending) in enumerate((("短暂故障", "done"), ("持续故障", "failed"))):
            raw = {"text": text, "request_id": f"retry-request-00{index}"}
            capture = self.request("POST", "/api/captures", raw, **mobile)[2]
            self.wait_for(capture["id"], mobile, ending)
            self.assertEqual(counts[text], 3)
        self.assertEqual(len(self.request("GET", "/api/items", **mobile)[2]["items"]), 2)

    def test_old_database_migration_and_online_backup(self):
        legacy_path = self.db_path.parent / "legacy.sqlite3"
        with closing(sqlite3.connect(legacy_path)) as database, database:
            database.execute("""CREATE TABLE captures (
                id INTEGER PRIMARY KEY,request_id TEXT NOT NULL UNIQUE,text TEXT NOT NULL,
                received_at REAL NOT NULL,state TEXT NOT NULL,error TEXT
            )""")
            database.execute("""CREATE TABLE items (
                id INTEGER PRIMARY KEY,capture_id INTEGER NOT NULL,kind TEXT NOT NULL,
                title TEXT NOT NULL,details TEXT NOT NULL,resolved INTEGER NOT NULL DEFAULT 0
            )""")
            database.execute("INSERT INTO captures VALUES(1,'existing-request','已有录入',100,'done',NULL)")
            database.execute("INSERT INTO captures VALUES(2,'queued-request','待整理',101,'queued',NULL)")
            database.execute("INSERT INTO items VALUES(1,1,'idea','老条目','老说明',0)")
        legacy = Store(legacy_path)
        synced = legacy.sync(0)
        self.assertEqual(synced["sync_version"], 1)
        self.assertEqual(synced["items"][0]["revision"], 1)
        self.assertEqual(synced["items"][0]["updated_at"], 100)
        claim = legacy.claim()
        self.assertEqual(claim["attempts"], 1)
        legacy.schedule_retry(claim["id"], 120)
        self.assertIsNone(Store(legacy_path).claim())
        destination = self.db_path.parent / "snapshot.sqlite3"
        backup_database(legacy_path, destination)
        with closing(sqlite3.connect(destination)) as snapshot:
            self.assertEqual(snapshot.execute("SELECT text,attempts FROM captures WHERE id=2").fetchone(), ("待整理", 1))
        with self.assertRaises(FileExistsError):
            backup_database(legacy_path, destination)

    def test_history_reuses_item_and_bumps_sync_version(self):
        android = self.android_session()
        original = {"kind": "idea", "title": "在 H100 上测吞吐量", "details": "覆盖不同 batch size"}
        followup = {"kind": "idea", "title": "给 H100 吞吐实验补一组数据", "details": "增加 batch size 128"}
        variant = {"kind": "idea", "title": "在 H200 上测吞吐量", "details": "覆盖不同 batch size"}
        calls = []

        def with_history(text, received_at, candidates):
            calls.append(candidates)
            if text == "给 H100 的吞吐实验加一个 batch size":
                return [dict(followup, existing_id=candidates[0]["id"])]
            return [dict(variant if text == "在 H200 重做" else original, existing_id=None)]

        self.server.worker.organize = with_history
        raw_notes = ["记录 H100 吞吐量实验", "给 H100 的吞吐实验加一个 batch size", "在 H200 重做", "H100 原样再提交"]
        receipts = []
        for index, text in enumerate(raw_notes):
            status, _, capture = self.request("POST", "/api/captures",
                {"text": text, "request_id": f"history-example-{index}"}, **android)
            self.assertEqual(status, 202)
            receipts.append(self.wait_for(capture["id"], android, "done"))
        self.assertEqual(calls[0], [])
        self.assertEqual(calls[1][0]["title"], original["title"])
        self.assertEqual(calls[2][0]["updates"], [{"title": followup["title"], "details": followup["details"]}])
        self.assertEqual([(r["created_count"], r["reused_count"]) for r in receipts],
                         [(1, 0), (0, 1), (1, 0), (0, 1)])
        synced = self.request("GET", "/api/sync?since=0", **android)[2]
        items = synced["items"]
        self.assertEqual([record["title"] for record in items], [variant["title"], original["title"]])
        self.assertEqual(items[1]["source_count"], 3)
        item_path = f"/api/items/{items[1]['id']}/sources"
        self.assertEqual(self.request("GET", item_path)[0], 401)
        history = self.request("GET", item_path, **android)[2]["sources"]
        self.assertEqual([row["text"] for row in history], [raw_notes[3], raw_notes[1], raw_notes[0]])
        restart = self.db_path.parent / "history-copy.sqlite3"
        backup_database(self.db_path, restart)
        related = Store(restart).context("补充 H100 的线索")
        self.assertEqual(related[0]["updates"][0]["details"], "增加 batch size 128")

    def test_link_must_use_offered_id_and_current_kind(self):
        proposed = {"kind": "idea", "title": "更新", "details": "补一个条件", "existing_id": 11}
        candidates = [{"id": 11, "kind": "idea"}]
        self.assertEqual(validate_items(json.dumps({"items": [proposed]}), candidates), [proposed])
        for invalid in (dict(proposed, existing_id=12), dict(proposed, kind="question"),
                        dict(proposed, existing_id=True)):
            with self.assertRaises(ValueError):
                validate_items(json.dumps({"items": [invalid]}), candidates)
        with self.assertRaises(ValueError):
            validate_items(json.dumps({"items": [proposed, proposed]}), candidates)

    def test_concurrent_edit_rolls_back_new_items_from_stale_decision(self):
        store = Store(self.db_path.parent / "stale.sqlite3")
        original = {"kind": "idea", "title": "测试 H100", "details": ""}
        first = store.capture("history-stale-001", "first")
        store.claim()
        store.complete(first["id"], [original])
        snapshot = store.context("H100")
        existing_id = snapshot[0]["id"]
        second = store.capture("history-stale-002", "second")
        store.claim()
        store.update(existing_id, {"title": "改为测试 H200"})
        with self.assertRaises(HistoryChanged):
            store.complete(second["id"], [
                {"kind": "idea", "title": "测试 H800", "details": ""},
                dict(original, existing_id=existing_id),
            ], snapshot)
        self.assertEqual([r["title"] for r in store.items({})], ["改为测试 H200"])
        self.assertEqual(store.capture_status(second["id"])["state"], "processing")

    def test_static_api_key_without_password(self):
        static_key = "A" * 43
        db = self.db_path.parent / "apikey.sqlite3"
        with patch("socketserver.TCPServer.server_bind"), patch("socketserver.TCPServer.server_activate"):
            server = AppServer(("127.0.0.1", 0), Store(db), ORIGIN, "", mock_organizer, api_key=static_key)
        server.worker.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.worker.join, 5)
        self.addCleanup(server.worker.stop)
        old = self.server
        self.server = server
        try:
            self.assertEqual(self.request("POST", "/api/android/login", {"password": PASSWORD})[0], 404)
            self.assertEqual(self.request("GET", "/api/sync")[0], 401)
            self.assertEqual(self.request("GET", "/api/sync", Authorization="Bearer " + "B" * 43)[0], 401)
            auth = {"Authorization": "Bearer " + static_key}
            self.assertEqual(self.request("GET", "/api/session", **auth)[0], 200)
            self.assertEqual(self.request("GET", "/api/sync?since=0", **auth)[2]["sync_version"], 0)
        finally:
            self.server = old

    def test_server_has_no_audio_upload_route(self):
        auth = self.android_session()
        status, _, _ = self.request("POST", "/api/transcriptions", b"RIFF-test", **auth)
        self.assertEqual(status, 404)
        self.assertEqual(self.request("GET", "/api/items", **auth)[2]["items"], [])

    def test_siliconflow_request_and_schema(self):
        model_content = json.dumps({"items": [dict(row, existing_id=None) for row in mock_organizer("example")]})
        fake_response = io.BytesIO(json.dumps({"choices": [{"message": {"content": model_content}}]}).encode())
        with patch("urllib.request.build_opener") as builder:
            builder.return_value.open.return_value = fake_response
            organize = siliconflow("test-key", "https://api.siliconflow.cn/v1", MODEL)
            self.assertEqual(len(organize("一个问题和一个想法", 1, [])), 2)
            request = builder.return_value.open.call_args.args[0]
            self.assertEqual(request.full_url, "https://api.siliconflow.cn/v1/chat/completions")
            request_body = json.loads(request.data)
            self.assertEqual(request_body["model"], MODEL)
            message = json.loads(request_body["messages"][-1]["content"])
            self.assertEqual(message["record"], "一个问题和一个想法")
            self.assertEqual(message["candidates"], [])
            self.assertIn("+08:00", message["received_at"])
        with self.assertRaises(OrganizerError):
            siliconflow(None, "https://api.siliconflow.cn/v1", MODEL)("example", 1, [])

    def test_antigravity_cli_stream_json_batch_and_limits(self):
        home = self.db_path.parent / "agy-home"
        cli = Antigravity("agy", "gemini-flash-test", home, effort="low")
        cli.prepare()
        settings = json.loads((home / ".gemini" / "antigravity-cli" / "settings.json").read_text())
        self.assertIn("command(*)", settings["permissions"]["deny"])

        session_id = "c3b66b04-872b-4fbe-a3a4-058a026ef20a"
        claims = [
            {"id": 1, "text": "测一下 H100 吞吐量", "received_at": 1000.0},
            {"id": 2, "text": "顺便补一下 H100 吞吐测试的 batch size", "received_at": 1005.0},
        ]
        stream_out = "\n".join([
            json.dumps({"event": "init", "conversation_id": session_id}),
            json.dumps({
                "event": "result",
                "result": {
                    "conversation_id": session_id,
                    "status": "SUCCESS",
                    "usage": {"total_tokens": 3200},
                    "structured_output": {
                        "results": [
                            {"id": 1, "items": [{"kind": "idea", "title": "测 H100 吞吐", "details": "", "existing_id": None, "batch_ref": None}]},
                            {"id": 2, "items": [{"kind": "idea", "title": "补充 batch size", "details": "", "existing_id": None, "batch_ref": "1:0"}]},
                        ]
                    },
                },
            }),
        ])
        fake_proc = type("Proc", (), {"returncode": 0, "stdout": stream_out, "stderr": ""})()
        with patch("antigravity.subprocess.run", return_value=fake_proc) as mocked:
            tokens, sid, output, backoff = cli.run_batch(claims, [], None)
            self.assertEqual((tokens, sid, backoff), (3200, session_id, 0))
            self.assertEqual(len(output["results"]), 2)
            cmd = mocked.call_args.args[0]
            self.assertIn("--disable-slash-commands", cmd)
            self.assertIn("--effort", cmd)
            self.assertEqual(mocked.call_args.kwargs["env"]["HOME"], str(home.resolve()))

        # Test end-to-end BatchWorker with priority trigger and daily call cap.
        batch_db = self.db_path.parent / "agy-batch.sqlite3"
        batch_store = Store(batch_db)
        fake_org = type("FakeAgy", (), {"run_batch": lambda _s, c, cand, conv: (3200, session_id, output, 0)})()
        worker = BatchWorker(batch_store, fake_org, interval=43200, daily_calls=1, daily_tokens=50000)
        salt = bytes(16)
        with patch("socketserver.TCPServer.server_bind"), patch("socketserver.TCPServer.server_activate"):
            bserver = AppServer(
                ("127.0.0.1", 0), batch_store, ORIGIN,
                salt.hex() + "$" + password_hash(PASSWORD, salt), None, worker=worker,
            )
        self.addCleanup(bserver.server_close)
        old = self.server
        self.server = bserver
        try:
            auth = self.android_session()
            c1 = self.request("POST", "/api/captures", {"text": claims[0]["text"], "request_id": "agy-req-00000001"}, **auth)[2]
            c2 = self.request("POST", "/api/captures", {"text": claims[1]["text"], "request_id": "agy-req-00000002"}, **auth)[2]
            bserver.worker.start()
            self.addCleanup(bserver.worker.join, 5)
            self.addCleanup(bserver.worker.stop)
            self.assertEqual(self.wait_for(c1["id"], auth, "done")["created_count"], 1)
            self.assertEqual(self.wait_for(c2["id"], auth, "done")["reused_count"], 1)
            synced = self.request("GET", "/api/sync?since=0", **auth)[2]
            self.assertTrue(synced["batch_organizer"])
            self.assertEqual(len(synced["items"]), 1)
            self.assertEqual(synced["items"][0]["source_count"], 2)
        finally:
            self.server = old

    def test_remote_worker_claim_complete_fail_and_stale_recovery(self):
        api_key = "A" * 43
        worker_key = "W" * 43
        remote_db = self.db_path.parent / "remote.sqlite3"
        rstore = Store(remote_db)
        rworker = RemoteWorker(rstore, interval=1, daily_calls=5, daily_tokens=50000, stale_after=60)
        with patch("socketserver.TCPServer.server_bind"), patch("socketserver.TCPServer.server_activate"):
            rserver = AppServer(
                ("127.0.0.1", 0), rstore, ORIGIN, "", None,
                api_key=api_key, worker=rworker, worker_key=worker_key,
            )
        rserver.worker.start()
        self.addCleanup(rserver.server_close)
        self.addCleanup(rserver.worker.join, 5)
        self.addCleanup(rserver.worker.stop)
        old = self.server
        self.server = rserver
        try:
            phone = {"Authorization": "Bearer " + api_key}
            mac = {"Authorization": "Bearer " + worker_key}
            # Rejects unauthenticated or wrong key on /api/worker/claim
            self.assertEqual(self.request("POST", "/api/worker/claim", {})[0], 401)
            self.assertEqual(self.request("POST", "/api/worker/claim", {}, **phone)[0], 401)
            self.assertEqual(self.request("POST", "/api/worker/claim", {}, **mac)[2], {"batch": None})

            # Phone submits confirmed text
            c1 = self.request("POST", "/api/captures", {"text": "提醒明天提交报销单", "request_id": "rem-req-00000001"}, **phone)[2]
            status, _, claimed = self.request("POST", "/api/worker/claim", {}, **mac)
            self.assertEqual(status, 200)
            batch = claimed["batch"]
            self.assertEqual(len(batch["claims"]), 1)
            self.assertEqual(batch["claims"][0]["id"], c1["id"])

            # Simulate worker sleep/crash -> stale recovery re-queues capture
            with rstore.connection() as db:
                db.execute("UPDATE captures SET processing_since=? WHERE id=?", (time.time() - 600, c1["id"]))
            rstore.recover_stale_processing(stale_after=60)
            self.assertEqual(rstore.capture_status(c1["id"])["state"], "queued")

            # Re-claim and complete via /api/worker/complete
            with rstore.connection() as db:
                db.execute("UPDATE agy_state SET next_automatic=0 WHERE id=1")
            batch2 = self.request("POST", "/api/worker/claim", {}, **mac)[2]["batch"]
            self.assertIsNotNone(batch2)
            sid = "c3b66b04-872b-4fbe-a3a4-058a026ef20a"
            status, _, done = self.request("POST", "/api/worker/complete", {
                "run_id": batch2["run_id"],
                "claims": batch2["claims"],
                "candidates": batch2["candidates"],
                "tokens": 2100,
                "conversation": sid,
                "output": {
                    "results": [{
                        "id": c1["id"],
                        "items": [{"kind": "idea", "title": "提交报销单", "details": "明天完成", "existing_id": None, "batch_ref": None}],
                    }]
                },
            }, **mac)
            self.assertEqual(status, 200)
            self.assertTrue(done["ok"])
            synced = self.request("GET", "/api/sync?since=0", **phone)[2]
            self.assertTrue(synced["batch_organizer"])
            self.assertEqual(len(synced["items"]), 1)
            self.assertEqual(synced["items"][0]["title"], "提交报销单")
        finally:
            self.server = old

    def test_remote_worker_auto_fallback_when_offline_or_error(self):
        api_key = "A" * 43
        worker_key = "W" * 43
        fb_db = self.db_path.parent / "remote-fallback.sqlite3"
        fb_store = Store(fb_db)
        fb_calls = []

        def fake_fallback(text, received_at, candidates):
            fb_calls.append(text)
            return [{"kind": "idea", "title": "备用兜底：" + text[:10], "details": ""}]

        rworker = RemoteWorker(
            fb_store, interval=1, daily_calls=5, daily_tokens=50000, stale_after=60,
            fallback_organize=fake_fallback, fallback_after=1, fallback_on_error=True,
        )
        with patch("socketserver.TCPServer.server_bind"), patch("socketserver.TCPServer.server_activate"):
            rserver = AppServer(
                ("127.0.0.1", 0), fb_store, ORIGIN, "", None,
                api_key=api_key, worker=rworker, worker_key=worker_key,
            )
        rserver.worker.start()
        self.addCleanup(rserver.server_close)
        self.addCleanup(rserver.worker.join, 5)
        self.addCleanup(rserver.worker.stop)
        old = self.server
        self.server = rserver
        try:
            phone = {"Authorization": "Bearer " + api_key}
            mac = {"Authorization": "Bearer " + worker_key}
            # Case 1: Remote worker is offline (never polled) -> fallback completes aged capture automatically
            c1 = self.request("POST", "/api/captures", {"text": "远端离线兜底测试", "request_id": "fb-request-000001"}, **phone)[2]
            with fb_store.connection() as db:
                db.execute("UPDATE captures SET received_at=? WHERE id=?", (time.time() - 10, c1["id"]))
            rworker.wake.set()
            self.assertEqual(self.wait_for(c1["id"], phone, "done")["created_count"], 1)
            self.assertIn("远端离线兜底测试", fb_calls)

            # Case 2: Remote worker is online, claims capture, reports error -> immediate error fallback
            c2 = self.request("POST", "/api/captures", {"text": "远端地区报错兜底", "request_id": "fb-request-000002"}, **phone)[2]
            batch = self.request("POST", "/api/worker/claim", {}, **mac)[2]["batch"]
            self.assertIsNotNone(batch)
            health = self.request("GET", "/healthz")[2]
            self.assertTrue(health["remote_worker_online"])
            self.assertTrue(health["fallback_enabled"])
            self.assertEqual(self.request("POST", "/api/worker/fail", {
                "run_id": batch["run_id"],
                "claim_ids": [c2["id"]],
                "error": "Gemini 当前出口地区受限，请切换节点后重试。",
                "tokens": 0,
                "backoff": 0,
            }, **mac)[0], 200)
            self.assertEqual(self.wait_for(c2["id"], phone, "done")["created_count"], 1)
            self.assertIn("远端地区报错兜底", fb_calls)
        finally:
            self.server = old

    def test_transcript_notes_separate_from_todos_and_remote_flow(self):
        api_key = "A" * 43
        worker_key = "W" * 43
        ndb = self.db_path.parent / "notes.sqlite3"
        nstore = Store(ndb)
        nworker = RemoteWorker(nstore, interval=1, daily_calls=5, daily_tokens=50000, stale_after=60)
        with patch("socketserver.TCPServer.server_bind"), patch("socketserver.TCPServer.server_activate"):
            nserver = AppServer(
                ("127.0.0.1", 0), nstore, ORIGIN, "", None,
                api_key=api_key, worker=nworker, worker_key=worker_key,
            )
        nserver.worker.start()
        self.addCleanup(nserver.server_close)
        self.addCleanup(nserver.worker.join, 5)
        self.addCleanup(nserver.worker.stop)
        old = self.server
        self.server = nserver
        try:
            phone = {"Authorization": "Bearer " + api_key}
            mac = {"Authorization": "Bearer " + worker_key}
            # Submit ambient transcript note
            status, _, cap = self.request("POST", "/api/notes/organize", {
                "request_id": "note-request-000001",
                "time_range": "2026-12-07 22:10–22:25",
                "text": "[22:10:05] 讨论新实验方案，batch size 拟定 64 和 128。\n[22:24:30] 结论先在 H100 跑三轮对比吞吐。",
            }, **phone)
            self.assertEqual(status, 202)
            # Todo sync MUST NOT include note captures in pending_captures or items!
            todo_sync = self.request("GET", "/api/sync?since=0", **phone)[2]
            self.assertEqual(todo_sync["items"], [])
            self.assertEqual(todo_sync["pending_captures"], [])
            # Notes list shows it in pending_notes
            notes_before = self.request("GET", "/api/notes", **phone)[2]
            self.assertEqual(len(notes_before["pending_notes"]), 1)
            self.assertEqual(notes_before["notes"], [])

            # Remote worker claims note batch
            batch = self.request("POST", "/api/worker/claim", {}, **mac)[2]["batch"]
            self.assertEqual(batch["mode"], "note")
            self.assertEqual(len(batch["claims"]), 1)

            # Remote worker posts rich key-points note back
            status, _, done = self.request("POST", "/api/worker/complete", {
                "mode": "note",
                "run_id": batch["run_id"],
                "claims": batch["claims"],
                "candidates": [],
                "tokens": 1800,
                "output": {
                    "time_range": "2026-12-07 22:10–22:25",
                    "title": "H100 实验方案讨论纪要",
                    "summary": "讨论了新实验的 batch size 设置与对比计划，明确先在 H100 上完成三轮吞吐测试。",
                    "key_points": [
                        "[22:10] 实验参数初步确定：batch size 拟定对比 64 与 128 两组配置。",
                        "[22:24] 执行结论：优先在 H100 上跑满三轮对比吞吐量数据，确认稳定性后再扩展。",
                    ],
                },
            }, **mac)
            self.assertEqual(status, 200)
            self.assertTrue(done["ok"])

            # Verify note appears under /api/notes while /api/sync (todos) stays completely empty!
            todo_after = self.request("GET", "/api/sync?since=0", **phone)[2]
            self.assertEqual(todo_after["items"], [])
            notes_after = self.request("GET", "/api/notes", **phone)[2]
            self.assertEqual(notes_after["pending_notes"], [])
            self.assertEqual(len(notes_after["notes"]), 1)
            note = notes_after["notes"][0]
            self.assertEqual(note["time_range"], "2026-12-07 22:10–22:25")
            self.assertEqual(len(note["key_points"]), 2)

            # Source retrieval and deletion work
            src = self.request("GET", f"/api/notes/{note['id']}/source", **phone)[2]
            self.assertIn("batch size", src["text"])
            self.assertEqual(self.request("POST", f"/api/notes/{note['id']}/delete", {}, **phone)[0], 200)
            self.assertEqual(self.request("GET", "/api/notes", **phone)[2]["notes"], [])
        finally:
            self.server = old


if __name__ == "__main__":
    unittest.main(verbosity=2)
