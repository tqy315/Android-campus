import json
import threading
import unittest
import uuid
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.request import Request, urlopen
from urllib.error import HTTPError

from server import create_server


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.temp = TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.server = create_server(Path(self.temp.name), port=0)
        self.root = "http://127.0.0.1:%d" % self.server.server_port
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.row = dict(id=str(uuid.uuid4()), deviceId="A203-01", room="A203", deviceName="投影仪",
                        address="A203", inspector="巡检员", time=100, note="", category="", severity="",
                        advice="", description="", status="正常", history=[], photos=[], version=1)

    def api(self, path, payload=None):
        with urlopen(self.root + "/api/" + path, json.dumps(payload).encode() if payload else None, timeout=5) as r:
            return json.load(r)

    def push(self, op=None):
        return self.api("sync/push", {"operations": [{"operationId": op or str(uuid.uuid4()), "payload": self.row}]})

    def test_tasks(self):
        self.assertEqual(4, len(self.api("tasks?room=A203")["tasks"]))
        self.assertEqual([], self.api("tasks?room=X")["tasks"])

    def test_catalog(self):
        rooms = self.api("catalog")["rooms"]
        self.assertEqual({"A203", "A204", "B301", "B302"}, set(rooms))
        self.assertEqual(12, sum(map(len, rooms.values())))
        for room, devices in rooms.items():
            self.assertEqual(devices, self.api("tasks?room=" + room)["tasks"])

    def test_dedup_and_cursor(self):
        key = str(uuid.uuid4())
        self.assertEqual([key], self.push(key)["accepted"])
        self.assertEqual([key], self.push(key)["duplicated"])
        self.assertEqual([self.row], self.api("records")["records"])
        self.assertEqual([], self.api("sync/pull?cursor=1")["records"])

    def test_ticket(self):
        for state in ["待处理", "处理中", "待复查", "处理中", "待复查", "已关闭"]:
            self.row["history"].append(dict(status=state, actor="巡检员", note="ok", time=123, photos=[]))
            self.row.update(version=len(self.row["history"]), status=state)
            self.assertEqual(1, len(self.push()["accepted"]))
        self.row["history"][-1]["note"] = "另一台设备的修改"
        self.assertEqual(1, len(self.push()["conflicts"]))
        self.assertEqual("ok", self.api("issues")["records"][0]["history"][-1]["note"])
        self.assertEqual(4, len(self.api("sync/pull?cursor=2")["records"]))

    def test_upload(self):
        name = str(uuid.uuid4())
        self.row["photos"] = [name]
        with self.assertRaises(HTTPError):
            self.push()
        photo = b"\xff\xd8example\xff\xd9"
        data = (f'--img\r\nContent-Disposition: form-data; name="photoId"\r\n\r\n{name}\r\n'
                '--img\r\nContent-Disposition: form-data; name="file"; filename="a.jpg"\r\n'
                'Content-Type: image/jpeg\r\n\r\n').encode() + photo + b"\r\n--img--\r\n"
        for _ in range(2):
            req = Request(self.root + "/api/photos", data, {"Content-Type": "multipart/form-data; boundary=img"})
            with urlopen(req) as r:
                result = json.load(r)
                self.assertEqual(name, result["photoId"])
        with urlopen(self.root + result["url"]) as r:
            self.assertEqual(photo, r.read())
        self.assertEqual(1, len(self.push()["accepted"]))


if __name__ == "__main__":
    unittest.main()
