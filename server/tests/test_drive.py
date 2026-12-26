import base64
import io
import json
import os
import time
import zipfile

import pytest
from test_push import BP, MOD, bp, manifest, pack, rp
from test_recording import film

from netherlink_server import drive as module
from netherlink_server.config import Config
from netherlink_server.drive import Drive

RCLONE = os.environ.get("TEST_RCLONE") or os.path.join(os.path.dirname(__file__), "fake_rclone.py")


def zipped(files):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, content in files.items():
            archive.writestr(name, content)
    return out.getvalue()


@pytest.fixture
def box(tmp_path):
    (tmp_path / "box").mkdir()
    return tmp_path / "box"


def settings(box, **more):
    conf = f"[box]\ntype = alias\nremote = {box}\n"
    return {"RCLONE_BIN": RCLONE, "RCLONE_CONF": base64.b64encode(conf.encode()).decode(), **more}


def reply(result):
    text = result.content[0].text
    return "Error: " + text if result.is_error else json.loads(text)


async def call(client, tool, /, **arguments):
    return reply(await client.call_tool(tool, arguments))


def on_phone(server, name):
    root = server.home / "phone" / name
    return {str(path.relative_to(root)): path.read_text() for path in root.rglob("*") if path.is_file()}


def test_without_a_drive_there_are_no_tools(start, use_tools):
    server = start(allow="read,sync", RCLONE_BIN=RCLONE)

    async def names(client):
        return {tool.name for tool in (await client.list_tools()).tools}

    assert not {name for name in use_tools(server, names) if name.startswith("drive_")}

    async def body(client):
        return await call(client, "drive_list")

    assert "nlkctl drive" in use_tools(server, body)


@pytest.mark.parametrize("name", ["mod.zip", "mod.tar.gz", "mod"])
def test_push_a_mod(start, use_tools, box, name):
    folder = box / "NetherLink"
    folder.mkdir()
    if name == "mod":
        for path, content in MOD.items():
            (folder / name / path).parent.mkdir(parents=True, exist_ok=True)
            (folder / name / path).write_text(content)
    else:
        (folder / name).write_bytes(zipped(MOD) if name.endswith("zip") else pack(MOD))
    server = start(allow="read,sync", **settings(box))

    async def body(client):
        listed = await call(client, "drive_list")
        assert [entry["name"] for entry in listed["entries"]] == ["mod/" if name == "mod" else name]
        wanted = {"world": "netherlink_test", "path": name}
        preview = await call(client, "drive_push_mod", **wanted)
        assert preview["preview"] and preview["upload_files"] == 6, preview
        assert not (server.home / "phone" / "behavior").exists()
        applied = await call(client, "drive_push_mod", **wanted, apply=preview["apply"])
        assert applied["applied"], applied
        assert "过期" in await call(client, "drive_push_mod", **wanted, apply=preview["apply"])
        again = await call(client, "drive_push_mod", **wanted)
        assert again["upload_files"] == 0

    use_tools(server, body)
    assert set(on_phone(server, f"behavior/{bp}")) == {"aScripts/__init__.py", "aScripts/main.py", "entities/a.json", "manifest.json"}
    assert on_phone(server, f"resource/{rp}")["textures/a.png"] == MOD["RP/textures/a.png"]
    assert not [path for path in server.temporary.rglob("*") if path.is_file()]  # nothing stays here


