"""Short recordings of the game, and pictures from them.

Agents can look at pictures but not at videos. The phone sends a small MP4; what an agent gets are
sheets of frames, each marked with its time. Recordings stay in memory, and only the last few.
"""

from __future__ import annotations

import asyncio
import io
import itertools
import tempfile
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import av
from PIL import Image, ImageDraw, ImageFont

from .nlk import Nlk, Refused

KEPT = 3
KEPT_SECONDS = 30 * 60
MAX_BYTES = 4_000_000  # the phone stops there; saves its data plan
PER_SHEET = 12


@dataclass
class Recording:
    video: bytes
    seconds: float
    made: float


def limited(value: float, low: float, high: float) -> float:
    return min(max(value, low), high)


class Recorder:
    def __init__(self, nlk: Nlk):
        self.nlk = nlk
        self._numbers = itertools.count(1)
        self._kept: dict[int, Recording] = {}

    async def _shot(self, params: dict[str, Any], timeout: float) -> dict[str, Any]:
        call = {"device": "", "method": "game.shot", "params": params, "timeout_ms": int(timeout * 1000)}
        reply = await self.nlk.request("device.call", call, timeout + 5)
        if "video" not in reply:
            # An older app takes this for a screenshot.
            raise Refused("手机上的 NetherLink 版本太旧，还不能录屏。请让用户安装新版 APK。")
        return reply

    async def start(self, seconds: float, fps: int, max_edge: int) -> float:
        """Returns once the phone is recording, with the length it was given."""
        seconds = limited(seconds, 1, 60)
        await self._shot(
            {
                "video": "start",
                "fps": int(limited(fps, 1, 30)),
                "max_edge": int(limited(max_edge, 320, 1600)),
                "max_ms": int(seconds * 1000),
                "max_bytes": MAX_BYTES,
            },
            20,
        )
        return seconds

    async def finish(self, seconds: float) -> tuple[dict[str, Any], list[bytes]]:
        """Waits for the end, fetches the video and shows it as a whole."""
        await asyncio.sleep(seconds)
        made = await self._shot({"video": "stop"}, 20)
        if int(made["bytes"]) > 2 * MAX_BYTES:
            raise Refused("录像太大，请缩短时间或降低清晰度")
        with tempfile.TemporaryDirectory(prefix="nlk-") as directory:
            out = Path(directory) / "video.mp4"
            fetch = {"device": "", "name": made["name"], "out": str(out), "timeout_ms": 180_000}
            await self.nlk.request("device.fetch", fetch, 185)
            video = out.read_bytes()
        number = next(self._numbers)
        self._kept[number] = Recording(video, made["duration_ms"] / 1000, time.monotonic())
        self._forget()
        about = {key: made[key] for key in ("width", "height", "bytes", "frames", "missed")}
        shown, sheets = await self.frames(number, 0, 0, PER_SHEET)
        return {"recording": number, "seconds": round(made["duration_ms"] / 1000, 1), **about, **shown}, sheets

    def video(self, number: int) -> bytes:
        self._forget()
        if number not in self._kept:
            raise Refused("没有这段录像，或已过期。服务器只保留最近 3 段，最多 30 分钟。")
        return self._kept[number].video

    async def frames(self, number: int, start: float, end: float, count: int) -> tuple[dict[str, Any], list[bytes]]:
        """count frames spread evenly from start to end (0: the end of the recording)."""
        self._forget()
        kept = self._kept.get(number)
        if kept is None:
            raise Refused("没有这段录像，或已过期。服务器只保留最近 3 段，最多 30 分钟。")
        start = limited(start, 0, kept.seconds)
        end = limited(end, start, kept.seconds) if end > 0 else kept.seconds
        count = int(limited(count, 1, 2 * PER_SHEET))
        try:
            times, sheets = await asyncio.to_thread(render, kept.video, start, end, count)
        except av.FFmpegError as problem:
            raise Refused(f"无法读取录像：{problem.strerror}") from problem
        return {"times": times}, sheets

    def _forget(self) -> None:
        now = time.monotonic()
        fresh = [(number, kept) for number, kept in self._kept.items() if now - kept.made < KEPT_SECONDS]
        self._kept = dict(fresh[-KEPT:])


def pick(video: bytes, wanted: list[float]) -> list[tuple[float, Image.Image]]:
    """For every wanted time the frame on screen then, each frame once."""
    picked: list[tuple[float, Image.Image]] = []
    with av.open(io.BytesIO(video), format="mp4") as container:
        shown = None  # the latest frame at or before the wanted time
        taken = None
        frames = iter(container.decode(video=0))
        coming = next(frames, None)
        for moment in wanted:
            while coming is not None and (shown is None or (coming.time or 0) <= moment + 0.001):
                shown, coming = coming, next(frames, None)
            if shown is not None and shown is not taken:
                picked.append((round(shown.time or 0, 2), shown.to_image()))
                taken = shown
    return picked


def render(video: bytes, start: float, end: float, count: int) -> tuple[list[float], list[bytes]]:
    step = (end - start) / (count - 1) if count > 1 else 0
    picked = pick(video, [start + step * index for index in range(count)])
    sheets = [sheet(picked[first : first + PER_SHEET]) for first in range(0, len(picked), PER_SHEET)]
    return [moment for moment, _ in picked], sheets


def sheet(frames: list[tuple[float, Image.Image]]) -> bytes:
    """Frames in reading order, few of them larger than many."""
    columns = 1 if len(frames) == 1 else 2 if len(frames) <= 4 else 3
    width, height = frames[0][1].size
    cell = min(width, {1: 1600, 2: 720, 3: 520}[columns])
    tall = max(1, round(height * cell / width))
    rows = -(-len(frames) // columns)
    gap = 4
    page = Image.new("RGB", (columns * (cell + gap) - gap, rows * (tall + gap) - gap), "white")
    font = ImageFont.load_default(16)
    draw = ImageDraw.Draw(page)
    for index, (moment, frame) in enumerate(frames):
        x, y = index % columns * (cell + gap), index // columns * (tall + gap)
        page.paste(frame.resize((cell, tall), Image.Resampling.LANCZOS), (x, y))
        label = f"{moment:.1f}s"
        draw.rectangle((x, y, x + 10 + draw.textlength(label, font), y + 22), fill="black")
        draw.text((x + 5, y + 2), label, fill="yellow", font=font)
    out = io.BytesIO()
    page.save(out, "JPEG", quality=80)
    return out.getvalue()
