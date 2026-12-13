
import os
import time
import secrets
import sqlite3
import threading
import mimetypes
from pathlib import Path
from urllib.parse import quote

import requests
from fastapi import FastAPI, UploadFile, File, Form, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import (
    FileResponse, JSONResponse, StreamingResponse, Response
)
from PIL import Image

try:
    import cv2
    _HAAR = cv2.CascadeClassifier(
        cv2.data.haarcascades +
        "haarcascade_frontalface_default.xml"
    )
    CV = not _HAAR.empty()
except Exception:
    CV = False


# ---------------------------------------------------------
# CONFIGURATION
# ---------------------------------------------------------

DATA = Path(os.environ.get("DATA_DIR", "./data")).resolve()
MEDIA = DATA / "media"
THUMBS = DATA / "thumbs"
FACES = DATA / "faces"

for p in (DATA, MEDIA, THUMBS, FACES):
    p.mkdir(parents=True, exist_ok=True)

DB = DATA / "aperture.db"

IA_KEY = os.environ.get("IA_ACCESS_KEY", "").strip()
IA_SECRET = os.environ.get("IA_SECRET_KEY", "").strip()

RETENTION = 30
MAX_BYTES = 200 * 1024 * 1024
IA_OK = bool(IA_KEY and IA_SECRET)

app = FastAPI(title="Aperture")

# Allow the native Android shell (https://aperture.local) to call the cloud API.
app.add_middleware(
    CORSMiddleware,
    allow_origins=["https://aperture.local"],
    allow_methods=["*"],
    allow_headers=["*"],
)


# ---------------------------------------------------------
# DATABASE
# ---------------------------------------------------------

def db():
    c = sqlite3.connect(DB, timeout=30)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA journal_mode=WAL")
    return c


def init():
    with db() as c:
        c.executescript("""
        CREATE TABLE IF NOT EXISTS items(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          name TEXT,
          kind TEXT,
          size INTEGER,
          taken_at INTEGER,
          app TEXT DEFAULT 'Uploads',
          folder TEXT DEFAULT 'Pictures',
          favorite INTEGER DEFAULT 0,
          deleted_at INTEGER,
          state TEXT DEFAULT 'local',
          ia_id TEXT,
          ia_path TEXT,
          cloud_folder TEXT DEFAULT '',
          n_faces INTEGER DEFAULT 0,
          mime TEXT,
          created_at INTEGER
        );

        CREATE TABLE IF NOT EXISTS people(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          label TEXT,
          fid TEXT,
          centroid TEXT,
          n INTEGER DEFAULT 0
        );

        CREATE TABLE IF NOT EXISTS faces(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          item_id INTEGER,
          person_id INTEGER,
          vec TEXT
        );

        CREATE TABLE IF NOT EXISTS cfolders(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          section TEXT,
          path TEXT,
          UNIQUE(section, path)
        );

        CREATE INDEX IF NOT EXISTS ix_state
        ON items(state, deleted_at);
        """)


init()


def ser(r):
    return {
        "id": r["id"],
        "name": r["name"],
        "kind": r["kind"],
        "size": r["size"],
        "taken_at": r["taken_at"],
        "app": r["app"],
        "favorite": r["favorite"],
        "deleted_at": r["deleted_at"],
        "storage_state": r["state"],
        "cloud_state": r["state"],
        "n_faces": r["n_faces"],
        "cloud_folder": r["cloud_folder"],
        "duration": 0
    }


def kind_of(name, mime):
    if (mime or "").startswith("video/"):
        return "video"
    if (mime or "").startswith("image/"):
        return "image"

    return (
        "video"
        if Path(name).suffix.lower() in
        {".mp4", ".mov", ".mkv", ".webm", ".3gp"}
        else "image"
    )


# ---------------------------------------------------------
# UPLOAD AND FILES
# ---------------------------------------------------------

