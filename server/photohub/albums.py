"""Albums managed from the app, kept the same as Synology Photos for people who linked their login.

PhotoHub's own album table stays the source the phones read. For linked people:
- pull: their Synology Photos albums are read every 15 minutes (and on demand) and mirrored here
  (photos are matched by file name + size); albums shared with others become family albums.
- push: creating / renaming / deleting an album and adding / removing photos in the app is sent to
  Synology Photos right away when the album came from there or the person is linked.
The Synology Photos API is undocumented: every call is best-effort and failures only get logged.
"""
from __future__ import annotations

from pathlib import Path

from sqlalchemy import select

from .config import Settings
from .db import KV, Album, AlbumItem, Database, Media, User, can_see, kv_get, kv_set, log_event, next_rev, touch_media

LIST = 100


class AlbumError(ValueError):
    pass


def _may_edit(user: User, a: Album) -> bool:
    return a.owner_id is None or a.owner_id == user.id


def _bump(s, a: Album) -> None:  # noqa: ANN001
    a.rev = next_rev(s)


def _media(s, user: User, hashes: list[str]) -> list[Media]:  # noqa: ANN001
    ms = s.execute(select(Media).where(Media.content_hash.in_(hashes[:5000]), Media.status == "active")).scalars()
    return [m for m in ms if can_see(s, user, m)]


# ---- app actions -------------------------------------------------------------------------------
def _album_name_free(db: Database, name: str, shared: bool, user: User) -> str:
    """The name, or 「name (2)」... when an album of that name is already there (names are unique)."""
    with db.session() as s:
        cond = Album.owner_id.is_(None) if shared else Album.owner_id == user.id
        taken = set(s.execute(select(Album.name).where(Album.origin == "manual", cond)).scalars())
    if name not in taken:
        return name
    i = 2
    while f"{name} ({i})" in taken:
        i += 1
    return f"{name} ({i})"


def create(db: Database, settings: Settings, user: User, name: str, hashes: list[str], shared: bool) -> int:
    name = name.strip()[:100]
    if not name:
        raise AlbumError("name is empty")
    with db.session() as s:
        a = Album(name=name, origin="manual", owner_id=None if shared else user.id)
        s.add(a)
        s.flush()
        for m in _media(s, user, hashes):
            s.add(AlbumItem(album_id=a.id, media_id=m.id))
            touch_media(s, m)
        _bump(s, a)
        aid = a.id
    _push(db, settings, user, aid, add=hashes, create=True)
    return aid


def rename(db: Database, settings: Settings, user: User, album_id: int, name: str) -> None:
    with db.session() as s:
        a = s.get(Album, album_id)
        if a is None or not _may_edit(user, a):
            raise AlbumError("album not found")
        a.name = name.strip()[:100] or a.name
        _bump(s, a)
        for ai in s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars():
            touch_media(s, s.get(Media, ai.media_id))
    _push(db, settings, user, album_id, rename=True)
    follow_family(db, settings, user, album_id)


def _detach_auto(s, a: Album) -> None:  # noqa: ANN001
    """An automatic album that someone edits becomes their own album."""
    ref = kv_get(s, f"autoref:{a.id}")
    if not ref:
        return
    from .autoalbums import gone_key
    origin, owner, key = ref.split("|", 2)
    kv_set(s, gone_key(origin, None if owner == "None" else int(owner), key), "1")
    kv_set(s, f"autoref:{a.id}", "")
    a.origin = "manual"


def device_gone_key(user_id: int, name: str) -> str:
    import hashlib
    return f"devicegone:{user_id}:{hashlib.sha1(name.encode()).hexdigest()[:20]}"


def delete(db: Database, settings: Settings, user: User, album_id: int) -> None:
    with db.session() as s:
        a = s.get(Album, album_id)
        if a is None or not _may_edit(user, a):
            raise AlbumError("album not found")
        syno = a.synology_album_id
        for ai in list(s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars()):
            m = s.get(Media, ai.media_id)
            s.delete(ai)
            if m is not None:
                touch_media(s, m)
        s.flush()  # items first (foreign key)
        s.delete(a)
        for k in (f"famlink:{a.id}", f"famlinked:{a.id}"):
            row = s.get(KV, k)
            if row is not None:
                s.delete(row)
        if syno:
            # deleted here: never bring it back from Synology Photos, even if deleting it there fails
            kv_set(s, f"albumgone:{user.id}:{syno}", "1")
        if a.origin == "device":
            # a phone folder: the phone sends it on every sync; it must not come back
            kv_set(s, device_gone_key(user.id, a.name), "1")
        ref = kv_get(s, f"autoref:{a.id}")
        if ref:   # an album PhotoHub made (ふりかえり / 旅行 / フォルダ): the nightly run must not remake it
            from .autoalbums import gone_key
            origin, owner, key = ref.split("|", 2)
            kv_set(s, gone_key(origin, None if owner == "None" else int(owner), key), "1")
    if syno:
        _synology(db, settings, user, lambda ses: ses.call("SYNO.Foto.Browse.Album", "delete", 1, id=[syno]))


