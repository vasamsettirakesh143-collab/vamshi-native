package com.vamshi.ai;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public class JarvisScreenProjectionHelper {

    public interface CaptureCallback {
        void onBitmap(Bitmap bitmap, String error);
    }

    private static final String TAG = "JarvisProjection";
    private static final int MAX_CAPTURE_DIM = 1024;
    private static final long FRAME_TIMEOUT_MS = 4000;

    private static final Object LOCK = new Object();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static MediaProjection mediaProjection;
    private static VirtualDisplay virtualDisplay;
    private static MediaProjection.Callback projectionCallback;
    private static HandlerThread workerThread;
    private static Handler workerHandler;
    private static int projWidth = 720;
    private static int projHeight = 1280;
    private static int projDpi = 320;

    public static boolean isActive() {
        synchronized (LOCK) {
            return mediaProjection != null && virtualDisplay != null;
        }
    }

    public static boolean start(Context context, int resultCode, Intent data) {
        if (context == null || data == null) return false;
        stop();

        try {
            MediaProjectionManager mpm = (MediaProjectionManager)
                    context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) return false;

            MediaProjection mp = mpm.getMediaProjection(resultCode, data);
            if (mp == null) return false;

            computeTargetMetrics(context);

            synchronized (LOCK) {
                workerThread = new HandlerThread("VamshiProjection");
                workerThread.start();
                workerHandler = new Handler(workerThread.getLooper());

                projectionCallback = new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        Log.i(TAG, "MediaProjection stopped by system/user");
                        stop();
                    }
                };
                mp.registerCallback(projectionCallback, mainHandler);

                virtualDisplay = mp.createVirtualDisplay(
                        "VamshiScreenEye",
                        projWidth,
                        projHeight,
                        projDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        null,
                        null,
                        workerHandler);

                mediaProjection = mp;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed starting MediaProjection: " + e.getMessage());
            stop();
            return false;
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            if (virtualDisplay != null) {
                try { virtualDisplay.setSurface(null); } catch (Exception ignored) {}
                try { virtualDisplay.release(); } catch (Exception ignored) {}
                virtualDisplay = null;
            }
            if (mediaProjection != null) {
                if (projectionCallback != null) {
                    try { mediaProjection.unregisterCallback(projectionCallback); } catch (Exception ignored) {}
                }
                try { mediaProjection.stop(); } catch (Exception ignored) {}
                mediaProjection = null;
            }
            projectionCallback = null;
            if (workerThread != null) {
                try { workerThread.quitSafely(); } catch (Exception ignored) {}
                workerThread = null;
                workerHandler = null;
            }
        }
    }

    public static void captureBitmap(final Context context, final CaptureCallback callback) {
        final VirtualDisplay vd;
        final Handler wh;
        final int w;
        final int h;
        final int dpi;

        synchronized (LOCK) {
            if (mediaProjection == null || virtualDisplay == null || workerHandler == null) {
                postResult(callback, null, "Screen Eye is not active");
                return;
            }
            computeTargetMetrics(context);
            vd = virtualDisplay;
            wh = workerHandler;
            w = projWidth;
            h = projHeight;
            dpi = projDpi;
        }

        final AtomicBoolean done = new AtomicBoolean(false);
        final ImageReader[] readerRef = new ImageReader[1];

        final Runnable cleanupReader = () -> {
            synchronized (LOCK) {
                if (virtualDisplay != null) {
                    try { virtualDisplay.setSurface(null); } catch (Exception ignored) {}
                }
            }
            if (readerRef[0] != null) {
                try { readerRef[0].setOnImageAvailableListener(null, null); } catch (Exception ignored) {}
                try { readerRef[0].close(); } catch (Exception ignored) {}
                readerRef[0] = null;
            }
        };

        final Runnable timeoutTask = () -> {
            if (done.compareAndSet(false, true)) {
                cleanupReader.run();
                postResult(callback, null, "Screen frame timed out");
            }
        };
        mainHandler.postDelayed(timeoutTask, FRAME_TIMEOUT_MS);

        wh.post(() -> {
            try {
                ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
                readerRef[0] = reader;

                reader.setOnImageAvailableListener(imgReader -> {
                    if (done.get()) return;
                    Image img = null;
                    Bitmap bmp = null;
                    try {
                        img = imgReader.acquireLatestImage();
                        if (img == null) return;
                        bmp = imageToBitmap(img);
                    } catch (Exception e) {
                        Log.e(TAG, "Image convert error: " + e.getMessage());
                    } finally {
                        if (img != null) {
                            try { img.close(); } catch (Exception ignored) {}
                        }
                    }

                    if (bmp != null && done.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeoutTask);
                        cleanupReader.run();
                        postResult(callback, bmp, null);
                    }
                }, wh);

                try {
                    vd.resize(w, h, dpi);
                } catch (Exception ignored) {}
                vd.setSurface(reader.getSurface());
            } catch (Exception e) {
                if (done.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(timeoutTask);
                    cleanupReader.run();
                    postResult(callback, null, "Screen capture error: " + e.getClass().getSimpleName());
                }
            }
        });
    }

    private static Bitmap imageToBitmap(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) return null;

        ByteBuffer buffer = planes[0].getBuffer();
        int pixelStride = planes[0].getPixelStride();
        int rowStride = planes[0].getRowStride();
        int rowPadding = rowStride - pixelStride * width;

        Bitmap padded = Bitmap.createBitmap(
                width + rowPadding / Math.max(1, pixelStride),
                height,
                Bitmap.Config.ARGB_8888);
        padded.copyPixelsFromBuffer(buffer);

        if (rowPadding == 0) {
            return padded;
        }
        Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, width, height);
        padded.recycle();
        return cropped;
    }

    @SuppressWarnings("deprecation")
    private static void computeTargetMetrics(Context context) {
        int rawW = 1080;
        int rawH = 2400;
        int dpi = 320;

        try {
            DisplayMetrics dm = new DisplayMetrics();
            DisplayManager dmSvc = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = dmSvc != null ? dmSvc.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (display != null) {
                display.getRealMetrics(dm);
            } else {
                dm = context.getResources().getDisplayMetrics();
            }
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                rawW = dm.widthPixels;
                rawH = dm.heightPixels;
            }
            if (dm.densityDpi > 0) dpi = dm.densityDpi;
        } catch (Exception ignored) {}

        float scale = Math.min(1.0f, (float) MAX_CAPTURE_DIM / Math.max(rawW, rawH));
        projWidth = Math.max(2, Math.round(rawW * scale) & ~1);
        projHeight = Math.max(2, Math.round(rawH * scale) & ~1);
        projDpi = Math.max(120, Math.round(dpi * scale));
    }

    private static void postResult(CaptureCallback callback, Bitmap bmp, String error) {
        if (callback == null) {
            if (bmp != null) bmp.recycle();
            return;
        }
        mainHandler.post(() -> callback.onBitmap(bmp, error));
    }
}
