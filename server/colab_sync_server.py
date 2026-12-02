#!/usr/bin/env python3
"""
Co-Lab Spatial · 华为云零依赖多人共享数据库与 RBAC 权限同步后端
- 仅使用 Python 3 标准库 + 内置 sqlite3，无需 pip install，上传到华为云即可一键启动：
    python3 colab_sync_server.py 8787
- 提供接口：
    GET  /                          -> 手机/电脑 Web 协作端（可与 PICO 实时联机发 Idea/看画布）
    GET  /api/health                -> 健康检查
    GET  /api/rooms/<room_id>       -> 拉取共享画布快照 + 版本号
    POST /api/rooms/<room_id>/sync  -> 推送画布更新（服务端严格校验 X-Colab-Role 权限！）
    POST /api/rooms/<room_id>/idea  -> Web 端/队友快速向共享画布追加一条 Idea
"""

import json
import os
import sqlite3
import sys
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

DB_PATH = os.environ.get("COLAB_DB_PATH", os.path.join(os.path.dirname(os.path.abspath(__file__)), "colab_shared.db"))

def init_db():
    conn = sqlite3.connect(DB_PATH)
    conn.execute("""
        CREATE TABLE IF NOT EXISTS rooms (
            room_id TEXT PRIMARY KEY,
            revision INTEGER NOT NULL DEFAULT 0,
            snapshot_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            updated_by TEXT NOT NULL
        )
    """)
    conn.execute("""
        CREATE TABLE IF NOT EXISTS audit_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            room_id TEXT NOT NULL,
            actor TEXT NOT NULL,
            role TEXT NOT NULL,
            action TEXT NOT NULL,
            detail TEXT NOT NULL,
            created_at INTEGER NOT NULL
        )
    """)
    conn.commit()
    conn.close()

def get_room(room_id: str):
    conn = sqlite3.connect(DB_PATH)
    cur = conn.execute("SELECT revision, snapshot_json, updated_at, updated_by FROM rooms WHERE room_id = ?", (room_id,))
    row = cur.fetchone()
    conn.close()
    if not row:
        return None
    return {"revision": row[0], "snapshot": row[1], "updatedAt": row[2], "updatedBy": row[3]}

def save_room(room_id: str, revision: int, snapshot_json: str, actor: str, role: str, action: str):
    now = int(time.time() * 1000)
    conn = sqlite3.connect(DB_PATH)
    conn.execute("""
        INSERT INTO rooms(room_id, revision, snapshot_json, updated_at, updated_by)
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(room_id) DO UPDATE SET
            revision = excluded.revision,
            snapshot_json = excluded.snapshot_json,
            updated_at = excluded.updated_at,
            updated_by = excluded.updated_by
    """, (room_id, revision, snapshot_json, now, actor))
    conn.execute("""
        INSERT INTO audit_logs(room_id, actor, role, action, detail, created_at)
        VALUES (?, ?, ?, ?, ?, ?)
    """, (room_id, actor, role, action, f"rev={revision}", now))
    conn.commit()
    conn.close()
    return now

