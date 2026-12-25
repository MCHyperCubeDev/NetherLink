import base64
import io
import json

import av
from PIL import Image


def picture(content):
    return Image.open(io.BytesIO(base64.b64decode(content.data)))


def film(path):
    """Two seconds of grey, one step brighter every tenth of a second."""
    with av.open(path, "w") as out:
        stream = out.add_stream("libx264", rate=10)
        stream.width, stream.height, stream.pix_fmt = 640, 288, "yuv420p"
        for index in range(20):
            grey = (50 + index * 8,) * 3
            out.mux(stream.encode(av.VideoFrame.from_image(Image.new("RGB", (640, 288), grey))))
        out.mux(stream.encode())


def test_record_and_look_closer(start, use_tools):
    server = start(allow="read")
    film(server.home / "rec-1.mp4")

    async def body(client):
        begun = json.loads((await client.call_tool("record", {"seconds": 2, "fps": 99})).content[0].text)
        assert begun["state"] == "recording"
        asked = json.loads((server.home / "recording.json").read_text())
        assert (asked["fps"], asked["max_edge"], asked["max_bytes"]) == (30, 640, 4_000_000)
        # Other tools work meanwhile.
        assert not (await client.call_tool("status", {})).is_error

        result = await client.call_tool("job", {"number": begun["job"]})
        assert not result.is_error and [item.type for item in result.content] == ["text", "image"]
        data = json.loads(result.content[0].text)["data"]
        assert data["seconds"] == 2 and len(data["times"]) == 12
        assert data["times"][0] == 0 and data["times"][-1] == 1.9
        assert picture(result.content[1]).size == (3 * 524 - 4, 4 * 238 - 4)

        # One frame comes in full size, and it is the one on screen at that time.
        number = data["recording"]
        one = await client.call_tool("recording_frames", {"recording": number, "start": 1.05, "count": 1})
        assert json.loads(one.content[0].text)["data"]["times"] == [1.0]
        frame = picture(one.content[1])
        assert frame.size == (640, 288) and abs(frame.getpixel((400, 200))[0] - 130) < 6

        many = await client.call_tool("recording_frames", {"recording": number, "count": 24})
        assert [item.type for item in many.content] == ["text", "image", "image"]
        assert (await client.call_tool("recording_frames", {"recording": 99})).is_error

    use_tools(server, body)
    assert not list(server.temporary.iterdir())


def test_an_old_app_is_named(start, use_tools):
    server = start(allow="read")
    (server.home / "old-app").touch()

    async def body(client):
        result = await client.call_tool("record", {})
        assert result.is_error and "APK" in result.content[0].text

    use_tools(server, body)


def test_only_the_last_recordings_stay():
    from netherlink_server.recording import Recorder, Recording

    recorder = Recorder(None)
    import time

    now = time.monotonic()
    recorder._kept = {1: Recording(b"", 1, now - 3600), **{n: Recording(b"", 1, now) for n in range(2, 7)}}
    recorder._forget()
    assert list(recorder._kept) == [4, 5, 6]