@app.post("/api/upload")
async def upload(
    file: UploadFile = File(...),
    thumb: UploadFile = File(None),
    name: str = Form(""),
    taken_at: int = Form(0)
):
    safe = (name or file.filename or "upload").replace("/", "_")[:120]

    mime = (
        file.content_type
        or mimetypes.guess_type(safe)[0]
        or "application/octet-stream"
    )

    ext = Path(safe).suffix[:8]

    with db() as c:
        cur = c.execute(
            "INSERT INTO items(name,kind,size,taken_at,mime,created_at) "
            "VALUES(?,?,0,?,?,?)",
            (
                safe,
                kind_of(safe, mime),
                taken_at or int(time.time()),
                mime,
                int(time.time())
            )
        )
        iid = cur.lastrowid

    dest = MEDIA / f"{iid}{ext}"
    size = 0

    with dest.open("wb") as f:
        while True:
            chunk = await file.read(1 << 20)
            if not chunk:
                break

            size += len(chunk)

            if size > MAX_BYTES:
                f.close()
                dest.unlink(missing_ok=True)

                with db() as c:
                    c.execute("DELETE FROM items WHERE id=?", (iid,))

                return JSONResponse(
                    {"ok": False, "msg": "File too large"},
                    413
                )

            f.write(chunk)

    if thumb is not None:
        data = await thumb.read()
        if data:
            (THUMBS / f"{iid}.jpg").write_bytes(data)

    if not (THUMBS / f"{iid}.jpg").exists():
        try:
            im = Image.open(dest)
            im.thumbnail((480, 480))
            im.convert("RGB").save(
                THUMBS / f"{iid}.jpg",
                "JPEG",
                quality=72
            )
        except Exception:
            pass

    with db() as c:
        c.execute(
            "UPDATE items SET size=? WHERE id=?",
            (size, iid)
        )

    return {"ok": True, "id": iid}


@app.get("/thumb/{iid}")
def thumb(iid: int):
    p = THUMBS / f"{iid}.jpg"

    if p.exists():
        return FileResponse(
            p,
            media_type="image/jpeg",
            headers={
                "Cache-Control": "public, max-age=604800"
            }
        )

    return full(iid)


@app.get("/full/{iid}")
def full(iid: int):
    with db() as c:
        r = c.execute(
            "SELECT * FROM items WHERE id=?",
            (iid,)
        ).fetchone()

    if not r:
        return Response(status_code=404)

    p = next(iter(MEDIA.glob(f"{iid}.*")), None)

    if p and p.exists():
        return FileResponse(
            p,
            media_type=r["mime"] or "application/octet-stream",
            filename=r["name"]
        )

    if r["ia_id"] and r["ia_path"]:
        url = (
            f"https://archive.org/download/"
            f"{r['ia_id']}/{quote(r['ia_path'])}"
        )

        def gen():
            with requests.get(
                url,
                stream=True,
                timeout=180
            ) as resp:
                resp.raise_for_status()
                for ch in resp.iter_content(1 << 16):
                    if ch:
                        yield ch

        return StreamingResponse(
            gen(),
            media_type=r["mime"] or "application/octet-stream"
        )

    return Response(status_code=404)


@app.get("/face/{fid}")
def face(fid: str):
    p = FACES / Path(fid).name
    return FileResponse(p) if p.exists() else Response(status_code=404)


@app.get("/api/download/{iid}")
def download(iid: int):
    return full(iid)


# ---------------------------------------------------------
# LISTING
# ---------------------------------------------------------

@app.get("/api/items")
def items(
    view: str = "all",
    k: str = "",
    q: str = "",
    kind: str = "all",
    fav: str = "",
    sort: str = "new",
    offset: int = 0,
    limit: int = 60
):
    w = []
    a = []

    if view == "trash":
        w.append("deleted_at IS NOT NULL")
    else:
        w.append("deleted_at IS NULL")

        if view == "fav" or fav:
            w.append("favorite=1")
        elif view == "app":
            w.append("app=?")
            a.append(k)
        elif view == "folder":
            w.append("folder=?")
            a.append(k)

    if kind in ("image", "video"):
        w.append("kind=?")
        a.append(kind)

    if q:
        w.append("name LIKE ?")
        a.append(f"%{q}%")

    order = {
        "old": "taken_at ASC",
        "name": "name COLLATE NOCASE ASC",
        "big": "size DESC"
    }.get(sort, "taken_at DESC")

    sql = (
        f"SELECT * FROM items WHERE {' AND '.join(w)} "
        f"ORDER BY {order} LIMIT ? OFFSET ?"
    )

    with db() as c:
        rows = c.execute(
            sql,
            (*a, min(limit, 200), offset)
        ).fetchall()

    return {"items": [ser(r) for r in rows]}


