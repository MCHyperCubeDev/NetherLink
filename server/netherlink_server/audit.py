"""Checks packs against the published rules of NetEase's automatic review, before an upload.

The rules, with their numbers, are in the developer manual on mc.163.com: "我的世界中国版打包错误信息汇整",
"Python模块白名单" (2.9 and later) and "组件上架的规范及过审攻略". What the review really runs is not public, so
a clean result is no promise. Nothing is kept: every file is read once from the stream.
"""

from __future__ import annotations

import io
import json
import re
import struct
from collections.abc import Iterable
from typing import Any, Protocol

from PIL import Image

from .nlk import Refused

SHOWN = 20
OWN_LIMIT = 2048  # pixels; the manual names no number
MODULES = set(
    "__future__ _md5 _random logging mod_log traceback random json math time copy base64 bisect calendar datetime re Queue "
    "string struct types weakref itertools fnmatch posixpath keyword hashlib zlib heapq abc uuid functools collections "
    "warnings io gzip singleton threading binascii cStringIO contextlib".split()
) | {"builtin_modules._inspect", "builtin_modules._operator"}
# The manual lists the parts of these one by one and is behind the SDK, so any part passes.
SDK = {"mod", "client", "server", "common", "Preset"}
PLAYER_CONTROLLERS = {
    f"controller.render.player.{name}" for name in ("first_person", "third_person", "first_person_bloom", "third_person_bloom")
}
NAMES = {
    6: "DirError", 10: "NoManifestError", 13: "HasLevelError", 16: "FileOrPathNameError", 18: "CodeReviewError",
    24: "ResourcePackUnvalid", 26: "TexturesSizeError", 27: "NameOverSizeError", 29: "PlayerEntityJsonReviewError",
    33: "AudioReviewError", 34: "GlyphReviewError", 35: "CodeExceptionError", 36: "McpFileError", 37: "ManifestJsonError",
    38: "MakeBehaviourPackJsonError", 40: "InvalidJsonDataError", 43: "SAPI",
}  # fmt: skip
NOT_CHECKED = [
    "Python 语法和未开放的 API（错误码 18 的其余部分）",
    "版本号是否比上次发布的高（错误码 42）、UUID 是否和平台上的作品重复",
    "核价，以及加载时长、内存和帧率",
    "版权、文字和图片内容、作品简介和封面等人工审核的部分",
]

QUOTED = re.compile(r"[uUbBrR]{0,2}(\"\"\"|''')(?:\\.|.)*?\1|[uUbBrR]{0,2}(\"|')(?:\\.|(?!\2)[^\\\n])*\2|#[^\n]*", re.DOTALL)
IMPORT = re.compile(r"(?:^|[;:])[ \t]*import[ \t]+([^;\n]+)", re.MULTILINE)
FROM = re.compile(r"(?:^|[;:])[ \t]*from[ \t]+([\w.]+)[ \t]+import\b", re.MULTILINE)
RISKY = re.compile(r"(?<![\w.])(?:(__import__|eval|execfile|open|compile)[ \t]*\(|(exec)\b)")
REPEATED = re.compile(r"([^\W\d]|_)\1{5}")
JSON_COMMENT = re.compile(r'("(?:\\.|[^"\\])*")|//[^\n]*|/\*.*?\*/', re.DOTALL)
OUTSIDE = re.compile(r"https?://|www\.|二维码|(?:QQ|qq|扣扣|微信)\s*群|加群")


class Readable(Protocol):
    def read(self, size: int = -1) -> bytes: ...


def imports(code: str) -> set[str]:
    """Modules named by absolute imports. Python 2, so the ast module cannot read it."""
    code = re.sub(r"\\\r?\n", " ", QUOTED.sub(lambda m: "" if m[0].startswith("#") else "''", code))
    found = set(FROM.findall(code))
    for names in IMPORT.findall(code):
        found |= {part.split()[0] for part in names.split(",") if part.split()}
    return {name for name in found if re.fullmatch(r"\w+(\.\w+)*", name)}


def allowed(module: str) -> bool:
    return module in MODULES or module.partition(".")[0] in SDK


def ogg_rate(content: bytes) -> int | None:
    """Bits per second of an Ogg Vorbis file; None if it is something else."""
    at = content.find(b"\x01vorbis", 0, 4096)
    if not content.startswith(b"OggS") or at < 0 or len(content) < at + 28:
        return None
    rate, _, nominal, _ = struct.unpack_from("<Iiii", content, at + 12)
    if nominal > 0:
        return nominal
    last = content.rfind(b"OggS")
    if len(content) < last + 14 or not rate:
        return None
    samples = struct.unpack_from("<q", content, last + 6)[0]
    return int(len(content) * 8 * rate / samples) if samples > 0 else None