def _items(s, album_id: int) -> set[int]:  # noqa: ANN001
    return set(s.execute(select(AlbumItem.media_id).join(Media, Media.id == AlbumItem.media_id)
                         .where(AlbumItem.album_id == album_id, Media.status == "active")).scalars())


def share_with_family(db: Database, settings: Settings, user: User, own_id: int) -> dict:
    """「家族に共有」 of an own album: a family album that keeps following it (name, photos) from then on.
    Shared again after it was changed without the link (made by an older version), it finds the family
    album(s) it made before: the one most like it is brought up to date, the ones whose photos are all in
    it now (albums merged in マイフォト) are removed - so the family side matches マイフォト again."""
    with db.session() as s:
        own = s.get(Album, own_id)
        if own is None or own.owner_id != user.id:
            raise AlbumError("album not found")
        mine = _items(s, own.id)
        link = kv_get(s, f"famlink:{own.id}")
        fam = s.get(Album, int(link)) if link else None
        removed = 0
        if fam is None:
            # family albums made by hand that are made of this album's photos
            best, best_share = None, 0.0
            contained = []
            for a in s.execute(select(Album).where(Album.owner_id.is_(None), Album.origin == "manual")).scalars():
                if kv_get(s, f"famlinked:{a.id}"):
                    continue   # following another album
                theirs = _items(s, a.id)
                if not theirs or not mine:
                    continue
                share = len(theirs & mine) / len(theirs)
                if share >= 0.6 and share > best_share:
                    best, best_share = a, share
                if theirs <= mine:
                    contained.append(a)
            fam = best
            for a in contained:
                if a is not best:
                    for ai in list(s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars()):
                        touch_media(s, s.get(Media, ai.media_id))
                        s.delete(ai)
                    s.flush()
                    s.delete(a)
                    removed += 1
            if fam is not None:
                kv_set(s, f"famlink:{own.id}", str(fam.id))
                kv_set(s, f"famlinked:{fam.id}", str(own.id))
        fam_id, name = (fam.id if fam else None), own.name
    if fam_id is None:
        hashes = []
        with db.session() as s:
            hashes = [s.get(Media, i).content_hash for i in _items(s, own_id)]
        fam_id = create(db, settings, user, _album_name_free(db, name, True, user), hashes, shared=True)
        with db.session() as s:
            kv_set(s, f"famlink:{own_id}", str(fam_id))
            kv_set(s, f"famlinked:{fam_id}", str(own_id))
    n = follow_family(db, settings, user, own_id)
    return {"album_id": fam_id, "shared": n, "removed": removed}


def follow_family(db: Database, settings: Settings, user: User, own_id: int) -> int:
    """The family album of an own album (家族に共有) takes its name and photos; the photos are shared with
    the family (not copied). Nothing when the album was never shared. Returns how many photos it has."""
    with db.session() as s:
        link = kv_get(s, f"famlink:{own_id}")
        if not link:
            return 0
        own, fam = s.get(Album, own_id), s.get(Album, int(link))
        if own is None or fam is None:
            k = s.get(KV, f"famlink:{own_id}")
            if k is not None:
                s.delete(k)
            return 0
        want = _items(s, own.id)
        have = {ai.media_id: ai for ai in s.execute(select(AlbumItem).where(AlbumItem.album_id == fam.id)).scalars()}
        changed = False
        for mid in want:
            m = s.get(Media, mid)
            if m.owner_id == user.id and not m.family_shared:
                m.family_shared = True
                touch_media(s, m)
            if mid not in have:
                s.add(AlbumItem(album_id=fam.id, media_id=mid))
                touch_media(s, m)
                changed = True
        for mid, ai in have.items():
            if mid not in want:
                s.delete(ai)
                touch_media(s, s.get(Media, mid))
                changed = True
        if fam.name != own.name:
            taken = s.execute(select(Album.id).where(Album.owner_id.is_(None), Album.origin == fam.origin,
                                                     Album.name == own.name, Album.id != fam.id)).first()
            if taken is None:
                fam.name = own.name
                changed = True
        if changed:
            _bump(s, fam)
        return len(want)