@app.get("/api/albums")
def albums():
    with db() as c:
        live = "deleted_at IS NULL"

        total = c.execute(
            f"SELECT COUNT(*) n, COALESCE(SUM(size),0) b "
            f"FROM items WHERE {live}"
        ).fetchone()

        fav = c.execute(
            f"SELECT COUNT(*) n FROM items "
            f"WHERE {live} AND favorite=1"
        ).fetchone()["n"]

        vids = c.execute(
            f"SELECT COUNT(*) n FROM items "
            f"WHERE {live} AND kind='video'"
        ).fetchone()["n"]

        tr = c.execute(
            "SELECT COUNT(*) n, COALESCE(SUM(size),0) b "
            "FROM items WHERE deleted_at IS NOT NULL"
        ).fetchone()

        apps = c.execute(
            f"SELECT app k, COUNT(*) n, COALESCE(SUM(size),0) b, "
            f"COUNT(DISTINCT folder) f FROM items WHERE {live} "
            f"GROUP BY app ORDER BY b DESC"
        ).fetchall()

        folders = c.execute(
            f"SELECT folder k, COUNT(*) n FROM items WHERE {live} "
            f"GROUP BY folder ORDER BY k"
        ).fetchall()

    return {
        "total": total["n"],
        "bytes": total["b"],
        "fav": fav,
        "videos": vids,
        "trash": tr["n"],
        "trashbytes": tr["b"],
        "retention": RETENTION,
        "shared": "/Aperture",
        "folders": [dict(f) for f in folders],
        "apps": [dict(x) for x in apps],
        "caps": {
            "opencv": CV,
            "face_mode": "haar" if CV else "off",
            "ffmpeg": False
        },
        "warm": {"done": 1, "total": 1}
    }


@app.get("/api/info/{iid}")
def info(iid: int):
    with db() as c:
        r = c.execute(
            "SELECT * FROM items WHERE id=?",
            (iid,)
        ).fetchone()

    if not r:
        return {"ok": False}

    d = ser(r)
    d.update({
        "ok": True,
        "path": f"/Aperture/{r['folder']}/{r['name']}",
        "parent": r["folder"]
    })

    return d


@app.post("/api/fav")
async def fav(req: Request):
    b = await req.json()

    with db() as c:
        c.execute(
            "UPDATE items SET favorite=? WHERE id=?",
            (1 if b.get("value") else 0, int(b["id"]))
        )

    return {"ok": True}


@app.post("/api/rename")
async def rename(req: Request):
    b = await req.json()

    with db() as c:
        c.execute(
            "UPDATE items SET name=? WHERE id=?",
            (b["name"], int(b["id"]))
        )

    return {"ok": True, "name": b["name"]}


@app.post("/api/move")
async def move(req: Request):
    b = await req.json()

    with db() as c:
        for i in b.get("ids", []):
            c.execute(
                "UPDATE items SET folder=? WHERE id=?",
                (b.get("folder", "Pictures"), int(i))
            )

    return {"moved": b.get("ids", [])}


@app.post("/api/mkdir")
async def mkdir(req: Request):
    b = await req.json()

    return {
        "ok": True,
        "path": f"/Aperture/Pictures/{b.get('name', 'New folder')}"
    }


@app.get("/api/folders")
def folders(app_name: str = ""):
    with db() as c:
        rows = c.execute(
            "SELECT folder k, COUNT(*) n FROM items "
            "WHERE app=? AND deleted_at IS NULL GROUP BY folder",
            (app_name,)
        ).fetchall()

    return {"folders": [dict(r) for r in rows], "files": 0}


@app.get("/api/subfolders")
def subfolders(path: str = ""):
    return {"folders": [], "files": 0}


@app.post("/api/trash")
async def trash(req: Request):
    b = await req.json()
    ids = [int(i) for i in b.get("ids", [])]

    with db() as c:
        for i in ids:
            c.execute(
                "UPDATE items SET deleted_at=? WHERE id=?",
                (int(time.time()), i)
            )

    return {"ids": ids}


@app.get("/api/trash-progress/{token}")
def trash_progress(token: str):
    return {
        "stage": "Moving to Trash",
        "percent": 100,
        "done": 1,
        "total": 1
    }


@app.post("/api/restore")
async def restore(req: Request):
    ids = [
        int(i)
        for i in (await req.json()).get("ids", [])
    ]

    with db() as c:
        for i in ids:
            c.execute(
                "UPDATE items SET deleted_at=NULL WHERE id=?",
                (i,)
            )

    return {"ids": ids}


