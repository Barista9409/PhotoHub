"""F7 + management REST API for the Android app. Token-protected; meant to be reached only on
the LAN or over Tailscale (spec §6: never exposed directly to the internet).

Family use: every person has their own token (`photohub user add`). Each request sees only the
shared space, their own personal space, and personal items they were granted (media_access).
Admins additionally organise the shared space and see every import job and the event log."""
from __future__ import annotations

import logging
import json
import os

import struct
from datetime import datetime, timezone
from pathlib import Path

from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, Response
from pydantic import BaseModel
from sqlalchemy import func, select

from . import derivatives, netinfo, similar, storage
from .dsm_login import login
from .config import Settings
from .db import (Album, AlbumItem, Database, Event, ImportItem, ImportJob, Location, Media, SimilarGroup,
                 SimilarMember, User, can_see, kv_get, kv_set, touch_media, utcnow, visible_clause)
from .users import by_token, redeem_invite

PACK_MAGIC = b"PHP1"
IMMUTABLE = {"Cache-Control": "private, max-age=31536000, immutable"}


class AlbumNew(BaseModel):
    name: str
    hashes: list[str] = []
    shared: bool = False


class AlbumName(BaseModel):
    name: str


class CopyTo(BaseModel):
    to: str  # shared / mine


class Move(BaseModel):
    hashes: list[str]
    to: str  # shared / mine


class Paths(BaseModel):
    paths: list[str]


class DateFix(BaseModel):
    file_hash: str
    taken_at: int  # ms since epoch, from the phone


class DateFixes(BaseModel):
    items: list[DateFix]


class SetDate(BaseModel):
    hashes: list[str]
    date: str  # local "YYYY-MM-DD" or "YYYY-MM-DDTHH:MM"


class Rotate(BaseModel):
    hashes: list[str]
    degrees: int  # clockwise: 90, -90, 180 (added to the current turn)


class LogItem(BaseModel):
    t: int | None = None
    kind: str = "info"   # crash / error / time / info
    name: str = ""
    ms: float | None = None
    msg: str | None = None


class LogBatch(BaseModel):
    device: str = ""
    version: str = ""
    items: list[LogItem] = []


class FavoriteSet(BaseModel):
    hashes: list[str]
    on: bool = True


class Birthday(BaseModel):
    date: str | None = None   # "YYYY-MM-DD"; empty = none


class Memo(BaseModel):
    text: str = ""


class AlbumMerge(BaseModel):
    ids: list[int]
    name: str | None = None


class Hashes(BaseModel):
    hashes: list[str]


UPDATE_REPO = os.environ.get("PHOTOHUB_UPDATE_REPO", "Barista9409/PhotoHub")


class Pins(BaseModel):
    ids: list[int]


class AlbumFiles(BaseModel):
    file_hashes: list[str]
    album_id: int | None = None
    name: str | None = None
    shared: bool = False


class Redeem(BaseModel):
    code: str
    device: str | None = None


class Login(BaseModel):
    username: str
    password: str
    otp: str | None = None
    device: str | None = None
    link_photos: bool = False  # keep the password (encrypted) to sync Synology Photos albums


class MySettings(BaseModel):
    takeout_target: str | None = None  # personal / shared
    backup_dir: str | None = None       # relative to the Photos folder; "" = automatic (MobileBackup/<phone>)
    drive_root: str | None = None       # relative to their home: where Cloud Sync puts their Google Drive; "" = automatic
    drive_photos_dir: str | None = None # relative to their home: where Drive's PhotoHub folder arrives; "" = automatic
    takeout_dir: str | None = None      # relative to their home: where Takeout ZIPs arrive; "" = automatic


class DeviceAlbum(BaseModel):
    name: str
    file_hashes: list[str]


class Keep(BaseModel):
    keep: list[int]


def _ms(dt: datetime | None) -> int | None:
    return int(dt.replace(tzinfo=timezone.utc).timestamp() * 1000) if dt else None


