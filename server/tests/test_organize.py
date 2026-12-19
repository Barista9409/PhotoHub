"""写真の整理: trash / restore / purge, move between spaces, duplicates, blur."""
from pathlib import Path

from fastapi.testclient import TestClient
from sqlalchemy import select

from photohub.api import create_app
from photohub.db import Media
from photohub.scanner import scan
from photohub.users import add_user, scan_roots

from photohub.sample import make_image


def _setup(settings, db):
    reo, tr = add_user(db, settings, "reo")
    chie, tc = add_user(db, settings, "chie")
    for u in (reo, chie):
        Path(u.personal_root).mkdir(parents=True)
    mine = Path(reo.personal_root) / "2024" / "a.jpg"
    mine.parent.mkdir(parents=True)
    mine.write_bytes(make_image(1))
    shared = settings.library / "trip" / "b.jpg"
    shared.parent.mkdir(parents=True)
    shared.write_bytes(make_image(2))
    theirs = Path(chie.personal_root) / "c.jpg"
    theirs.write_bytes(make_image(3))
    scan(db, settings, scan_roots(db, settings), apply=True)
    c = TestClient(create_app(settings, db))
    with db.session() as s:
        h = {Path(m.nas_path).name: m.content_hash for m in s.execute(select(Media)).scalars()}
    return c, {"Authorization": f"Bearer {tr}"}, {"Authorization": f"Bearer {tc}"}, h, mine, shared, theirs


def test_trash_restore_and_purge(settings, db):
    c, hr, hc, h, mine, shared, theirs = _setup(settings, db)
    # reo may delete own and shared photos, not chie's
    r = c.post("/api/media/delete", json={"hashes": [h["a.jpg"], h["b.jpg"], h["c.jpg"]]}, headers=hr).json()
    assert r["trashed"] == 2 and r["days"] == 30
    assert not mine.exists() and not shared.exists() and theirs.exists()
    # gone from every phone at the next sync, and the phone will not send it again
    items = {i["name"]: i for i in c.get("/api/sync", headers=hr).json()["items"]}
    assert items["a.jpg"]["deleted"]
    fh = __import__("hashlib").sha256(make_image(1)).hexdigest()
    assert c.post("/api/have", json={"hashes": [fh]}, headers=hr).json()[fh] == "deleted"
    # anyone in the family sees the shared one in the trash
    t = c.get("/api/trash", headers=hc).json()
    assert [i["name"] for i in t["items"]] == ["b.jpg"] and t["items"][0]["by"] == "reo"
    assert t["items"][0]["albums"] == [] and t["items"][0]["folder"] == "trip"
    assert c.post("/api/trash/restore", json={"hashes": [h["b.jpg"]]}, headers=hc).json()["restored"] == 1
    assert shared.exists()
    assert c.post("/api/trash/empty", json={"hashes": [h["a.jpg"]]}, headers=hr).json()["deleted"] == 1
    assert not list((settings.trash / "bin").rglob("a.jpg"))
    assert c.get("/api/trash", headers=hr).json()["items"] == []


def test_move_between_mine_and_shared(settings, db):
    c, hr, hc, h, mine, shared, theirs = _setup(settings, db)
    assert c.post("/api/media/move", json={"hashes": [h["a.jpg"]], "to": "shared"}, headers=hr).json()["moved"] == 1
    assert not mine.exists() and list(settings.library.rglob("a.jpg"))
    # now chie sees it as a shared photo
    names = {i["name"]: i["space"] for i in c.get("/api/sync", headers=hc).json()["items"] if not i["deleted"]}
    assert names["a.jpg"] == "shared"
    assert c.post("/api/media/move", json={"hashes": [h["b.jpg"]], "to": "mine"}, headers=hc).json()["moved"] == 1
    assert list(Path(settings.homes_root / "chie" / "Photos" / "PhotoHub").rglob("b.jpg"))


def test_exact_duplicates_and_deleted_in_synology(settings, db):
    c, hr, hc, h, mine, shared, theirs = _setup(settings, db)
    copy = Path(settings.homes_root / "reo" / "Photos" / "2023" / "a copy.jpg")
    copy.parent.mkdir(parents=True)
    copy.write_bytes(mine.read_bytes())
    scan(db, settings, scan_roots(db, settings), apply=True)
    from photohub import organize
    # looked for ahead of time (the daemon); the list just reads what was found
    assert organize.refresh_duplicates(db, settings) == 1
    d = c.get("/api/duplicates", headers=hr).json()["items"]
    assert [x["path"] for x in d] == [str(copy)]
    assert c.get("/api/duplicates", headers=hc).json()["items"] == []  # not chie's to tidy
    assert c.post("/api/duplicates/remove", json={"paths": [str(copy)]}, headers=hr).json()["removed"] == 1
    assert not copy.exists() and mine.exists()
    # a photo deleted in Synology Photos disappears from the app too
    theirs.unlink()
    scan(db, settings, scan_roots(db, settings), apply=True)
    assert {i["name"]: i["deleted"] for i in c.get("/api/sync", headers=hc).json()["items"]}["c.jpg"]