@app.post("/api/forever")
async def forever(req: Request):
    ids = [
        int(i)
        for i in (await req.json()).get("ids", [])
    ]

    n = 0

    with db() as c:
        for i in ids:
            r = c.execute(
                "SELECT ia_id FROM items WHERE id=?",
                (i,)
            ).fetchone()

            if r and r["ia_id"]:
                threading.Thread(
                    target=ia_delete_item,
                    args=(r["ia_id"],),
                    daemon=True
                ).start()

            for p in MEDIA.glob(f"{i}.*"):
                p.unlink(missing_ok=True)

            (THUMBS / f"{i}.jpg").unlink(missing_ok=True)

            c.execute(
                "DELETE FROM items WHERE id=?",
                (i,)
            )

            n += 1

    return {"deleted": n}


@app.post("/api/scan")
def scan():
    return {"ok": True}


@app.post("/api/warm")
def warm():
    return {"ok": True}


# ---------------------------------------------------------
# JOB STATUS
# ---------------------------------------------------------

FJ = {
    "running": False,
    "msg": "idle",
    "total": 0,
    "done": 0
}


@app.get("/api/job")
def job():
    return {
        "running": FJ.get("running", False),
        "msg": FJ.get("msg", "idle"),
        "total": FJ.get("total", 0),
        "done": FJ.get("done", 0),
        "warm": {
            "running": False,
            "done": 1,
            "total": 1
        }
    }


# ---------------------------------------------------------
# INTERNET ARCHIVE
# ---------------------------------------------------------

CL = {
    "status": "Idle",
    "percent": 0,
    "done": 0,
    "total": 0,
    "running": False
}

_lock = threading.Lock()


def ia_headers(mime, title):
    return {
        "Authorization": f"LOW {IA_KEY}:{IA_SECRET}",
        "x-archive-auto-make-bucket": "1",
        "x-archive-meta-mediatype": "image",
        "x-archive-meta-collection": "opensource",
        "x-archive-meta-subject": "aperture-gallery",
        "x-archive-meta-title": title,
        "Content-Type": mime
    }


def ia_delete_item(ia_id):
    try:
        requests.post(
            "https://archive.org/services/tasks.php",
            data={
                "identifier": ia_id,
                "cmd": "delete",
                "comment": "Aperture"
            },
            timeout=60
        )
    except Exception:
        pass


def ia_push(iid):
    with db() as c:
        r = c.execute(
            "SELECT * FROM items WHERE id=?",
            (iid,)
        ).fetchone()

    if not r:
        CL.update(status="Failed", running=False)
        return

    p = next(iter(MEDIA.glob(f"{iid}.*")), None)

    if not p:
        CL.update(status="Failed", running=False)
        return

    ia_id = f"aperture-{secrets.token_hex(6)}"

    path = (
        f"{r['cloud_folder'].strip('/')}/{r['name']}"
    ).lstrip("/")

    try:
        with p.open("rb") as f:
            resp = requests.put(
                f"https://s3.us.archive.org/{ia_id}/{quote(path)}",
                data=f,
                headers=ia_headers(
                    r["mime"] or "application/octet-stream",
                    r["name"]
                ),
                timeout=1800
            )

        if resp.status_code not in (200, 201):
            raise RuntimeError(resp.text[:200])

        with db() as c:
            c.execute(
                "UPDATE items SET "
                "state=CASE WHEN state='local' THEN 'both' "
                "ELSE 'cloud' END, ia_id=?, ia_path=? WHERE id=?",
                (ia_id, path, iid)
            )

        CL.update(
            status="Completed",
            percent=100,
            running=False,
            done=CL.get("done", 0) + 1
        )

    except Exception as e:
        CL.update(
            status="Failed",
            percent=0,
            running=False,
            msg=str(e)[:160]
        )


@app.post("/api/cloud/upload")
async def cloud_upload(req: Request):
    b = await req.json()

    if not IA_OK:
        return {
            "ok": False,
            "msg": "Server has no Archive.org keys configured"
        }

    iid = int(b["media_id"])

    if CL.get("running"):
        return {
            "ok": False,
            "msg": "An upload is already running"
        }

    CL.update(
        status="Preparing",
        percent=5,
        running=True,
        done=0,
        total=1
    )

    threading.Thread(
        target=ia_push,
        args=(iid,),
        daemon=True
    ).start()

    return {"ok": True}


@app.get("/api/cloud/progress")
def cloud_progress():
    return CL


@app.get("/api/cloud/download-progress/{iid}")
def dl_progress(iid: int):
    return {
        "percent": 100,
        "downloaded": 1,
        "total": 1,
        "stage": "Done"
    }


