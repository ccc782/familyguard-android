#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""FamilyGuard Phase 1 public relay server (Python 3.10+ stdlib only).

Blind AES-GCM ciphertext relay: SQLite WAL persistence, Bearer token auth,
idempotent send, ACK-based at-least-once delivery, Condition long-poll with
same-member supersede, in-memory presence, per-IP token bucket and optional TLS.
"""

from __future__ import annotations

import argparse
import hmac
import json
import os
import re
import secrets
import socket
import sqlite3
import ssl
import sys
import threading
import time
import traceback
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
MSG_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
ENC_RE = re.compile(r"^[A-Za-z0-9+/=]+:[A-Za-z0-9+/=]+$")

MAX_BODY_BYTES = 128000
MAX_POLL_WAIT_SEC = 25
MAX_ACK_IDS = 200
MAX_PRESENCE_IDS = 50
MAX_POLL_RETURN = 20
SWEEP_INTERVAL_SEC = 30.0

DEFAULTS = {
    "host": "0.0.0.0",
    "port": 18770,
    "relay_tokens": [],
    "allowed_family_ids": [],
    "prefix": "",
    "cert_file": "",
    "key_file": "",
    "db": "data/relay.db",
    "max_message_enc_chars": 64000,
    "max_pending_per_target": 100,
    "max_pending_total": 20000,
    "online_timeout_ms": 60000,
    "max_ttl_sec": 3600,
    "rate_limit_per_sec": 20.0,
    "rate_limit_burst": 60,
}


def now_ms() -> int:
    return int(time.time() * 1000)


def is_int(v) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


class ApiError(Exception):
    def __init__(self, status: int, code: str):
        super().__init__(code)
        self.status = status
        self.code = code


class RateLimiter:
    """Per-key token bucket; time_func injectable for deterministic unit tests."""

    def __init__(self, rate: float = 20.0, burst: int = 60, time_func=time.monotonic):
        self.rate = float(rate)
        self.burst = float(burst)
        self.time_func = time_func
        self._lock = threading.Lock()
        self._buckets: dict[str, list[float]] = {}

    def allow(self, key: str) -> bool:
        now = self.time_func()
        with self._lock:
            entry = self._buckets.get(key)
            if entry is None:
                tokens, last = self.burst, now
            else:
                tokens, last = entry
                tokens = min(self.burst, tokens + max(0.0, now - last) * self.rate)
            if tokens >= 1.0:
                self._buckets[key] = [tokens - 1.0, now]
                if len(self._buckets) > 65536:
                    cutoff = now - 3600.0
                    for k in [k for k, v in self._buckets.items() if v[1] < cutoff]:
                        self._buckets.pop(k, None)
                return True
            self._buckets[key] = [tokens, now]
            return False


class RelayStore:
    """Single sqlite connection serialized by one RLock shared with Condition.

    Long-poll cond.wait() releases the lock so concurrent sends/polls proceed;
    writes and SELECT-before-ACK ordering stay atomic with respect to each other.
    """

    def __init__(
        self,
        db_path: str,
        max_pending_per_target: int = 100,
        max_pending_total: int = 20000,
        max_ttl_sec: int = 3600,
        online_timeout_ms: int = 60000,
        max_message_enc_chars: int = 64000,
        now_func=None,
        max_per_target: int | None = None,
        max_global: int | None = None,
    ):
        if max_per_target is not None:
            max_pending_per_target = max_per_target
        if max_global is not None:
            max_pending_total = max_global
        self.db_path = db_path
        self.max_pending_per_target = max_pending_per_target
        self.max_pending_total = max_pending_total
        self.max_ttl_sec = max_ttl_sec
        self.online_timeout_ms = online_timeout_ms
        self.max_message_enc_chars = max_message_enc_chars
        self.now_func = now_func
        self.lock = threading.RLock()
        self.cond = threading.Condition(self.lock)
        self.presence: dict[tuple[str, str], int] = {}
        self.active_polls: dict[tuple[str, str], object] = {}
        self._last_sweep = 0.0
        self._last_presence_prune = time.monotonic()
        self._closed = False

        if db_path != ":memory:":
            parent = os.path.dirname(os.path.abspath(db_path))
            os.makedirs(parent, exist_ok=True)
        self.conn = sqlite3.connect(db_path, check_same_thread=False, timeout=30.0)
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS messages(
              family_id TEXT NOT NULL,
              target_id TEXT NOT NULL,
              msg_id TEXT NOT NULL,
              enc TEXT NOT NULL,
              sent_at_ms INTEGER NOT NULL,
              expires_at_ms INTEGER NOT NULL,
              PRIMARY KEY(family_id,target_id,msg_id),
              CHECK(expires_at_ms>sent_at_ms)
            ) WITHOUT ROWID;
            CREATE INDEX IF NOT EXISTS idx_family_target_exp_sent
              ON messages(family_id,target_id,expires_at_ms,sent_at_ms);
            """
        )
        self.conn.commit()
        with self.cond:
            self._cleanup_expired_locked(now_ms())

    def _now(self) -> int:
        return self.now_func() if self.now_func is not None else now_ms()

    def _cleanup_expired_locked(self, now: int) -> None:
        self.conn.execute("DELETE FROM messages WHERE expires_at_ms <= ?", (now,))
        self.conn.commit()
        self._last_sweep = time.monotonic()

    def sweep_if_due(self, force: bool = False) -> None:
        if force or (time.monotonic() - self._last_sweep) >= SWEEP_INTERVAL_SEC:
            with self.cond:
                self._cleanup_expired_locked(self._now())

    def send(self, family_id: str, target_id: str, msg_id: str, ttl_sec: int, enc: str) -> dict:
        with self.cond:
            now = self._now()
            if (time.monotonic() - self._last_sweep) >= SWEEP_INTERVAL_SEC:
                self._cleanup_expired_locked(now)
            # 仅未过期记录占用配额与幂等；已过期的同 key 视为新消息覆盖
            row = self.conn_row(now, family_id, target_id, msg_id)
            if row is not None:
                return {"ok": True, "msgId": msg_id, "duplicated": True, "expiresAtMs": row}

            self.conn.execute(
                "DELETE FROM messages WHERE family_id=? AND target_id=? AND msg_id=? AND expires_at_ms<=?",
                (family_id, target_id, msg_id, now),
            )
            t_cnt = self.conn.execute(
                "SELECT COUNT(*) FROM messages WHERE family_id=? AND target_id=? AND expires_at_ms>?",
                (family_id, target_id, now),
            ).fetchone()[0]
            if t_cnt >= self.max_pending_per_target:
                raise ApiError(429, "queue_full")
            g_cnt = self.conn.execute(
                "SELECT COUNT(*) FROM messages WHERE expires_at_ms>?", (now,)
            ).fetchone()[0]
            if g_cnt >= self.max_pending_total:
                raise ApiError(429, "queue_full")

            sent = now
            expires = now + ttl_sec * 1000
            self.conn.execute(
                "INSERT INTO messages(family_id,target_id,msg_id,enc,sent_at_ms,expires_at_ms) VALUES(?,?,?,?,?,?)",
                (family_id, target_id, msg_id, enc, sent, expires),
            )
            self.conn.commit()
            self.cond.notify_all()
            return {"ok": True, "msgId": msg_id, "duplicated": False, "expiresAtMs": expires}

    def conn_row(self, now: int, family_id: str, target_id: str, msg_id: str):
        r = self.conn.execute(
            "SELECT expires_at_ms FROM messages WHERE family_id=? AND target_id=? AND msg_id=? AND expires_at_ms>?",
            (family_id, target_id, msg_id, now),
        ).fetchone()
        return r[0] if r else None

    def _presence_view_locked(self, now: int, family_id: str, member_ids: list[str]) -> dict:
        out = {}
        for mid in member_ids:
            last = self.presence.get((family_id, mid))
            if last is not None:
                ago = max(0, now - last)
                out[mid] = {"online": (now - last <= self.online_timeout_ms), "lastSeenAgoMs": ago}
        return out

    def poll(
        self,
        family_id: str,
        member_id: str,
        wait_sec: int,
        ack_ids: list[str],
        presence_member_ids: list[str],
    ) -> dict:
        token = object()
        key = (family_id, member_id)
        deadline = time.monotonic() + wait_sec
        with self.cond:
            now = self._now()
            # poll 到达即刷新自己的在线时间（已通过上层鉴权）并顶替同成员旧长轮询
            self.presence[key] = now
            prev = self.active_polls.get(key)
            self.active_polls[key] = token
            if prev is not None:
                self.cond.notify_all()

            if ack_ids:
                # target_id 恒等于请求者 memberId：ACK 绝不删除发给别人的消息
                ph = ",".join("?" for _ in ack_ids)
                self.conn.execute(
                    f"DELETE FROM messages WHERE family_id=? AND target_id=? AND msg_id IN ({ph})",
                    [family_id, member_id, *ack_ids],
                )
                self.conn.commit()

            cutoff = now - 24 * 3600 * 1000
            if time.monotonic() - self._last_presence_prune > 3600.0:
                self.presence = {k: v for k, v in self.presence.items() if v >= cutoff}
                self._last_presence_prune = time.monotonic()

            while True:
                now = self._now()
                if self.active_polls.get(key) is not token:
                    return {
                        "ok": True,
                        "serverTimeMs": now,
                        "superseded": True,
                        "messages": [],
                        "presence": {},
                    }
                rows = self.conn.execute(
                    "SELECT msg_id,family_id,target_id,sent_at_ms,expires_at_ms,enc FROM messages "
                    "WHERE family_id=? AND target_id=? AND expires_at_ms>? "
                    "ORDER BY sent_at_ms, msg_id LIMIT ?",
                    (family_id, member_id, now, MAX_POLL_RETURN),
                ).fetchall()
                msgs = [
                    {
                        "msgId": r[0],
                        "familyId": r[1],
                        "targetId": r[2],
                        "sentAtMs": r[3],
                        "expiresAtMs": r[4],
                        "enc": r[5],
                    }
                    for r in rows
                ]
                remaining = deadline - time.monotonic()
                if msgs or wait_sec <= 0 or remaining <= 0:
                    return {
                        "ok": True,
                        "serverTimeMs": now,
                        "superseded": False,
                        "messages": msgs,
                        "presence": self._presence_view_locked(now, family_id, presence_member_ids),
                    }
                # 短 tick + notify_all 双保险：新消息立即唤醒，同时兜底轮询 superseded 状态
                self.cond.wait(timeout=min(remaining, 0.25))

    def presence_query(self, family_id: str, member_ids: list[str]) -> dict:
        with self.cond:
            now = self._now()
            # 只读查询：绝不更新查询者或任何成员的 presence 时间戳
            return self._presence_view_locked(now, family_id, member_ids)

    def close(self) -> None:
        with self.cond:
            if self._closed:
                return
            self._closed = True
            self.active_polls.clear()
            self.cond.notify_all()
            try:
                self.conn.close()
            except Exception:
                pass