def keys(value: Any) -> Iterable[str]:
    waiting = [value]
    while waiting:
        item = waiting.pop()
        if isinstance(item, dict):
            yield from item
            waiting += item.values()
        elif isinstance(item, list):
            waiting += item


class Audit:
    def __init__(self, paths: list[str]):
        self.within = [base for path in paths if (base := path.strip("/")) not in ("", ".")]
        self.files: dict[str, int] = {}
        self.found: dict[tuple[bool, int, str, str], list[str]] = {}
        self.manifests: dict[str, Any] = {}
        self.imports: dict[str, set[str]] = {}
        self.later: list[tuple[str, bool, int, str, str]] = []  # findings that count inside packs only

    def wants(self, path: str) -> bool:
        return not self.within or any(path.startswith(base + "/") for base in self.within)

    # ---- One file at a time ----

    def add(self, path: str, size: int, data: Readable) -> None:
        if not self.wants(path):
            return
        self.files[path] = size
        name = path.rpartition("/")[2]
        kind = name.rpartition(".")[2].lower() if "." in name else ""
        note = lambda block, code, problem, fix: self.later.append((path, block, code, problem, fix))
        if re.search(r"[^\x20-\x7e]", name):
            note(True, 16, "文件名有中文或特殊字符", "改成英文、数字和下划线")
        elif re.search(r"[\s()\[\]{}]", name):
            note(False, 16, "文件名有空格或括号", "改成英文、数字和下划线")
        if REPEATED.search(name):
            note(True, 35, "文件名里有超过 5 个连续相同的字符", "改名")
        if len(name) > 100:
            note(False, 27, "文件名很长（官方没有写明上限）", "缩短文件名")
        if kind == "mcp":
            note(True, 36, "包里有已编译的 .mcp 文件", "删除后用源码重新打包")
        elif kind in ("js", "ts"):
            note(True, 43, "包里有 Script API 脚本", "目前没有 SAPI 上传权限，删除这些文件")
        elif kind in ("wav", "mp3", "fsb", "m4a", "aac", "flac"):
            note(True, 33, "音频不是 .ogg", "转成 .ogg，码率不超过 128 kbps")
        elif kind == "ogg":
            rate = ogg_rate(data.read())
            if rate is None:
                note(False, 33, "读不出 .ogg 的码率，可能不是 Vorbis 编码", "用 Ogg Vorbis 重新导出，码率不超过 128 kbps")
            elif rate > 128_000:
                note(True, 33, "音频码率超过 128 kbps", "重新导出，码率不超过 128 kbps")
        elif kind == "png":
            self._picture(path, name, data, note)
        elif kind == "json":
            self._json(path, name, data.read(), note)
        elif kind == "py":
            self._python(path, data.read(), note)
        elif kind == "lang" and OUTSIDE.search(data.read().decode("utf-8", "replace")):
            note(False, 0, "文本里有网址、二维码或群信息", "删除外链和第三方平台的宣传")

    def _picture(self, path: str, name: str, data: Readable, note: Any) -> None:
        head = data.read(24)
        if len(head) < 24 or head[:8] != b"\x89PNG\r\n\x1a\n":
            return note(False, 26, "不是有效的 PNG", "重新导出图片")
        width, height = struct.unpack(">II", head[16:24])
        if max(width, height) > OWN_LIMIT:
            note(False, 26, f"贴图边长超过 {OWN_LIMIT} 像素（官方没有写明上限）", "确认是否需要这么大的贴图")
        if not re.search(r"(^|/)font/glyph_[0-9A-Fa-f]{2}\.png$", path):
            return None
        if (width, height) != (256, 256):
            return note(True, 34, "位图字体不是 256×256", "改成 256×256，每个字 16×16")
        try:
            pixels = Image.open(io.BytesIO(head + data.read())).convert("RGBA")
        except (OSError, ValueError, SyntaxError):
            return note(True, 34, "位图字体无法读取", "重新导出图片")
        if any(not alpha and (red or green or blue) for red, green, blue, alpha in (c for _, c in pixels.getcolors(65536) or [])):
            note(True, 34, "位图字体的透明像素带有颜色", "把透明像素的 RGBA 全部设为 0")
        return None

    def _json(self, path: str, name: str, content: bytes, note: Any) -> None:
        manifest = name in ("manifest.json", "pack_manifest.json")
        code = 38 if manifest else 40
        if manifest:
            self.manifests[path] = None
        try:
            plain = content.decode("utf-8")
        except UnicodeDecodeError:
            return note(True, code, "JSON 不是 UTF-8 编码", "另存为 UTF-8")
        if plain.startswith("\ufeff"):
            note(False, code, "JSON 开头有 BOM", "另存为不带 BOM 的 UTF-8")
            plain = plain[1:]
        try:
            document = json.loads(plain)
        except (ValueError, RecursionError):
            try:
                document = json.loads(JSON_COMMENT.sub(lambda m: m[1] or " ", plain))
            except (ValueError, RecursionError):
                return note(True, code, "JSON 格式错误", "用 JSON 格式化工具检查，常见的是多余的逗号")
            note(manifest, code, "JSON 里有注释", "删除注释")
        if manifest:
            self.manifests[path] = document
        numbers = [int(key.rpartition(":")[2]) for key in keys(document) if re.fullmatch(r"[^:]+:-?[0-9]{1,30}", key)]
        if any(not -(2**31) <= number < 2**31 for number in numbers):
            note(True, 40, "“名称:数字”形式的键，数字超出 Int32，会让游戏崩溃", "换一种键名")
        elif numbers:
            note(False, 40, "“名称:数字”形式的键会被当成图集查询", "如果是贴图或界面用的键，换一种键名")
        try:
            entity = document["minecraft:client_entity"]["description"]
            player = entity["identifier"] == "minecraft:player"
        except (KeyError, TypeError):
            return None
        if player:
            used = entity.get("render_controllers")
            used = used if isinstance(used, list) else []
            names = {key for item in used for key in (item if isinstance(item, dict) else [item]) if isinstance(key, str)}
            if PLAYER_CONTROLLERS - names:
                note(True, 29, "玩家实体缺少必须保留的 render_controllers", "补上：" + "、".join(sorted(PLAYER_CONTROLLERS)))
        return None

    def _python(self, path: str, content: bytes, note: Any) -> None:
        declared = content.startswith(b"\xef\xbb\xbf") or any(
            re.match(rb"^[ \t\f]*#.*?coding[:=][ \t]*[-\w.]+", line) for line in content.split(b"\n", 2)[:2]
        )
        if not declared and not content.isascii():
            note(True, 18, "有中文但没有编码声明，Python 2 会报语法错误", "第一行加上 # -*- coding: utf-8 -*-")
        code = content.decode("utf-8", "replace")
        self.imports[path] = imports(code)
        bare = QUOTED.sub(lambda m: "" if m[0].startswith("#") else "''", code)
        if any(REPEATED.search(word) for word in re.findall(r"\b[^\W\d]\w*", bare)):
            note(True, 35, "变量名或函数名里有超过 5 个连续相同的字符", "改名")
        for name in sorted({a or b for a, b in RISKY.findall(bare)}):
            note(False, 18, f"使用了 {name}，可能被当成禁止的方法", "能不用就不用；官方没有公布完整清单")

    # ---- All together ----

    def _found(self, path: str, block: bool, code: int, problem: str, fix: str) -> None:
        self.found.setdefault((block, code, problem, fix), []).append(path)

    def _packs(self) -> dict[str, str]:
        """Pack directories and their types. A manifest inside another pack does not start one."""
        packs: dict[str, str] = {}
        for path in sorted(self.manifests, key=lambda path: path.count("/")):
            root = path.rpartition("/")[0]
            if any(root == other or not other or root.startswith(other + "/") for other in packs):
                continue
            modules = self.manifests[path].get("modules") if isinstance(self.manifests[path], dict) else None
            types = {str(item.get("type")) for item in modules if isinstance(item, dict)} if isinstance(modules, list) else set()
            packs[root] = "resource" if "resources" in types else "behavior" if types else "unknown"
        return packs

    def report(self) -> dict[str, Any]:
        if not self.files:
            raise Refused("上传的内容里没有文件，或者 paths 指定的目录不存在")
        packs = self._packs()
        inside = {path: root for path in self.files if (root := self._root(path, packs)) is not None}
        if not packs:
            self._found(self.within[0] if self.within else ".", True, 10, "没有找到 manifest.json", "每个包的根目录都要有 manifest.json")
        for path in self.files:
            if path.rpartition("/")[2] in ("level.dat", "level.dat_old"):
                self._found(path, True, 13, "模组里有地图数据", "作为模组上架时删除；如果这是地图作品，可以忽略")
        for path, *finding in self.later:
            if path in inside:
                self._found(path, *finding)
        for path in self.manifests:
            if path.rpartition("/")[0] in packs:
                self._manifest(path)
        for root, kind in packs.items():
            self._layout(root, kind, [path[len(root) + 1 if root else 0 :] for path, other in inside.items() if other == root])
        self._modules({path: names for path, names in self.imports.items() if path in inside}, packs)

        def rows(block: bool) -> list[dict[str, Any]]:
            chosen = sorted((key[1], key[2], key[3], paths) for key, paths in self.found.items() if key[0] == block)
            return [
                {"code": code, "name": NAMES.get(code, "人工审核"), "problem": problem, "fix": fix, "count": len(paths), "files": sorted(paths)[:SHOWN]}
                for code, problem, fix, paths in chosen
            ]  # fmt: skip

        blocking = rows(True)
        return {
            "audit": True,
            "passed": not blocking,
            "blocking": blocking,
            "advice": rows(False),
            "packs": [
                {"path": root or ".", "type": kind, "files": sum(other == root for other in inside.values()),
                 "bytes": sum(self.files[path] for path, other in inside.items() if other == root)}
                for root, kind in packs.items()
            ],
            "ignored_files": len(self.files) - len(inside),
            "not_checked": NOT_CHECKED,
        }  # fmt: skip

    def _root(self, path: str, packs: dict[str, str]) -> str | None:
        return next((root for root in packs if not root or path.startswith(root + "/")), None)

    def _manifest(self, path: str) -> None:
        document = self.manifests[path]
        if document is None:
            return  # reported when it was read
        try:
            header, modules = document["header"], document["modules"]
            uuids = [header["uuid"], *(module["uuid"] for module in modules)]
            types = {module["type"] for module in modules}
        except (KeyError, TypeError):
            return self._found(path, True, 37, "manifest 缺少 header、modules、type 或 uuid", "按官方示例补全")
        version = header.get("min_engine_version")
        if not (isinstance(version, list) and all(type(part) is int for part in version) and version >= [1, 18, 0]):
            self._found(path, True, 37, "没有 min_engine_version，或低于 1.18.0", '在 header 里写 "min_engine_version": [1, 18, 0] 或更高')
        if len({str(uuid).lower() for uuid in uuids}) < len(uuids):
            self._found(path, False, 37, "header 和 modules 用了相同的 uuid", "每个 uuid 都要不同")
        dependencies = document.get("dependencies")
        names = [item.get("module_name") for item in dependencies if isinstance(item, dict)] if isinstance(dependencies, list) else []
        if "script" in types or any(str(name).startswith("@minecraft/") for name in names):
            self._found(path, True, 43, "manifest 声明了 Script API", "目前没有 SAPI 上传权限，删除相关模块和依赖")

    def _layout(self, root: str, kind: str, paths: list[str]) -> None:
        full = lambda path: f"{root}/{path}" if root else path
        folders = {path.partition("/")[0] for path in paths if "/" in path}
        named = {full(path.rpartition("/")[0]) for path in paths if "/" in path} | {root}
        for folder in named:
            if re.search(r"[^\x20-\x7e]", folder[len(root.rpartition("/")[0]) :]):
                self._found(folder, True, 16, "文件夹名有中文或特殊字符", "改成英文、数字和下划线")
        if kind == "behavior" and "entities" not in folders:
            self._found(root or ".", True, 24, "行为包里没有 entities 文件夹", "加上 entities 文件夹，里面至少放一个文件")
        if kind == "resource":
            if not folders & {"textures", "shader", "shaders"}:
                self._found(root or ".", True, 24, "资源包里没有 textures 或 shader 文件夹", "加上 textures 文件夹，里面至少放一个文件")
            for folder in {path[: path.index("entities/") + 8] for path in paths if re.search(r"(^|/)entities/", path)}:
                self._found(full(folder), True, 10, "资源包里有 entities 文件夹，会被当成行为包", "资源包的实体定义放在 entity 文件夹")
        for path in paths:
            if path.startswith("structures/") and path.count("/") > 2:
                self._found(full(path), True, 6, "structures 里的路径超过 2 层", "减少目录层数")

    def _modules(self, scripts: dict[str, set[str]], packs: dict[str, str]) -> None:
        own: set[str] = set()  # directories and modules directly in a pack
        beside: dict[str, set[str]] = {}  # Python 2 also looks next to the importing file
        for path in self.imports:
            folder, _, name = path.rpartition("/")
            beside.setdefault(folder, set()).add(name.removesuffix(".py"))
            while folder:
                parent, _, name = folder.rpartition("/")
                beside.setdefault(parent, set()).add(name)
                folder = parent
        for root in packs:
            own |= beside.get(root, set())
        for path, names in scripts.items():
            near = beside[path.rpartition("/")[0]] | own
            for module in sorted(names):
                if not allowed(module) and module.partition(".")[0] not in near:
                    self._found(path, True, 18, f"导入了不在官方白名单里的模块 {module}", "换成白名单里的模块或 ModSDK 接口")