@app.post("/api/cloud/download")
async def cloud_download(req: Request):
    iid = int((await req.json())["media_id"])

    with db() as c:
        r = c.execute(
            "SELECT * FROM items WHERE id=?",
            (iid,)
        ).fetchone()

    if not r or not r["ia_id"]:
        return {"ok": False, "msg": "Not in cloud"}

    url = (
        f"https://archive.org/download/"
        f"{r['ia_id']}/{quote(r['ia_path'])}"
    )

    dest = MEDIA / f"{iid}{Path(r['name']).suffix}"

    with requests.get(
        url,
        stream=True,
        timeout=600
    ) as resp:
        resp.raise_for_status()

        with dest.open("wb") as f:
            for ch in resp.iter_content(1 << 16):
                if ch:
                    f.write(ch)

    with db() as c:
        c.execute(
            "UPDATE items SET state='both' WHERE id=?",
            (iid,)
        )

    return {"ok": True}


@app.post("/api/cloud/delete-from-phone")
async def del_phone(req: Request):
    ids = [
        int(i)
        for i in (await req.json()).get("ids", [])
    ]

    for i in ids:
        for p in MEDIA.glob(f"{i}.*"):
            p.unlink(missing_ok=True)

        with db() as c:
            c.execute(
                "UPDATE items SET state='cloud' WHERE id=?",
                (i,)
            )

    return {"deleted": len(ids)}


@app.post("/api/cloud/delete-from-cloud")
async def del_cloud(req: Request):
    ids = [
        int(i)
        for i in (await req.json()).get("ids", [])
    ]

    for i in ids:
        with db() as c:
            r = c.execute(
                "SELECT ia_id, state FROM items WHERE id=?",
                (i,)
            ).fetchone()

            if not r:
                continue

            if r["ia_id"]:
                threading.Thread(
                    target=ia_delete_item,
                    args=(r["ia_id"],),
                    daemon=True
                ).start()

            if (
                r["state"] == "cloud"
                and not list(MEDIA.glob(f"{i}.*"))
            ):
                c.execute(
                    "DELETE FROM items WHERE id=?",
                    (i,)
                )
            else:
                c.execute(
                    "UPDATE items SET state='local', "
                    "ia_id=NULL, ia_path=NULL WHERE id=?",
                    (i,)
                )

    return {"deleted": len(ids)}


def ia_search_items():
    ids = []
    page = 1
    while page <= 20:
        try:
            r = requests.get(
                "https://archive.org/advancedsearch.php",
                params={
                    "q": "identifier:aperture-*",
                    "fl[]": "identifier",
                    "rows": 500,
                    "page": page,
                    "output": "json",
                },
                timeout=60,
            )
            r.raise_for_status()
            docs = r.json().get("response", {}).get("docs", [])
        except Exception:
            break
        if not docs:
            break
        ids += [d.get("identifier") for d in docs if d.get("identifier")]
        if len(docs) < 500:
            break
        page += 1
    return ids


@app.post("/api/cloud/resync")
def cloud_resync():
    if not IA_OK:
        return {"ok": False, "msg": "Server has no Archive.org keys configured"}
    found = 0
    added = 0
    skip_fmt = {"Metadata", "Archive BitTorrent", "SQLite", "Item Tile", "JPEG Thumb", "PNG Thumb"}
    for ia_id in ia_search_items():
        try:
            meta = requests.get(
                f"https://archive.org/metadata/{ia_id}", timeout=60
            ).json()
        except Exception:
            continue
        for f in meta.get("files", []):
            fname = f.get("name") or ""
            fmt = f.get("format") or ""
            if not fname or fmt in skip_fmt or "Thumb" in fmt:
                continue
            if fname.endswith(("_meta.xml", "_files.xml", ".torrent", ".sqlite")):
                continue
            found += 1
            try:
                size = int(f.get("size") or 0)
            except Exception:
                size = 0
            mime = mimetypes.guess_type(fname)[0] or "application/octet-stream"
            try:
                taken = int(f.get("mtime")) if f.get("mtime") else int(time.time())
            except Exception:
                taken = int(time.time())
            folder = str(Path(fname).parent)
            if folder == ".":
                folder = ""
            with db() as c:
                row = c.execute(
                    "SELECT id FROM items WHERE ia_id=? AND ia_path=?",
                    (ia_id, fname),
                ).fetchone()
                if row:
                    c.execute(
                        "UPDATE items SET size=?, deleted_at=NULL, "
                        "state=CASE WHEN state='local' THEN 'both' ELSE 'cloud' END "
                        "WHERE id=?",
                        (size, row["id"]),
                    )
                else:
                    c.execute(
                        "INSERT INTO items(name,kind,size,taken_at,mime,created_at,"
                        "state,ia_id,ia_path,cloud_folder,app,folder) "
                        "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        (
                            Path(fname).name,
                            kind_of(fname, mime),
                            size,
                            taken,
                            mime,
                            int(time.time()),
                            "cloud",
                            ia_id,
                            fname,
                            folder,
                            "Cloud",
                            folder or "Cloud",
                        ),
                    )
                    added += 1
    return {"ok": True, "found": found, "added": added}


