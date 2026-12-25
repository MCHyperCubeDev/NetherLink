import io
import json
import struct

import pytest
from PIL import Image
from test_push import Agent, pack

from netherlink_server.audit import Audit, imports, ogg_rate
from netherlink_server.nlk import Refused


def manifest(kind: str, start: int = 1, **header) -> str:
    uuids = [f"{number:08x}-8d4e-4b9a-a1c3-5e7f9b2d4c61" for number in (start, start + 1)]
    header = {"uuid": uuids[0], "version": [1, 0, 0], "min_engine_version": [1, 18, 0]} | header
    return json.dumps({"format_version": 1, "header": header, "modules": [{"type": kind, "uuid": uuids[1], "version": [1, 0, 0]}]})


CLEAN = {
    "BP/manifest.json": manifest("data"),
    "BP/entities/a.json": "{}",
    "BP/aScripts/__init__.py": "",
    "BP/aScripts/main.py": "# -*- coding: utf-8 -*-\nimport json, math as m  # import os\nfrom mod.server import extraServerApi\nimport helper\nfrom aScripts import helper\nfrom .helper import x\nX = 0xffffffff  # 中文\n",
    "BP/aScripts/helper.py": "x = 'import os; eval(1)'\n'''\nfrom os import path\n'''\n",
    "RP/manifest.json": manifest("resources", 3),
    "RP/textures/a.json": "{}",
}


def check(files, paths=()):
    audit = Audit(list(paths))
    for name, content in files.items():
        data = content if isinstance(content, bytes) else content.encode()
        audit.add(name, len(data), io.BytesIO(data))
    return audit.report()


def codes(report, kind="blocking"):
    return [row["code"] for row in report[kind]]


def png(width, height, pixel=(0, 0, 0, 0)) -> bytes:
    out = io.BytesIO()
    Image.new("RGBA", (width, height), pixel).save(out, "PNG")
    return out.getvalue()


def ogg(nominal: int, samples: int = 44100, padding: int = 0) -> bytes:
    page = lambda at, body: b"OggS\0\0" + struct.pack("<q", at) + bytes(13) + body
    return page(0, b"\x01vorbis" + struct.pack("<IBIiii", 0, 2, 44100, 0, nominal, 0)) + bytes(padding) + page(samples, b"")


def test_clean_mod():
    report = check(CLEAN | {"README.md": "x", "tools/中文.py": "import os"})
    assert report["passed"] and report["blocking"] == report["advice"] == [], report
    assert [(row["path"], row["type"], row["files"]) for row in report["packs"]] == [("BP", "behavior", 5), ("RP", "resource", 2)]
    assert report["ignored_files"] == 2 and report["not_checked"]


@pytest.mark.parametrize(
    ("name", "content", "code"),
    [
        ("BP/aScripts/b.py", "import os\n", 18),
        ("BP/aScripts/b.py", "if x: import json, sys\n", 18),
        ("BP/aScripts/b.py", "from os.path import (\n    join)\n", 18),
        ("BP/aScripts/b.py", "x = '中'\n", 18),
        ("BP/aScripts/b.py", "aaaaaaa = 1\n", 35),
        ("BP/aScripts/bbbbbbb.py", "", 35),
        ("BP/aScripts/b.mcp", "x", 36),
        ("BP/scripts/main.js", "", 43),
        ("BP/structures/a/b/c.mcstructure", "", 6),
        ("BP/level.dat", "", 13),
        ("BP/entities/中.json", "{}", 16),
        ("BP/中文/a.json", "{}", 16),
        ("BP/entities/b.json", "{,}", 40),
        ("BP/entities/b.json", '{"a": "中"}'.encode("gbk"), 40),
        ("BP/entities/b.json", '{"a:99999999999": 1}', 40),
        ("BP/manifest.json", "/* a */" + manifest("data"), 38),
        ("BP/manifest.json", "{", 38),
        ("BP/manifest.json", manifest("data", min_engine_version=[1, 17, 9]), 37),
        ("BP/manifest.json", manifest("data", min_engine_version=None), 37),
        ("BP/manifest.json", '{"header": 1, "modules": [{"type": []}]}', 37),
        ("RP/entities/a.json", "{}", 10),
        ("RP/sounds/a.wav", "x", 33),
        ("RP/sounds/a.ogg", ogg(192_000), 33),
        ("RP/font/glyph_E1.png", png(128, 128), 34),
        ("RP/font/glyph_E1.png", png(256, 256, (9, 0, 0, 0)), 34),
        ("RP/entity/player.entity.json", '{"minecraft:client_entity": {"description": {"identifier": "minecraft:player"}}}', 29),
    ],
)
def test_blocking(name, content, code):
    report = check(CLEAN | {name: content})
    assert not report["passed"] and codes(report) == [code], report
    assert report["blocking"][0]["files"][0].startswith(name.split("/")[0])