def test_sharpness_is_low_for_flat_images(tmp_path):
    from PIL import Image, ImageFilter
    from photohub.organize import sharpness
    import numpy as np
    sharp = tmp_path / "s.png"
    Image.fromarray((np.indices((64, 64)).sum(0) % 2 * 255).astype("uint8")).save(sharp)
    soft = tmp_path / "b.png"
    Image.open(sharp).filter(ImageFilter.GaussianBlur(6)).save(soft)
    assert sharpness(sharp) > 1000 > 60 > sharpness(soft)


def test_copy_between_mine_and_family(settings, db):
    from pathlib import Path
    from fastapi.testclient import TestClient
    from sqlalchemy import select
    from photohub.api import create_app
    from photohub.db import Album, Media
    from photohub.sample import make_image
    from photohub.scanner import scan
    from photohub.users import add_user, scan_roots
    u, token = add_user(db, settings, "reo")
    own = Path(u.personal_root) / "a.jpg"
    own.parent.mkdir(parents=True, exist_ok=True)
    own.write_bytes(make_image(71))
    fam = settings.library / "b.jpg"
    fam.parent.mkdir(parents=True, exist_ok=True)
    fam.write_bytes(make_image(72))
    scan(db, settings, scan_roots(db, settings), apply=True)
    c = TestClient(create_app(settings, db))
    h = {"Authorization": f"Bearer {token}"}
    with db.session() as s:
        ha = s.execute(select(Media.content_hash).where(Media.nas_path == str(own))).scalar_one()
        hb = s.execute(select(Media.content_hash).where(Media.nas_path == str(fam))).scalar_one()
    # mine -> family: both files stay, the photo is now the family's
    assert c.post("/api/media/copy", json={"hashes": [ha], "to": "shared"}, headers=h).json()["copied"] == 1
    assert own.exists()
    with db.session() as s:
        m = s.execute(select(Media).where(Media.content_hash == ha)).scalar_one()
        assert m.owner_id is None and Path(m.nas_path).is_relative_to(settings.library) and Path(m.nas_path).exists()
    # family -> mine: a copy in their Photos, the family one stays
    assert c.post("/api/media/copy", json={"hashes": [hb], "to": "mine"}, headers=h).json()["copied"] == 1
    assert fam.exists() and list((Path(u.personal_root) / "PhotoHub").rglob("b*.jpg"))
    # the copies made on purpose are not offered as duplicates
    scan(db, settings, scan_roots(db, settings), apply=True)
    from photohub import organize
    organize.refresh_duplicates(db, settings)
    assert c.get("/api/duplicates", headers=h).json()["items"] == []
    # an album to the family
    aid = c.post("/api/albums", json={"name": "旅行", "hashes": [hb]}, headers=h).json()["id"]
    r = c.post(f"/api/albums/{aid}/copy", json={"to": "shared"}, headers=h).json()
    with db.session() as s:
        assert s.get(Album, r["album_id"]).owner_id is None


def test_family_share_without_copy(settings, db):
    from pathlib import Path
    from fastapi.testclient import TestClient
    from sqlalchemy import select
    from photohub.api import create_app
    from photohub.db import Media
    from photohub.sample import make_image
    from photohub.scanner import scan
    from photohub.users import add_user, scan_roots
    u, tok_u = add_user(db, settings, "reo")
    v, tok_v = add_user(db, settings, "chie")
    own = Path(u.personal_root) / "x.jpg"
    own.parent.mkdir(parents=True, exist_ok=True)
    own.write_bytes(make_image(81))
    scan(db, settings, scan_roots(db, settings), apply=True)
    c = TestClient(create_app(settings, db))
    hu, hv = {"Authorization": f"Bearer {tok_u}"}, {"Authorization": f"Bearer {tok_v}"}
    with db.session() as s:
        hx = s.execute(select(Media.content_hash)).scalar_one()
    assert not c.get("/api/sync", headers=hv).json()["items"]          # chie cannot see reo's photo
    assert c.post("/api/media/family", json={"hashes": [hx]}, headers=hu).json()["changed"] == 1
    it = c.get("/api/sync", headers=hv).json()["items"]
    assert [i["space"] for i in it] == ["family"]                       # now she can
    assert [i["space"] for i in c.get("/api/sync", headers=hu).json()["items"]] == ["minefam"]   # still reo's マイフォト
    assert own.exists() and len(list(settings.library.rglob("x*.jpg"))) == 0   # no copy was made
    c.post("/api/media/family", json={"hashes": [hx], "on": False}, headers=hu)
    assert [i["deleted"] or i["space"] for i in c.get("/api/sync", headers=hv).json()["items"]] in ([], [True])