def ia_list_server():
    out = []
    if not IA_OK:
        return out
    hdr = {"Authorization": f"LOW {IA_KEY}:{IA_SECRET}"}
    try:
        r = requests.get("https://s3.us.archive.org/", headers=hdr, timeout=60)
        for bn in re.findall(r"<Name>(.*?)</Name>", r.text):
            try:
                rb = requests.get(f"https://s3.us.archive.org/{bn}", headers=hdr, timeout=60)
                for ch in rb.text.split("<Contents>")[1:]:
                    mk = re.search(r"<Key>(.*?)</Key>", ch)
                    ms = re.search(r"<Size>(\d+)</Size>", ch)
                    if not mk:
                        continue
                    k = mk.group(1)
                    low = k.lower()
                    if (low.endswith("_meta.xml") or low.endswith("_files.xml") or low.endswith(".torrent")
                            or low.endswith(".sqlite") or "__ia_thumb" in low or low.endswith("_thumb.jpg")):
                        continue
                    out.append({
                        "ia_id": bn, "ia_path": k,
                        "name": k.rsplit("/", 1)[-1],
                        "size": int(ms.group(1)) if ms else 0,
                    })
            except Exception:
                continue
    except Exception:
        pass
    return out


@app.get("/api/cloud/album")
def cloud_album():
    arch = ia_list_server()
    with db() as c:
        rows = c.execute("SELECT * FROM items WHERE deleted_at IS NULL").fetchall()
    bypath = {}
    for r in rows:
        if r["ia_id"] and r["ia_path"]:
            bypath[(r["ia_id"], r["ia_path"])] = r
    seen = set()
    items = []
    for a in arch:
        key = (a["ia_id"], a["ia_path"])
        seen.add(key)
        r = bypath.get(key)
        has_local = r is not None and next(iter(MEDIA.glob(f"{r['id']}.*")), None) is not None
        st = "both" if has_local else "cloud"
        items.append({
            "id": len(items), "name": a["name"], "kind": kind_of(a["name"], None),
            "size": a["size"], "taken_at": 0, "app": "Cloud", "favorite": 0,
            "deleted_at": None, "storage_state": st, "cloud_state": st,
            "n_faces": 0, "cloud_folder": "", "duration": 0,
            "ia_id": a["ia_id"], "ia_path": a["ia_path"],
        })
    for r in rows:
        if (r["ia_id"], r["ia_path"]) in seen:
            continue
        if r["state"] == "local":
            continue
        items.append(ser(r))
    return {"items": items}


@app.get("/api/cloud/folders/tree")
def cloud_tree(section: str = "", parent: str = ""):
    with db() as c:
        rows = c.execute(
            "SELECT path FROM cfolders "
            "WHERE section=? AND path LIKE ? ORDER BY path",
            (section, f"{parent}%")
        ).fetchall()

    out = []

    for r in rows:
        rel = r["path"][len(parent):].strip("/")

        if rel and "/" not in rel:
            out.append({
                "name": rel,
                "path": r["path"]
            })

    return {"ok": True, "folders": out}


@app.post("/api/cloud/folders/tree")
async def cloud_tree_new(req: Request):
    b = await req.json()

    p = "/".join(
        x for x in (
            b.get("parent", "").strip("/"),
            b.get("name", "").strip("/")
        )
        if x
    )

    with db() as c:
        c.execute(
            "INSERT OR IGNORE INTO cfolders(section,path) "
            "VALUES(?,?)",
            (b.get("section", ""), p)
        )

    return {"ok": True, "path": p}