def test_advice_and_limits():
    fine = {"RP/font/glyph_E1.png": png(256, 256), "RP/sounds/a.ogg": ogg(128_000)}
    assert check(CLEAN | fine)["advice"] == []
    more = {
        "BP/aScripts/b.py": "eval('1')\nre.compile('a')\ndef reopen(): pass\n", "BP/entities/b c.json": '{"a:1": 1} // x',
        "RP/textures/big.png": png(4096, 1), "RP/texts/zh_CN.lang": "a=加群 123",
    }  # fmt: skip
    report = check(CLEAN | more)
    assert report["passed"] and codes(report, "advice") == [0, 16, 18, 26, 40, 40], report
    many = check(CLEAN | {f"BP/m/{number}.mcp": "" for number in range(50)})["blocking"][0]
    assert many["count"] == 50 and len(many["files"]) == 20


def test_layout():
    assert codes(check({name: content for name, content in CLEAN.items() if "entities" not in name and "textures" not in name})) == [24, 24]
    assert codes(check({"a.txt": ""})) == [10]
    assert check(CLEAN | {"old/BP/manifest.json": "{"}, ["BP", "RP/"])["passed"]
    assert check({name.removeprefix("BP/"): content for name, content in CLEAN.items() if name.startswith("BP/")})["passed"]
    with pytest.raises(Refused):
        check(CLEAN, ["nowhere"])


def test_parts():
    assert imports("import a.b as c, d; import e\nfrom f.g import h\ns = \"\"\"\nimport i\n\"\"\"\nx = 'it\\'s' # import j\n") == {"a.b", "d", "e", "f.g"}
    assert ogg_rate(ogg(0, 44100, 20_000)) > 128_000 > ogg_rate(ogg(0, 441_000, 20_000))
    assert ogg_rate(b"RIFF") is None


def test_over_http(start, use_tools):
    server = start(allow="read")

    async def body(client):
        agent = Agent(server, client)
        url = await agent.call("mod_audit_url", paths=["BP"])
        assert (await agent.put(url.replace("/audit/", "/push/"), b""))[0] == 403  # no sync here
        code, report = await agent.put(url, pack(CLEAN | {"BP/aScripts/b.py": "import os\n"}))
        assert code == 200 and codes(report) == [18] and report["packs"][0]["path"] == "BP", report
        assert (await agent.put(url, b""))[0] == 404  # only once
        code, refused = await agent.put(await agent.call("mod_audit_url"), b"not a tar")
        assert code == 400 and refused["error"]

    use_tools(server, body)
    assert not [path for path in server.temporary.rglob("*") if path.is_file()]


def test_addresses_do_not_mix(start, use_tools):
    server = start(allow="read,sync")

    async def body(client):
        agent = Agent(server, client)
        audit, push = await agent.call("mod_audit_url"), await agent.address()
        assert (await agent.put(audit.replace("/audit/", "/push/"), pack(CLEAN)))[0] == 404
        assert (await agent.put(push.replace("/push/", "/audit/"), pack(CLEAN)))[0] == 404
        assert (await agent.put(push, pack(CLEAN)))[1]["preview"] and (await agent.put(audit, pack(CLEAN)))[1]["passed"]

    use_tools(server, body)