def create_app(settings: Settings, db: Database) -> FastAPI:
    app = FastAPI(title="PhotoHub", version="0.1.0")

    def auth(request: Request) -> User:
        h = request.headers.get("authorization", "")
        token = h[7:] if h.lower().startswith("bearer ") else request.query_params.get("token", "")
        user = by_token(db, token)
        if user is None:
            raise HTTPException(401, "bad token")
        return user

    def admin(user: User = Depends(auth)) -> User:
        if not user.is_admin:
            raise HTTPException(403, "admin only")
        return user

    def media_or_404(s, content_hash: str, user: User) -> Media:  # noqa: ANN001
        m = s.execute(select(Media).where(Media.content_hash == content_hash)).scalar_one_or_none()
        if m is None or not can_see(s, user, m):
            raise HTTPException(404)  # someone else's personal photo looks like "not found"
        return m

    def album_visible(user: User):  # noqa: ANN202
        return (Album.owner_id.is_(None)) | (Album.owner_id == user.id)

    @app.middleware("http")
    async def record_server_errors(request: Request, call_next):  # noqa: ANN001, ANN202
        """A failure inside the Synology (HTTP 500) goes into the error record with its reason, so it shows in
        the app's エラーの記録 next to the phones' own (otherwise only the container log has it)."""
        try:
            return await call_next(request)
        except Exception as e:
            import re as _re
            import traceback
            from . import applog
            path = _re.sub(r"/\d+", "/n", request.url.path)
            where = "".join(traceback.format_exception(type(e), e, e.__traceback__)[-3:])
            try:
                applog.store(settings, "Synology", "サーバー", os.environ.get("PHOTOHUB_BUILD", "dev"),
                             [{"at": int(__import__("time").time() * 1000), "kind": "error",
                               "name": f"Synologyの中で失敗 {path}", "msg": f"{type(e).__name__}: {e}\n{where}"[:1500]}])
            except Exception:  # noqa: BLE001
                pass
            raise

    @app.get("/api/health")
    def health() -> dict:
        # "app" lets the phone recognise a PhotoHub server when it looks around the home network
        return {"ok": True, "app": "photohub", "version": "0.1.0", "apply": settings.apply,
                "build": os.environ.get("PHOTOHUB_BUILD", "dev")}

    fails: dict[str, list[float]] = {}

    @app.post("/api/setup/redeem")
    def setup_redeem(body: Redeem, request: Request) -> dict:
        """Setup QR code -> this phone's own token. No token needed; the code is single-use."""
        import time
        ip = request.client.host if request.client else "?"
        recent = [t for t in fails.get(ip, []) if time.time() - t < 600]
        if len(recent) >= 10:
            raise HTTPException(429, "too many attempts")
        res = redeem_invite(db, settings, body.code, body.device)
        if res is None:
            fails[ip] = recent + [time.time()]
            raise HTTPException(400, "invalid or expired setup code")
        return res

    @app.post("/api/login")
    def dsm_login(body: Login, request: Request) -> dict:
        """DSM user name + password (+ 2-step code) -> this phone's own token."""
        import time
        ip = request.client.host if request.client else "?"
        recent = [t for t in fails.get(ip, []) if time.time() - t < 600]
        if len(recent) >= 10:
            raise HTTPException(429, "too many attempts")
        status_, res = login(db, settings, body.username, body.password, body.otp, body.device, body.link_photos)
        if status_ != "ok":
            if status_ not in ("otp_required", "unreachable", "need_username"):
                fails[ip] = recent + [time.time()]
            raise HTTPException(503 if status_ == "unreachable" else 401, status_)
        return {**res, "lan": netinfo.lan_url(settings), "remote": netinfo.remote_url(settings)}

    @app.put("/api/me/settings")
    def my_settings(body: MySettings, user: User = Depends(auth)) -> dict:
        """Each person's own Synology places (from the next photo on):
        takeout_target - photos from *their* Google Takeout / Drive go to their space or the shared one;
        backup_dir - the folder in their Photos where photos sent from the phone go."""
        from .db import log_event
        if body.takeout_target is not None and body.takeout_target not in ("personal", "shared"):
            raise HTTPException(400, "takeout_target must be personal or shared")
        if body.backup_dir:
            base = Path(user.personal_root or "/nonexistent").resolve()
            d = (base / body.backup_dir.strip("/")).resolve()
            if not d.is_relative_to(base) or d == base or not d.is_dir():
                raise HTTPException(400, "folder not found in your Photos folder")
        home = (settings.homes_root / user.name).resolve()
        for v in (body.drive_root, body.drive_photos_dir, body.takeout_dir):
            if v:
                d = (home / v.strip("/")).resolve()
                if not d.is_relative_to(home) or d == home or not d.is_dir():
                    raise HTTPException(400, "folder not found in your home folder")
        with db.session() as s:
            u = s.get(User, user.id)
            if body.drive_root is not None:
                u.drive_root = body.drive_root.strip("/") or None
            if body.drive_photos_dir is not None:
                u.drive_photos_dir = body.drive_photos_dir.strip("/") or None
            if body.takeout_dir is not None:
                u.takeout_dir = body.takeout_dir.strip("/") or None
            if body.takeout_target is not None:
                u.takeout_target = body.takeout_target
            if body.backup_dir is not None:
                u.backup_dir = body.backup_dir.strip("/") or None
            log_event(s, "info", "user_setting", f"{u.name}: takeout_target={u.takeout_target} backup_dir={u.backup_dir}")
            return {"takeout_target": u.takeout_target, "backup_dir": u.backup_dir or "", "drive_root": u.drive_root or "",
                    "drive_photos_dir": u.drive_photos_dir or "", "takeout_dir": u.takeout_dir or ""}

    @app.get("/api/me/folders")
    def my_folders(user: User = Depends(auth)) -> dict:
        """Folders inside the person's Photos folder (3 levels), to choose where phone photos go."""
        base = Path(user.personal_root or "/nonexistent")
        out: list[dict] = []
        if base.is_dir():
            def walk(d: Path, depth: int) -> None:
                try:
                    kids = sorted(p for p in d.iterdir() if p.is_dir() and not p.name.startswith((".", "@", "#")))
                except OSError:
                    return
                for k in kids:
                    rel = k.relative_to(base).as_posix()
                    out.append({"path": rel, "depth": depth})
                    if depth < 3 and len(out) < 500:
                        walk(k, depth + 1)
            walk(base, 1)
        # their home (for the Google Drive folder): two levels, without Photos
        home = settings.homes_root / user.name
        home_out: list[dict] = []
        try:
            for a in sorted(p for p in home.iterdir() if p.is_dir() and not p.name.startswith((".", "@", "#"))):
                if a.name == "Photos":
                    continue
                home_out.append({"path": a.name, "depth": 1})
                for b in sorted(p for p in a.iterdir() if p.is_dir() and not p.name.startswith((".", "@", "#"))):
                    home_out.append({"path": f"{a.name}/{b.name}", "depth": 2})
        except OSError:
            pass
        from .incoming import drive_dir
        dd = drive_dir(settings, user)
        detected = ""
        if dd.exists():
            try:
                detected = dd.parent.relative_to(home).as_posix() if dd.parent != home else ""
            except ValueError:  # outside the home folder, e.g. photohub/inbox/drive/<name>
                try:
                    shown = dd.parent if dd.name == "PhotoHub" else dd
                    detected = "/" + shown.relative_to(settings.root.parent).as_posix()
                except ValueError:
                    detected = ""
        # where Takeout ZIPs were last found automatically (shown when nothing is chosen)
        take = ""
        try:
            z = next(iter(sorted(home.glob("Takeout")) + sorted(home.glob("*/Takeout"))), None)
            take = z.relative_to(home).as_posix() if z else ""
        except (OSError, ValueError):
            pass
        return {"root": f"homes/{user.name}/Photos", "folders": out, "backup_dir": user.backup_dir or "",
                "home": f"homes/{user.name}", "home_folders": home_out, "drive_root": user.drive_root or "",
                "drive_detected": detected, "drive_photos_dir": user.drive_photos_dir or "",
                "takeout_dir": user.takeout_dir or "", "takeout_detected": take}

    @app.get("/api/me/browse")
    def browse(base: str = "home", path: str = "", user: User = Depends(auth)) -> dict:
        """One folder level inside the person's own home ("home") or Photos ("photos"), to pick a folder
        at any depth. Only folders; hidden and Synology system folders are left out."""
        root = (settings.homes_root / user.name) if base == "home" else Path(user.personal_root or "/nonexistent")
        root = root.resolve()
        d = (root / path.strip("/")).resolve()
        if not d.is_relative_to(root) or not d.is_dir():
            raise HTTPException(404, "folder not found")
        kids = []
        try:
            for p in sorted(d.iterdir(), key=lambda p: p.name.lower()):
                if p.is_dir() and not p.name.startswith((".", "@", "#")):
                    kids.append(p.name)
        except OSError:
            pass
        try:
            zips = sum(1 for _ in d.glob("*.zip"))
        except OSError:
            zips = 0
        return {"path": d.relative_to(root).as_posix() if d != root else "", "folders": kids[:1000], "zips": zips}

    @app.post("/api/device-albums")
    def device_albums(body: DeviceAlbum, user: User = Depends(auth)) -> dict:
        """A folder on the person's phone (LINE, Download, ...) -> their own album on the NAS.
        Photos are matched by whole-file hash; ones not on the NAS yet are linked on a later sync.
        Add-only: removing a photo from the phone folder does not remove it from the album."""
        name = body.name.strip()[:100]
        if not name:
            raise HTTPException(400, "empty name")
        hashes = list(dict.fromkeys(body.file_hashes))[:5000]
        from .albums import device_gone_key
        from .ingest import _album
        with db.session() as s:
            if kv_get(s, device_gone_key(user.id, name)):
                return {"album_id": 0, "matched": 0, "added": 0}   # deleted in the app: stays deleted
            album = _album(s, name, "device", user.id)
            matched = added = 0
            for m in s.execute(select(Media).where(Media.file_hash.in_(hashes), Media.status == "active",
                                                   visible_clause(user))).scalars():
                matched += 1
                if kv_get(s, f"devicerm:{album.id}:{m.id}"):
                    continue   # taken out of the album by hand
                if s.get(AlbumItem, (album.id, m.id)) is None:
                    s.add(AlbumItem(album_id=album.id, media_id=m.id))
                    touch_media(s, m)  # the phone gets the new album link on its next sync
                    added += 1
        return {"album_id": album.id, "matched": matched, "added": added}

    @app.post("/api/upload")
    async def upload(request: Request, user: User = Depends(auth)) -> dict:
        """Phone backup straight to the NAS. Body: the file. Headers: X-File-Hash (sha256), X-File-Name."""
        import os
        import tempfile
        from urllib.parse import unquote
        fh = request.headers.get("x-file-hash", "")
        name = unquote(request.headers.get("x-file-name", "upload"))
        if len(fh) != 64:
            raise HTTPException(400, "X-File-Hash required")
        tmp_dir = settings.root / "incoming" / ".tmp"
        tmp_dir.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=tmp_dir)
        size = 0
        try:
            with os.fdopen(fd, "wb") as f:
                async for chunk in request.stream():
                    size += len(chunk)
                    if size > 8 * 1024**3:
                        raise HTTPException(413, "too large")
                    f.write(chunk)
            # the phone's own date for the photo: files without a date inside (screenshots, PNG, saved
            # images) get it as their file time, so they are not dated "the day they arrived"
            taken = request.headers.get("x-taken-at", "")
            if taken.isdigit() and int(taken) > 0:
                t = int(taken) / 1000
                os.utime(tmp, (t, t))
            from .incoming import UploadRejected, store_upload
            try:
                return store_upload(db, settings, user, Path(tmp), fh, name,
                                    unquote(request.headers.get("x-device", "")), unquote(request.headers.get("x-rel-path", "")))
            except UploadRejected as e:
                raise HTTPException(400, str(e))
        finally:
            if Path(tmp).exists():
                Path(tmp).unlink()

    # ---- Takeout ZIP upload from the phone (resumable; ZIPs can be 50 GB) ------------------
    @app.post("/api/have")
    def have_files(body: Hashes, user: User = Depends(auth)) -> dict:
        """Which of these file hashes are safely on the NAS ('nas') or received ('queued')."""
        from .incoming import have
        return have(db, user, body.hashes)

    @app.post("/api/me/synology-probe")
    def synology_probe(user: User = Depends(auth)) -> dict:
        """Log in to Synology Photos as this person and report what its album APIs return (read only).
        Used once to confirm the undocumented API on this NAS before albums are synced."""
        from .photos_link import probe
        return probe(settings, user)

    @app.post("/api/me/photos-reindex")
    def photos_reindex(user: User = Depends(auth)) -> dict:
        """Ask Synology Photos to look at this person's folders again now (new photos appear in it)."""
        from .db import kv_get, kv_set
        from .photos_link import reindex
        with db.session() as s:
            pref = kv_get(s, "photos_reindex_form")
        r = reindex(settings, user, int(pref) if pref else None)
        if r["ok"]:
            with db.session() as s:
                kv_set(s, "photos_reindex_form", str(r["form"]))
                kv_set(s, f"reindex_due:{user.id}", "")
        return r

    @app.delete("/api/me/synology-link")
    def synology_unlink(user: User = Depends(auth)) -> dict:
        with db.session() as s:
            s.get(User, user.id).dsm_secret = None
        return {"ok": True}

    # ---- app updates through the Synology (a phone that cannot reach GitHub, e.g. its VPN lets only
    # PhotoHub through and that way has no internet): the Synology fetches them for it. The phone still
    # checks the file's hash and its signing key, so this path cannot hand it anything else.
    _app_cache: dict = {}

    def _github(url: str, timeout: float = 30):  # noqa: ANN202
        import httpx
        r = httpx.get(url, follow_redirects=True, timeout=timeout)
        r.raise_for_status()
        return r

    @app.get("/api/app/latest")
    def app_latest(user: User = Depends(auth)) -> dict:
        """PhotoHub.json of the newest app release (kept 10 minutes)."""
        import time
        hit = _app_cache.get("latest")
        if hit and time.time() - hit[0] < 600:
            return hit[1]
        try:
            data = _github(f"https://github.com/{UPDATE_REPO}/releases/latest/download/PhotoHub.json").json()
        except Exception as e:  # noqa: BLE001
            raise HTTPException(502, f"GitHub unreachable from the Synology: {e}") from e
        _app_cache["latest"] = (time.time(), data)
        return data

    @app.get("/api/app/apk/{name}")
    def app_apk(name: str, user: User = Depends(auth)):  # noqa: ANN201
        """The APK of a release, downloaded once to the Synology and handed to the phones from there."""
        import re as _re
        from fastapi.responses import FileResponse
        m = _re.fullmatch(r"photohub-(\d+(?:\.\d+){1,3})\.apk", name)
        if not m:
            raise HTTPException(404, "not an app file")
        d = settings.cache / "app"
        d.mkdir(parents=True, exist_ok=True)
        f = d / name
        if not f.exists():
            try:
                body = _github(f"https://github.com/{UPDATE_REPO}/releases/download/v{m.group(1)}/{name}", timeout=300).content
            except Exception as e:  # noqa: BLE001
                raise HTTPException(502, f"GitHub unreachable from the Synology: {e}") from e
            tmp = f.with_suffix(".part")
            tmp.write_bytes(body)
            tmp.replace(f)
            for old in d.glob("photohub-*.apk"):   # keep the newest few only
                if old != f and old.stat().st_mtime < f.stat().st_mtime - 30 * 86400:
                    old.unlink(missing_ok=True)
        return FileResponse(f, media_type="application/vnd.android.package-archive", filename=name)

    @app.get("/api/family/people")
    def family_people(user: User = Depends(auth)) -> dict:
        """The family's names (for an administrator looking at someone's Takeout import)."""
        if not user.is_admin:
            raise HTTPException(403, "administrators only")
        with db.session() as s:
            return {"names": [u.name for u in s.execute(select(User).order_by(User.id)).scalars()]}

    @app.get("/api/me/takeout")
    def my_takeout(who: str | None = None, user: User = Depends(auth)) -> dict:
        """Where this person's Google Photos migration is: ZIPs found, waiting, being imported, results.
        An administrator may look at another family member's (who=<name>)."""
        from .takeout import PROGRESS, takeout_sources
        if who and who != user.name:
            if not user.is_admin:
                raise HTTPException(403, "administrators only")
            with db.session() as s:
                other = s.execute(select(User).where(User.name == who)).scalars().first()
                if other is None:
                    raise HTTPException(404, "no such person")
                s.expunge(other)
            user = other
        def zinfo(p: Path) -> dict:
            try:
                return {"name": p.name, "bytes": p.stat().st_size}
            except OSError:
                return {"name": p.name, "bytes": 0}
        sources = [zinfo(p) for p in takeout_sources(settings, user)]
        inbox = settings.inbox / user.name
        waiting = [zinfo(p) for p in sorted(inbox.glob("*.zip"))] if inbox.is_dir() else []
        with db.session() as s:
            jobs = [{"id": j.id, "state": j.state, "archive": j.archive_name, "new": j.new_count or 0,
                     "duplicate": j.dup_count or 0, "error": j.error_count or 0,
                     "finished_at": j.finished_at.isoformat() if j.finished_at else None}
                    for j in s.execute(select(ImportJob).where(ImportJob.source == "takeout", ImportJob.user_id == user.id)
                                       .order_by(ImportJob.id.desc()).limit(10)).scalars()]
        cur = dict(PROGRESS.get(user.id) or {})
        # ZIPs already deleted after an error-free import, and imported ones still lying around
        from .db import KV
        pre = f"takeout_deleted:{user.name}/"
        with db.session() as s:
            deleted = [{"name": k.key[len(pre):], "at": k.value} for k in
                       s.execute(select(KV).where(KV.key.like(pre + "%")).order_by(KV.value.desc())).scalars()]
            done_names = set()
            for j in s.execute(select(ImportJob).where(ImportJob.source == "takeout", ImportJob.user_id == user.id,
                                                       ImportJob.state == "done")).scalars():
                done_names |= {n.strip() for n in (j.archive_name or "").split(",")}
        leftover = [z for z in sources if z["name"] in done_names]
        return {"apply": settings.apply, "sources": sources, "waiting": waiting, "current": cur or None, "jobs": jobs,
                "deleted": deleted, "leftover": leftover}

    @app.post("/api/me/takeout/cleanup")
    def my_takeout_cleanup(user: User = Depends(auth)) -> dict:
        """Delete Takeout ZIPs (in the person's Drive folder on the Synology) that were already imported
        without errors. With a two-way Cloud Sync task this also frees the space in Google Drive."""
        from .takeout import takeout_sources
        with db.session() as s:
            done_names = set()
            for j in s.execute(select(ImportJob).where(ImportJob.source == "takeout", ImportJob.user_id == user.id,
                                                       ImportJob.state == "done")).scalars():
                done_names |= {n.strip() for n in (j.archive_name or "").split(",")}
        n = 0
        for p in takeout_sources(settings, user):
            if p.name in done_names:
                try:
                    p.unlink()
                    n += 1
                    with db.session() as s:
                        kv_set(s, f"takeout_deleted:{user.name}/{p.name}", utcnow().isoformat())
                except OSError:
                    pass
        return {"deleted": n}

    # ---- 写真の整理 (organize.py) -------------------------------------------
    @app.post("/api/media/delete")
    def media_delete(body: Hashes, user: User = Depends(auth)) -> dict:
        from . import organize
        return {"trashed": organize.trash(db, settings, user, body.hashes), "days": settings.trash_days}

    @app.get("/api/trash")
    def trash_list(user: User = Depends(auth)) -> dict:
        from . import organize
        return {"days": settings.trash_days, "items": organize.trashed(db, settings, user)}

    @app.post("/api/trash/restore")
    def trash_restore(body: Hashes, user: User = Depends(auth)) -> dict:
        from . import organize
        return {"restored": organize.restore(db, settings, user, body.hashes)}

    @app.post("/api/trash/empty")
    def trash_empty(body: Hashes, user: User = Depends(auth)) -> dict:
        from . import organize
        return {"deleted": organize.purge(db, settings, user, hashes=body.hashes or None)}

    @app.post("/api/media/move")
    def media_move(body: Move, user: User = Depends(auth)) -> dict:
        from . import organize
        try:
            return {"moved": organize.move_space(db, settings, user, body.hashes, body.to)}
        except ValueError as e:
            raise HTTPException(400, str(e)) from e

    @app.get("/api/duplicates")
    def duplicates(user: User = Depends(auth)) -> dict:
        from . import organize
        items = organize.duplicate_files(db, settings, user)
        return {"items": items, "pending": organize.duplicates_pending(db), "removing": organize.removing_duplicates(db)}

    @app.post("/api/duplicates/remove")
    def duplicates_remove(body: Paths, user: User = Depends(auth)) -> dict:
        from . import organize
        return organize.remove_duplicates(db, settings, user, body.paths)

    @app.get("/api/suggestions/blurry")
    def suggestions_blurry(user: User = Depends(auth)) -> dict:
        from . import organize
        return {"items": organize.blurry(db, settings, user)}

    # ---- albums (albums.py) ------------------------------------------------------
    def _album_call(fn):  # noqa: ANN001, ANN202
        from .albums import AlbumError
        try:
            return fn()
        except AlbumError as e:
            raise HTTPException(400 if "empty" in str(e) else 404, str(e)) from e

    @app.post("/api/albums")
    def album_create(body: AlbumNew, user: User = Depends(auth)) -> dict:
        from . import albums
        return _album_call(lambda: {"id": albums.create(db, settings, user, body.name, body.hashes, body.shared)})

    @app.post("/api/albums/files")
    def albums_files(body: AlbumFiles, user: User = Depends(auth)) -> dict:
        """Photos shared from another app (LINE ...) into a new or existing album, by the file hashes the
        phone sent; the ones not filed yet go in when they are."""
        from . import albums as al
        return _album_call(lambda: al.add_files(db, settings, user, body.file_hashes, body.album_id, body.name, body.shared))

    # ---- pinned albums (each person's, kept on the Synology so every phone of theirs has them) ----------
    @app.get("/api/albums/pins")
    def pins_get(user: User = Depends(auth)) -> dict:
        from .db import kv_get
        with db.session() as s:
            return {"ids": json.loads(kv_get(s, f"pins:{user.id}") or "[]")}

    @app.put("/api/albums/pins")
    def pins_put(body: Pins, user: User = Depends(auth)) -> dict:
        from .db import kv_set
        ids = list(dict.fromkeys(body.ids))[:200]   # in the order people pinned them
        with db.session() as s:
            kv_set(s, f"pins:{user.id}", json.dumps(ids))
        return {"ids": ids}

    @app.put("/api/albums/{album_id}")
    def album_rename(album_id: int, body: AlbumName, user: User = Depends(auth)) -> dict:
        from . import albums
        return _album_call(lambda: (albums.rename(db, settings, user, album_id, body.name), {"ok": True})[1])

    @app.delete("/api/albums/{album_id}")
    def album_delete(album_id: int, user: User = Depends(auth)) -> dict:
        from . import albums
        return _album_call(lambda: (albums.delete(db, settings, user, album_id), {"ok": True})[1])

    # ---- search by what is in the photo ("犬", "海" ...: Synology Photos' recognition) ----------
    @app.get("/api/search/tags")
    def search_tags(q: str = "", user: User = Depends(auth)) -> dict:
        from .db import MediaTag
        with db.session() as s:
            base = (select(MediaTag.tag, func.count()).join(Media, Media.id == MediaTag.media_id)
                    .where(Media.status == "active", visible_clause(user)).group_by(MediaTag.tag))
            if not q.strip():   # the most common ones, as suggestions
                top = s.execute(base.order_by(func.count().desc()).limit(30)).all()
                return {"tags": [{"name": t, "count": n} for t, n in top], "hashes": []}
            like = f"%{q.strip()}%"
            found = s.execute(base.where(MediaTag.tag.like(like)).order_by(func.count().desc()).limit(20)).all()
            hashes = list(s.execute(select(Media.content_hash).join(MediaTag, MediaTag.media_id == Media.id)
                                    .where(MediaTag.tag.like(like), Media.status == "active", visible_clause(user))
                                    .distinct().limit(5000)).scalars())
        return {"tags": [{"name": t, "count": n} for t, n in found], "hashes": hashes}

    # ---- ♡ kept on the Synology ----------------------------------------------------------------
    @app.get("/api/favorites")
    def favorites_list(user: User = Depends(auth)) -> dict:
        from .db import Favorite
        with db.session() as s:
            return {"hashes": list(s.execute(select(Media.content_hash).join(Favorite, Favorite.media_id == Media.id)
                                             .where(Favorite.user_id == user.id)).scalars())}

    @app.post("/api/favorites")
    def favorites_set(body: FavoriteSet, user: User = Depends(auth)) -> dict:
        from .db import Favorite
        n = 0
        with db.session() as s:
            for m in s.execute(select(Media).where(Media.content_hash.in_(body.hashes[:5000]), visible_clause(user))).scalars():
                f = s.get(Favorite, (user.id, m.id))
                if body.on and f is None:
                    s.add(Favorite(user_id=user.id, media_id=m.id)); n += 1
                elif not body.on and f is not None:
                    s.delete(f); n += 1
        if n:   # the お気に入り album follows the ♡ at once, not at night
            from . import autoalbums
            try:
                autoalbums.favorites(db, settings)
            except Exception:  # noqa: BLE001 - the ♡ itself is saved; the night run catches up
                logging.getLogger(__name__).exception("favorite albums")
        return {"changed": n}

    # ---- a person's birthday (growth albums 「はると 1歳」) -------------------------------------
    @app.put("/api/albums/{album_id}/birthday")
    def album_birthday(album_id: int, body: Birthday, user: User = Depends(auth)) -> dict:
        from datetime import datetime as _dt
        from .db import kv_set
        with db.session() as s:
            a = s.get(Album, album_id)
            if a is None or a.origin != "person" or a.owner_id != user.id:
                raise HTTPException(404, "person album not found")
            if body.date:
                try:
                    _dt.strptime(body.date, "%Y-%m-%d")
                except ValueError:
                    raise HTTPException(400, "date must be YYYY-MM-DD")
            kv_set(s, f"birthday:{album_id}", body.date or "")
        from . import autoalbums
        return {"albums": autoalbums.growth(db, settings)}

    @app.get("/api/albums/{album_id}/birthday")
    def album_birthday_get(album_id: int, user: User = Depends(auth)) -> dict:
        from .db import kv_get
        with db.session() as s:
            return {"date": kv_get(s, f"birthday:{album_id}") or None}

    # ---- a short note on a photo (searchable) ---------------------------------------------------
    @app.post("/api/media/{content_hash}/memo")
    def media_memo(content_hash: str, body: Memo, user: User = Depends(auth)) -> dict:
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
            m = s.get(Media, m.id)
            m.description = body.text.strip()[:1000] or None
            touch_media(s, m)
        return {"ok": True}

    # ---- the weekly report ----------------------------------------------------------------------
    @app.get("/api/me/report")
    def my_report(days: int = 7, user: User = Depends(auth)) -> dict:
        from datetime import timedelta as _td
        from .db import Upload, disk_free_gb
        since = utcnow() - _td(days=max(1, min(days, 31)))
        with db.session() as s:
            saved = s.scalar(select(func.count()).select_from(Upload).where(Upload.user_id == user.id,
                                                                             Upload.processed_at >= since)) or 0
            waiting = s.scalar(select(func.count()).select_from(Upload).where(Upload.user_id == user.id,
                                                                               Upload.processed_at.is_(None))) or 0
            photos = s.scalar(select(func.count()).select_from(Media).where(Media.status == "active", Media.kind == "photo",
                                                                             visible_clause(user))) or 0
            videos = s.scalar(select(func.count()).select_from(Media).where(Media.status == "active", Media.kind == "video",
                                                                             visible_clause(user))) or 0
        return {"days": days, "saved": saved, "waiting": waiting, "photos": photos, "videos": videos,
                "free_gb": round(disk_free_gb(settings.library), 1)}

    @app.post("/api/media/copy")
    def media_copy(body: Move, user: User = Depends(auth)) -> dict:
        """Copy (not move) to the family's shared space ("shared") or to the person's own photos ("mine")."""
        from . import organize
        try:
            return {"copied": organize.copy_space(db, settings, user, body.hashes, body.to)}
        except ValueError as e:
            raise HTTPException(400, str(e))

    @app.post("/api/media/family")
    def media_family(body: FavoriteSet, user: User = Depends(auth)) -> dict:
        """「家族に共有」: own photos the whole family may see (no copy; the file stays where it is).
        on=false stops sharing."""
        n = 0
        with db.session() as s:
            for m in s.execute(select(Media).where(Media.content_hash.in_(body.hashes[:5000]), Media.owner_id == user.id,
                                                   Media.status == "active")).scalars():
                if bool(m.family_shared) != body.on:
                    m.family_shared = body.on
                    touch_media(s, m)
                    n += 1
        return {"changed": n}

    @app.post("/api/albums/{album_id}/family")
    def album_family(album_id: int, user: User = Depends(auth)) -> dict:
        """An own album -> a family album with the same photos (shared, not copied) that keeps following it."""
        from . import albums as al
        return _album_call(lambda: al.share_with_family(db, settings, user, album_id))

    @app.post("/api/albums/{album_id}/copy")
    def album_copy(album_id: int, body: CopyTo, user: User = Depends(auth)) -> dict:
        """An album to the family (a shared album with the same photos; own photos copied to the family
        folder) or to the person (an own album with the same photos; family photos copied to their Photos)."""
        from . import organize
        from .albums import _album_name_free
        with db.session() as s:
            a = s.get(Album, album_id)
            if a is None or not (a.owner_id is None or a.owner_id == user.id):
                raise HTTPException(404, "album not found")
            hashes = [m.content_hash for m in s.execute(select(Media).join(AlbumItem, AlbumItem.media_id == Media.id)
                                                         .where(AlbumItem.album_id == a.id, Media.status == "active")).scalars()]
            name = a.name
        try:
            copied = organize.copy_space(db, settings, user, hashes, body.to)
        except ValueError as e:
            raise HTTPException(400, str(e))
        from . import albums as al
        new_id = al.create(db, settings, user, _album_name_free(db, name, body.to == "shared", user), hashes,
                           shared=body.to == "shared")
        return {"album_id": new_id, "copied": copied}

    @app.post("/api/albums/{album_id}/move")
    def album_move(album_id: int, body: CopyTo, user: User = Depends(auth)) -> dict:
        """An album moved to the family (its own photos move into the family folder; the album becomes a
        family album) or to the person (family photos move into their Photos; the album becomes theirs)."""
        from . import albums as al
        from . import organize
        from .albums import _album_name_free
        with db.session() as s:
            a = s.get(Album, album_id)
            if a is None or not (a.owner_id is None or a.owner_id == user.id):
                raise HTTPException(404, "album not found")
            if (a.owner_id is None) == (body.to == "shared"):
                raise HTTPException(400, "the album is already there")
            hashes = [m.content_hash for m in s.execute(select(Media).join(AlbumItem, AlbumItem.media_id == Media.id)
                                                         .where(AlbumItem.album_id == a.id, Media.status == "active")).scalars()]
            name = a.name
        try:
            moved = organize.move_space(db, settings, user, hashes, body.to)
        except ValueError as e:
            raise HTTPException(400, str(e))
        new_id = al.create(db, settings, user, _album_name_free(db, name, body.to == "shared", user), hashes,
                           shared=body.to == "shared")
        try:
            al.delete(db, settings, user, album_id)   # the old one: deleting it is remembered (no comeback)
        except al.AlbumError:
            pass
        return {"album_id": new_id, "moved": moved}

    @app.post("/api/albums/merge")
    def albums_merge(body: AlbumMerge, user: User = Depends(auth)) -> dict:
        """Several albums -> the first one (optionally renamed); the others are deleted."""
        from . import albums as al
        try:
            return {"album_id": al.merge(db, settings, user, body.ids, body.name)}
        except al.AlbumError as e:
            raise HTTPException(400, str(e))

    @app.post("/api/albums/auto")
    def albums_auto(user: User = Depends(auth)) -> dict:  # noqa: D401
        """Make / refresh the automatic albums now (otherwise every night)."""
        from . import autoalbums
        return autoalbums.run_all(db, settings)

    @app.post("/api/albums/{album_id}/add")
    def album_add(album_id: int, body: Hashes, user: User = Depends(auth)) -> dict:
        from . import albums
        return _album_call(lambda: {"changed": albums.change(db, settings, user, album_id, body.hashes, [])})

    @app.post("/api/albums/{album_id}/remove")
    def album_remove(album_id: int, body: Hashes, user: User = Depends(auth)) -> dict:
        from . import albums
        return _album_call(lambda: {"changed": albums.change(db, settings, user, album_id, [], body.hashes)})

    @app.post("/api/albums/pull")
    def album_pull(user: User = Depends(auth)) -> dict:
        """Read this person's Synology Photos albums now."""
        from . import albums
        return albums.pull(db, settings, user)

    @app.post("/api/media/rotate")
    def media_rotate(body: Rotate, user: User = Depends(auth)) -> dict:
        """Turn photos upright (own and family photos). Returns each photo's new turn."""
        if body.degrees % 90:
            raise HTTPException(400, "degrees must be a multiple of 90")
        out: dict[str, int] = {}
        with db.session() as s:
            for m in s.execute(select(Media).where(Media.content_hash.in_(body.hashes[:5000]), Media.status == "active")).scalars():
                if m.kind != "photo" or not can_see(s, user, m):
                    continue
                m.rotation = ((m.rotation or 0) + body.degrees) % 360
                touch_media(s, m)
                out[m.content_hash] = m.rotation
        return {"rotation": out}

    @app.post("/api/media/set-date")
    def media_set_date(body: SetDate, user: User = Depends(auth)) -> dict:
        from datetime import datetime
        from .dates import set_by_hand
        try:
            local = datetime.fromisoformat(body.date if "T" in body.date else body.date + "T12:00")
        except ValueError as e:
            raise HTTPException(400, "date must be YYYY-MM-DD") from e
        return {"changed": set_by_hand(db, user.id, body.hashes, local, settings.default_tz_minutes)}

    @app.post("/api/media/dates")
    def media_dates(body: DateFixes, user: User = Depends(auth)) -> dict:
        """Photos that got the day they arrived as their date (no date inside the file): the phone knows
        the real one. Only dates that look like an arrival date are changed (close to when PhotoHub
        first saw the photo), and only to an earlier date. The file time is set too (Synology Photos uses it)."""
        import os
        from datetime import datetime, timedelta, timezone
        n = 0
        with db.session() as s:
            for fx in body.items[:2000]:
                when = datetime.fromtimestamp(fx.taken_at / 1000, tz=timezone.utc).replace(tzinfo=None)
                for m in s.execute(select(Media).where(Media.file_hash == fx.file_hash.lower(), Media.status == "active")).scalars():
                    if not can_see(s, user, m):
                        continue
                    arrival_like = m.taken_at is None or abs((m.taken_at - m.created_at).total_seconds()) < 2 * 86400
                    if not arrival_like or (m.taken_at is not None and when >= m.taken_at - timedelta(days=1)):
                        continue
                    m.taken_at, m.tz_offset = when, None
                    try:
                        os.utime(m.nas_path, (fx.taken_at / 1000, fx.taken_at / 1000))
                    except OSError:
                        pass
                    touch_media(s, m)
                    n += 1
        return {"fixed": n}

    @app.post("/api/drive-removed")
    def drive_removed_files(body: Hashes, user: User = Depends(auth)) -> dict:
        """The phone removed these from Google Drive; tidy the Synology's copy of the Drive folder."""
        from .incoming import drive_removed
        return {"deleted": drive_removed(db, settings, user, body.hashes)}

    @app.get("/api/me")
    def me(user: User = Depends(auth)) -> dict:
        return {"id": user.id, "name": user.name, "admin": user.is_admin, "takeout_target": user.takeout_target,
                # False = their Synology Photos folder (/homes/<name>/Photos) is not there: log in again
                "photo_folder": bool(user.personal_root and Path(user.personal_root).is_dir()),
                "backup_dir": user.backup_dir or "",
                "photos_linked": bool(user.dsm_secret)}

    @app.get("/api/status")
    def status(user: User = Depends(auth)) -> dict:
        vis = visible_clause(user)
        with db.session() as s:
            photos = s.scalar(select(func.count()).select_from(Media).where(Media.status == "active",
                                                                            Media.kind == "photo", vis))
            videos = s.scalar(select(func.count()).select_from(Media).where(Media.status == "active",
                                                                            Media.kind == "video", vis))
            jobs_q = select(ImportJob.id) if user.is_admin else select(ImportJob.id).where(ImportJob.user_id == user.id)
            dups = s.scalar(select(func.count()).select_from(ImportItem).where(ImportItem.result == "duplicate",
                                                                               ImportItem.job_id.in_(jobs_q)))
            open_groups = s.scalar(select(func.count()).select_from(SimilarGroup).where(
                SimilarGroup.status == "open", _group_scope(user)))
            last_import = kv_get(s, f"last_import_at:{user.id}")
            last_scan = kv_get(s, "last_scan_at")
            last_device = kv_get(s, f"last_device_sync:{user.id}")
            max_rev = s.scalar(select(func.max(Media.rev))) or 0
            scan_progress = kv_get(s, "scan_progress")
            cov = json.loads(kv_get(s, "album_coverage") or "{}").get(str(user.id))
        return {"album_coverage": cov, "user": user.name, "admin": user.is_admin,
                "photos": photos, "videos": videos, "stores": storage.store_counts(db, user),
                "last_import_at": last_import, "last_scan_at": last_scan, "last_device_sync_at": last_device,
                "duplicates": dups, "similar_open": open_groups, "rev": max_rev, "apply": settings.apply,
                "scan_progress": scan_progress or None,
                "build": os.environ.get("PHOTOHUB_BUILD", "dev"),
                "remote": netinfo.remote_url(settings),
                "amazon_heartbeat": (hb.isoformat() if (hb := storage.amazon_heartbeat(db, settings)) else None)}

    def _group_scope(user: User):  # noqa: ANN202
        """Similar groups a person may organise: their own space and the family's shared one
        (rejected photos go to the trash, restorable for 30 days)."""
        return (SimilarGroup.owner_id.is_(None)) | (SimilarGroup.owner_id == user.id)

    @app.get("/api/jobs")
    def jobs(limit: int = 50, user: User = Depends(auth)) -> list[dict]:
        with db.session() as s:
            names = {u.id: u.name for u in s.execute(select(User)).scalars()}
            q = select(ImportJob)
            if not user.is_admin:
                q = q.where(ImportJob.user_id == user.id)
            rows = s.execute(q.order_by(ImportJob.id.desc()).limit(min(limit, 500))).scalars()
            return [{"id": j.id, "source": j.source, "user": names.get(j.user_id), "archive": j.archive_name, "state": j.state,
                     "started_at": j.started_at.isoformat(), "finished_at": j.finished_at.isoformat() if j.finished_at else None,
                     "new": j.new_count, "duplicate": j.dup_count, "error": j.error_count, "message": j.message}
                    for j in rows]

    @app.get("/api/jobs/{job_id}/errors")
    def job_errors(job_id: int, user: User = Depends(auth)) -> list[dict]:
        with db.session() as s:
            job = s.get(ImportJob, job_id)
            if job is None or not (user.is_admin or job.user_id == user.id):
                raise HTTPException(404)
            rows = s.execute(select(ImportItem).where(ImportItem.job_id == job_id, ImportItem.result == "error")
                             .limit(1000)).scalars()
            return [{"path": i.original_path, "message": i.message} for i in rows]

    @app.get("/api/events", dependencies=[Depends(admin)])
    def events(limit: int = 100) -> list[dict]:
        with db.session() as s:
            rows = s.execute(select(Event).order_by(Event.id.desc()).limit(min(limit, 1000))).scalars()
            return [{"at": e.at.isoformat(), "level": e.level, "kind": e.kind, "message": e.message} for e in rows]

    # ---- F7 delta sync ---------------------------------------------------
    def _folder_of(m: Media, owners: dict) -> str:
        """The photo's folder inside its space (shared: the photo folder; personal: that person's
        Photos folder), e.g. "2024年 沖縄旅行" - for browsing by folder in the app."""
        root = settings.library if m.owner_id is None else owners.get(m.owner_id)
        if not root:
            return ""
        try:
            rel = Path(m.nas_path).parent.relative_to(root).as_posix()
        except ValueError:
            return ""
        return "" if rel == "." else rel

    @app.get("/api/sync")
    def sync(cursor: int = 0, limit: int = 2000, albums_tag: str = "", user: User = Depends(auth)) -> dict:
        """Changes since `cursor` (every change gets a higher rev; deletions stay as rows marked deleted,
        so nothing is missed). The album list is sent only when it differs from what the phone has
        (`albums_tag`, a fingerprint of the list, like an HTTP ETag)."""
        limit = max(1, min(limit, 5000))
        vis = visible_clause(user)
        with db.session() as s:
            rows = list(s.execute(select(Media).where(Media.rev > cursor, vis).order_by(Media.rev).limit(limit)).scalars())
            owners = {u.id: u.personal_root for u in s.execute(select(User)).scalars() if u.personal_root}
            my_albums = set(s.execute(select(Album.id).where(album_visible(user))).scalars())
            ids = [m.id for m in rows]
            # place names in one query (asking per photo made each page of 2000 take seconds)
            from .db import KV
            places = {k.key[6:]: k.value for k in s.execute(select(KV).where(KV.key.in_([f"place:{i}" for i in ids]))).scalars()} if ids else {}
            stores: dict[int, list[str]] = {}
            albums_of: dict[int, list[int]] = {}
            if ids:
                for loc in s.execute(select(Location).where(Location.media_id.in_(ids),
                                                            Location.state.in_(["present", "assumed", "queued"]))).scalars():
                    if loc.store == "amazon" and loc.state == "queued":
                        continue
                    if loc.store == "google" and loc.user_id != user.id:
                        continue  # the "G" badge means: in *your* Google account
                    stores.setdefault(loc.media_id, []).append(loc.store)
                for ai in s.execute(select(AlbumItem).where(AlbumItem.media_id.in_(ids))).scalars():
                    if ai.album_id in my_albums:
                        albums_of.setdefault(ai.media_id, []).append(ai.album_id)
            items = [{
                "hash": m.content_hash, "file_hash": m.file_hash, "kind": m.kind, "mime": m.mime,
                "taken_at": _ms(m.taken_at), "tz": m.tz_offset, "lat": m.lat, "lon": m.lon,
                "w": m.width, "h": m.height, "duration": m.duration, "bytes": m.bytes,
                "name": Path(m.nas_path).name, "folder": _folder_of(m, owners), "place": places.get(str(m.id)) or None,
                "albums": albums_of.get(m.id, []), "stores": sorted(stores.get(m.id, [])),
                "deleted": m.status != "active", "rev": m.rev, "rot": m.rotation or 0, "pair": m.pair_key, "desc": m.description,
                # mine / minefam (mine, also shown to the family) / shared / family (someone's, shown to
                # the family) / granted: マイフォト shows mine + minefam, ファミリー the rest
                "space": "shared" if m.owner_id is None else (
                    ("minefam" if m.family_shared else "mine") if m.owner_id == user.id
                    else ("family" if m.family_shared else "granted")),
            } for m in rows]
            # rev: when the album last changed (made, renamed, photos added) - 「最近使った順」 on the phones
            albums = [{"id": a.id, "name": a.name, "origin": a.origin, "shared": a.owner_id is None, "rev": a.rev or 0}
                      for a in s.execute(select(Album).where(album_visible(user)).order_by(Album.id)).scalars()]
            import hashlib
            tag = hashlib.sha1(json.dumps(albums, ensure_ascii=False).encode()).hexdigest()[:16]
            next_cursor = rows[-1].rev if rows else cursor
            more = bool(rows) and s.scalar(select(func.count()).select_from(Media).where(Media.rev > next_cursor, vis)) > 0
        return {"items": items, "albums": None if albums_tag == tag else albums, "albums_tag": tag,
                "cursor": next_cursor, "has_more": more}

    @app.post("/api/logs")
    def logs_store(body: LogBatch, user: User = Depends(auth)) -> dict:
        """The phone's own record: stops, errors and timings (kept 14 days on the Synology)."""
        from . import applog
        return {"stored": applog.store(settings, user.name, body.device, body.version, [i.model_dump() for i in body.items])}

    @app.get("/api/logs/summary")
    def logs_summary(days: int = 7, user: User = Depends(auth)) -> dict:
        """Grouped stops / errors and how long things take. Administrators see every phone in the family."""
        from . import applog
        return applog.summary(settings, max(1, min(days, 14)), None if user.is_admin else user.name)

    @app.post("/api/logs/reset")
    def logs_reset(user: User = Depends(auth)) -> dict:
        """Count again from now (administrators: the whole family's record)."""
        from . import applog
        if not user.is_admin:
            raise HTTPException(403, "administrators only")
        return {"since": applog.reset(settings)}

    @app.get("/api/logs/detail")
    def logs_detail(what: str, days: int = 7, user: User = Depends(auth)) -> dict:
        """One item of the record, every time it happened (newest first) with its whole message."""
        from . import applog
        return {"items": applog.detail(settings, what, max(1, min(days, 14)), None if user.is_admin else user.name)}

    @app.get("/api/aliases")
    def aliases(after: int = 0, user: User = Depends(auth)) -> dict:
        """Other files that turned out to be the same photo as one on the Synology (e.g. the phone's
        original in Google Drive, while the Synology keeps the Google Photos copy): file hash -> photo.
        Only the ones added since `after` (the `last` of the previous answer)."""
        from .db import Upload
        with db.session() as s:
            q = (select(Upload.rev, Upload.file_hash, Media.content_hash).join(Media, Media.id == Upload.media_id)
                 .where(Upload.file_hash != Media.file_hash, Media.status == "active", visible_clause(user)))
            rows = s.execute(q.where(Upload.rev > after) if after > 0 else q).all()
            last = s.scalar(select(func.max(Upload.rev))) or 0
        return {"items": sorted({(fh, h) for _, fh, h in rows}), "last": max(last, after)}

    @app.post("/api/thumbs")
    def thumbs(body: Hashes, user: User = Depends(auth)) -> Response:
        """Thumbnail pack: 'PHP1' u32 count, then per item: u16 len, hash, u32 len, webp bytes.
        Missing thumbnails are generated on the fly; still-missing ones get length 0."""
        hashes = body.hashes[:1000]
        parts = [PACK_MAGIC, struct.pack(">I", len(hashes))]
        with db.session() as s:
            ms = {m.content_hash: m for m in s.execute(select(Media).where(Media.content_hash.in_(hashes),
                                                                           visible_clause(user))).scalars()}
        for h in hashes:
            p = derivatives.path_for(settings, "thumb", h)
            if h not in ms:  # not visible to this person -> empty entry, like a missing one
                hb = h.encode()
                parts += [struct.pack(">H", len(hb)), hb, struct.pack(">I", 0)]
                continue
            if not p.exists():
                try:
                    derivatives.make(settings, ms[h], kinds=("thumb",))
                except Exception:
                    pass
            data = p.read_bytes() if p.exists() else b""
            hb = h.encode()
            parts += [struct.pack(">H", len(hb)), hb, struct.pack(">I", len(data)), data]
        return Response(b"".join(parts), media_type="application/octet-stream")

    def _derived(kind: str, content_hash: str, user: User) -> FileResponse:
        p = derivatives.path_for(settings, kind, content_hash)
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
        if not p.exists():
            derivatives.make(settings, m, kinds=(kind,))  # only the size asked for: a thumbnail stays quick
        if not p.exists():
            raise HTTPException(404)
        return FileResponse(p, media_type="image/webp", headers=IMMUTABLE)

    @app.get("/api/thumb/{content_hash}")
    def thumb(content_hash: str, user: User = Depends(auth)) -> FileResponse:
        return _derived("thumb", content_hash, user)

    @app.get("/api/preview/{content_hash}")
    def preview(content_hash: str, user: User = Depends(auth)) -> FileResponse:
        return _derived("preview", content_hash, user)

    @app.post("/api/playable/{content_hash}")
    def playable_prepare(content_hash: str, user: User = Depends(auth)) -> dict:
        """Make a phone-friendly MP4 of a video the phone cannot play (first time only; can take a while)."""
        from . import playable
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
        if not Path(m.nas_path).exists():
            raise HTTPException(410, "file not on NAS")
        try:
            p = playable.make(settings, m)
        except RuntimeError as e:
            raise HTTPException(422, str(e)) from e
        return {"ok": True, "bytes": p.stat().st_size}

    @app.get("/api/media/{content_hash}/probe")
    def media_probe(content_hash: str, user: User = Depends(auth)) -> dict:
        """What the Synology can tell about a video file (for "it does not play"): format, codecs,
        length, whether the file is complete and where its index is."""
        import json
        import subprocess
        from . import playable
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
        p = Path(m.nas_path)
        if not p.exists():
            return {"exists": False}
        r = subprocess.run([settings.ffprobe_bin, "-v", "error", "-show_entries",
                            "format=duration,bit_rate,format_name:stream=codec_type,codec_name,profile,pix_fmt,width,height,color_transfer",
                            "-of", "json", str(p)], capture_output=True, text=True, timeout=120)
        try:
            info = json.loads(r.stdout or "{}")
        except ValueError:
            info = {}
        return {"exists": True, "bytes": p.stat().st_size, "indexed_bytes": m.bytes, "path": str(p),
                "faststart": playable.is_faststart(p), "ready_copy": playable.path_for(settings, m).exists(),
                "copy_needed": playable.wants_copy(m),
                "streams": info.get("streams", []), "format": info.get("format", {}), "errors": r.stderr[-600:]}

    @app.head("/api/playable/{content_hash}")
    def playable_ready(content_hash: str, user: User = Depends(auth)) -> Response:
        """200 when the phone-friendly copy is already there (made ahead of time), 404 when not."""
        from . import playable
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
        return Response(status_code=200 if playable.path_for(settings, m).exists() else 404)

    @app.get("/api/playable/{content_hash}")
    def playable_get(content_hash: str, user: User = Depends(auth)) -> FileResponse:
        from . import playable
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
        p = playable.path_for(settings, m)
        if not p.exists():
            raise HTTPException(404, "prepare it first (POST)")
        return FileResponse(p, media_type="video/mp4", headers=IMMUTABLE)

    @app.get("/api/original/{content_hash}")
    def original(content_hash: str, user: User = Depends(auth)) -> FileResponse:
        """Original file; also used to stream videos (Range requests supported)."""
        with db.session() as s:
            m = media_or_404(s, content_hash, user)
        p = Path(m.nas_path)
        if not p.exists():
            raise HTTPException(410, "file not on NAS")
        return FileResponse(p, media_type=m.mime or None, filename=p.name, headers=IMMUTABLE)

    # ---- management --------------------------------------------------------
    @app.get("/api/similar")
    def similar_groups(status: str = "open", limit: int = 100, user: User = Depends(auth)) -> list[dict]:
        with db.session() as s:
            groups = list(s.execute(select(SimilarGroup).where(SimilarGroup.status == status, _group_scope(user))
                                    .order_by(SimilarGroup.id).limit(min(limit, 500))).scalars())
            out = []
            for g in groups:
                mem = s.execute(select(SimilarMember, Media).join(Media, Media.id == SimilarMember.media_id)
                                .where(SimilarMember.group_id == g.id)).all()
                out.append({"id": g.id, "status": g.status, "space": "shared" if g.owner_id is None else "mine", "members": [
                    {"media_id": m.id, "hash": m.content_hash, "w": m.width, "h": m.height, "bytes": m.bytes,
                     "taken_at": _ms(m.taken_at), "name": Path(m.nas_path).name, "keep": sm.keep}
                    for sm, m in mem]})
        return out

    bulk: dict[int, dict] = {}  # user id -> progress of "resolve all with the recommendation"

    @app.post("/api/similar/resolve-all")
    def similar_resolve_all(user: User = Depends(auth)) -> dict:
        """Every open group the person may organise: keep the recommended photo (the biggest picture,
        then the biggest file), the rest go to the trash. Runs in the background; poll GET."""
        import threading
        cur = bulk.get(user.id)
        if cur and cur.get("running"):
            return cur
        with db.session() as s:
            ids = list(s.execute(select(SimilarGroup.id).where(SimilarGroup.status == "open", _group_scope(user))
                                 .order_by(SimilarGroup.id)).scalars())
        st = bulk[user.id] = {"running": True, "total": len(ids), "done": 0, "trashed": 0, "failed": 0, "applied": settings.apply}

        def work() -> None:
            try:
                for gid in ids:
                    try:
                        with db.session() as s:
                            mem = s.execute(select(SimilarMember.media_id, Media.width, Media.height, Media.bytes)
                                            .join(Media, Media.id == SimilarMember.media_id)
                                            .where(SimilarMember.group_id == gid)).all()
                        if not mem:
                            st["failed"] += 1
                            continue
                        best = max(mem, key=lambda r: ((r.width or 0) * (r.height or 0), r.bytes or 0)).media_id
                        acts = similar.resolve(db, settings, gid, {best}, apply=settings.apply, user=user)
                        st["trashed"] += len(acts)
                    except Exception:  # noqa: BLE001 - one bad group must not stop the rest
                        st["failed"] += 1
                    st["done"] += 1
            finally:
                st["running"] = False

        threading.Thread(target=work, name="similar-all", daemon=True).start()
        return st

    @app.get("/api/similar/resolve-all")
    def similar_resolve_all_status(user: User = Depends(auth)) -> dict:
        with db.session() as s:
            open_n = s.execute(select(func.count()).select_from(SimilarGroup)
                               .where(SimilarGroup.status == "open", _group_scope(user))).scalar_one()
        return {**bulk.get(user.id, {"running": False, "total": 0, "done": 0, "trashed": 0, "failed": 0,
                                     "applied": settings.apply}), "open": open_n}

    @app.post("/api/similar/{group_id}/resolve")
    def similar_resolve(group_id: int, body: Keep, user: User = Depends(auth)) -> dict:
        try:
            actions = similar.resolve(db, settings, group_id, set(body.keep), apply=settings.apply, user=user)
        except similar.Forbidden as e:
            raise HTTPException(403, str(e))
        except ValueError as e:
            raise HTTPException(400, str(e))
        return {"applied": settings.apply, "actions": actions}

    @app.get("/api/google-candidates")
    def candidates(user: User = Depends(auth)) -> list[dict]:
        return storage.google_candidates(db, settings, user.id)  # only your own Google account

    @app.post("/api/google-candidates/{cid}/confirm")
    def candidates_confirm(cid: int, user: User = Depends(auth)) -> dict:
        try:
            return {"marked_removed": storage.confirm_cleanup(db, settings, cid, user.id)}
        except ValueError as e:
            raise HTTPException(404, str(e))

    @app.post("/api/amazon/heartbeat", dependencies=[Depends(admin)])
    def amazon_heartbeat() -> dict:
        storage.record_heartbeat(db)
        return {"ok": True}

    @app.post("/api/device-sync")
    def device_sync(user: User = Depends(auth)) -> dict:
        with db.session() as s:
            kv_set(s, f"last_device_sync:{user.id}", utcnow().isoformat())
        return {"ok": True}

    @app.exception_handler(Exception)
    async def errors(_: Request, exc: Exception) -> JSONResponse:  # pragma: no cover
        return JSONResponse({"error": str(exc)}, status_code=500)

    return app