@app.post("/api/cloud/folders/delete")
async def cloud_tree_del(req: Request):
    b = await req.json()

    with db() as c:
        c.execute(
            "UPDATE items SET cloud_folder=? WHERE cloud_folder=?",
            (
                b["path"].rsplit("/", 1)[0]
                if "/" in b["path"] else "",
                b["path"]
            )
        )

        c.execute(
            "DELETE FROM cfolders WHERE path LIKE ?",
            (b["path"] + "%",)
        )

    return {"ok": True}


@app.post("/api/cloud/subfolder")
async def cloud_subfolder(req: Request):
    b = await req.json()

    with db() as c:
        for i in b.get("ids", []):
            c.execute(
                "UPDATE items SET cloud_folder=? WHERE id=?",
                (b.get("folder") or "", int(i))
            )

    return {"ok": True}


# ---------------------------------------------------------
# FACE RECOGNITION
# ---------------------------------------------------------

@app.get("/api/faces/status")
def fstatus():
    if not CV:
        return {
            "available": False,
            "why": "opencv not installed",
            "images": 0,
            "processed": 0,
            "faces": 0,
            "people": 0,
            "pending": 0,
            "job": FJ
        }

    with db() as c:
        n = c.execute(
            "SELECT COUNT(*) n FROM items "
            "WHERE kind='image' AND deleted_at IS NULL"
        ).fetchone()["n"]

        p = c.execute(
            "SELECT COUNT(*) n FROM people"
        ).fetchone()["n"]

        f = c.execute(
            "SELECT COUNT(*) n FROM faces"
        ).fetchone()["n"]

    return {
        "available": True,
        "mode": "haar",
        "images": n,
        "processed": n,
        "faces": f,
        "people": p,
        "pending": 0,
        "job": FJ
    }


@app.post("/api/faces/install")
def finstall():
    return {"ok": True}


@app.post("/api/faces/stop")
def fstop():
    FJ["running"] = False
    return {"ok": True}


def vec_of(gray_crop):
    v = cv2.resize(
        gray_crop,
        (32, 32)
    ).astype("float32").ravel()

    v -= v.mean()
    n = (v * v).sum() ** 0.5 or 1

    return (v / n).tolist()


def match_person(vec, thr):
    best = -1
    bid = None

    with db() as c:
        for r in c.execute(
            "SELECT id, centroid FROM people "
            "WHERE centroid IS NOT NULL"
        ):
            cen = __import__("json").loads(r["centroid"])
            s = sum(a * b for a, b in zip(vec, cen))

            if s > best:
                best = s
                bid = r["id"]

    return (bid if best >= thr else None), best


def scan_job(thr):
    FJ.update(
        running=True,
        msg="Scanning",
        done=0,
        total=0
    )

    with db() as c:
        rows = c.execute(
            "SELECT id FROM items "
            "WHERE kind='image' AND deleted_at IS NULL"
        ).fetchall()

    FJ["total"] = len(rows)

    for row in rows:
        if not FJ["running"]:
            break

        iid = row["id"]
        p = next(iter(MEDIA.glob(f"{iid}.*")), None)

        FJ["done"] += 1

        if not p:
            continue

        try:
            img = cv2.imread(
                str(p),
                cv2.IMREAD_GRAYSCALE
            )

            if img is None:
                continue

            img = cv2.resize(
                img,
                (0, 0),
                fx=.5,
                fy=.5
            )

            img = cv2.equalizeHist(img)

            boxes = _HAAR.detectMultiScale(
                img,
                1.1,
                5,
                minSize=(36, 36)
            )

        except Exception:
            continue

        with db() as c:
            c.execute(
                "DELETE FROM faces WHERE item_id=?",
                (iid,)
            )

            c.execute(
                "UPDATE items SET n_faces=? WHERE id=?",
                (len(boxes), iid)
            )

        for (x, y, w, h) in boxes:
            crop = img[y:y + h, x:x + w]
            v = vec_of(crop)

            pid, score = match_person(v, thr)

            with db() as c:
                if pid is None:
                    cur = c.execute(
                        "INSERT INTO people(label,centroid,n) "
                        "VALUES(NULL,?,1)",
                        (__import__("json").dumps(v),)
                    )

                    pid = cur.lastrowid
                    fid = f"p{pid}_{iid}.jpg"

                    cv2.imwrite(
                        str(FACES / fid),
                        cv2.resize(crop, (160, 160))
                    )

                    c.execute(
                        "UPDATE people SET fid=? WHERE id=?",
                        (fid, pid)
                    )
                else:
                    c.execute(
                        "UPDATE people SET n=n+1 WHERE id=?",
                        (pid,)
                    )

                c.execute(
                    "INSERT INTO faces(item_id,person_id,vec) "
                    "VALUES(?,?,?)",
                    (
                        iid,
                        pid,
                        __import__("json").dumps(v)
                    )
                )

    FJ.update(
        running=False,
        msg=f"Done · {FJ['done']} images"
    )