def change(db: Database, settings: Settings, user: User, album_id: int, add: list[str], remove: list[str]) -> int:
    n = 0
    with db.session() as s:
        a = s.get(Album, album_id)
        if a is None or not _may_edit(user, a):
            raise AlbumError("album not found")
        _detach_auto(s, a)   # changed by hand: PhotoHub stops refreshing it (and does not remake it)
        for m in _media(s, user, add):
            if s.get(AlbumItem, (a.id, m.id)) is None:
                s.add(AlbumItem(album_id=a.id, media_id=m.id))
                touch_media(s, m)
                n += 1
        for m in _media(s, user, remove):
            ai = s.get(AlbumItem, (a.id, m.id))
            if ai is not None:
                s.delete(ai)
                touch_media(s, m)
                n += 1
            if a.origin == "device":   # the phone sends its folder again: do not put this one back
                kv_set(s, f"devicerm:{a.id}:{m.id}", "1")
        _bump(s, a)
    _push(db, settings, user, album_id, add=add, remove=remove)
    follow_family(db, settings, user, album_id)   # its family album (家族に共有) follows
    return n


# ---- Synology Photos ---------------------------------------------------------------------------
def _synology(db: Database, settings: Settings, user: User, fn):  # noqa: ANN001, ANN202
    """Run fn(session) as this person in Synology Photos; None when not linked or it failed."""
    if not user.dsm_secret:
        return None
    from .photos_link import Session
    try:
        with Session(settings, user) as ses:
            return fn(ses)
    except Exception as e:  # noqa: BLE001 - undocumented API: never break the app action
        import logging
        logging.getLogger(__name__).warning("synology album: %r", e, exc_info=True)
        with db.session() as s:
            log_event(s, "warn", "synology_album", f"{user.name}: {e}")
        return None


def _list_all(ses, api: str, method: str, **params) -> list[dict]:  # noqa: ANN001, ANN003
    out, offset = [], 0
    while True:
        d = ses.call(api, method, 1, offset=offset, limit=LIST, **params)
        page = d.get("list") or []
        out += page
        if len(page) < LIST:
            return out
        offset += LIST


def _item_ids(db: Database, settings: Settings, user: User, ses, media: list[Media]) -> dict[int, int]:  # noqa: ANN001
    """Synology Photos item id per media id: remembered from pulls, else looked up by folder."""
    out: dict[int, int] = {}
    by_folder: dict[tuple[bool, str], list[Media]] = {}
    with db.session() as s:
        for m in media:
            v = kv_get(s, f"synoitem:{user.id}:{m.id}")
            if v:
                out[m.id] = int(v)
                continue
            p = Path(m.nas_path)
            team = m.owner_id is None
            root = settings.library if team else Path(user.personal_root or "/nonexistent")
            try:
                rel = "/" + p.parent.relative_to(root).as_posix()
            except ValueError:
                continue
            by_folder.setdefault((team, rel.rstrip("/.") or "/"), []).append(m)
    for (team, rel), ms in by_folder.items():
        pre = "SYNO.FotoTeam" if team else "SYNO.Foto"
        try:
            f = (ses.call(f"{pre}.Browse.Folder", "get", 1, name=rel).get("folder") or {}).get("id")
            names = {it.get("filename"): it.get("id") for it in _list_all(ses, f"{pre}.Browse.Item", "list", folder_id=f)} if f else {}
        except Exception:  # noqa: BLE001
            names = {}
        with db.session() as s:
            for m in ms:
                iid = names.get(Path(m.nas_path).name)
                if iid:
                    out[m.id] = iid
                    kv_set(s, f"synoitem:{user.id}:{m.id}", str(iid))
    return out


def _push(db: Database, settings: Settings, user: User, album_id: int, add: list[str] = (), remove: list[str] = (),
          create: bool = False, rename: bool = False) -> None:
    if not user.dsm_secret:
        return
    with db.session() as s:
        a = s.get(Album, album_id)
        if a is None or a.origin not in ("manual", "synology"):
            return
        name, syno = a.name, a.synology_album_id
        adds = _media(s, user, list(add))
        rems = _media(s, user, list(remove))
        for x in adds + rems:
            s.expunge(x)

    def run(ses):  # noqa: ANN001, ANN202
        nonlocal syno
        ids_add = list(_item_ids(db, settings, user, ses, adds).values())
        ids_rem = list(_item_ids(db, settings, user, ses, rems).values())
        if syno is None:
            if not (create or ids_add):
                return
            syno = (ses.call("SYNO.Foto.Browse.NormalAlbum", "create", 1, name=name, item=ids_add).get("album") or {}).get("id")
            with db.session() as s:
                s.get(Album, album_id).synology_album_id = syno
            return
        if rename:
            ses.call("SYNO.Foto.Browse.Album", "set_name", 1, id=syno, name=name)
        if ids_add:
            ses.call("SYNO.Foto.Browse.NormalAlbum", "add_item", 1, id=syno, item=ids_add)
        if ids_rem:
            ses.call("SYNO.Foto.Browse.NormalAlbum", "remove_item", 1, id=syno, item=ids_rem)
    _synology(db, settings, user, run)


