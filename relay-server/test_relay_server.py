# -*- coding: utf-8 -*-
"""标准库 unittest：python -m unittest discover -s relay-server -v"""

import http.client
import importlib.util
import json
import os
import shutil
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SPEC = importlib.util.spec_from_file_location("relay_server", os.path.join(HERE, "relay_server.py"))
rs = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(rs)

TOKEN = "test_token_0123456789abcdef"
FAM = "F1"
ALICE = "MA"
BOB = "MB"


def mid(i):
    return "msg_%06d" % i


def enc(tag=""):
    return "AAAA%s:BBBB" % tag


class RelayHttpTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="fg_relay_test_")
        self.services = []
        self.svc = self._make_service()

    def _make_service(self, **overrides):
        cfg = {
            "host": "127.0.0.1",
            "port": 0,
            "relay_tokens": [TOKEN],
            "db": os.path.join(self.tmp, "db_%d.sqlite" % len(self.services)),
            "rate_limit_per_sec": 1000.0,
            "rate_limit_burst": 10000,
        }
        cfg.update(overrides)
        svc = rs.RelayService(cfg)
        svc.start_background()
        self.services.append(svc)
        return svc

    def tearDown(self):
        for svc in self.services:
            svc.stop()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def req(self, method, path, body=None, token=TOKEN, raw_body=None, ctype="application/json", extra_headers=None, svc=None):
        svc_obj = svc if svc is not None else self.svc
        host, port = svc_obj.httpd.server_address[:2]
        conn = http.client.HTTPConnection(host, port, timeout=15)
        try:
            headers = {}
            if ctype is not None:
                headers["Content-Type"] = ctype
            if token is not None:
                headers["Authorization"] = "Bearer " + token
            if extra_headers:
                headers.update(extra_headers)
            data = raw_body
            if data is None and body is not None:
                data = json.dumps(body).encode("utf-8")
            conn.request(method, path, body=data, headers=headers)
            resp = conn.getresponse()
            raw = resp.read()
            parsed = None
            try:
                parsed = json.loads(raw.decode("utf-8"))
            except Exception:
                pass
            hdrs = dict(resp.getheaders())
            return resp.status, parsed, hdrs
        finally:
            conn.close()

    def send_msg(self, target=ALICE, msgid=None, ttl=120, enc_text=None, fam=FAM, svc=None):
        return self.req("POST", "/v1/send", {
            "familyId": fam,
            "targetId": target,
            "msgId": msgid if msgid is not None else mid(1),
            "ttlSec": ttl,
            "enc": enc_text if enc_text is not None else enc(),
        }, svc=svc)

    def poll(self, member=ALICE, wait=0, acks=None, pm=None, fam=FAM, svc=None, token=TOKEN):
        return self.req("POST", "/v1/poll", {
            "familyId": fam,
            "memberId": member,
            "waitSec": wait,
            "ackIds": acks if acks is not None else [],
            "presenceMemberIds": pm if pm is not None else [],
        }, token=token, svc=svc)

    def test_healthz_and_auth(self):
        st, body, hdrs = self.req("GET", "/healthz", token=None)
        self.assertEqual(st, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["service"], "familyguard-relay")
        self.assertEqual(body["version"], "1.0.0")
        self.assertIsInstance(body["timeMs"], int)
        self.assertIs(body["tls"], False)
        self.assertEqual(hdrs.get("Cache-Control"), "no-store")

        for bad in (None, "wrong_token", "tokén"):
            for path, payload in [
                ("/v1/send_placeholder_never", None),
            ]:
                pass
            st_send = self.req("POST", "/v1/send", {
                "familyId": FAM, "targetId": ALICE, "msgId": mid(1), "enc": enc()
            }, token=bad)
            self.assertEqual(st_send[0], 401)
            self.assertEqual(st_send[1], {" " : 1} if False else {"ok": False, "error": "unauthorized"})
            self.assertEqual(self.poll(token=bad)[0], 401)
            self.assertEqual(self.req("POST", "/v1/presence", {"familyId": FAM, "memberIds": []}, token=bad)[0], 401)

    def test_03_idempotent_duplicate_and_limits(self):
        st, r1, _ = self.send_msg(msgid=mid(7), ttl=100)
        self.assertEqual(st, 200)
        time.sleep(0.05)
        st, r2, _ = self.send_msg(msgid=mid(7), ttl=200, enc_text="QUJEOQ==:REVGRw==")
        self.assertEqual(st, 200)
        self.assertTrue(r2["duplicated"])
        self.assertEqual(r2["expiresAtMs"], r1["expiresAtMs"])
        msgs = self.poll(ALICE)[1]["messages"]
        self.assertEqual(len(msgs), 1)
        self.assertEqual(msgs[0]["enc"], enc())

    def test_04_field_and_body_validation(self):
        base = {"familyId": FAM, "targetId": ALICE, "msgId": mid(1), "ttlSec": 60, "enc": enc()}
        for bad_ttl in (0, -1, 3601, 1.5, True, False, "30"):
            b = dict(base, ttlSec=bad_ttl)
            st, resp, _ = self.req("POST", "/v1/send", b)
            self.assertEqual((st, resp["error"]), (400, "invalid_ttl"), bad_ttl)

        for key, bad_val in [
            ("targetId", "*"), ("targetId", ""), ("targetId", "a" * 65), ("targetId", "a b"),
            ("familyId", ""), ("familyId", "a b"), ("msgId", "short"), ("msgId", "m" * 65),
            ("msgId", "bad.dot"), ("enc", "nocolon"), ("enc", "a b:cd"), ("enc", ""),
        ]:
            b = dict(base, **{key: bad_val})
            st, _, _ = self.req("POST", "/v1/send", b)
            self.assertEqual(st, 400, (key, bad_val))

        st, resp, _ = self.send_msg(enc_text="A" * 65000 + ":B")
        self.assertEqual((st, resp["error"]), (400, "message_too_large"))
        st, resp, _ = self.req("POST", "/v1/send", raw_body=b" " * 129000)
        self.assertEqual((st, resp["error"]), (413, "body_too_large"))
        # Content-Length alone > 128000 is rejected before reading body
        st, resp, _ = self.req("POST", "/v1/send", raw_body=b"", extra_headers={"Content-Length": "999999"})
        self.assertEqual(st, 413)

        st, resp, _ = self.req("POST", "/v1/send", raw_body=b"{}", ctype="text/plain")
        self.assertEqual((st, resp["error"]), (415, "unsupported_media_type"))
        st, resp, _ = self.req("POST", "/v1/send", raw_body=b"{broken")
        self.assertEqual((st, resp["error"]), (400, "bad_json"))
        st, resp, _ = self.req("POST", "/v1/send", raw_body=b"[1,2]")
        self.assertEqual((st, resp["error"]), (400, "bad_json"))

        # poll field limits and clamping
        self.assertEqual(self.req("POST", "/v1/poll", {"familyId": FAM, "memberId": ALICE, "waitSec": "5"})[0], 400)
        self.assertEqual(self.req("POST", "/v1/poll", {"familyId": FAM, "memberId": ALICE, "waitSec": True})[0], 400)
        self.assertEqual(self.poll(acks=[mid(i) for i in range(201)])[0], 400)
        self.assertEqual(self.poll(pm=["M%d" % i for i in range(51)])[0], 400)
        # waitSec > 25 clamped: send a message so it returns immediately anyway
        self.send_msg(msgid=mid(30))
        t0 = time.monotonic()
        st, p, _ = self.poll(ALICE, wait=999)
        self.assertEqual(st, 200)
        self.assertLess(time.monotonic() - t0, 2.0)
        self.assertEqual(self.req("POST", "/v1/presence", {"familyId": FAM, "memberIds": ["M%d" % i for i in range(51)]})[0], 400)
        self.assertEqual(self.req("POST", "/v1/presence", {"familyId": FAM, "memberIds": []})[1]["presence"], {})

    def test_05_family_allowlist(self):
        svc = self._make_service(allowed_family_ids=["F1"])
        self.assertEqual(self.send_msg(fam="F1", svc=svc)[0], 200)
        st, b, _ = self.send_msg(fam="F2", svc=svc)
        self.assertEqual((st, b["error"]), (403, "family_forbidden"))

    def test_06_long_poll_wakeup_and_supersede(self):
        result = {}
        t0 = time.monotonic()

        def waiter():
            t_start = time.monotonic()
            st, body, _ = self.poll(ALICE, wait=5)
            result["elapsed"] = time.monotonic() - t_start
            result["status"] = st
            result["body"] = body

        th = threading.Thread(target=waiter, daemon=True)
        th.start()
        time.sleep(0.3)
        self.assertEqual(self.send_msg(msgid=mid(50))[0], 200)
        th.join(timeout=4.0)
        self.assertFalse(th.is_alive())
        self.assertLess(result["elapsed"], 2.0)
        self.assertEqual(result["status"], 200)
        self.assertEqual([m["msgId"] for m in result["body"]["messages"]], [mid(50)])
        # cleanup ack
        self.poll(ALICE, acks=[mid(50)])

        # supersede: first long poll gets superseded=True quickly when second poll starts
        old_res = {}

        def old_waiter():
            old_res["resp"] = self.poll(ALICE, wait=10)

        old_th = threading.Thread(target=old_waiter, daemon=True)
        old_th.start()
        time.sleep(0.3)
        st2, p2, _ = self.poll(ALICE, wait=0)
        self.assertEqual(st2, 200)
        old_th.join(timeout=3.0)
        self.assertFalse(old_th.is_alive(), "old long poll was not superseded")
        self.assertTrue(old_res["resp"][1]["superseded"])
        self.assertEqual(old_res["resp"][1]["messages"], [])
        self.assertFalse(p2["superseded"])

    def test_07_persistence_across_restart(self):
        svc = self.svc
        db_path = svc.config["db"]
        self.assertEqual(self.send_msg(msgid=mid(70))[0], 200)
        svc.stop()
        svc2 = rs.RelayService({
            "host": "127.0.0.1", "port": 0, "relay_tokens": [TOKEN],
            "db": db_path, "rate_limit_per_sec": 1000.0, "rate_limit_burst": 1000,
        })
        svc2.start_background()
        self.services.append(svc2)
        st, body, _ = self.poll(ALICE, svc=svc2)
        self.assertEqual(st, 200)
        self.assertEqual([m["msgId"] for m in body["messages"]], [mid(70)])

    def test_08_presence_rules(self):
        _, p, _ = self.poll(ALICE, pm=[ALICE, "NeverSeen"])
        self.assertIn(ALICE, p["presence"])
        self.assertTrue(p["presence"][ALICE]["online"])
        self.assertNotIn("NeverSeen", p["presence"])
        self.assertNotIn(BOB, p["presence"])  # query self ALICE does not make BOB online

        # /v1/presence must NOT refresh caller's presence; caller not in map if never polled
        st, q, _ = self.req("POST", "/v1/presence", {"familyId": FAM, "memberIds": [BOB, ALICE]})
        self.assertEqual(st, 200)
        self.assertIn(ALICE, q["presence"])
        self.assertNotIn(BOB, q["presence"])

        # simulate 120s since ALICE last poll -> offline (online_timeout_ms=60000)
        with self.svc.store.cond:
            self.svc.store.presence[(FAM, ALICE)] = int(time.time() * 1000) - 120000
        _, q2, _ = self.req("POST", "/v1/presence", {"familyId": FAM, "memberIds": [ALICE]})
        self.assertFalse(q2["presence"][ALICE]["online"])
        self.assertGreaterEqual(q2["presence"][ALICE]["lastSeenAgoMs"], 120000)

    def test_09_rate_limiter_unit_and_integration(self):
        fake = [1000.0]
        rl = rs.RateLimiter(rate=20, burst=60, time_func=lambda: fake[0])
        self.assertEqual(rl.rate, 20)
        self.assertEqual(rl.burst, 60)
        self.assertTrue(all(rl.allow("1.2.3.4") for _ in range(60)))
        self.assertFalse(rl.allow("1.2.3.4"))
        self.assertTrue(rl.allow("5.6.7.8"))  # separate IP bucket
        fake[0] += 0.5
        self.assertTrue(all(rl.allow("1.2.3.4") for _ in range(10)))
        self.assertFalse(rl.allow("1.2.3.4"))

        # integration with tiny burst=3 rate=0.1
        svc = self._make_service(rate_limit_per_sec=0.1, rate_limit_burst=3)
        codes = [self.poll(ALICE, wait=0, svc=svc)[0] for _ in range(5)]
        self.assertIn(429, codes)
        # first 3 pass
        self.assertEqual(codes[:3], [200, 200, 200])

    def test_10_queue_full_limits_and_defaults(self):
        self.assertEqual(rs.DEFAULTS["max_pending_per_target"], 100)
        self.assertEqual(rs.DEFAULTS["max_pending_total"], 20000)
        self.assertEqual(rs.DEFAULTS["max_ttl_sec"], 3600)
        svc = self._make_service(max_pending_per_target=3, max_pending_total=5)
        for i in range(3):
            self.assertEqual(self.send_msg(target=ALICE, msgid=mid(i + 1), svc=svc)[0], 200)
        st, b, _ = self.send_msg(target=ALICE, msgid=mid(100), svc=svc)
        self.assertEqual((st, b["error"]), (429, "queue_full"))
        # duplicate existing msgId bypasses queue_full
        self.assertEqual(self.send_msg(target=ALICE, msgid=mid(1), svc=svc)[1]["duplicated"], True)
        # global cap = 5: add 2 to BOB, 3rd to BOB exceeds global 5
        self.assertEqual(self.send_msg(target=BOB, msgid=mid(11), svc=svc)[0], 200)
        self.assertEqual(self.send_msg(target=BOB, msgid=mid(12), svc=svc)[0], 200)

        self.assertEqual(self.send_msg(target=BOB, msgid=mid(12), svc=svc)[0], 200)
        st, b, _ = self.send_msg(target=BOB, msgid=mid(99), svc=svc)
        self.assertEqual((st, b["error"]), (429, "queue_full"))

    def test_11_expired_not_delivered_and_swept(self):
        store = self.svc.store
        now = int(time.time() * 1000)
        with store.cond:
            # direct insert of already-expired row (expires > sent satisfies CHECK)
            store.conn.execute(
                "INSERT INTO messages(family_id,target_id,msg_id,enc,sent_at_ms,expires_at_ms) VALUES(?,?,?,?,?,?)",
                (FAM, ALICE, "expired001", enc(), now - 10000, now - 1000),
            )
            store.conn.commit()
            row_cnt = store.conn.execute("SELECT COUNT(*) FROM messages WHERE msg_id='expired001'").fetchone()[0]
            self.assertEqual(row_cnt, 1)

        _, p, _ = self.poll(ALICE)
        self.assertEqual(p["messages"], [])
        # sweep removes expired rows
        store.sweep_if_due(force=True)
        with store.cond:
            row_cnt2 = store.conn.execute("SELECT COUNT(*) FROM messages WHERE msg_id='expired001'").fetchone()[0]
        self.assertEqual(row_cnt2, 0)

        # short ttl=1 message expires via store clock
        self.assertEqual(self.send_msg(msgid="shortttl01", ttl=1)[0], 200)
        with store.cond:
            store.conn.execute("UPDATE messages SET sent_at_ms=?, expires_at_ms=? WHERE msg_id='shortttl01'", (now - 2000, now - 5))
            store.conn.commit()
        self.assertEqual(self.poll(ALICE)[1]["messages"], [])

    def test_12_order_and_limit_20(self):
        # insert 25 rows with distinct sent_at_ms to verify ORDER BY sent_at_ms,msg_id LIMIT 20
        now = int(time.time() * 1000)
        with self.svc.store.cond:
            for i in range(25):
                self.svc.store.conn.execute(
                    "INSERT INTO messages(family_id,target_id,msg_id,enc,sent_at_ms,expires_at_ms) VALUES(?,?,?,?,?,?)",
                    (FAM, ALICE, "m_order_%03d" % (24 - i), enc(), now - i * 100, now + 60000),
                )
            self.svc.store.conn.commit()
        _, p, _ = self.poll(ALICE)
        msgs = p["messages"]
        self.assertEqual(len(msgs), 20)
        sent_list = [m["sentAtMs"] for m in msgs]
        self.assertEqual(sent_list, sorted(sent_list))
        # msgId with latest sent_at (24-i smallest? verify max sent_at present)

    def test_13_prefix_routing(self):
        svc = self._make_service(prefix="/fg")
        self.assertEqual(self.req("GET", "/fg/healthz", token=None, svc=svc)[0], 200)
        self.assertEqual(self.req("GET", "/healthz", token=None, svc=svc)[0], 200)
        st, b, _ = self.req("POST", "/fg/v1/send", {
            "familyId": FAM, "targetId": ALICE, "msgId": "prefixmsg01", "ttlSec": 60, "enc": enc()
        }, svc=svc)
        self.assertEqual(st, 200)
        st, p, _ = self.req("POST", "/fg/v1/poll", {
            "familyId": FAM, "memberId": ALICE, "waitSec": 0
        }, svc=svc)
        self.assertEqual(st, 200)
        self.assertEqual(len(p["messages"]), 1)
        self.assertEqual(self.req("POST", "/v1/send", {
            "familyId": FAM, "targetId": ALICE, "msgId": "prefixmsg02", "ttlSec": 60, "enc": enc()
        }, svc=svc)[0], 404)

    def test_14_auto_config_generation(self):
        cfg_path = os.path.join(self.tmp, "gen", "relay_config.json")
        cfg, generated, tok = rs.load_or_create_config(cfg_path, {"port": 19999})
        self.assertTrue(generated)
        self.assertIsNotNone(tok)
        self.assertTrue(len(tok) >= 32)
        self.assertEqual(cfg["port"], 19999)
        self.assertEqual(cfg["host"], "0.0.0.0")
        self.assertEqual(cfg["max_pending_total"], 20000)
        cfg2, gen2, _ = rs.load_or_create_config(cfg_path, {})
        self.assertFalse(gen2)
        self.assertEqual(cfg2["relay_tokens"][0], cfg["relay_tokens"][0])

    def test_15_tls_cert_and_key_must_pair(self):
        # 只给 cert_file 或只给 key_file 时必须拒绝启动，禁止静默降级明文 HTTP
        with self.assertRaises(ValueError):
            self._make_service(cert_file="only_cert.pem", key_file="")
        with self.assertRaises(ValueError):
            self._make_service(cert_file="", key_file="only_key.pem")
        # 同时给了两个但文件不存在：抛 OSError（ssl.FileNotFoundError），不静默降级
        with self.assertRaises(OSError):
            self._make_service(cert_file="/nonexistent/cert.pem", key_file="/nonexistent/key.pem")

    def test_16_main_exits_cleanly_on_bad_tls_config(self):
        cfg_path = os.path.join(self.tmp, "bad_tls_config.json")
        with open(cfg_path, "w", encoding="utf-8") as f:
            json.dump({
                "host": "127.0.0.1", "port": 0, "relay_tokens": [TOKEN],
                "cert_file": "only_cert.pem", "key_file": "", "db": os.path.join(self.tmp, "bad_tls.db")
            }, f)
        self.assertEqual(rs.main(["--config", cfg_path]), 2)


if __name__ == "__main__":
    unittest.main()
