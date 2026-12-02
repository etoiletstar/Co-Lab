#!/usr/bin/env python3
"""Co-Lab room snapshots and Web collaboration over HTTP using only Python and SQLite.

python colab_sync_server.py 8787
Set COLAB_TEAM_TOKENS to a JSON object keyed by member name. Each member needs
"token" and "role", and can optionally be restricted to a "rooms" array.
Use --invite ROOM ROLE to enable one-time invitations for self-registration.
Rooms with password authentication require a valid account session. Use HTTPS for remote
access, with the reverse proxy forwarding to the default loopback listener.
"""

import argparse
import getpass
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import sys
import time
import uuid
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock
from urllib.parse import unquote, urlparse

DB_PATH = os.environ.get("COLAB_DB_PATH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "colab_shared.db"))
ROLES = {"OWNER", "EDITOR", "VIEWER"}
TEAM = json.loads(os.environ.get("COLAB_TEAM_TOKENS", "{}"))
MAX_BODY = 8 * 1024 * 1024
ROOM_PATTERN = r"[A-Za-z0-9_-]{1,64}"
ACCOUNT_PATTERN = r"[a-z0-9_.-]{1,64}"
PASSWORD_ROUNDS = 600_000
SESSION_SECONDS = 7 * 24 * 60 * 60
INVITE_SECONDS = 7 * 24 * 60 * 60
LOGIN_LOCK = Lock()
LOGIN_ATTEMPTS = {}


def allow_auth_attempt(address):
    now = int(time.time())
    with LOGIN_LOCK:
        for key in [key for key, (expires, _) in LOGIN_ATTEMPTS.items() if expires <= now]:
            del LOGIN_ATTEMPTS[key]
        expires, attempts = LOGIN_ATTEMPTS.get(address, (now + 60, 0))
        if attempts >= 30 or (address not in LOGIN_ATTEMPTS and len(LOGIN_ATTEMPTS) >= 1024):
            return False
        LOGIN_ATTEMPTS[address] = (expires, attempts + 1)
        return True


def password_hash(password, salt):
    return hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PASSWORD_ROUNDS)


def session_hash(token):
    return hashlib.sha256(token.encode("utf-8")).digest()


def init_db():
    with closing(sqlite3.connect(DB_PATH)) as conn, conn:
        conn.executescript("""
            CREATE TABLE IF NOT EXISTS rooms (
                room_id TEXT PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0,
                snapshot_json TEXT NOT NULL, updated_at INTEGER NOT NULL, updated_by TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT, room_id TEXT NOT NULL, actor TEXT NOT NULL,
                role TEXT NOT NULL, action TEXT NOT NULL, detail TEXT NOT NULL, created_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS accounts (
                username TEXT PRIMARY KEY, actor TEXT NOT NULL UNIQUE, role TEXT NOT NULL,
                room_id TEXT NOT NULL, salt BLOB NOT NULL, password_hash BLOB NOT NULL
            );
            CREATE TABLE IF NOT EXISTS sessions (
                token_hash BLOB PRIMARY KEY, username TEXT NOT NULL, expires_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS room_members (
                username TEXT NOT NULL, room_id TEXT NOT NULL, PRIMARY KEY (username, room_id)
            );
            CREATE TABLE IF NOT EXISTS registration_invites (
                code_hash BLOB PRIMARY KEY, room_id TEXT NOT NULL, role TEXT NOT NULL, expires_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS disabled_accounts (username TEXT PRIMARY KEY);
            CREATE TABLE IF NOT EXISTS self_service_rooms (
                room_id TEXT PRIMARY KEY, owner_username TEXT NOT NULL, request_id TEXT NOT NULL,
                UNIQUE (owner_username, request_id)
            );
        """)


