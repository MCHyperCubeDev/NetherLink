#!/usr/bin/env python3
"""Stands in for rclone: remotes of type alias, each a directory. With TEST_RCLONE the tests use a real one."""
import configparser
import datetime
import json
import os
import sys
import tarfile
from pathlib import Path

args = sys.argv[1:]
plain, options = [], {}
while args:
    arg = args.pop(0)
    if arg in ("--stat", "--no-mimetype", "--obscure", "--non-interactive"):
        options[arg] = True
    elif arg.startswith("--"):
        options[arg] = args.pop(0)
    else:
        plain.append(arg)
conf = configparser.ConfigParser(interpolation=None)
conf.read(options["--config"])


def fail(message: str) -> None:
    sys.exit(f"2026/12/26 20:00:00 ERROR : {message}")


def place(text: str) -> Path:
    name, _, path = text.partition(":")
    if conf[name]["type"] != "alias":
        fail("couldn't connect: Get https://drive.example/x?token=secret: refused")
    return Path(conf[name]["remote"]) / path


def about(path: Path) -> dict:
    size = -1 if path.is_dir() else path.stat().st_size
    when = datetime.datetime.fromtimestamp(path.stat().st_mtime).isoformat()
    return {"Path": path.name, "Name": path.name, "Size": size, "ModTime": when, "IsDir": path.is_dir()}


assert "MCP_TOKEN" not in os.environ and "NLK_HOME" not in os.environ
match plain:
    case ["lsjson", where]:
        if not (path := place(where)).exists():
            fail("error listing: directory not found")
        print(json.dumps(about(path) if "--stat" in options else [about(item) for item in path.iterdir()]))
    case ["mkdir", where]:
        place(where).mkdir(parents=True)
    case ["cat", where]:
        content = place(where).read_bytes()
        start = int(options.get("--offset", 0))
        sys.stdout.buffer.write(content[start : start + int(options.get("--count", len(content)))])
    case ["rcat", where]:
        place(where).parent.mkdir(parents=True, exist_ok=True)
        place(where).write_bytes(sys.stdin.buffer.read())
    case ["archive", "create", where]:
        with tarfile.open(fileobj=sys.stdout.buffer, mode="w|") as out:
            for path in sorted(place(where).rglob("*")):
                out.add(path, path.relative_to(place(where)), recursive=False)
    case ["config", "create", name, kind, *pairs]:
        conf[name] = {"type": kind, **dict(zip(pairs[::2], pairs[1::2]))}
        with open(options["--config"], "w") as out:
            conf.write(out)
        print("{}")
    case _:
        fail(f"unknown command {plain}")