def test_trash_on_another_volume_moves_in_background(settings, db, monkeypatch):
    from photohub import organize
    c, hr, hc, h, mine, shared, theirs = _setup(settings, db)
    monkeypatch.setattr(organize, "_quick_move", lambda src, dst: False)   # as if the trash were another volume
    monkeypatch.setattr(organize.threading, "Thread", lambda **kw: type("T", (), {"start": lambda self: None})())
    # answered at once: gone for everyone, the file still waiting to be moved
    assert c.post("/api/media/delete", json={"hashes": [h["a.jpg"], h["b.jpg"]]}, headers=hr).json()["trashed"] == 2
    assert mine.exists()
    assert {i["name"]: i["deleted"] for i in c.get("/api/sync", headers=hr).json()["items"]}["a.jpg"]
    # restored before the move: stays where it was (no "a.1.jpg")
    assert c.post("/api/trash/restore", json={"hashes": [h["a.jpg"]]}, headers=hr).json()["restored"] == 1
    assert mine.exists() and not list(mine.parent.glob("a.1.jpg"))
    # the background move finishes the other one
    assert organize.move_pending(db, settings) == 1
    assert not shared.exists() and list((settings.trash / "bin").rglob("b.jpg"))
    assert c.post("/api/trash/restore", json={"hashes": [h["b.jpg"]]}, headers=hr).json()["restored"] == 1
    assert shared.exists()


def test_blurry_measured_ahead_of_time(settings, db):
    import numpy as np
    from PIL import Image
    from photohub import derivatives, organize
    c, hr, hc, h, mine, shared, theirs = _setup(settings, db)
    rng = np.random.default_rng(0)
    pics = {"a.jpg": np.full((64, 64), 128, np.uint8),                       # flat: blurry
            "b.jpg": rng.integers(0, 255, (64, 64), dtype=np.uint8)}        # busy: sharp
    for name, px in pics.items():
        t = derivatives.path_for(settings, "thumb", h[name])
        t.parent.mkdir(parents=True, exist_ok=True)
        Image.fromarray(px).save(t, "WEBP")
    # nothing measured yet: the list does not measure while the person waits
    assert c.get("/api/suggestions/blurry", headers=hr).json()["items"] == []
    assert organize.measure_sharpness(db, settings) == 2     # c.jpg has no thumbnail yet
    assert organize.measure_sharpness(db, settings) == 0     # done once
    assert [i["hash"] for i in c.get("/api/suggestions/blurry", headers=hr).json()["items"]] == [h["a.jpg"]]


def test_album_move_between_mine_and_family(settings, db):
    from photohub.db import Album
    c, hr, hc, h, mine, shared, theirs = _setup(settings, db)
    aid = c.post("/api/albums", json={"name": "旅行", "hashes": [h["a.jpg"]], "shared": False}, headers=hr).json()["id"]
    r = c.post(f"/api/albums/{aid}/move", json={"to": "shared"}, headers=hr).json()
    assert r["moved"] == 1 and not mine.exists() and list(settings.library.rglob("a.jpg"))
    with db.session() as s:
        assert s.get(Album, aid) is None
        assert s.get(Album, r["album_id"]).owner_id is None and s.get(Album, r["album_id"]).name == "旅行"
    # already the family's: refused, nothing changes
    assert c.post(f"/api/albums/{r['album_id']}/move", json={"to": "shared"}, headers=hr).status_code == 400
    # and back to reo
    back = c.post(f"/api/albums/{r['album_id']}/move", json={"to": "mine"}, headers=hr).json()
    assert back["moved"] == 1 and list((Path(settings.homes_root) / "reo" / "Photos" / "PhotoHub").rglob("a.jpg"))