def validate_rbac(old_snapshot_str: str | None, new_snapshot_str: str, actor: str, role: str):
    """服务端强制 RBAC 权限校验：防止越权删除/拍板/修改他人节点"""
    role = (role or "VIEWER").upper()
    if role == "OWNER":
        return True, "OK"

    if not old_snapshot_str:
        return (role == "EDITOR"), "访客无权初始化项目空间"

    try:
        old_data = json.loads(old_snapshot_str)
        new_data = json.loads(new_snapshot_str)
    except Exception:
        return False, "无效的 JSON 快照"

    old_nodes = {n["id"]: n for n in old_data.get("nodes", [])}
    new_nodes = {n["id"]: n for n in new_data.get("nodes", [])}

    if role == "VIEWER":
        # 访客只允许给已有节点追加讨论 comments，禁止增删节点、修改正文或拍板
        if set(old_nodes.keys()) != set(new_nodes.keys()):
            return False, "权限拒绝（访客）：只读访客不可新增或删除画布节点"
        for nid, old_n in old_nodes.items():
            new_n = new_nodes[nid]
            if (old_n.get("title") != new_n.get("title") or
                old_n.get("body") != new_n.get("body") or
                old_n.get("kind") != new_n.get("kind") or
                old_n.get("pending") != new_n.get("pending")):
                return False, "权限拒绝（访客）：只读访客仅可补充讨论，不可修改节点内容或状态"
        return True, "OK"

    if role == "EDITOR":
        # 协作成员：不可删除他人节点，不可把 pending 节点拍板转为正式 DECISION
        for nid, old_n in old_nodes.items():
            if nid not in new_nodes and old_n.get("author") != actor:
                return False, f"权限拒绝（协作成员）：不可删除他人（{old_n.get('author')}）创建的节点"
            if nid in new_nodes:
                new_n = new_nodes[nid]
                if old_n.get("pending") and not new_n.get("pending") and new_n.get("kind") == "DECISION":
                    return False, "权限拒绝（协作成员）：仅项目管理员可拍板确认最终决议"
        return True, "OK"

    return False, f"未知角色权限：{role}"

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
async function loadRoom(){
  const room = document.getElementById('room').value.trim() || 'colab-demo';
  const r = await fetch('/api/rooms/' + encodeURIComponent(room));
  if(!r.ok){ document.getElementById('status').innerText = '房间暂无数据（等待 PICO 端首次同步）'; return; }
  const data = await r.json();
  document.getElementById('status').innerText = `已同步 rev=${data.revision} · 最近更新：${data.updatedBy}`;
  const snap = JSON.parse(data.snapshot);
  const box = document.getElementById('nodes');
  box.innerHTML = (snap.nodes || []).map(n => `
    <div class="node">
      <div><span class="badge">${n.kind}</span><b>${n.title}</b> <span class="muted">· ${n.author} ${n.pending ? '⏳待确认' : ''}</span></div>
      <div style="margin-top:6px;font-size:13px;color:#cbd5e1">${n.body || ''}</div>
    </div>
  `).join('');
}
async function sendIdea(){
  const room = document.getElementById('room').value.trim() || 'colab-demo';
  const [role, actor] = document.getElementById('role').value.split('|');
  const title = document.getElementById('title').value.trim();
  const body = document.getElementById('body').value.trim();
  if(!title) return;
  const r = await fetch('/api/rooms/' + encodeURIComponent(room) + '/idea', {
    method:'POST',
    headers:{'Content-Type':'application/json','X-Colab-Role':role,'X-Colab-Actor':encodeURIComponent(actor)},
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
    def _send_json(self, code: int, obj: dict):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Colab-Role, X-Colab-Actor")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Colab-Role, X-Colab-Actor")
        self.end_headers()

    def do_GET(self):
        parsed = urlparse(self.path)
        if parsed.path in ("/", "/index.html"):
            html = WEB_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(html)))
            self.end_headers()
            self.wfile.write(html)
            return
        if parsed.path == "/api/health":
            self._send_json(200, {"ok": True, "service": "colab-spatial-sync"})
            return
        if parsed.path.startswith("/api/rooms/"):
            room_id = parsed.path[len("/api/rooms/"):].strip("/")
            room = get_room(room_id)
            if not room:
                self._send_json(404, {"ok": False, "message": "room_not_found"})
                return
            self._send_json(200, {"ok": True, **room})
            return
        self._send_json(404, {"ok": False, "message": "not_found"})

    def do_POST(self):
        parsed = urlparse(self.path)
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length).decode("utf-8") if length > 0 else "{}"
        body = json.loads(raw)

        if parsed.path.startswith("/api/rooms/") and parsed.path.endswith("/sync"):
            room_id = parsed.path[len("/api/rooms/"):-len("/sync")].strip("/")
            snapshot = body.get("snapshot", "")
            client_rev = int(body.get("revision", 0))
            actor = body.get("actor", "成员")
            role = body.get("role", self.headers.get("X-Colab-Role", "VIEWER"))
            existing = get_room(room_id)

            ok, reason = validate_rbac(existing["snapshot"] if existing else None, snapshot, actor, role)
            if not ok:
                self._send_json(403, {"ok": False, "message": reason})
                return

            next_rev = max(client_rev, (existing["revision"] if existing else 0) + 1)
            # 同步更新 snapshot 内部的 revision 字段
            try:
                snap_obj = json.loads(snapshot)
                snap_obj["revision"] = next_rev
                snapshot = json.dumps(snap_obj, ensure_ascii=False)
            except Exception:
                pass
            updated_at = save_room(room_id, next_rev, snapshot, actor, role, "sync")
            self._send_json(200, {"ok": True, "revision": next_rev, "updatedAt": updated_at, "message": "云端同步成功"})
            return

        if parsed.path.startswith("/api/rooms/") and parsed.path.endswith("/idea"):
            room_id = parsed.path[len("/api/rooms/"):-len("/idea")].strip("/")
            actor = body.get("actor", "队友")
            role = body.get("role", "EDITOR").upper()
            if role == "VIEWER":
                self._send_json(403, {"ok": False, "message": "权限拒绝：只读访客不可新增画布节点"})
                return
            existing = get_room(room_id)
            if not existing:
                self._send_json(404, {"ok": False, "message": "请先在 PICO 端点击一次同步以初始化房间"})
                return
            snap = json.loads(existing["snapshot"])
            nodes = snap.get("nodes", [])
            new_node = {
                "id": "web_" + uuid.uuid4().hex[:8],
                "kind": "IDEA",
                "title": str(body.get("title", "新观点"))[:120],
                "body": str(body.get("body", ""))[:4000],
                "author": actor,
                "x": 120 + (len(nodes) % 4) * 320,
                "y": 140 + (len(nodes) // 4) * 230,
                "parentId": nodes[0]["id"] if nodes else None,
                "pending": False,
                "completed": False,
                "dueDate": "",
                "note": "",
                "contentRevision": 1,
                "comments": []
            }
            nodes.append(new_node)
            snap["nodes"] = nodes
            next_rev = existing["revision"] + 1
            snap["revision"] = next_rev
            save_room(room_id, next_rev, json.dumps(snap, ensure_ascii=False), actor, role, "add_idea")
            self._send_json(200, {"ok": True, "revision": next_rev, "message": f"已同步到 PICO 画布（rev={next_rev}）"})
            return

        self._send_json(404, {"ok": False, "message": "not_found"})

if __name__ == "__main__":
    init_db()
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8787
    server = ThreadingHTTPServer(("0.0.0.0", port), CoLabHandler)
    print(f"Co-Lab Spatial Cloud Sync Server running on http://0.0.0.0:{port} (SQLite: {DB_PATH})")
    server.serve_forever()
