"""校园巡检课程服务。仅部署在本机或可信演示网络。"""
import argparse
import json
import sqlite3
import uuid
from contextlib import closing
from email.parser import BytesParser
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

ROOMS = {"A203": ["激光投影仪", "多媒体主机", "无线话筒", "空调"],
         "A204": ["网络交换机", "实验台电源", "温湿度传感器"],
         "B301": ["智慧黑板", "讲台控制器", "音响"], "B302": ["门窗传感器", "照明设备"]}
NEXT = {"待处理": ["处理中"], "处理中": ["待复查"], "待复查": ["处理中", "已关闭"], "已关闭": []}


def devices(room):
    return [dict(id=f"{room}-{i:02}", deviceName=name, location=f"{room} 教室 · {i:02} 号设备")
            for i, name in enumerate(ROOMS.get(room, []), 1)]


def valid(ok):
    if not ok:
        raise ValueError("invalid data")


def identifier(text):
    valid(str(uuid.UUID(text)) == text)
    return text


def verify(record, folder):
    identifier(record["id"])
    for key in ("deviceId", "deviceName", "room", "inspector", "address", "category",
                "severity", "description", "advice", "note", "status"):
        valid(isinstance(record[key], str))
    valid(isinstance(record["time"], int))
    events = record["history"]
    valid(isinstance(events, list) and record["version"] == max(1, len(events)))
    valid(record["status"] == (events[-1]["status"] if events else "正常"))
    state = None
    for e in events:
        valid(e["status"] in (NEXT[state] if state else ["待处理"]))
        valid(isinstance(e["note"], str) and isinstance(e["time"], int) and e["actor"].strip())
        state = e["status"]
    for source in [record] + events:
        valid(isinstance(source["photos"], list) and len(source["photos"]) <= 3)
        for photo in source["photos"]:
            valid((folder / (identifier(photo) + ".jpg")).is_file())


def push(db, operations, folder):
    result = {"accepted": [], "duplicated": [], "conflicts": []}
    db.execute("BEGIN IMMEDIATE")
    for op in operations:
        key = identifier(op["operationId"])
        row = op["payload"]
        if db.execute("SELECT 1 FROM changes WHERE op=?", (key,)).fetchone():
            result["duplicated"].append(key)
            continue
        verify(row, folder)
        last = db.execute("SELECT data FROM current WHERE id=?", (row["id"],)).fetchone()
        if last:
            old = json.loads(last[0])
            # 同一条记录只允许在已有历史上继续追加，避免两台设备同时操作时覆盖。
            if (row["version"] <= old["version"] or not old["history"] or
                    row["history"][:len(old["history"])] != old["history"]):
                result["conflicts"].append(old)
                continue
        data = json.dumps(row, ensure_ascii=False)
        db.execute("INSERT OR REPLACE INTO current VALUES (?,?)", (row["id"], data))
        db.execute("INSERT INTO changes(op,data) VALUES (?,?)", (key, data))
        result["accepted"].append(key)
    return result


class Handler(BaseHTTPRequestHandler):
    def send(self, obj, status=200):
        image = isinstance(obj, bytes)
        body = obj if image else json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "image/jpeg" if image else "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def upload(self, data, folder):
        header = self.headers["Content-Type"]
        msg = BytesParser(policy=default).parsebytes(b"Content-Type: " + header.encode() + b"\r\n\r\n" + data)
        fields = {f.get_param("name", header="content-disposition"): f.get_payload(decode=True)
                  for f in msg.iter_parts()}
        name = identifier(fields["photoId"].decode())
        image = fields["file"]
        valid(image.startswith(b"\xff\xd8") and image.endswith(b"\xff\xd9"))
        path = folder / (name + ".jpg")
        if path.exists():
            valid(image == path.read_bytes())
        else:
            tmp = folder / str(uuid.uuid4())
            tmp.write_bytes(image)
            tmp.replace(path)
        return {"photoId": name, "url": "/uploads/" + path.name}

    def route(self, db):
        url = urlsplit(self.path)
        args = parse_qs(url.query)
        folder = self.server.folder
        if self.command == "POST":
            size = int(self.headers.get("Content-Length", "0"))
            valid(0 < size <= 12 * 1024 * 1024)
            body = self.rfile.read(size)
            if url.path == "/api/photos":
                return self.upload(body, folder)
            if url.path == "/api/sync/push":
                return push(db, json.loads(body)["operations"], folder)
        elif url.path == "/health":
            return {"status": "ok"}
        elif url.path == "/api/tasks":
            room = args["room"][0].strip().upper()
            return {"room": room, "tasks": devices(room)}
        elif url.path == "/api/catalog":
            return {"rooms": {room: devices(room) for room in ROOMS}}
        elif url.path in ("/api/records", "/api/issues"):
            rows = [json.loads(r[0]) for r in db.execute("SELECT data FROM current ORDER BY rowid DESC")]
            return {"records": [r for r in rows if url.path.endswith("records") or r["history"]]}
        elif url.path == "/api/sync/pull":
            cursor = int(args.get("cursor", ["0"])[0])
            rows = db.execute("SELECT seq,data FROM changes WHERE seq>? ORDER BY seq LIMIT 50", (cursor,)).fetchall()
            return {"cursor": rows[-1][0] if rows else cursor, "records": [json.loads(r[1]) for r in rows]}
        elif url.path.startswith("/uploads/") and url.path.endswith(".jpg"):
            file = folder / (identifier(url.path[9:-4]) + ".jpg")
            if file.is_file():
                return file.read_bytes()
        return None

    def handle_request(self):
        try:
            with closing(sqlite3.connect(self.server.db)) as db, db:
                result = self.route(db)
            if result is None:
                self.send({"error": "not found"}, 404)
            else:
                self.send(result)
        except (ValueError, KeyError, TypeError, AttributeError, IndexError):
            self.send({"error": "invalid request or missing photo"}, 400)
        except (ConnectionResetError, BrokenPipeError):
            pass
        except (sqlite3.Error, OSError):
            self.send({"error": "storage unavailable"}, 500)

    do_GET = do_POST = handle_request


def create_server(root, bind="127.0.0.1", port=8765):
    server = ThreadingHTTPServer((bind, port), Handler)
    server.folder = root / "uploads"
    server.folder.mkdir(parents=True, exist_ok=True)
    server.db = root / "inspection.db"
    with closing(sqlite3.connect(server.db)) as db:
        db.executescript("""
            CREATE TABLE IF NOT EXISTS current(id TEXT PRIMARY KEY, data TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS changes(seq INTEGER PRIMARY KEY AUTOINCREMENT,
                op TEXT UNIQUE NOT NULL, data TEXT NOT NULL);
        """)
    return server


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    with create_server(Path(__file__).resolve().parent / "data", args.bind, args.port) as http:
        print(f"Campus Inspection  http://{args.bind}:{args.port}/health", flush=True)
        http.serve_forever()