def set_account(username, actor, role, room, password):
    username, actor = username.lower().strip(), actor.strip()
    if (not re.fullmatch(ACCOUNT_PATTERN, username) or not 1 <= len(actor) <= 80
            or role not in ROLES or not re.fullmatch(ROOM_PATTERN, room) or not 12 <= len(password) <= 128):
        raise ValueError("账号配置无效，密码须为 12 至 128 个字符")
    salt = secrets.token_bytes(16)
    with closing(sqlite3.connect(DB_PATH)) as conn, conn:
        conn.execute("INSERT INTO accounts VALUES (?, ?, ?, ?, ?, ?) "
                     "ON CONFLICT(username) DO UPDATE SET actor=excluded.actor, role=excluded.role, "
                     "room_id=excluded.room_id, salt=excluded.salt, password_hash=excluded.password_hash",
                     (username, actor, role, room, salt, password_hash(password, salt)))
        conn.execute("DELETE FROM sessions WHERE username = ?", (username,))


def grant_room(username, room):
    with closing(sqlite3.connect(DB_PATH)) as conn, conn:
        if not re.fullmatch(ROOM_PATTERN, room) or not get_room(conn, room):
            raise ValueError("房间不存在")
        if not conn.execute("SELECT 1 FROM accounts WHERE username=?", (username,)).fetchone():
            raise ValueError("账号不存在")
        conn.execute("INSERT OR IGNORE INTO room_members VALUES (?, ?)", (username, room))


def create_invite(room, role):
    if not re.fullmatch(ROOM_PATTERN, room) or role not in ROLES:
        raise ValueError("房间号或角色无效")
    code = secrets.token_urlsafe(24)
    with closing(sqlite3.connect(DB_PATH)) as conn, conn:
        if not get_room(conn, room):
            raise ValueError("房间不存在")
        conn.execute("INSERT INTO registration_invites VALUES (?, ?, ?, ?)",
                     (session_hash(code), room, role, int(time.time()) + INVITE_SECONDS))
    return code


def get_room(conn, room_id):
    row = conn.execute(
        "SELECT revision, snapshot_json, updated_at, updated_by FROM rooms WHERE room_id = ?", (room_id,)
    ).fetchone()
    return dict(zip(("revision", "snapshot", "updatedAt", "updatedBy"), row)) if row else None


def save_room(conn, room_id, revision, snapshot, actor, role, action):
    now = int(time.time() * 1000)
    snapshot["revision"] = revision
    conn.execute("""
        INSERT INTO rooms(room_id, revision, snapshot_json, updated_at, updated_by)
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(room_id) DO UPDATE SET revision = excluded.revision,
            snapshot_json = excluded.snapshot_json, updated_at = excluded.updated_at, updated_by = excluded.updated_by
    """, (room_id, revision, json.dumps(snapshot, ensure_ascii=False, allow_nan=False), now, actor))
    conn.execute("""
        INSERT INTO audit_logs(room_id, actor, role, action, detail, created_at)
        VALUES (?, ?, ?, ?, ?, ?)
    """, (room_id, actor, role, action, f"rev={revision}", now))
    return now


def indexed(records):
    result = {record["id"]: record for record in records}
    if len(result) != len(records) or any(not isinstance(key, str) or not key for key in result):
        raise ValueError("记录 ID 无效或重复")
    return result


def decode_snapshot(raw):
    data = json.loads(raw)
    if data.get("schema") != 1 or not data.get("nodes") or not isinstance(data.get("activity"), list):
        raise ValueError("无效的 schema 1 快照")
    nodes = indexed(data["nodes"])
    if data.get("selectedId") not in nodes:
        raise ValueError("快照缺少有效选中节点")
    for node in nodes.values():
        if node["kind"] not in {"IDEA", "DISCUSSION", "DECISION", "TASK", "ARTIFACT"} or not node["title"].strip():
            raise ValueError("节点类型或标题无效")
        if node.get("parentId") is not None and node["parentId"] not in nodes:
            raise ValueError("来源节点不存在")
        if not all(isinstance(node[key], str) for key in ("title", "body", "author")):
            raise ValueError("节点文字字段无效")
        if not all(isinstance(node[key], (int, float)) and abs(node[key]) <= 3.4e38 for key in ("x", "y")):
            raise ValueError("节点坐标无效")
        indexed(node["comments"])
    for artifact in indexed(data["artifacts"]).values():
        if artifact["sourceNodeId"] not in nodes:
            raise ValueError("产物来源不存在")
    indexed(data.get("evidence", []))
    return data


