package dev.netherlink.game;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * :game 进程里的录屏，经 game.shot 的 video 参数调用："start" 开始并立即返回，"stop" 结束并返回文件名。
 * 与截图一样用 PixelCopy 抓 SurfaceView（不需要录屏授权，也录不到别的应用），由 PixelCopy 直接缩小，
 * 再用硬件编码（优先 H.265，同样清晰度下更小）。到 max_ms 或 max_bytes 会自己停，所以 PC 断开也不会一直录，
 * 也不会用掉太多流量。没有声音。
 */
final class ScreenRecorder {
    private static final String TAG = "NetherLink";
    private static final long MAX_MS = 120_000;
    private static final long DRAIN_TIMEOUT_US = 10_000;
    private static final long FINISH_TIMEOUT_MS = 5_000;
    private static ScreenRecorder current;

    private final Activity activity;
    private final File file;
    private final int width;
    private final int height;
    private final int fps;
    private final long maxMs;
    private final long maxBytes;
    private final MediaCodec codec;
    private final Surface input;
    private final MediaMuxer muxer;
    private final Thread thread = new Thread(this::run, "nl-record");
    private volatile boolean stopping;
    private volatile String error;
    private int frames;
    private int missed;
    private long durationMs;
    private int track = -1;
    private long firstUs = -1;
    private long written;

    static synchronized String handle(Activity activity, JSONObject params, String path) throws JSONException {
        String action = params.optString("video");
        if ("start".equals(action)) {
            if (current != null && current.thread.isAlive()) {
                return ScreenCapture.failure("invalid_argument", "已经在录屏，请等它结束");
            }
            try {
                current = new ScreenRecorder(activity, params, new File(path));
            } catch (IOException | RuntimeException e) {
                return ScreenCapture.failure("internal_error", "无法开始录屏：" + e.getMessage());
            }
            current.thread.start();
            return new JSONObject().put("ok", true).put("video", "started")
                    .put("width", current.width).put("height", current.height).put("fps", current.fps).toString();
        }
        if (!"stop".equals(action)) {
            return ScreenCapture.failure("invalid_argument", "video 只能是 start 或 stop");
        }
        ScreenRecorder recorder = current;
        if (recorder == null) {
            return ScreenCapture.failure("invalid_argument", "没有正在进行的录屏，游戏可能重新启动过");
        }
        current = null;
        return recorder.finish();
    }