def test_bad_paths_and_archives(start, use_tools, box):
    folder = box / "NetherLink"
    folder.mkdir()
    (box / "outside.zip").write_bytes(zipped(MOD))
    (folder / "cut.zip").write_bytes(zipped(MOD)[:-40])
    (folder / "cut.tar.gz").write_bytes(pack(MOD)[: len(pack(MOD)) // 2])
    (folder / "notes.txt").write_text("x")
    (folder / "up.zip").write_bytes(zipped({"BP/manifest.json": manifest(BP, "data"), "BP/../../x": "x"}))
    server = start(allow="read,sync", **settings(box))

    async def body(client):
        for path in ("../outside.zip", "a/../../outside.zip"):
            assert "路径无效" in await call(client, "drive_list", path=path)
            assert "路径无效" in await call(client, "drive_push_mod", world="netherlink_test", path=path)
        for path, problem in {
            "cut.zip": "无法读取", "cut.tar.gz": "不是完整的 tar", "notes.txt": "只支持", "up.zip": "路径无效", "none.zip": "失败",
        }.items():  # fmt: skip
            said = await call(client, "drive_push_mod", world="netherlink_test", path=path)
            assert problem in said, (path, said)

    use_tools(server, body)


def test_save(start, use_tools, box):
    server = start(allow="read", **settings(box))
    film(server.home / "rec-1.mp4")

    async def body(client):
        assert "drive_push_mod" not in {tool.name for tool in (await client.list_tools()).tools}
        saved = await call(client, "drive_save", what="screenshot", name="商店 1")
        assert saved["saved"].startswith("screenshots/") and saved["saved"].endswith("-商店 1.png")
        assert (box / "NetherLink" / saved["saved"]).stat().st_size == saved["bytes"] > 100
        assert "名称" in await call(client, "drive_save", what="screenshot", name="../x")
        assert "没有这段录像" in await call(client, "drive_save", what="recording", recording=9)
        begun = await call(client, "record", seconds=1)
        number = (await call(client, "job", number=begun["job"]))["data"]["recording"]
        saved = await call(client, "drive_save", what="recording", recording=number)
        assert (box / "NetherLink" / saved["saved"]).read_bytes() == (server.home / "rec-1.mp4").read_bytes()
        await client.call_tool("screenshot", {})
        assert len(list((box / "NetherLink/screenshots").iterdir())) == 1  # autosave is off

        assert server.ctl("drive", "autosave", "on").returncode == 0
        await client.call_tool("screenshot", {})

    use_tools(server, body)
    for _ in range(50):
        if len(list((box / "NetherLink/screenshots").iterdir())) == 2:
            return
        time.sleep(0.1)
    raise AssertionError("not saved")


def test_nlkctl(start, box):
    server = start(RCLONE_BIN=RCLONE)
    assert "none" in server.ctl("drive", "show").stdout
    added = server.ctl("drive", "add", "box", "alias", f"remote={box}")
    assert "box:NetherLink" in added.stdout and "connected" in added.stdout, added
    assert (box / "NetherLink").is_dir()
    assert (server.home / "rclone.conf").stat().st_mode & 0o777 == 0o600
    assert "box:mods/a" in server.ctl("drive", "use", "box:/mods/a/").stdout
    for bad in (["use", "other:x"], ["use", "box:../x"], ["add", "b", "local"], ["add", "b", "webdav", "secret"], ["import", "%%"]):
        failed = server.ctl("drive", *bad)
        assert failed.returncode == 1 and "secret" not in failed.stderr, bad
    assert "box:mods/a" in server.ctl("drive", "show").stdout
    assert server.ctl("drive", "off").returncode == 0
    assert not (server.home / "rclone.conf").exists()


def test_a_bad_preset_does_not_stop_the_server(start):
    server = start(RCLONE_BIN=RCLONE, RCLONE_CONF="nonsense")
    assert server.process.poll() is None


def test_preset(tmp_path):
    drive = Drive(Config(home=tmp_path, rclone=RCLONE))
    one = {"RCLONE_CONF": "[a]\ntype = webdav\ntoken = old\n", "DRIVE_AUTOSAVE": "1"}
    drive.preset(one)
    assert drive.root == "a:NetherLink" and drive.autosave
    # rclone renewed the sign-in: the same preset must not bring the old one back.
    drive.conf.write_text("[a]\ntype = webdav\ntoken = new\n")
    drive.preset(one)
    assert drive.remotes()["a"]["token"] == "new"
    drive.preset({"RCLONE_CONF": "[b]\ntype = s3\n"})
    assert drive.root == "" and not drive.ready()  # which bucket?
    drive.preset({"DRIVE_PATH": "b:bucket/mods"})
    assert drive.root == "b:bucket/mods"
    for bad in ("[x]\ntype = local\n", "[x]\nurl = y\n", "RCLONE_ENCRYPT_V0:\nabc"):
        with pytest.raises(ValueError):
            drive.load(bad)
    assert drive.root == "b:bucket/mods"


def test_names_from_windows():
    entry = zipfile.ZipInfo("x")
    entry.orig_filename = "行为包\\脚本.py".encode("gbk").decode("cp437")
    assert module.file_name(entry) == "行为包/脚本.py"
    entry.orig_filename, entry.flag_bits = "行为包/a.py", 0x800
    assert module.file_name(entry) == "行为包/a.py"


def test_what_rclone_says_is_shortened():
    said = b"2026/12/26 20:00:00 NOTICE: x\n2026/12/26 20:00:00 ERROR : a.zip: Get https://h/a?sig=secret: refused\n"
    assert module.explain(said) == "a.zip: Get https://h/a?… refused"