@app.post("/api/faces/start")
async def fstart(req: Request):
    b = await req.json()

    if not CV:
        return {"started": False}

    if FJ.get("running"):
        return {"started": False}

    threading.Thread(
        target=scan_job,
        args=(float(b.get("thr", .5)),),
        daemon=True
    ).start()

    return {"started": True}


@app.get("/api/people")
def people():
    with db() as c:
        rows = c.execute(
            "SELECT id,label,fid,n FROM people "
            "WHERE n>0 ORDER BY n DESC"
        ).fetchall()

        pairs = c.execute(
            "SELECT a.person_id p1, b.person_id p2, COUNT(*) n "
            "FROM faces a JOIN faces b "
            "ON a.item_id=b.item_id AND a.person_id<b.person_id "
            "GROUP BY p1,p2 HAVING n>1 "
            "ORDER BY n DESC LIMIT 12"
        ).fetchall()

    return {
        "people": [dict(r) for r in rows],
        "pairs": [dict(p) for p in pairs]
    }


@app.post("/api/person/rename")
async def prename(req: Request):
    b = await req.json()

    with db() as c:
        c.execute(
            "UPDATE people SET label=? WHERE id=?",
            (
                b.get("label") or None,
                int(b["id"])
            )
        )

    return {"ok": True}


@app.post("/api/people/search")
async def psearch(req: Request):
    b = await req.json()

    ids = [int(i) for i in b.get("ids", [])]
    mode = b.get("mode", "together")
    lim = int(b.get("limit", 120))
    off = int(b.get("offset", 0))

    if not ids:
        return {"items": []}

    placeholders = ",".join("?" for _ in ids)

    with db() as c:
        if mode == "any":
            q = (
                "SELECT DISTINCT i.* FROM items i "
                "JOIN faces f ON f.item_id=i.id "
                f"WHERE f.person_id IN ({placeholders}) "
                "AND i.deleted_at IS NULL "
                "ORDER BY i.taken_at DESC LIMIT ? OFFSET ?"
            )

            rows = c.execute(
                q,
                (*ids, lim, off)
            ).fetchall()

        elif mode == "only":
            q = (
                "SELECT i.* FROM items i "
                "JOIN faces f ON f.item_id=i.id "
                "WHERE f.person_id=? AND i.n_faces=1 "
                "AND i.deleted_at IS NULL "
                "ORDER BY i.taken_at DESC LIMIT ? OFFSET ?"
            )

            rows = c.execute(
                q,
                (ids[0], lim, off)
            ).fetchall()

        else:
            q = (
                "SELECT i.* FROM items i "
                "JOIN faces f ON f.item_id=i.id "
                f"WHERE f.person_id IN ({placeholders}) "
                "AND i.deleted_at IS NULL "
                "GROUP BY i.id "
                f"HAVING COUNT(DISTINCT f.person_id)={len(ids)} "
                "ORDER BY i.taken_at DESC LIMIT ? OFFSET ?"
            )

            rows = c.execute(
                q,
                (*ids, lim, off)
            ).fetchall()

    return {"items": [ser(r) for r in rows]}


# ---------------------------------------------------------
# FRONTEND
# ---------------------------------------------------------

@app.get("/")
def root():
    return FileResponse(
        "index.html",
        media_type="text/html"
    )


@app.get("/app.js")
def js():
    return FileResponse(
        "app.js",
        media_type="application/javascript"
    )


@app.get("/sw.js")
def sw():
    return FileResponse(
        "sw.js",
        media_type="application/javascript",
        headers={"Service-Worker-Allowed": "/"}
    )


@app.get("/manifest.webmanifest")
def mf():
    return FileResponse(
        "manifest.webmanifest",
        media_type="application/manifest+json"
    )


@app.get("/icon-192.png")
def icon192():
    return FileResponse("icon-192.png", media_type="image/png")


@app.get("/icon-512.png")
def icon512():
    return FileResponse("icon-512.png", media_type="image/png")