def test_duplicates_keep_the_copy_in_a_named_folder(settings, db):
    """Same picture, other name: the phone backup's copy goes, the one filed in 「パリ編」 stays (and the
    photo then points at it); two named folders: both stay."""
    from photohub import organize
    reo, tr = add_user(db, settings, "reo")
    root = Path(reo.personal_root)
    backup = root / "MobileBackup" / "iPhone" / "2022" / "10" / "IMG_20221018_201305.JPG"
    backup.parent.mkdir(parents=True)
    backup.write_bytes(make_image(5))
    scan(db, settings, scan_roots(db, settings), apply=True)
    filed = root / "パリ編" / "IMG_3582.JPG"
    filed.parent.mkdir(parents=True)
    filed.write_bytes(make_image(5))
    again = root / "旅行アルバム" / "IMG_3582 (1).JPG"
    again.parent.mkdir(parents=True)
    again.write_bytes(make_image(5))
    scan(db, settings, scan_roots(db, settings), apply=True)
    organize.refresh_duplicates(db, settings)
    c = TestClient(create_app(settings, db))
    h = {"Authorization": f"Bearer {tr}"}
    d = c.get("/api/duplicates", headers=h).json()["items"]
    assert [(x["path"], x["keep"]) for x in d] == [(str(backup), str(filed))]   # 旅行アルバム's copy is not offered
    assert c.post("/api/duplicates/remove", json={"paths": [str(backup)]}, headers=h).json()["removed"] == 1
    assert not backup.exists() and filed.exists() and again.exists()
    with db.session() as s:
        assert s.execute(select(Media)).scalar_one().nas_path == str(filed)


def test_files_moved_by_the_old_duplicate_rule_go_back(settings, db):
    from photohub import organize
    reo, tr = add_user(db, settings, "reo")
    root = Path(reo.personal_root)
    first = root / "パリ編" / "a.jpg"
    first.parent.mkdir(parents=True)
    first.write_bytes(make_image(8))
    scan(db, settings, scan_roots(db, settings), apply=True)
    second = root / "欧州旅行" / "0507" / "a.jpg"
    second.parent.mkdir(parents=True)
    second.write_bytes(make_image(8))
    scan(db, settings, scan_roots(db, settings), apply=True)
    # what the old rule did: the second copy into trash/<day>/duplicates
    moved = settings.trash / "2026-11-27" / "duplicates" / "a.jpg"
    moved.parent.mkdir(parents=True)
    second.rename(moved)
    assert organize.restore_removed_duplicates(db, settings) == 1
    assert second.exists() and not moved.exists()
    assert organize.restore_removed_duplicates(db, settings) == 0   # once only
    organize.refresh_duplicates(db, settings)
    c = TestClient(create_app(settings, db))
    assert c.get("/api/duplicates", headers={"Authorization": f"Bearer {tr}"}).json()["items"] == []   # two named folders: both stay


def test_family_album_follows_its_own_album(settings, db):
    """家族に共有 of an album: renaming, adding and merging in マイフォト show on ファミリー too; an album
    shared by an older version (no link) is found again and brought up to date by sharing it again."""
    from photohub.db import Album, AlbumItem
    reo, tr = add_user(db, settings, "reo")
    root = Path(reo.personal_root)
    root.mkdir(parents=True, exist_ok=True)
    for i in range(6):
        (root / f"p{i}.jpg").write_bytes(make_image(100 + i))
    scan(db, settings, scan_roots(db, settings), apply=True)
    c = TestClient(create_app(settings, db))
    h = {"Authorization": f"Bearer {tr}"}
    with db.session() as s:
        hs = {Path(m.nas_path).name: m.content_hash for m in s.execute(select(Media)).scalars()}

    def fam():
        with db.session() as s:
            return sorted((a.name, len(list(s.execute(select(AlbumItem).where(AlbumItem.album_id == a.id)).scalars())))
                          for a in s.execute(select(Album).where(Album.owner_id.is_(None))).scalars())

    a1 = c.post("/api/albums", json={"name": "加賀", "hashes": [hs["p0.jpg"], hs["p1.jpg"]], "shared": False}, headers=h).json()["id"]
    a2 = c.post("/api/albums", json={"name": "金沢", "hashes": [hs["p2.jpg"]], "shared": False}, headers=h).json()["id"]
    c.post(f"/api/albums/{a1}/family", headers=h)
    c.post(f"/api/albums/{a2}/family", headers=h)
    assert fam() == [("加賀", 2), ("金沢", 1)]
    c.put(f"/api/albums/{a1}", json={"name": "北陸旅行"}, headers=h)
    c.post(f"/api/albums/{a1}/add", json={"hashes": [hs["p3.jpg"]]}, headers=h)
    assert fam() == [("北陸旅行", 3), ("金沢", 1)]
    c.post("/api/albums/merge", json={"ids": [a1, a2], "name": "北陸"}, headers=h)
    assert fam() == [("北陸", 4)]
    # shared by an older version (no link), then changed in マイフォト: sharing again puts it right
    b1 = c.post("/api/albums", json={"name": "旧1", "hashes": [hs["p4.jpg"]], "shared": False}, headers=h).json()["id"]
    b2 = c.post("/api/albums", json={"name": "旧2", "hashes": [hs["p5.jpg"]], "shared": False}, headers=h).json()["id"]
    c.post("/api/albums", json={"name": "旧1", "hashes": [hs["p4.jpg"]], "shared": True}, headers=h)
    c.post("/api/albums", json={"name": "旧2", "hashes": [hs["p5.jpg"]], "shared": True}, headers=h)
    c.post("/api/albums/merge", json={"ids": [b1, b2], "name": "まとめ"}, headers=h)
    r = c.post(f"/api/albums/{b1}/family", headers=h).json()
    assert r["removed"] == 1
    assert fam() == [("まとめ", 2), ("北陸", 4)]