def creator(node):
    return node.get("createdBy") or node["author"]


def comment_append(before, after, actor):
    if after[:len(before)] != before:
        return False
    return all(comment.get("author") == actor and isinstance(comment.get("text"), str) and comment["text"].strip()
               and isinstance(comment.get("createdAt"), int) for comment in after[len(before):])


def validate_rbac(old_data, new_data, actor, role):
    if role not in ROLES:
        return False, "未知角色"
    if role == "OWNER":
        return True, "OK"
    if old_data is None:
        return False, "仅项目管理员可初始化房间"

    protected = {"artifacts": [], "interval": "FIVE", "proposals": [], "runs": [], "inspected": {}, "receipts": []}
    if any(old_data.get(field, default) != new_data.get(field, default) for field, default in protected.items()):
        return False, "仅项目管理员可更改评审、巡检、产物或飞书回执"
    allowed = set(protected) | {"schema", "revision", "nodes", "evidence", "activity", "drafts", "pins", "layout", "selectedId"}
    if any(old_data.get(field) != new_data.get(field) for field in (old_data.keys() | new_data.keys()) - allowed):
        return False, "存在受保护的快照字段"

    old_nodes = indexed(old_data["nodes"])
    new_nodes = indexed(new_data["nodes"])
    removed = old_nodes.keys() - new_nodes.keys()
    added = new_nodes.keys() - old_nodes.keys()
    if role == "VIEWER" and (removed or added or old_data.get("evidence", []) != new_data.get("evidence", [])):
        return False, "只读访客仅可补充讨论"
    if any(creator(old_nodes[key]) != actor or old_nodes[key].get("pending") or old_nodes[key]["kind"] == "DECISION"
           for key in removed):
        return False, "协作成员不可删除他人的节点或评审决议"
    if any(creator(new_nodes[key]) != actor or new_nodes[key]["kind"] != "IDEA" or new_nodes[key].get("pending")
           or new_nodes[key].get("completed") or not comment_append([], new_nodes[key]["comments"], actor) for key in added):
        return False, "协作成员只能新增自己创建的观点"

    defaults = {"pending": False, "completed": False, "contentRevision": 0, "note": "", "dueDate": "",
                "parentId": None, "createdBy": None}
    for key in old_nodes.keys() & new_nodes.keys():
        old, new = old_nodes[key], new_nodes[key]
        if not comment_append(old["comments"], new["comments"], actor):
            return False, "讨论只允许以当前身份追加"
        delta = {field for field in (old.keys() | new.keys()) - {"comments"}
                 if old.get(field, defaults.get(field)) != new.get(field, defaults.get(field))}
        if role == "VIEWER" and delta:
            return False, "只读访客仅可补充讨论"
        if not delta:
            continue
        if old.get("parentId") in removed and new.get("parentId") == old_nodes[old["parentId"]].get("parentId"):
            delta.discard("parentId")
        if "createdBy" in delta and new.get("createdBy") == creator(old):
            delta.discard("createdBy")
        mutable = {"title", "body", "author", "x", "y", "completed", "contentRevision", "note", "dueDate"}
        if delta and (creator(old) != actor or creator(new) != actor or old["kind"] == "DECISION"
                      or old.get("pending") or not delta <= mutable):
            return False, "协作成员只能编辑自己的普通节点，评审由管理员处理"

    if role == "EDITOR":
        old_evidence = indexed(old_data.get("evidence", []))
        new_evidence = indexed(new_data.get("evidence", []))
        for key, old in old_evidence.items():
            if key not in new_evidence:
                return False, "仅项目管理员可删除证据"
            new = new_evidence[key]
            old_links = set(old.get("nodes", [])) - removed
            if ({k: v for k, v in old.items() if k != "nodes"} != {k: v for k, v in new.items() if k != "nodes"}
                    or not old_links <= set(new.get("nodes", []))):
                return False, "协作成员只能追加证据及其关联"
    return True, "OK"


