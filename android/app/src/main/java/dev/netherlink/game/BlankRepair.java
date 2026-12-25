package dev.netherlink.game;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

/**
 * 小窗与全屏互相切换后，引擎可能只清屏而不再画世界和界面（实测画面只剩天空色，游戏仍在运行，且不会自行恢复）。
 * 切换后检查画面，确实是纯色时依次尝试让引擎重建画面，由轻到重，有效就停。每一步的结果写进会话记录。
 * 只在主线程使用。
 */
final class BlankRepair {
    /** 切换动画结束、引擎按新尺寸画出几帧之后再看。 */
    private static final long SETTLE_MS = 800;
    private static final long CONFIRM_MS = 500;
    private static final long REDO_MS = 150;
    private static final int SAMPLE_WIDTH = 64;
    private static final int SAMPLE_HEIGHT = 32;
    private static final int TOLERANCE = 6;
    private static final String[] STEPS = {"resize", "surface", "pause"};

    private final Activity activity;
    private final Runnable restartEngine;
    private final Handler main = new Handler(Looper.getMainLooper());
    private SurfaceView watched;
    private Runnable restore; // 做了一半的步骤：取消时必须还原视图
    private int generation;
    private int events;

    /** restartEngine：让引擎经历一次暂停与恢复。 */
    BlankRepair(Activity activity, Runnable restartEngine) {
        this.activity = activity;
        this.restartEngine = restartEngine;
    }

    /** 窗口刚切换了大小。 */
    void check() {
        cancel();
        int current = generation;
        main.postDelayed(() -> sample(current, -1, false), SETTLE_MS);
    }

    void cancel() {
        generation++;
        main.removeCallbacksAndMessages(null);
        if (restore != null) {
            Runnable undo = restore;
            restore = null;
            undo.run();
        }
    }

    /** 记录画面图层的重建与尺寸变化。 */
    void watch() {
        SurfaceView surface = surface();
        if (surface == null || surface == watched) {
            return;
        }
        watched = surface;
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                event("created");
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                event(width + "x" + height);
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                event("destroyed");
            }
        });
    }

    private void event(String what) {
        if (events++ < 24) {
            Bootstrap.record("surface", Bootstrap.detail("event", what));
        }
    }

    /** step 是刚做完的步骤，-1 表示还没有做；confirmed 表示上一次取样已经是纯色。 */
    private void sample(int current, int step, boolean confirmed) {
        SurfaceView surface = surface();
        if (current != generation || surface == null || !surface.getHolder().getSurface().isValid()) {
            return;
        }
        Bitmap frame = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(surface, frame, code -> {
                boolean blank = code == PixelCopy.SUCCESS && blank(frame);
                frame.recycle();
                if (current != generation) {
                    return;
                }
                if (blank && !confirmed) { // 载入或切换界面时也可能有一瞬间是纯色
                    main.postDelayed(() -> sample(current, step, true), CONFIRM_MS);
                } else {
                    decide(current, step, code, blank);
                }
            }, main);
        } catch (IllegalArgumentException ignored) { // 图层恰好在此时被销毁
            frame.recycle();
        }
    }

    private void decide(int current, int step, int code, boolean blank) {
        if (step >= 0) {
            Bootstrap.record(blank ? "blank_remains" : "blank_repaired",
                    Bootstrap.detail("step", STEPS[step], "copy", code));
        }
        if (!blank) {
            return;
        }
        if (step < 0) {
            Bootstrap.record("blank_found");
        }
        int next = step + 1;
        if (next >= STEPS.length) {
            return;
        }
        run(next);
        main.postDelayed(() -> sample(current, next, false), SETTLE_MS);
    }

    private void run(int step) {
        SurfaceView surface = surface();
        if (surface == null) {
            return;
        }
        switch (STEPS[step]) {
            case "resize": {
                ViewGroup.LayoutParams layout = surface.getLayoutParams();
                int width = layout.width;
                layout.width = Math.max(2, surface.getWidth() - 2);
                surface.setLayoutParams(layout);
                undoLater(() -> {
                    layout.width = width;
                    surface.setLayoutParams(layout);
                });
                break;
            }
            case "surface": // 与切到后台再回来相同：引擎重建窗口图层
                surface.setVisibility(View.INVISIBLE);
                undoLater(() -> surface.setVisibility(View.VISIBLE));
                break;
            default:
                restartEngine.run();
        }
    }

    private void undoLater(Runnable undo) {
        restore = undo;
        main.postDelayed(() -> {
            restore = null;
            undo.run();
        }, REDO_MS);
    }

    private SurfaceView surface() {
        return activity.getWindow() == null || activity.isDestroyed() ? null
                : ScreenCapture.findSurface(activity.getWindow().getDecorView());
    }

    private static boolean blank(Bitmap frame) {
        int[] pixels = new int[SAMPLE_WIDTH * SAMPLE_HEIGHT];
        frame.getPixels(pixels, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT);
        for (int pixel : pixels) {
            if (Math.abs(Color.red(pixel) - Color.red(pixels[0])) > TOLERANCE
                    || Math.abs(Color.green(pixel) - Color.green(pixels[0])) > TOLERANCE
                    || Math.abs(Color.blue(pixel) - Color.blue(pixels[0])) > TOLERANCE) {
                return false;
            }
        }
        return true;
    }
}
