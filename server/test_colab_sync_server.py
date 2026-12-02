import copy
import json
import sqlite3
import tempfile
import threading
import unittest
from contextlib import closing
from http.client import HTTPConnection
from pathlib import Path

import colab_sync_server as server


def sample():
    return {
        "schema": 1, "revision": 1, "selectedId": "root", "artifacts": [], "activity": [], "evidence": [],
        "nodes": [
            {"id": "root", "kind": "IDEA", "title": "Root", "body": "Original", "author": "陈默",
             "x": 0, "y": 0, "comments": [], "pending": False},
            {"id": "member", "kind": "IDEA", "title": "Member", "body": "", "author": "周野",
             "x": 330, "y": 0, "parentId": "root", "comments": [], "pending": False},
            {"id": "draft", "kind": "IDEA", "title": "Draft", "body": "", "author": "周野",
             "x": 660, "y": 0, "parentId": "root", "comments": [], "pending": True},
        ],
    }


class CloudApiTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.addCleanup(setattr, server, "DB_PATH", server.DB_PATH)
        self.addCleanup(setattr, server, "TEAM", server.TEAM)
        self.addCleanup(setattr, server, "LOGIN_ATTEMPTS", server.LOGIN_ATTEMPTS)
        server.LOGIN_ATTEMPTS = {}
        server.DB_PATH = str(Path(temporary.name) / "rooms.sqlite")
        server.TEAM = {
            "陈默": {"token": "test-owner", "role": "OWNER"},
            "周野": {"token": "test-editor", "role": "EDITOR", "rooms": ["colab-demo"]},
            "林访客": {"token": "test-viewer", "role": "VIEWER"},
        }
        server.init_db()
        http = server.ThreadingHTTPServer(("127.0.0.1", 0), server.CoLabHandler)
        self.port = http.server_port
        worker = threading.Thread(target=http.serve_forever, daemon=True)
        worker.start()
        self.addCleanup(http.server_close)
        self.addCleanup(http.shutdown)

    def request(self, method, path, actor, role, token, payload=None, headers=None):
        from urllib.parse import quote
        with closing(HTTPConnection("127.0.0.1", self.port, timeout=5)) as conn:
            values = {"X-Colab-Actor": quote(actor), "X-Colab-Role": role, "Authorization": "Bearer " + token}
            values.update(headers or {})
            conn.request(method, path, body=json.dumps(payload) if payload is not None else None, headers=values)
            response = conn.getresponse()
            body = response.read().decode()
            return response.status, json.loads(body) if response.getheader("Content-Type").startswith("application/json") else body

    def sync(self, snap, actor="陈默", role="OWNER", token="test-owner", expected=0):
        return self.request("POST", "/api/rooms/colab-demo/sync", actor, role, token, {
            "snapshot": json.dumps(snap), "revision": snap["revision"],
            "actor": actor, "role": role
        }, {"If-Match": str(expected)})

    def pull(self, actor="陈默", role="OWNER", token="test-owner"):
        return self.request("GET", "/api/rooms/colab-demo", actor, role, token)

    def test_demo_keeps_original_transport_and_home_page(self):
        server.TEAM = {}
        self.assertEqual(404, self.pull()[0])
        self.assertEqual(200, self.sync(sample())[0])
        status, payload = self.pull()
        self.assertEqual(200, status)
        self.assertIsInstance(payload["snapshot"], str)
        self.assertEqual(1, payload["revision"])
        self.assertEqual("陈默", payload["updatedBy"])
        self.assertIsInstance(payload["updatedAt"], int)
        self.assertIn("Co-Lab Spatial", self.request("GET", "/", "周野", "EDITOR", "")[1])

    def test_secure_server_checks_membership_and_room(self):
        self.assertEqual(403, self.sync(sample(), token="test-editor")[0])
        self.assertEqual(403, self.pull(token="")[0])
        status, _ = self.request("GET", "/api/rooms/other", "周野", "EDITOR", "test-editor")
        self.assertEqual(403, status)

    def test_password_login_assigns_role_and_revokes_session_on_logout(self):
        password = "unit-test password only"
        server.set_account("owner", "陈默", "OWNER", "colab-demo", password)
        server.set_account("editor", "周野", "EDITOR", "colab-demo", password)
        self.assertEqual(403, self.pull()[0])

        def login(username, supplied):
            return self.request("POST", "/api/auth/login", "", "", "", {
                "username": username, "password": supplied
            })

        self.assertEqual(401, login("editor", "wrong")[0])
        self.assertEqual(401, login("unknown", password)[0])
        status, owner = login("owner", password)
        self.assertEqual(200, status)
        self.assertEqual(200, self.sync(sample(), token=owner["token"])[0])

        status, member = login("EDITOR", password)
        self.assertEqual(200, status)
        self.assertEqual(("周野", "EDITOR", "colab-demo"), (member["actor"], member["role"], member["roomId"]))
        token = member["token"]
        self.assertEqual(403, self.pull(token=token)[0])
        self.assertEqual(403, self.request("GET", "/api/rooms/other", "周野", "EDITOR", token)[0])
        self.assertEqual(200, self.pull("周野", "EDITOR", token)[0])
        with closing(sqlite3.connect(server.DB_PATH)) as conn, conn:
            server.save_room(conn, "second-room", 1, sample(), "陈默", "OWNER", "test")
        self.assertEqual(403, self.request("GET", "/api/rooms/second-room", "周野", "EDITOR", token)[0])
        server.grant_room("editor", "second-room")
        self.assertEqual(200, self.request("GET", "/api/rooms/second-room", "周野", "EDITOR", token)[0])
        self.assertEqual(200, self.request("POST", "/api/auth/logout", "", "", token, {})[0])
        self.assertEqual(403, self.pull("周野", "EDITOR", token)[0])

    def test_self_registration_uses_invite_once_and_login_uses_custom_credentials(self):
        self.assertEqual(200, self.sync(sample())[0])
        code = server.create_invite("colab-demo", "EDITOR")
        self.assertEqual(403, self.pull()[0])
        password = "a private custom password"

        def register(username, invite):
            return self.request("POST", "/api/auth/register", "", "", "", {
                "username": username, "password": password, "inviteCode": invite, "role": "OWNER"
            })

        self.assertEqual(403, register("first-member", "x" * 32)[0])
        status, member = register("First-Member", code)
        self.assertEqual(201, status)
        self.assertEqual(("first-member", "EDITOR", "colab-demo"), (member["actor"], member["role"], member["roomId"]))
        self.assertEqual(403, register("second-member", code)[0])
        next_code = server.create_invite("colab-demo", "EDITOR")
        self.assertEqual(409, register("first-member", next_code)[0])
        self.assertEqual(201, register("second-member", next_code)[0])
        status, login = self.request("POST", "/api/auth/login", "", "", "", {
            "username": "first-member", "password": password
        })
        self.assertEqual(200, status)
        self.assertEqual(200, self.pull("first-member", "EDITOR", login["token"])[0])
        self.assertEqual(403, self.pull("first-member", "OWNER", login["token"])[0])

    def test_open_registration_and_hosted_rooms_are_isolated(self):
        self.assertEqual(200, self.sync(sample())[0])

        def signup(username):
            status, account = self.request("POST", "/api/auth/register", "", "", "", {
                "username": username, "password": "a private custom password"
            })
            self.assertEqual(201, status)
            self.assertEqual("", account["roomId"])
            return account["token"]

        def action(path, token, payload=None):
            return self.request("POST", path, "", "", token, payload or {})

        host = signup("roadshow-host")
        guest = signup("roadshow-guest")
        create = "/api/rooms/create"
        request = {"requestId": "repeatable-create-id"}
        self.assertEqual(401, action(create, "", request)[0])
        status, room = action(create, host, request)
        self.assertEqual(201, status)
        code = room["roomId"]
        self.assertEqual("OWNER", room["role"])
        self.assertEqual(code, action(create, host, request)[1]["roomId"])
        self.assertEqual(403, action("/api/rooms/colab-demo/join", guest)[0])
        self.assertEqual(403, self.request("GET", "/api/rooms/" + code, "roadshow-guest", "EDITOR", guest)[0])
        status, joined = action("/api/rooms/" + code.lower() + "/join", guest)
        self.assertEqual(200, status)
        self.assertEqual(("EDITOR", code), (joined["role"], joined["roomId"]))
        self.assertEqual("OWNER", action("/api/rooms/" + code + "/join", host)[1]["role"])
        self.assertEqual(room["snapshot"], joined["snapshot"])
        self.assertEqual(403, self.request("GET", "/api/rooms/" + code, "roadshow-guest", "OWNER", guest)[0])

    def test_editor_permissions_and_stale_compare_and_swap(self):
        original = sample()
        self.assertEqual(200, self.sync(original)[0])
        ours = copy.deepcopy(original)
        ours["revision"] = 2
        ours["nodes"][1]["body"] = "Editor changes own node"
        self.assertEqual(200, self.sync(ours, "周野", "EDITOR", "test-editor", 1)[0])
        disallowed = copy.deepcopy(ours)
        disallowed["nodes"][0]["body"] = "Changed someone else's node"
        self.assertEqual(403, self.sync(disallowed, "周野", "EDITOR", "test-editor", 2)[0])
        disallowed = copy.deepcopy(ours)
        disallowed["nodes"].pop(0)
        disallowed["selectedId"] = "member"
        for node in disallowed["nodes"]:
            node["parentId"] = None
        self.assertEqual(403, self.sync(disallowed, "周野", "EDITOR", "test-editor", 2)[0])
        disallowed = copy.deepcopy(ours)
        disallowed["nodes"][2].update(kind="DECISION", pending=False)
        self.assertEqual(403, self.sync(disallowed, "周野", "EDITOR", "test-editor", 2)[0])
        self.assertEqual(409, self.sync(original, expected=1)[0])
        self.assertEqual("Editor changes own node", json.loads(self.pull()[1]["snapshot"])["nodes"][1]["body"])

    def test_viewer_comment_append_only_and_web_idea(self):
        original = sample()
        self.assertEqual(200, self.sync(original)[0])
        original["nodes"][0]["comments"].append({"id": "c1", "author": "林访客", "text": "Comment", "createdAt": 2})
        self.assertEqual(200, self.sync(original, "林访客", "VIEWER", "test-viewer", 1)[0])
        removed = copy.deepcopy(original)
        removed["nodes"][0]["comments"] = []
        self.assertEqual(403, self.sync(removed, "林访客", "VIEWER", "test-viewer", 2)[0])
        evidence = copy.deepcopy(original)
        evidence["evidence"] = [{"id": "e", "title": "Evidence", "body": "", "url": "", "nodes": []}]
        self.assertEqual(403, self.sync(evidence, "林访客", "VIEWER", "test-viewer", 2)[0])
        payload = {"actor": "周野", "role": "EDITOR", "title": "Web idea", "body": "Works"}
        status, response = self.request("POST", "/api/rooms/colab-demo/idea", "周野", "EDITOR", "test-editor", payload)
        self.assertEqual(200, status)
        self.assertEqual(3, response["revision"])
        snapshot = json.loads(self.pull()[1]["snapshot"])
        self.assertEqual("周野", snapshot["nodes"][-1]["createdBy"])
        self.assertEqual("Web idea", snapshot["nodes"][-1]["title"])


if __name__ == "__main__":
    unittest.main()