WEB_HTML = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Co-Lab Spatial · 华为云团队实时协作端</title>
<style>
  body{margin:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:#0b1020;color:#eef2ff;padding:20px}
  .wrap{max-width:900px;margin:0 auto}
  .card{background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.15);border-radius:16px;padding:18px;margin-bottom:16px}
  h1{margin:0 0 8px;font-size:22px;color:#60a5fa}
  .row{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
  input,select,textarea{background:#0f172a;color:#fff;border:1px solid #334155;border-radius:10px;padding:10px;font-size:14px}
  button{background:#3b72ff;color:#fff;border:none;border-radius:10px;padding:10px 16px;font-weight:700;cursor:pointer}
  button:hover{opacity:.9}
  .node{background:rgba(255,255,255,.04);border-left:4px solid #3b72ff;border-radius:10px;padding:12px;margin-top:10px}
  .badge{display:inline-block;padding:2px 8px;border-radius:999px;font-size:12px;background:rgba(59,114,255,.25);color:#93c5fd;margin-right:8px}
  .muted{color:#94a3b8;font-size:12px}
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <h1>Co-Lab Spatial · 华为云共享数据库实时协作端</h1>
    <div class="row">
      房间号：<input id="room" value="colab-demo" style="width:140px"/>
      身份：
      <select id="role">
        <option value="OWNER|陈默">👑 陈默（项目管理员 · 全权限）</option>
        <option value="EDITOR|周野" selected>🛠️ 周野（协作成员 · 可新增/编辑自己）</option>
        <option value="VIEWER|林访客">👀 林访客（只读访客 · 仅评论）</option>
      </select>
      <input id="token" type="password" placeholder="成员令牌（正式部署）" autocomplete="off" />
      <button onclick="loadRoom()">🔄 刷新同步</button>
      <span id="status" class="muted">等待同步…</span>
    </div>
  </div>

  <div class="card">
    <h3 style="margin:0 0 10px">向 PICO 空间无限画布实时投递 Idea</h3>
    <div class="row" style="margin-bottom:8px">
      <input id="title" placeholder="输入 Idea 标题（会实时同步到 PICO 画布）" style="flex:1"/>
    </div>
    <textarea id="body" rows="2" placeholder="输入补充说明或现场观察…" style="width:100%;box-sizing:border-box;margin-bottom:8px"></textarea>
    <button onclick="sendIdea()">🚀 实时发送到 PICO 空间画布</button>
    <span id="msg" class="muted" style="margin-left:10px"></span>
  </div>

  <div class="card">
    <h3 style="margin:0 0 8px">当前共享画布节点（每 3 秒自动与 PICO 同步）</h3>
    <div id="nodes"></div>
  </div>
</div>
<script>
const initialRoom = new URLSearchParams(location.search).get('room');
if(initialRoom) document.getElementById('room').value = initialRoom;
function teamHeaders(){
  const [role, actor] = document.getElementById('role').value.split('|');
  const token = document.getElementById('token').value.trim();
  return {'Content-Type':'application/json','X-Colab-Role':role,'X-Colab-Actor':encodeURIComponent(actor),
    ...(token ? {'Authorization':'Bearer '+token} : {})};
}
async function loadRoom(){
  const room = document.getElementById('room').value.trim() || 'colab-demo';
  const r = await fetch('api/rooms/' + encodeURIComponent(room), {headers:teamHeaders()});
  if(!r.ok){ const err = await r.json(); document.getElementById('status').textContent = r.status === 404 ? '房间暂无数据（等待 PICO 端首次同步）' : err.message; document.getElementById('nodes').replaceChildren(); return; }
  const data = await r.json();
  document.getElementById('status').innerText = `已同步 rev=${data.revision} · 最近更新：${data.updatedBy}`;
  const snap = JSON.parse(data.snapshot);
  const box = document.getElementById('nodes');
  box.replaceChildren(...(snap.nodes || []).map(n => {
    const card = document.createElement('div');
    card.className = 'node';
    const kind = document.createElement('span');
    kind.className = 'badge';
    kind.textContent = n.kind;
    const title = document.createElement('b');
    title.textContent = n.title;
    const author = document.createElement('span');
    author.className = 'muted';
    author.textContent = ' · '+n.author+(n.pending ? ' ⏳待确认' : '');
    const body = document.createElement('div');
    body.style.cssText = 'margin-top:6px;font-size:13px;color:#cbd5e1';
    body.textContent = n.body || '';
    card.append(kind, title, author, body);
    return card;
  }));
}
async function sendIdea(){
  const room = document.getElementById('room').value.trim() || 'colab-demo';
  const [role, actor] = document.getElementById('role').value.split('|');
  const title = document.getElementById('title').value.trim();
  const body = document.getElementById('body').value.trim();
  if(!title) return;
  const r = await fetch('api/rooms/' + encodeURIComponent(room) + '/idea', {
    method:'POST',
    headers:teamHeaders(),
    body: JSON.stringify({title, body, actor, role})
  });
  const res = await r.json();
  document.getElementById('msg').innerText = res.message || (r.ok ? '发送成功' : '权限拒绝');
  if(r.ok){ document.getElementById('title').value=''; document.getElementById('body').value=''; loadRoom(); }
}
loadRoom();
setInterval(loadRoom, 3000);
</script>
</body>
</html>
"""


class CoLabHandler(BaseHTTPRequestHandler):
    def _send_json(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def error_json(self, code, message):
        self._send_json(code, {"ok": False, "message": message})

    def signed_in_member(self, conn):
        bearer = self.headers.get("Authorization", "")
        token = bearer[7:] if bearer.startswith("Bearer ") else ""
        if not token or len(token) > 512:
            return None
        return conn.execute(
            "SELECT username, actor, role, room_id FROM sessions JOIN accounts USING (username) "
            "WHERE token_hash=? AND expires_at>? AND username NOT IN (SELECT username FROM disabled_accounts)",
            (session_hash(token), int(time.time()))
        ).fetchone()

    @staticmethod
    def room_role(conn, member, room):
        username, _, role, home = member
        hosted = conn.execute("SELECT owner_username FROM self_service_rooms WHERE room_id=?", (room,)).fetchone()
        allowed = room == home or conn.execute("SELECT 1 FROM room_members WHERE username=? AND room_id=?",
                                               (username, room)).fetchone()
        if hosted:
            return "OWNER" if hosted[0] == username else "EDITOR" if allowed else None
        return role if allowed else None

    def identity(self, room, actor, role):
        if not isinstance(actor, str) or not actor.strip() or len(actor) > 80 or role not in ROLES:
            return False
        with closing(sqlite3.connect(DB_PATH)) as conn:
            if conn.execute("SELECT EXISTS(SELECT 1 FROM accounts) OR "
                            "EXISTS(SELECT 1 FROM registration_invites)").fetchone()[0]:
                member = self.signed_in_member(conn)
                return bool(member and member[1] == actor and self.room_role(conn, member, room) == role)
        if not TEAM:
            return True
        member = TEAM.get(actor)
        bearer = self.headers.get("Authorization", "")
        return (isinstance(member, dict) and bool(member.get("token")) and member.get("role") == role
                and ("rooms" not in member or room in member["rooms"])
                and hmac.compare_digest(bearer.encode("utf-8"), ("Bearer " + member["token"]).encode("utf-8")))

    def login(self, body):
        username, password = body.get("username"), body.get("password")
        if not isinstance(username, str) or not isinstance(password, str) or len(password) > 128:
            return self.error_json(400, "请输入有效的账号和密码")
        now = int(time.time())
        username = username.strip().lower()
        with closing(sqlite3.connect(DB_PATH)) as conn, conn:
            member = conn.execute("SELECT actor, role, room_id, salt, password_hash FROM accounts WHERE username=? "
                                  "AND username NOT IN (SELECT username FROM disabled_accounts)",
                                  (username,)).fetchone()
            salt, expected = member[3:] if member else (bytes(16), bytes(32))
            valid = hmac.compare_digest(password_hash(password, salt), expected)
            if not valid or member is None:
                return self.error_json(401, "账号或密码错误")
            token = secrets.token_urlsafe(32)
            conn.execute("DELETE FROM sessions WHERE expires_at <= ?", (now,))
            inserted = conn.execute("INSERT INTO sessions SELECT ?, username, ? FROM accounts "
                                    "WHERE username=? AND salt=? AND password_hash=? "
                                    "AND username NOT IN (SELECT username FROM disabled_accounts)",
                                    (session_hash(token), now + SESSION_SECONDS, username, salt, expected))
            if inserted.rowcount != 1:
                return self.error_json(401, "账号或密码错误")
        actor, role, room = member[:3]
        self._send_json(200, {"ok": True, "token": token, "actor": actor, "role": role, "roomId": room})

    def register(self, body):
        username, password, code = body.get("username"), body.get("password"), body.get("inviteCode", "")
        if not all(isinstance(value, str) for value in (username, password, code)):
            return self.error_json(400, "请输入账号和密码")
        username = username.strip().lower()
        code = code.strip()
        if not re.fullmatch(r"[a-z0-9_.-]{3,64}", username) or not 12 <= len(password) <= 128:
            return self.error_json(400, "账号须为 3 至 64 位字母、数字、点、短横线或下划线，密码至少 12 位")
        if code and not re.fullmatch(r"[A-Za-z0-9_-]{32}", code):
            return self.error_json(403, "邀请码无效、已使用或已过期")
        now = int(time.time())
        digest = session_hash(code) if code else None
        with closing(sqlite3.connect(DB_PATH, timeout=5)) as conn, conn:
            if digest and not conn.execute("SELECT 1 FROM registration_invites WHERE code_hash=? AND expires_at>?",
                                (digest, now)).fetchone():
                return self.error_json(403, "邀请码无效、已使用或已过期")
            salt = secrets.token_bytes(16)
            hashed = password_hash(password, salt)
            conn.execute("BEGIN IMMEDIATE")
            invite = conn.execute("SELECT room_id, role FROM registration_invites WHERE code_hash=? AND expires_at>?",
                                  (digest, int(time.time()))).fetchone()
            if digest and invite is None:
                return self.error_json(403, "邀请码无效、已使用或已过期")
            room, role = invite if invite else ("", "EDITOR")
            try:
                conn.execute("INSERT INTO accounts VALUES (?, ?, ?, ?, ?, ?)",
                             (username, username, role, room, salt, hashed))
            except sqlite3.IntegrityError:
                return self.error_json(409, "账号已存在，请换一个账号")
            if digest:
                conn.execute("DELETE FROM registration_invites WHERE code_hash=?", (digest,))
            token = secrets.token_urlsafe(32)
            conn.execute("INSERT INTO sessions VALUES (?, ?, ?)",
                         (session_hash(token), username, now + SESSION_SECONDS))
        self._send_json(201, {"ok": True, "token": token, "actor": username, "role": role, "roomId": room})

    def enter_room(self, room=None, request_id=None):
        create = room is None
        if create and (not isinstance(request_id, str) or not re.fullmatch(r"[A-Za-z0-9_-]{16,64}", request_id)):
            return self.error_json(400, "创建请求无效，请重试")
        if room and re.fullmatch(r"[A-Fa-f0-9]{12}", room):
            room = room.upper()
        with closing(sqlite3.connect(DB_PATH, timeout=5)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            member = self.signed_in_member(conn)
            if member is None:
                return self.error_json(401, "登录已失效，请重新登录")
            username, actor, _, _ = member
            if create:
                existing = conn.execute("SELECT room_id FROM self_service_rooms WHERE owner_username=? AND request_id=?",
                                        (username, request_id)).fetchone()
                if existing:
                    room = existing[0]
                else:
                    room = secrets.token_hex(6).upper()
                    while get_room(conn, room):
                        room = secrets.token_hex(6).upper()
                    conn.execute("INSERT INTO self_service_rooms VALUES (?, ?, ?)", (room, username, request_id))
                    save_room(conn, room, 1, {
                        "schema": 1, "selectedId": "idea-root", "activity": [], "artifacts": [], "interval": "PAUSED",
                        "nodes": [{"id": "idea-root", "kind": "IDEA", "title": "路演协作室", "body": "",
                                   "author": actor, "createdBy": actor, "x": 120, "y": 140, "comments": []}]
                    }, actor, "OWNER", "create")
            snapshot = get_room(conn, room)
            if snapshot is None:
                return self.error_json(404, "房间不存在，请核对房间号")
            if conn.execute("SELECT 1 FROM self_service_rooms WHERE room_id=?", (room,)).fetchone():
                conn.execute("INSERT OR IGNORE INTO room_members VALUES (?, ?)", (username, room))
            role = self.room_role(conn, member, room)
            if role is None:
                return self.error_json(403, "当前账号没有该房间的访问权限")
        self._send_json(201 if create else 200, {"ok": True, "roomId": room, "role": role, **snapshot})

    def logout(self):
        bearer = self.headers.get("Authorization", "")
        if bearer.startswith("Bearer ") and len(bearer) <= 519:
            with closing(sqlite3.connect(DB_PATH)) as conn, conn:
                conn.execute("DELETE FROM sessions WHERE token_hash=?", (session_hash(bearer[7:]),))
        self._send_json(200, {"ok": True})

    def do_GET(self):
        path = urlparse(self.path).path
        if path in ("/", "/index.html"):
            html = WEB_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(html)))
            self.end_headers()
            self.wfile.write(html)
            return
        if path == "/api/health":
            self._send_json(200, {"ok": True, "service": "colab-spatial-sync"})
            return
        match = re.fullmatch(r"/api/rooms/([A-Za-z0-9_-]{1,64})", path)
        if not match:
            self.error_json(404, "not_found")
            return
        room = match[1]
        if not self.identity(room, unquote(self.headers.get("X-Colab-Actor", "访客")), self.headers.get("X-Colab-Role", "VIEWER")):
            self.error_json(403, "成员身份或房间权限未通过验证")
            return
        with closing(sqlite3.connect(DB_PATH)) as conn:
            data = get_room(conn, room)
        if data is None:
            self.error_json(404, "room_not_found")
        else:
            self._send_json(200, {"ok": True, **data})

    def do_POST(self):
        path = urlparse(self.path).path
        login_path = path == "/api/auth/login"
        register_path = path == "/api/auth/register"
        logout_path = path == "/api/auth/logout"
        create_path = path == "/api/rooms/create"
        join_path = re.fullmatch(rf"/api/rooms/({ROOM_PATTERN})/join", path)
        match = re.fullmatch(rf"/api/rooms/({ROOM_PATTERN})/(sync|idea)", path)
        if not (match or login_path or register_path or logout_path or create_path or join_path):
            self.error_json(404, "not_found")
            return
        try:
            count = int(self.headers.get("Content-Length", "0"))
            if count <= 0 or count > (MAX_BODY if match else 4096):
                self.error_json(413, "请求体大小不符")
                return
            body = json.loads(self.rfile.read(count))
            if (login_path or register_path or create_path or join_path) and not allow_auth_attempt(self.client_address[0]):
                return self.error_json(429, "操作过于频繁，请稍后重试")
            if login_path:
                return self.login(body)
            if register_path:
                return self.register(body)
            if logout_path:
                return self.logout()
            if create_path or join_path:
                return self.enter_room(join_path[1] if join_path else None, body.get("requestId"))
            room, action = match.groups()
            actor, role = body.get("actor"), body.get("role")
            if not self.identity(room, actor, role):
                self.error_json(403, "成员身份或房间权限未通过验证")
                return
            with closing(sqlite3.connect(DB_PATH, timeout=5)) as conn, conn:
                conn.execute("BEGIN IMMEDIATE")
                status, result = self.handle_write(conn, room, action, body, actor, role)
            self._send_json(status, result)
        except (ValueError, TypeError, KeyError, AttributeError):
            self.error_json(400, "请求或快照格式无效")
        except sqlite3.OperationalError:
            self.error_json(503, "数据库忙，请稍后重试")

    def handle_write(self, conn, room, action, body, actor, role):
        existing = get_room(conn, room)
        old_revision = existing["revision"] if existing else 0
        previous = json.loads(existing["snapshot"]) if existing else None
        if action == "sync":
            incoming = decode_snapshot(body["snapshot"])
            client_revision = body["revision"]
            if type(client_revision) is not int or client_revision < 1 or client_revision >= 2**31:
                raise ValueError("invalid revision")
            match = self.headers.get("If-Match")
            if (match is not None and int(match.strip('"')) != old_revision) or (match is None and client_revision <= old_revision):
                return 409, {"ok": False, "message": "版本已更新，请重新拉取", "revision": old_revision}
            allowed, reason = validate_rbac(previous, incoming, actor, role)
            if not allowed:
                return 403, {"ok": False, "message": reason}
            revision = max(client_revision, old_revision + 1)
        else:
            if role == "VIEWER":
                return 403, {"ok": False, "message": "只读访客不可新增画布节点"}
            if previous is None:
                return 404, {"ok": False, "message": "请先由管理员同步以初始化房间"}
            title = body["title"].strip()[:120]
            if not title:
                raise ValueError("标题不能为空")
            incoming = previous
            nodes = incoming["nodes"]
            revision = old_revision + 1
            nodes.append({
                "id": "web_" + uuid.uuid4().hex, "kind": "IDEA", "title": title,
                "body": body.get("body", "").strip()[:12000], "author": actor, "createdBy": actor,
                "x": 120 + (len(nodes) % 4) * 320, "y": 140 + (len(nodes) // 4) * 230,
                "parentId": nodes[0]["id"], "pending": False, "completed": False, "contentRevision": revision,
                "dueDate": "", "note": "", "comments": []
            })
        at = save_room(conn, room, revision, incoming, actor, role, action)
        return 200, {"ok": True, "revision": revision, "updatedAt": at, "message": "云端同步成功"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("port", type=int, nargs="?", default=8787)
    parser.add_argument("--set-account", nargs=4, metavar=("USERNAME", "ACTOR", "ROLE", "ROOM"))
    parser.add_argument("--grant-room", nargs=2, metavar=("USERNAME", "ROOM"))
    parser.add_argument("--invite", nargs=2, metavar=("ROOM", "ROLE"))
    args = parser.parse_args()
    init_db()
    if args.invite:
        try:
            print(create_invite(*args.invite))
        except ValueError as error:
            parser.error(str(error))
        sys.exit(0)
    if args.grant_room:
        try:
            grant_room(*args.grant_room)
        except ValueError as error:
            parser.error(str(error))
        sys.exit(0)
    if args.set_account:
        password = getpass.getpass("Co-Lab password: ")
        if password != getpass.getpass("Confirm Co-Lab password: "):
            parser.error("Passwords did not match")
        try:
            set_account(*args.set_account, password)
        except (ValueError, sqlite3.IntegrityError) as error:
            parser.error(str(error))
        sys.exit(0)
    with ThreadingHTTPServer((os.environ.get("COLAB_BIND", "127.0.0.1"), args.port), CoLabHandler) as server:
        print(f"Co-Lab sync on port {args.port}", flush=True)
        server.serve_forever()