def pull(db: Database, settings: Settings, user: User) -> dict:
    """Mirror this person's Synology Photos albums into PhotoHub. Returns counts."""
    stats = {"albums": 0, "matched": 0, "unmatched": 0}

    def run(ses):  # noqa: ANN001, ANN202
        albums = _list_all(ses, "SYNO.Foto.Browse.Album", "list")
        with db.session() as s:
            index: dict[tuple[str, int], Media] = {}
            from .db import visible_clause
            for m in s.execute(select(Media).where(Media.status == "active", visible_clause(user))).scalars():
                index[(Path(m.nas_path).name.lower(), m.bytes)] = m
            seen_ids = set()
            for alb in albums:
                aid = alb.get("id")
                if aid is None:
                    continue
                seen_ids.add(aid)
                if kv_get(s, f"albumgone:{user.id}:{aid}"):
                    continue  # deleted in PhotoHub
                shared = bool(alb.get("shared") or alb.get("is_shared") or alb.get("sharing_info"))
                a = s.execute(select(Album).where(Album.synology_album_id == aid,
                                                  Album.owner_id.in_([user.id]) | Album.owner_id.is_(None))).scalars().first()
                if a is None:
                    a = Album(name=alb.get("name") or f"アルバム {aid}", origin="synology",
                              owner_id=None if shared else user.id, synology_album_id=aid)
                    s.add(a)
                    s.flush()
                changed = a.name != (alb.get("name") or a.name)
                a.name = alb.get("name") or a.name
                want: set[int] = set()
                for it in _list_all(ses, "SYNO.Foto.Browse.Item", "list", album_id=aid):
                    m = index.get(((it.get("filename") or "").lower(), int(it.get("filesize") or 0)))
                    if m is None:
                        stats["unmatched"] += 1
                        continue
                    want.add(m.id)
                    kv_set(s, f"synoitem:{user.id}:{m.id}", str(it.get("id")))
                have = {ai.media_id: ai for ai in s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars()}
                for mid in want - set(have):
                    s.add(AlbumItem(album_id=a.id, media_id=mid, synced=True))
                    touch_media(s, s.get(Media, mid))
                    changed = True
                for mid in set(have) - want:
                    s.delete(have[mid])
                    touch_media(s, s.get(Media, mid))
                    changed = True
                if changed:   # rev is 「最近使った順」 on the phones: only a real change moves an album up
                    _bump(s, a)
                stats["albums"] += 1
                stats["matched"] += len(want)
            # albums deleted in Synology Photos
            for a in s.execute(select(Album).where(Album.origin == "synology", Album.owner_id == user.id)).scalars():
                if a.synology_album_id not in seen_ids:
                    for ai in list(s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars()):
                        touch_media(s, s.get(Media, ai.media_id))
                        s.delete(ai)
                    s.flush()  # items first (foreign key)
                    s.delete(a)
        return stats

    r = _synology(db, settings, user, run)
    if r is None and user.dsm_secret:
        stats["error"] = "Synology Photosのアルバムを読めませんでした（記録を確認）"
    return stats


def pull_all(db: Database, settings: Settings) -> None:
    from .users import all_users
    for u in all_users(db):
        if u.dsm_secret:
            pull(db, settings, u)