def test_server_failures_go_into_the_error_record(settings, db, monkeypatch):
    from photohub import applog, organize
    reo, tr = add_user(db, settings, "reo")
    monkeypatch.setattr(organize, "duplicate_files", lambda *a, **k: 1 / 0)
    c = TestClient(create_app(settings, db), raise_server_exceptions=False)
    assert c.get("/api/duplicates", headers={"Authorization": f"Bearer {tr}"}).status_code == 500
    errs = applog.summary(settings)["errors"]
    assert errs[0]["what"] == "Synologyの中で失敗 /api/duplicates" and "ZeroDivisionError" in errs[0]["sample"]
    # each time it happened, with the whole message
    d = c.get("/api/logs/detail", params={"what": errs[0]["what"]}, headers={"Authorization": f"Bearer {tr}"}).json()["items"]
    assert len(d) == 1 and "ZeroDivisionError" in d[0]["msg"] and d[0]["device"] == "Synology・サーバー"


def test_error_record_counts_again_from_a_reset(settings, db):
    from photohub import applog
    reo, tr = add_user(db, settings, "reo", admin=True)
    c = TestClient(create_app(settings, db))
    h = {"Authorization": f"Bearer {tr}"}
    applog.store(settings, "reo", "phone", "0.1", [{"kind": "error", "name": "old failure"}])
    assert [e["what"] for e in c.get("/api/logs/summary", headers=h).json()["errors"]] == ["old failure"]
    import time
    time.sleep(0.01)
    assert c.post("/api/logs/reset", headers=h).json()["since"] > 0
    time.sleep(0.01)
    applog.store(settings, "reo", "phone", "0.2", [{"kind": "error", "name": "new failure"}])
    assert [e["what"] for e in c.get("/api/logs/summary", headers=h).json()["errors"]] == ["new failure"]


def test_albums_carry_when_they_last_changed(settings, db):
    """「自分で作ったアルバム」 are shown most recently used first: the album list says when each changed, and an
    empty album can be made (「＋新しく作る」, photos chosen next)."""
    reo, tr = add_user(db, settings, "reo")
    c = TestClient(create_app(settings, db))
    h = {"Authorization": f"Bearer {tr}"}
    a = c.post("/api/albums", json={"name": "旅行", "hashes": [], "shared": False}, headers=h).json()["id"]
    b = c.post("/api/albums", json={"name": "運動会", "hashes": [], "shared": False}, headers=h).json()["id"]
    revs = {x["id"]: x["rev"] for x in c.get("/api/sync", headers=h).json()["albums"]}
    assert revs[b] > revs[a]
    c.put(f"/api/albums/{a}", json={"name": "北陸旅行"}, headers=h)   # used again: now the newest
    page = c.get("/api/sync", headers=h).json()
    revs = {x["id"]: x["rev"] for x in page["albums"]}
    assert revs[a] > revs[b]


def test_album_order_starts_again_newest_made_first(settings, db):
    """Once: albums whose rev an older Synology sync kept bumping start again in the order they were made."""
    from photohub import albums
    from photohub.db import Album
    reo, _ = add_user(db, settings, "reo")
    with db.session() as s:
        ids = []
        for i, rev in enumerate([900, 500, 100]):   # oldest made = most recently bumped
            a = Album(name=f"a{i}", origin="synology", owner_id=reo.id, rev=rev)
            s.add(a)
            s.flush()
            ids.append(a.id)
    assert albums.reset_album_revs(db) == 3
    with db.session() as s:
        revs = [s.get(Album, i).rev for i in ids]
    assert revs[0] < revs[1] < revs[2]
    assert albums.reset_album_revs(db) == 0   # only once
