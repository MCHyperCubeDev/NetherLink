"""The owner's cloud drive, through rclone (https://rclone.org). Optional: without it nothing changes.

Agents see one folder of it. The rclone configuration is a private file on the data volume, because
rclone renews sign-ins there. Mods pass through on their way to the phone, as in push.py.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
import configparser
import contextlib
import hashlib
import io
import json
import logging
import os
import re
import shutil
import stat
import tempfile
import time
import zipfile
import zlib
from collections.abc import AsyncIterator, Iterator, Mapping
from pathlib import Path
from typing import IO, Any

from .config import Config
from .nlk import Refused
from .push import Incoming, plain_file, relative

log = logging.getLogger("netherlink.drive")

ZIPS = (".zip", ".mcpack", ".mcaddon")
TARS = (".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tar.xz")
# Their first folder is a bucket with a name of its own, so there is no folder to suggest.
BUCKETS = frozenset(("s3", "b2", "oracleobjectstorage", "azureblob", "swift", "storj", "qingstor", "google cloud storage"))
BLOCK = 8 * 1024 * 1024
SHOWN = 200
TIMEOUT = 90
QUICK = ("--contimeout", "15s", "--timeout", "45s", "--retries", "2", "--low-level-retries", "3")


def parse(text: str) -> dict[str, dict[str, str]]:
    """The remotes in an rclone configuration."""
    if "RCLONE_ENCRYPT_V" in text:
        raise ValueError("This rclone configuration has a password; remove it in rclone config first")
    found = configparser.ConfigParser(interpolation=None, strict=False, delimiters=("=",), comment_prefixes=("#", ";"))
    try:
        found.read_string(text)
    except configparser.Error:
        raise ValueError("Not an rclone configuration") from None  # the message would quote secrets
    remotes = {name: dict(found[name]) for name in found.sections()}
    if not remotes or not all(remote.get("type") for remote in remotes.values()):
        raise ValueError("Not an rclone configuration: it needs [name] and type = ...")
    if any(remote["type"] == "local" for remote in remotes.values()):
        raise ValueError("Type local is this server's own disk, not a cloud drive")
    return remotes


def decode(text: str) -> str:
    """A configuration given as it is, or in base64 so that it fits on one line."""
    if "[" in text:
        return text
    try:
        return base64.b64decode("".join(text.split()), validate=True).decode()
    except (binascii.Error, UnicodeDecodeError):
        raise ValueError("Give the content of rclone.conf in base64") from None


def on(text: str) -> bool:
    return text.strip().lower() in ("1", "true", "yes", "on")


class Drive:
    def __init__(self, config: Config):
        self.program = shutil.which(config.rclone)
        self.conf = config.home / "rclone.conf"
        self.settings = config.home / "drive.json"
        self._running = asyncio.Semaphore(3)
        self._saving: set[asyncio.Task[Any]] = set()

    # ---- Settings ----

    def _get(self) -> dict[str, Any]:
        try:
            return json.loads(self.settings.read_text())
        except FileNotFoundError:
            return {}

    def _write(self, path: Path, content: str) -> None:
        handle, temporary = tempfile.mkstemp(dir=path.parent, prefix=".drive-")  # mode 0600
        try:
            with os.fdopen(handle, "w") as out:
                out.write(content)
            os.replace(temporary, path)
        except BaseException:
            os.unlink(temporary)
            raise

    def _set(self, **values: Any) -> None:
        self._write(self.settings, json.dumps(self._get() | values, ensure_ascii=False, indent=2))

    def remotes(self) -> dict[str, dict[str, str]]:
        return parse(self.conf.read_text()) if self.conf.exists() else {}

    @property
    def root(self) -> str:
        return self._get().get("root", "")

    @property
    def autosave(self) -> bool:
        return self.ready() and bool(self._get().get("autosave"))

    def ready(self) -> bool:
        return bool(self.program and self.conf.exists() and self.root)

    def _choose(self) -> None:
        """Suggests a folder when there is only one place it can be."""
        remotes = self.remotes()
        if self.root.partition(":")[0] in remotes:
            return
        (name, remote), *others = remotes.items()
        self._set(root="" if others or remote["type"] in BUCKETS else f"{name}:NetherLink")

    def load(self, text: str) -> None:
        content = decode(text)
        parse(content)
        self._write(self.conf, content)
        self._choose()

    def use(self, root: str) -> None:
        name, colon, folder = root.partition(":")
        if not colon or name not in self.remotes():
            raise ValueError(f"Give REMOTE:FOLDER; the remotes are {', '.join(self.remotes()) or 'not set up yet'}")
        folder = folder.strip("/")
        try:
            self._set(root=f"{name}:{relative(folder) if folder else ''}")
        except Refused as problem:
            raise ValueError(str(problem)) from None

    def set_autosave(self, wanted: bool) -> None:
        self._set(autosave=wanted)

    def off(self) -> None:
        for path in (self.conf, self.settings):
            path.unlink(missing_ok=True)

    def preset(self, env: Mapping[str, str]) -> None:
        """Values from the deployment. The configuration counts only when it is a new one: rclone has
        renewed the sign-in in its file since, and the old one may no longer work."""
        if text := env.get("RCLONE_CONF", "").strip():
            seen = hashlib.sha256(text.encode()).hexdigest()
            if self._get().get("preset") != seen or not self.conf.exists():
                self.load(text)
                self._set(preset=seen)
        if root := env.get("DRIVE_PATH", "").strip():
            self.use(root)
        if wanted := env.get("DRIVE_AUTOSAVE", "").strip():
            self.set_autosave(on(wanted))

    # ---- rclone ----

    async def _start(self, args: tuple[str, ...], given: bool = False) -> asyncio.subprocess.Process:
        if not self.program:
            raise Refused("服务器里没有 rclone，请更新服务器镜像")
        # Not the whole environment: this process holds the console's and MCP's secrets.
        kept = {key: os.environ[key] for key in ("PATH", "HOME", "TMPDIR", "LANG", "TZ", "HTTPS_PROXY", "SSL_CERT_FILE") if key in os.environ}
        return await asyncio.create_subprocess_exec(
            self.program, *args, *QUICK, "--config", str(self.conf), cwd="/", env=kept,
            stdin=asyncio.subprocess.PIPE if given else asyncio.subprocess.DEVNULL,
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
        )  # fmt: skip

    async def _run(self, *args: str, given: bytes | None = None, timeout: float = TIMEOUT) -> bytes:
        async with self._running:
            process = await self._start(args, given is not None)
            try:
                output, errors = await asyncio.wait_for(process.communicate(given), timeout)
            except TimeoutError:
                raise Refused("网盘没有在限定时间内回应") from None
            finally:
                await ended(process)
        if process.returncode:
            raise Refused(f"网盘操作失败：{explain(errors)}")
        return output

    async def _stream(self, *args: str) -> AsyncIterator[bytes]:
        process = await self._start(args)
        assert process.stdout and process.stderr
        errors = asyncio.create_task(process.stderr.read())
        try:
            while chunk := await process.stdout.read(1 << 18):
                yield chunk
            # An archive that was cut off must not pass for a complete one.
            if await process.wait():
                raise Refused(f"读取网盘失败：{explain(await errors)}。")
        finally:
            await ended(process)
            errors.cancel()

    def _at(self, path: str) -> str:
        if not self.ready():
            raise Refused("还没有设置网盘。请让用户在服务器上运行 nlkctl drive show。")
        root, path = self.root, path.strip("/")
        if not path:
            return root
        return f"{root}{'' if root.endswith(':') else '/'}{relative(path)}"

    async def check(self) -> None:
        """Whether the folder can be reached; makes it if it is not there."""
        try:
            await self._run("lsjson", self._at(""))
        except Refused as problem:
            if "not found" not in str(problem):
                raise
            await self._run("mkdir", self._at(""))

    async def add(self, name: str, kind: str, options: list[str]) -> None:
        """A remote that needs no browser to sign in, such as WebDAV or S3."""
        if not re.fullmatch(r"\w[\w-]{0,31}", name) or not re.fullmatch(r"[a-z0-9]+", kind) or kind == "local":
            raise ValueError("Give a name of letters, digits, _ and -, then an rclone type such as webdav or s3")
        if bad := [option for option in options if not re.match(r"[a-z0-9_]+=", option)]:
            raise ValueError(f"Options look like key=value; option {options.index(bad[0]) + 1} does not")
        if name in self.remotes():
            raise ValueError(f"{name} exists already")
        before = self.conf.read_text() if self.conf.exists() else None
        self._write(self.conf, before or "")
        try:
            pairs = [part for option in options for part in option.split("=", 1)]
            asked = await self._run("config", "create", name, kind, *pairs, "--obscure", "--non-interactive")
            with contextlib.suppress(ValueError):
                if json.loads(asked or b"{}").get("State"):
                    raise Refused(f"{kind} 要在浏览器里登录：请在电脑上运行 rclone config，再用 nlkctl drive import 导入")
            self.remotes()
        except (Refused, ValueError):
            if before is None:
                self.conf.unlink()
            else:
                self._write(self.conf, before)
            raise
        self._choose()

    # ---- What agents do ----

    async def listing(self, path: str) -> dict[str, Any]:
        found = json.loads(await self._run("lsjson", "--no-mimetype", self._at(path)))
        found.sort(key=lambda item: (not item["IsDir"], item["Name"]))
        rows = [
            {"name": item["Name"] + "/"} if item["IsDir"] else {"name": item["Name"], "bytes": item["Size"], "changed": item["ModTime"][:19]}
            for item in found[:SHOWN]
        ]
        return {"path": path, "entries": rows} | ({"more": len(found) - SHOWN} if len(found) > SHOWN else {})

    @contextlib.asynccontextmanager
    async def packs(self, path: str) -> AsyncIterator[Incoming]:
        """An archive or a folder on the drive, to be read like a tar an agent sends."""
        place = self._at(path)
        about = json.loads(await self._run("lsjson", "--stat", "--no-mimetype", place))
        loop = asyncio.get_running_loop()
        name = path.lower()
        if not about["IsDir"] and name.endswith(ZIPS):
            yield Zip(self, place, about["Size"], loop)
            return
        if about["IsDir"]:
            left_out = ("--exclude", ".*/**", "--exclude", "__pycache__/**")
            body = self._stream("archive", "create", "--format", "tar", *left_out, place)
        elif name.endswith(TARS):
            body = self._stream("cat", place)
        else:
            raise Refused(f"只支持文件夹和这些压缩包：{' '.join((*ZIPS, *TARS))}")
        async with contextlib.aclosing(body):
            yield Incoming(body, loop)

    async def part(self, place: str, offset: int, count: int) -> bytes:
        return await self._run("cat", "--offset", str(offset), "--count", str(count), place)

    async def save(self, folder: str, name: str, ending: str, content: bytes) -> dict[str, Any]:
        if name and (len(name) > 80 or not re.fullmatch(r"[\w .()+-]+", name)):
            raise Refused("名称只能用文字、数字、空格和 . _ - ( ) +，最多 80 个字")
        stamp = time.strftime("%Y%m%d-%H%M%S") + f"-{time.time_ns() // 1_000_000 % 1000:03}"
        path = f"{folder}/{'-'.join(filter(None, (stamp, name.strip())))}.{ending}"
        await self._run("rcat", self._at(path), given=content)
        return {"saved": path, "bytes": len(content)}

    def save_later(self, folder: str, ending: str, content: bytes) -> None:
        """For autosave: nobody waits for it, and a slow drive must not pile up pictures here."""
        if len(self._saving) >= 4:
            log.warning("the drive is too slow, a file was not saved")
            return

        async def work() -> None:
            try:
                await self.save(folder, "", ending, content)
            except Refused as problem:
                log.warning("not saved to the drive: %s", problem)

        task = asyncio.create_task(work())
        self._saving.add(task)
        task.add_done_callback(self._saving.discard)


async def ended(process: asyncio.subprocess.Process) -> None:
    if process.returncode is None:
        with contextlib.suppress(ProcessLookupError):
            process.kill()
        await process.wait()


def explain(errors: bytes) -> str:
    """rclone's last line, without the date and without what could be a signed address."""
    lines = [line for line in errors.decode(errors="replace").splitlines() if line.strip()]
    last = re.sub(r"^\d{4}/\d\d/\d\d \d\d:\d\d:\d\d (\w+\s*: )*", "", lines[-1]) if lines else "没有说明原因"
    return re.sub(r"\?\S+", "?…", last)[:300]