    private ScreenRecorder(Activity activity, JSONObject params, File file) throws IOException {
        this.activity = activity;
        this.file = file;
        fps = Math.max(1, Math.min(30, params.optInt("fps", 5)));
        maxMs = Math.max(500, Math.min(MAX_MS, params.optLong("max_ms", 10_000)));
        maxBytes = Math.max(100_000, params.optLong("max_bytes", 4_000_000));
        SurfaceView view = ScreenCapture.findSurface(activity.getWindow().getDecorView());
        if (view == null || view.getWidth() <= 0 || view.getHeight() <= 0) {
            throw new IOException("游戏画面还没有显示");
        }
        double edge = Math.max(320, Math.min(1920, params.optInt("max_edge", 640)));
        double factor = Math.min(1, edge / Math.max(view.getWidth(), view.getHeight()));
        String type = MediaFormat.MIMETYPE_VIDEO_HEVC;
        MediaCodec encoder;
        try {
            encoder = MediaCodec.createEncoderByType(type);
        } catch (IOException | IllegalArgumentException e) {
            type = MediaFormat.MIMETYPE_VIDEO_AVC;
            encoder = MediaCodec.createEncoderByType(type);
        }
        codec = encoder;
        Surface surface = null;
        try {
            MediaCodecInfo.VideoCapabilities limits = codec.getCodecInfo()
                    .getCapabilitiesForType(type).getVideoCapabilities();
            width = align(view.getWidth() * factor, limits.getWidthAlignment());
            height = align(view.getHeight() * factor, limits.getHeightAlignment());
            // 每像素约 0.1 位：默认的 5 帧/秒、640×288 约 92 kbps，每 10 秒约 0.12 MB
            int bitrate = (int) Math.max(60_000, Math.min(2_000_000, width * (long) height * fps * 0.1));
            MediaFormat format = MediaFormat.createVideoFormat(type, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (IOException | RuntimeException e) {
            codec.release();
            if (surface != null) {
                surface.release();
            }
            throw e;
        }
        input = surface;
    }

    private static int align(double size, int step) {
        int unit = Math.max(2, step);
        return Math.max(unit, (int) Math.round(size / unit) * unit);
    }

    private void run() {
        Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        long begun = SystemClock.elapsedRealtime();
        try {
            for (long number = 0; !stopping; number++) {
                long due = begun + number * 1000 / fps;
                long now = SystemClock.elapsedRealtime();
                if (now - begun >= maxMs || written >= maxBytes) {
                    break;
                }
                if (due > now) {
                    SystemClock.sleep(due - now);
                } else if (now - due > 1000 / fps) {
                    number = (now - begun) * fps / 1000; // 跟不上时跳过，不积压
                }
                if (grab(frame)) {
                    draw(frame);
                    frames++;
                } else {
                    missed++;
                }
                drain(false);
            }
            durationMs = SystemClock.elapsedRealtime() - begun;
            codec.signalEndOfInputStream();
            drain(true);
        } catch (InterruptedException | RuntimeException e) {
            Log.e(TAG, "recording failed", e);
            error = String.valueOf(e.getMessage());
        } finally {
            release();
            frame.recycle();
        }
    }

    /** 切换小窗时画面图层会短暂消失：那一帧跳过，继续录。 */
    private boolean grab(Bitmap frame) throws InterruptedException {
        SurfaceView view = ScreenCapture.findSurface(activity.getWindow().getDecorView());
        if (view == null || !view.getHolder().getSurface().isValid()) {
            return false;
        }
        try {
            return ScreenCapture.copy(null, view, frame) == PixelCopy.SUCCESS;
        } catch (IllegalArgumentException e) {
            return false; // 检查之后图层刚好被销毁
        }
    }

    private void draw(Bitmap frame) {
        // PixelCopy 在原生侧写入像素；写一次像素让硬件画布知道内容变了，否则可能重复上传旧画面
        frame.setPixel(0, 0, frame.getPixel(0, 0) | 0xFF000000);
        Canvas canvas = input.lockHardwareCanvas();
        try {
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(frame, 0, 0, null);
        } finally {
            input.unlockCanvasAndPost(canvas);
        }
    }

    private void drain(boolean toEnd) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long deadline = SystemClock.elapsedRealtime() + FINISH_TIMEOUT_MS;
        while (true) {
            int index = codec.dequeueOutputBuffer(info, toEnd ? DRAIN_TIMEOUT_US : 0);
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!toEnd) {
                    return;
                }
                if (SystemClock.elapsedRealtime() > deadline) {
                    throw new IllegalStateException("编码器没有按时结束");
                }
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.getOutputFormat());
                muxer.start();
            } else if (index >= 0) {
                ByteBuffer data = codec.getOutputBuffer(index);
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (data != null && info.size > 0 && !config && track >= 0) {
                    if (firstUs < 0) {
                        firstUs = info.presentationTimeUs;
                    }
                    info.presentationTimeUs -= firstUs;
                    muxer.writeSampleData(track, data, info);
                    written += info.size;
                }
                codec.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            }
        }
    }

    private void release() {
        try {
            codec.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "codec stop", e);
        }
        codec.release();
        input.release();
        try {
            if (track >= 0) {
                muxer.stop();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "muxer stop", e);
            error = "无法写完录像";
        }
        muxer.release();
    }

    private String finish() throws JSONException {
        stopping = true;
        try {
            thread.join(FINISH_TIMEOUT_MS + 5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            return ScreenCapture.failure("timeout", "录屏没有按时结束");
        }
        if (error != null || frames == 0) {
            if (!file.delete()) {
                Log.w(TAG, "cannot delete " + file);
            }
            return ScreenCapture.failure("internal_error", error != null ? "录屏失败：" + error : "没有录到画面：游戏不在前台或小窗里");
        }
        return new JSONObject().put("ok", true).put("video", "finished").put("name", file.getName())
                .put("width", width).put("height", height).put("bytes", file.length())
                .put("duration_ms", durationMs).put("frames", frames).put("missed", missed).toString();
    }
}