def merge(db: Database, settings: Settings, user: User, ids: list[int], name: str | None) -> int:
    """Put the photos of several albums into the first one (renamed if a name is given) and delete
    the others. Returns the id of the album that is left."""
    ids = list(dict.fromkeys(ids))
    if len(ids) < 2:
        raise AlbumError("choose two albums or more")
    with db.session() as s:
        albums = [s.get(Album, i) for i in ids]
        if any(a is None or not _may_edit(user, a) for a in albums):
            raise AlbumError("album not found")
        target = albums[0]
        # albums shared with the family (家族に共有): the target keeps (or takes over) one family album, the
        # family albums of the others go - the family side is merged too
        fams = [kv_get(s, f"famlink:{a.id}") for a in albums]
        if not fams[0]:
            first = next((f for f in fams[1:] if f), None)
            if first:
                kv_set(s, f"famlink:{target.id}", first)
                kv_set(s, f"famlinked:{first}", str(target.id))
                fams[0] = first
        for f in fams[1:]:
            if f and f != fams[0]:
                fa = s.get(Album, int(f))
                if fa is not None:
                    for ai in list(s.execute(select(AlbumItem).where(AlbumItem.album_id == fa.id)).scalars()):
                        touch_media(s, s.get(Media, ai.media_id))
                        s.delete(ai)
                    s.flush()
                    s.delete(fa)
        hashes = []
        for a in albums[1:]:
            for ai in s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars():
                m = s.get(Media, ai.media_id)
                if m is not None:
                    hashes.append(m.content_hash)
        tid = target.id
    if hashes:
        change(db, settings, user, tid, add=hashes, remove=[])
    for a in ids[1:]:
        delete(db, settings, user, a)
    if name and name.strip():
        rename(db, settings, user, tid, name)
    return tid


# ---- 「共有」 from other apps (LINE ...): photos sent from the phone go into an album once they are filed ----

def add_files(db: Database, settings: Settings, user: User, file_hashes: list[str], album_id: int | None = None,
              name: str | None = None, shared: bool = False) -> dict:
    """Photos by their file hash (what the phone sent) into an album - a new one (name) or an existing one.
    The ones the Synology has not filed yet go in as soon as it has (add_waiting, after every incoming run)."""
    from .db import Upload
    if album_id is None:
        album_id = create(db, settings, user, _album_name_free(db, (name or "").strip() or "共有された写真", shared, user),
                          [], shared=shared)
    with db.session() as s:
        a = s.get(Album, album_id)
        if a is None or not _may_edit(user, a):
            raise AlbumError("album not found")
    now, waiting = [], 0
    with db.session() as s:
        for fh in dict.fromkeys(h.lower() for h in file_hashes[:2000]):
            m = s.execute(select(Media).where(Media.file_hash == fh, Media.status == "active")).scalars().first()
            if m is None:
                up = s.execute(select(Upload).where(Upload.user_id == user.id, Upload.file_hash == fh,
                                                    Upload.media_id.is_not(None))).scalars().first()
                m = s.get(Media, up.media_id) if up else None
            if m is not None and can_see(s, user, m):
                now.append(m.content_hash)
            else:
                key = f"albumwait:{user.id}:{fh}"
                ids = set(filter(None, (kv_get(s, key) or "").split(",")))
                kv_set(s, key, ",".join(sorted(ids | {str(album_id)})))
                waiting += 1
    if now:
        change(db, settings, user, album_id, add=now, remove=[])
    return {"album_id": album_id, "added": len(now), "waiting": waiting}


def add_waiting(db: Database, settings: Settings) -> int:
    """Photos waiting to go into an album (add_files) that the Synology has filed now: put them in."""
    from .db import Upload
    todo: dict[tuple[int, int], list[str]] = {}
    with db.session() as s:
        for k in list(s.execute(select(KV).where(KV.key.like("albumwait:%"))).scalars()):
            _, uid, fh = k.key.split(":", 2)
            up = s.execute(select(Upload).where(Upload.user_id == int(uid), Upload.file_hash == fh,
                                                Upload.media_id.is_not(None))).scalars().first()
            m = s.get(Media, up.media_id) if up else None
            if m is None:
                continue   # not filed yet (or not arrived yet): keep waiting
            for aid in filter(None, (k.value or "").split(",")):
                todo.setdefault((int(uid), int(aid)), []).append(m.content_hash)
            s.delete(k)
    n = 0
    for (uid, aid), hashes in todo.items():
        with db.session() as s:
            u = s.get(User, uid)
            if u is not None:
                s.expunge(u)
        if u is None:
            continue
        try:
            n += change(db, settings, u, aid, add=hashes, remove=[])
        except AlbumError:
            pass   # the album was deleted meanwhile
    return n


def reset_album_revs(db: Database) -> int:
    """Once: an older version marked every Synology Photos album as changed on each sync, so
    「最近使った順」 came out in Synology's list order. The albums people made start again in the
    order they were made (the newest first); real changes move them up from now on."""
    from .autoalbums import AUTO_ORIGINS
    with db.session() as s:
        if kv_get(s, "album_rev_v1"):
            return 0
        n = 0
        for a in s.execute(select(Album).where(Album.origin.not_in(list(AUTO_ORIGINS))).order_by(Album.id)).scalars():
            a.rev = next_rev(s)
            n += 1
        kv_set(s, "album_rev_v1", "1")
    return n