class Parts(io.RawIOBase):
    """A file on the drive with random access, a block at a time: a zip has its index at the end."""

    def __init__(self, archive: Zip):
        self._archive, self._at = archive, 0
        self._blocks: dict[int, bytes] = {}

    def readable(self) -> bool:
        return True

    def seekable(self) -> bool:
        return True

    def tell(self) -> int:
        return self._at

    def seek(self, offset: int, whence: int = 0) -> int:
        self._at = max(0, offset + (0, self._at, self._archive.size)[whence])
        return self._at

    def readinto(self, target: Any) -> int:
        start = self._at // BLOCK * BLOCK
        length = min(BLOCK, self._archive.size - start)
        if self._at >= self._archive.size:
            return 0
        if start not in self._blocks:
            block = self._archive.fetch(start, length)
            if len(block) != length:
                raise Refused("网盘返回的文件不完整，请重试。")
            self._blocks = dict([*self._blocks.items(), (start, block)][-2:])
        part = self._blocks[start][self._at - start :][: len(target)]
        target[: len(part)] = part
        self._at += len(part)
        return len(part)


class Zip(Incoming):
    """A zip on the drive in place of a request body."""

    def __init__(self, drive: Drive, place: str, size: int, loop: asyncio.AbstractEventLoop):
        self._drive, self._place, self.size, self._loop = drive, place, size, loop

    def fetch(self, offset: int, count: int) -> bytes:
        return self.wait(self._drive.part(self._place, offset, count))

    def entries(self, limit: int) -> Iterator[tuple[str, int, IO[bytes]]]:
        seen: set[str] = set()
        try:
            with zipfile.ZipFile(io.BufferedReader(Parts(self), 1 << 16)) as archive:
                for entry in archive.infolist():
                    name = file_name(entry)
                    if entry.is_dir() or name.endswith("/") or not plain_file(name, entry.file_size, limit, seen):
                        continue
                    if stat.S_ISLNK(entry.external_attr >> 16) or entry.flag_bits & 1:
                        raise Refused(f"不支持链接和加密的文件：{name}")
                    with archive.open(entry) as data:
                        yield name, entry.file_size, data
        except (zipfile.BadZipFile, NotImplementedError, EOFError, zlib.error) as problem:
            raise Refused(f"无法读取这个压缩包：{problem}。") from problem


def file_name(entry: zipfile.ZipInfo) -> str:
    """Windows writes Chinese names in GBK without saying so; Python then takes them for CP437."""
    name = entry.orig_filename
    if not entry.flag_bits & 0x800:
        raw = name.encode("cp437", "replace")
        for encoding in ("utf-8", "gbk"):
            with contextlib.suppress(UnicodeDecodeError):
                name = raw.decode(encoding)
                break
    return name.replace("\\", "/").removeprefix("./")