class _ThreadingHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64


class RelayService:
    def __init__(self, config: dict, db_path: str | None = None, bind_host: str | None = None, bind_port: int | None = None):
        cfg = dict(DEFAULTS)
        cfg.update(config or {})
        # 兼容 design/task 文档中另一组字段命名（token/tls_cert/tls_key/db_path）
        if not cfg.get("relay_tokens"):
            single = cfg.get("token") or os.environ.get("FG_RELAY_TOKEN") or ""
            cfg["relay_tokens"] = [single] if single else []
        if not cfg.get("cert_file") and cfg.get("tls_cert"):
            cfg["cert_file"] = cfg["tls_cert"]
        if not cfg.get("key_file") and cfg.get("tls_key"):
            cfg["key_file"] = cfg["tls_key"]
        if db_path:
            cfg["db"] = db_path
        elif cfg.get("db_path") and not config.get("db"):
            cfg["db"] = cfg["db_path"]
        self.config = cfg
        tokens = [str(t) for t in cfg["relay_tokens"] if isinstance(t, str) and t]
        if not tokens:
            raise ValueError("relay_tokens 为空：请在配置中设置 relay_tokens 或设置环境变量 FG_RELAY_TOKEN")
        self.tokens = tokens
        self.allowed_family_ids = set(cfg.get("allowed_family_ids") or [])
        prefix = str(cfg.get("prefix") or "").strip()
        if prefix and not prefix.startswith("/"):
            prefix = "/" + prefix
        self.prefix = prefix.rstrip("/")
        self.cert_file = str(cfg.get("cert_file") or "")
        self.key_file = str(cfg.get("key_file") or "")
        if bool(self.cert_file) != bool(self.key_file):
            raise ValueError("cert_file 与 key_file 必须同时配置")
        self.is_tls = bool(self.cert_file and self.key_file)
        self.max_enc_chars = int(cfg["max_message_enc_chars"])
        self.max_ttl_sec = int(cfg["max_ttl_sec"])
        self.limiter = RateLimiter(float(cfg["rate_limit_per_sec"]), int(cfg["rate_limit_burst"]))

        self.store = RelayStore(
            cfg["db"],
            max_pending_per_target=int(cfg["max_pending_per_target"]),
            max_pending_total=int(cfg["max_pending_total"]),
            max_ttl_sec=self.max_ttl_sec,
            online_timeout_ms=int(cfg["online_timeout_ms"]),
            max_message_enc_chars=self.max_enc_chars,
        )
        host = bind_host if bind_host is not None else cfg["host"]
        port = bind_port if bind_port is not None else int(cfg["port"])
        self.httpd = _ThreadingHTTPServer((host, port), self._make_handler())
        self.httpd.daemon_threads = True
        self._httpd = self.httpd
        if self.is_tls:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(self.cert_file, self.key_file)
            self.httpd.socket = ctx.wrap_socket(self.httpd.socket, server_side=True)
        self._thread: threading.Thread | None = None

    def _make_handler(self):
        outer = self

        class Handler(BaseHTTPRequestHandler):
            server_version = "FamilyGuardRelay/1.0"
            protocol_version = "HTTP/1.1"
            # 读客户端请求行的 socket 超时（Slowloris 防护）；服务端 Condition 长轮询为本地等待不受影响
            timeout = 15

            def log_message(self, fmt, *args):
                pass

            def _send_json(self, status: int, payload: dict, close: bool = True):
                body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                self.end_headers()
                try:
                    self.wfile.write(body)
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass
                if close:
                    self.close_connection = True

            def _strip_prefix(self, raw_path: str):
                path = urllib.parse.urlsplit(raw_path).path
                if outer.prefix:
                    if path == outer.prefix:
                        return "/"
                    if path.startswith(outer.prefix + "/"):
                        return path[len(outer.prefix):]
                    # 根路径 /healthz 始终允许（便于探活），业务接口必须带 prefix
                    if path != "/healthz":
                        return None
                return path

            def _check_auth(self):
                hdr = self.headers.get("Authorization", "") or ""
                if not hdr.startswith("Bearer "):
                    raise ApiError(401, "unauthorized")
                supplied = hdr[7:].strip().encode("utf-8")
                # compare_digest 对非 ASCII str 会抛 TypeError，统一按 bytes 常量时间比对
                for tok in outer.tokens:
                    if hmac.compare_digest(supplied, tok.encode("utf-8")):
                        return
                raise ApiError(401, "unauthorized")

            def _check_family(self, family_id: str):
                if outer.allowed_family_ids and family_id not in outer.allowed_family_ids:
                    raise ApiError(403, "family_forbidden")

            def _read_json_body(self) -> dict:
                ct = (self.headers.get("Content-Type") or "").split(";")[0].strip().lower()
                if ct != "application/json":
                    raise ApiError(415, "unsupported_media_type")
                cl_raw = self.headers.get("Content-Length")
                if cl_raw is None:
                    raise ApiError(411, "length_required")
                try:
                    length = int(cl_raw)
                except ValueError:
                    raise ApiError(400, "bad_content_length")
                if length < 0 or length > MAX_BODY_BYTES:
                    # 提前拒绝超大包并直接关闭连接，不读完剩余字节避免阻塞
                    self.close_connection = True
                    raise ApiError(413, "body_too_large")
                try:
                    raw = self.rfile.read(length)
                except (TimeoutError, socket.timeout):
                    self.close_connection = True
                    raise ApiError(408, "request_timeout")
                except (ConnectionResetError, BrokenPipeError):
                    self.close_connection = True
                    raise ApiError(408, "client_disconnected")
                try:
                    obj = json.loads(raw.decode("utf-8"))
                except Exception:
                    raise ApiError(400, "bad_json")
                if not isinstance(obj, dict):
                    raise ApiError(400, "bad_json")
                return obj

            def do_GET(self):
                path = self._strip_prefix(self.path)
                if path is None:
                    return self._send_json(404, {"ok": False, "error": "not_found"})
                if path == "/healthz":
                    return self._send_json(200, {
                        "ok": True,
                        "service": "familyguard-relay",
                        "version": "1.0.0",
                        "timeMs": now_ms(),
                        "tls": outer.is_tls,
                    })
                return self._send_json(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                try:
                    path = self._strip_prefix(self.path)
                    if path is None or path not in ("/v1/send", "/v1/poll", "/v1/presence"):
                        return self._send_json(404, {"ok": False, "error": "not_found"})
                    if not outer.limiter.allow(self.client_address[0]):
                        raise ApiError(429, "rate_limited")
                    self._check_auth()
                    body = self._read_json_body()

                    if path == "/v1/send":
                        fam = body.get("familyId")
                        tgt = body.get("targetId")
                        mid = body.get("msgId")
                        ttl = body.get("ttlSec")
                        enc = body.get("enc")
                        if not isinstance(fam, str) or not ID_RE.match(fam):
                            raise ApiError(400, "invalid_field")
                        self._check_family(fam)
                        if not isinstance(tgt, str) or not ID_RE.match(tgt) or tgt == "*":
                            raise ApiError(400, "invalid_field")
                        if not isinstance(mid, str) or not MSG_RE.match(mid):
                            raise ApiError(400, "invalid_msg_id")
                        if not is_int(ttl) or ttl < 1 or ttl > outer.max_ttl_sec:
                            raise ApiError(400, "invalid_ttl")
                        if not isinstance(enc, str) or len(enc) < 1:
                            raise ApiError(400, "bad_enc")
                        if len(enc) > outer.max_enc_chars:
                            raise ApiError(400, "message_too_large")
                        if not ENC_RE.match(enc):
                            raise ApiError(400, "bad_enc")
                        resp = outer.store.send(fam, tgt, mid, ttl, enc)
                        return self._send_json(200, resp)

                    if path == "/v1/poll":
                        fam = body.get("familyId")
                        mid = body.get("memberId")
                        if not isinstance(fam, str) or not ID_RE.match(fam):
                            raise ApiError(400, "invalid_field")
                        self._check_family(fam)
                        if not isinstance(mid, str) or not ID_RE.match(mid) or mid == "*":
                            raise ApiError(400, "invalid_field")
                        w = body.get("waitSec", 0)
                        if not is_int(w):
                            raise ApiError(400, "invalid_wait_sec")
                        w = max(0, min(MAX_POLL_WAIT_SEC, w))
                        raw_acks = body.get("ackIds", [])
                        if raw_acks is None:
                            raw_acks = []
                        if not isinstance(raw_acks, list):
                            raise ApiError(400, "invalid_ack_ids")
                        if len(raw_acks) > MAX_ACK_IDS:
                            raise ApiError(400, "too_many_acks")
                        acks = []
                        for a in raw_acks:
                            if not isinstance(a, str) or not MSG_RE.match(a):
                                raise ApiError(400, "invalid_id")
                            acks.append(a)
                        raw_pm = body.get("presenceMemberIds", [])
                        if raw_pm is None:
                            raw_pm = []
                        if not isinstance(raw_pm, list):
                            raise ApiError(400, "invalid_presence_ids")
                        if len(raw_pm) > MAX_PRESENCE_IDS:
                            raise ApiError(400, "too_many_presence_ids")
                        pm = []
                        for m in raw_pm:
                            if not isinstance(m, str) or not ID_RE.match(m):
                                raise ApiError(400, "invalid_id")
                            pm.append(m)
                        resp = outer.store.poll(fam, mid, w, acks, pm)
                        return self._send_json(200, resp)

                    if path == "/v1/presence":
                        fam = body.get("familyId")
                        if not isinstance(fam, str) or not ID_RE.match(fam):
                            raise ApiError(400, "invalid_field")
                        self._check_family(fam)
                        raw_mids = body.get("memberIds")
                        if not isinstance(raw_mids, list):
                            raise ApiError(400, "invalid_presence_ids")
                        if len(raw_mids) > MAX_PRESENCE_IDS:
                            raise ApiError(400, "too_many_presence_ids")
                        mids = []
                        for m in raw_mids:
                            if not isinstance(m, str) or not ID_RE.match(m):
                                raise ApiError(400, "invalid_id")
                            mids.append(m)
                        pres = outer.store.presence_query(fam, mids)
                        return self._send_json(200, {"ok": True, "serverTimeMs": now_ms(), "presence": pres})

                    return self._send_json(404, {"ok": False, "error": "not_found"})
                except ApiError as e:
                    return self._send_json(e.status, {"ok": False, "error": e.code})
                except Exception:
                    traceback.print_exc()
                    return self._send_json(500, {"ok": False, "error": "internal_error"})

        return Handler

    def start_background(self) -> str:
        self._thread = threading.Thread(target=self.httpd.serve_forever, name="fg-relay-http", daemon=True)
        self._thread.start()
        host, port = self.httpd.server_address[:2]
        scheme = "https" if self.is_tls else "http"
        return f"{scheme}://{host}:{port}{self.prefix}"

    def stop(self) -> None:
        # 清空 active_polls 触发挂起 poll 立即返回，随后等待 handler 退出再关 sqlite
        with self.store.cond:
            self.store.active_polls.clear()
            self.store.cond.notify_all()
        try:
            self.httpd.shutdown()
        except Exception:
            pass
        try:
            self.httpd.server_close()
        except Exception:
            pass
        self.store.close()
        if self._thread is not None and self._thread.is_alive():
            self._thread.join(timeout=5.0)


def load_or_create_config(path: str, cli_overrides: dict) -> tuple[dict, bool, str | None]:
    generated = False
    generated_token = None
    base_dir = os.path.dirname(os.path.abspath(path))
    if os.path.exists(path):
        with open(path, "r", encoding="utf-8") as f:
            raw = json.load(f)
        if not isinstance(raw, dict):
            raise ValueError(f"配置文件不是 JSON 对象: {path}")
    else:
        raw = dict(DEFAULTS)
        raw["relay_tokens"] = [secrets.token_urlsafe(32)]
        generated_token = raw["relay_tokens"][0]
        os.makedirs(base_dir, exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(raw, f, ensure_ascii=False, indent=2)
        generated = True

    cfg = dict(DEFAULTS)
    cfg.update(raw)
    for k, v in cli_overrides.items():
        if v is not None:
            cfg[k] = v
    if not cfg.get("cert_file") and cfg.get("tls_cert"):
        cfg["cert_file"] = cfg["tls_cert"]
    if not cfg.get("key_file") and cfg.get("tls_key"):
        cfg["key_file"] = cfg["tls_key"]
    # 相对数据库路径相对于配置文件所在目录解析，避免从不同工作目录启动落到不同库
    if cfg["db"] != ":memory:" and not os.path.isabs(cfg["db"]):
        cfg["db"] = os.path.join(base_dir, cfg["db"])
    return cfg, generated, generated_token


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description="FamilyGuard public relay server")
    p.add_argument("--config", default="relay_config.json", help="配置文件路径（不存在则自动生成随机令牌）")
    p.add_argument("--host", default=None)
    p.add_argument("--port", type=int, default=None)
    p.add_argument("--token", default=None, help="追加/覆盖令牌（逗号分隔多个）")
    p.add_argument("--prefix", default=None)
    p.add_argument("--cert-file", "--cert", dest="cert_file", default=None)
    p.add_argument("--key-file", "--key", dest="key_file", default=None)
    p.add_argument("--db", default=None)
    args = p.parse_args(argv)

    overrides = {
        "host": args.host,
        "port": args.port,
        "prefix": args.prefix,
        "cert_file": args.cert_file,
        "key_file": args.key_file,
        "db": args.db,
    }
    if args.token:
        overrides["relay_tokens"] = [t.strip() for t in args.token.split(",") if t.strip()]
    overrides = {k: v for k, v in overrides.items() if v is not None}

    try:
        cfg, generated, generated_token = load_or_create_config(args.config, overrides)
        svc = RelayService(cfg)
    except (ValueError, OSError) as e:
        print(f"[FamilyGuard Relay] 启动失败（配置/证书/端口错误）: {e}", file=sys.stderr, flush=True)
        return 2

    host, port = svc.httpd.server_address[:2]
    scheme = "https" if svc.is_tls else "http"
    print("=" * 64)
    print(f"FamilyGuard Relay v1.0 启动成功 ({scheme})")
    print(f"监听地址: {scheme}://{host}:{port}{svc.prefix or ''}")
    bind_host = str(cfg.get("host") or host).strip().lower()
    if not svc.is_tls and bind_host not in ("127.0.0.1", "localhost", "::1"):
        print("[安全警告] 当前为明文 HTTP 且监听非回环地址，Bearer 令牌存在被网络嗅探风险！")
        print("           公网部署请配置 TLS（--cert-file/--key-file），或仅监听 127.0.0.1 后配合 Cloudflare Tunnel / Nginx HTTPS 使用。")
    print(f"URL prefix: {svc.prefix or '(无)'}   TLS: {'开启' if svc.is_tls else '关闭(HTTP)'}")
    print(f"数据库: {cfg['db']}")
    if generated and generated_token:
        print(f"已自动生成配置文件: {args.config}")
        print(f"本次随机生成的 Bearer 令牌（请复制填入 App「中继令牌」）: {generated_token}")
    else:
        shown = svc.tokens[0] if len(svc.tokens) == 1 else f"{len(svc.tokens)} 个令牌"
        print(f"令牌已加载: {shown}")
    print("按 Ctrl+C 停止服务")
    print("=" * 64, flush=True)

    try:
        svc.httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        svc.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
