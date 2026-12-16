package com.vamshi.ai;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

public class JarvisVisionHelper {

    public interface VisionCallback {
        void onResult(String reply);
    }

    private static final String TAG = "JarvisVisionHelper";
    private static final String FACE_FILE_NAME = "rakesh_face.jpg";
    private static final int MAX_IMAGE_DIM = 768;
    private static final int JPEG_QUALITY = 80;
    private static final long EXPOSURE_WARMUP_MS = 650;
    private static final long FALLBACK_SNAP_DELAY_MS = 2400;
    private static final long CAPTURE_TIMEOUT_MS = 14000;
    private static final int HTTP_TIMEOUT_MS = 60000;

    private final Context appContext;
    private final String visionUrl;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean busy = new AtomicBoolean(false);

    public JarvisVisionHelper(Context context, String visionUrl) {
        this.appContext = context.getApplicationContext();
        this.visionUrl = visionUrl;
    }

    public boolean hasSavedFace() {
        File f = new File(appContext.getFilesDir(), FACE_FILE_NAME);
        return f.exists() && f.length() > 1000;
    }

    public boolean forgetSavedFace() {
        File f = new File(appContext.getFilesDir(), FACE_FILE_NAME);
        return !f.exists() || f.delete();
    }

    public void captureAndAsk(
            final String userPrompt,
            final boolean useFrontCamera,
            final boolean saveAsMyFace,
            final VisionCallback callback) {

        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            postResult(callback, "Please open the app and grant camera permission first, Rakesh.");
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            postResult(callback, "Give me one second, I am still looking.");
            return;
        }

        CameraManager manager = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            busy.set(false);
            postResult(callback, "I cannot access the camera right now.");
            return;
        }

        String cameraId = findCameraId(manager, useFrontCamera);
        if (cameraId == null) {
            busy.set(false);
            postResult(callback, "No camera was found on this device.");
            return;
        }

        int sensorOrientation = 0;
        Size captureSize = new Size(1280, 720);
        Size previewSize = new Size(640, 480);
        try {
            CameraCharacteristics chars = manager.getCameraCharacteristics(cameraId);
            Integer ori = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            if (ori != null) sensorOrientation = ori;
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
                if (jpegSizes != null && jpegSizes.length > 0) {
                    captureSize = chooseBestSize(jpegSizes, 640, 1600);
                }
                Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                if (yuvSizes != null && yuvSizes.length > 0) {
                    previewSize = chooseBestSize(yuvSizes, 320, 960);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Camera characteristics error: " + e.getMessage());
        }

        final int rotationDegrees = sensorOrientation;
        final HandlerThread bgThread = new HandlerThread("VamshiVisionCam");
        bgThread.start();
        final Handler bgHandler = new Handler(bgThread.getLooper());

        final AtomicBoolean finished = new AtomicBoolean(false);
        final CameraDevice[] camRef = new CameraDevice[1];
        final CameraCaptureSession[] sessionRef = new CameraCaptureSession[1];
        final ImageReader[] jpegReaderRef = new ImageReader[1];
        final ImageReader[] previewReaderRef = new ImageReader[1];

        final Runnable cleanupCamera = () -> {
            try { if (sessionRef[0] != null) sessionRef[0].close(); } catch (Exception ignored) {}
            try { if (camRef[0] != null) camRef[0].close(); } catch (Exception ignored) {}
            try { if (jpegReaderRef[0] != null) jpegReaderRef[0].close(); } catch (Exception ignored) {}
            try { if (previewReaderRef[0] != null) previewReaderRef[0].close(); } catch (Exception ignored) {}
            sessionRef[0] = null;
            camRef[0] = null;
            jpegReaderRef[0] = null;
            previewReaderRef[0] = null;
            try { bgThread.quitSafely(); } catch (Exception ignored) {}
        };

        final Runnable timeoutTask = () -> {
            if (finished.compareAndSet(false, true)) {
                cleanupCamera.run();
                busy.set(false);
                postResult(callback, "The camera took too long to open. Try again with the app open if needed.");
            }
        };
        bgHandler.postDelayed(timeoutTask, CAPTURE_TIMEOUT_MS);

        try {
            ImageReader previewReader = ImageReader.newInstance(
                    previewSize.getWidth(), previewSize.getHeight(), ImageFormat.YUV_420_888, 2);
            previewReaderRef[0] = previewReader;
            previewReader.setOnImageAvailableListener(r -> {
                try (Image ignored = r.acquireLatestImage()) {
                    // Drain warmup preview frames cleanly without requiring an EGL SurfaceTexture.
                } catch (Exception ignored) {}
            }, bgHandler);

            ImageReader jpegReader = ImageReader.newInstance(
                    captureSize.getWidth(), captureSize.getHeight(), ImageFormat.JPEG, 2);
            jpegReaderRef[0] = jpegReader;

            jpegReader.setOnImageAvailableListener(imgReader -> {
                if (!finished.compareAndSet(false, true)) return;
                bgHandler.removeCallbacks(timeoutTask);

                byte[] rawBytes = null;
                try (Image image = imgReader.acquireLatestImage()) {
                    if (image != null) {
                        ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                        rawBytes = new byte[buffer.remaining()];
                        buffer.get(rawBytes);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Image read error: " + e.getMessage());
                }

                cleanupCamera.run();

                if (rawBytes == null || rawBytes.length == 0) {
                    busy.set(false);
                    postResult(callback, "I could not capture a clear frame. Try again.");
                    return;
                }

                final byte[] captured = rawBytes;
                Thread uploadThread = new Thread(() -> {
                    try {
                        byte[] processed = rotateAndResize(captured, rotationDegrees, useFrontCamera);
                        if (saveAsMyFace) {
                            saveFaceBytes(processed);
                        }
                        byte[] refBytes = (useFrontCamera && !saveAsMyFace) ? loadFaceBytes() : null;
                        String reply = uploadToVision(userPrompt, processed, refBytes, saveAsMyFace);
                        postResult(callback, reply);
                    } catch (Exception e) {
                        Log.e(TAG, "Vision upload error: " + e.getMessage());
                        postResult(callback, "My vision check failed for a moment, Rakesh.");
                    } finally {
                        busy.set(false);
                    }
                }, "vamshi-vision-upload");
                uploadThread.setDaemon(true);
                uploadThread.start();
            }, bgHandler);

            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                @SuppressWarnings("deprecation")
                public void onOpened(@NonNull CameraDevice camera) {
                    if (finished.get()) {
                        camera.close();
                        return;
                    }
                    camRef[0] = camera;
                    try {
                        camera.createCaptureSession(
                                Arrays.asList(previewReader.getSurface(), jpegReader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override
                                    public void onConfigured(@NonNull CameraCaptureSession session) {
                                        if (finished.get()) return;
                                        sessionRef[0] = session;
                                        try {
                                            CaptureRequest.Builder previewReq =
                                                    camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                            previewReq.addTarget(previewReader.getSurface());
                                            previewReq.set(CaptureRequest.CONTROL_AF_MODE,
                                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                            previewReq.set(CaptureRequest.CONTROL_AE_MODE,
                                                    CaptureRequest.CONTROL_AE_MODE_ON);
                                            session.setRepeatingRequest(previewReq.build(), null, bgHandler);

                                            bgHandler.postDelayed(() -> {
                                                if (finished.get() || camRef[0] == null || sessionRef[0] == null) return;
                                                try {
                                                    CaptureRequest.Builder snapReq =
                                                            camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                                                    snapReq.addTarget(jpegReader.getSurface());
                                                    snapReq.set(CaptureRequest.CONTROL_AF_MODE,
                                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                                    snapReq.set(CaptureRequest.CONTROL_AE_MODE,
                                                            CaptureRequest.CONTROL_AE_MODE_ON);
                                                    snapReq.set(CaptureRequest.JPEG_QUALITY, (byte) 85);
                                                    session.capture(snapReq.build(), null, bgHandler);
                                                } catch (Exception e) {
                                                    Log.w(TAG, "Still snap error, trying fallback: " + e.getMessage());
                                                }
                                            }, EXPOSURE_WARMUP_MS);

                                            bgHandler.postDelayed(() -> {
                                                if (finished.get() || camRef[0] == null || sessionRef[0] == null) return;
                                                try {
                                                    CaptureRequest.Builder fallbackReq =
                                                            camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                                    fallbackReq.addTarget(jpegReader.getSurface());
                                                    fallbackReq.set(CaptureRequest.CONTROL_AF_MODE,
                                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                                    fallbackReq.set(CaptureRequest.CONTROL_AE_MODE,
                                                            CaptureRequest.CONTROL_AE_MODE_ON);
                                                    session.stopRepeating();
                                                    session.capture(fallbackReq.build(), null, bgHandler);
                                                } catch (Exception e) {
                                                    if (finished.compareAndSet(false, true)) {
                                                        bgHandler.removeCallbacks(timeoutTask);
                                                        cleanupCamera.run();
                                                        busy.set(false);
                                                        postResult(callback, "Could not snap the photo right now.");
                                                    }
                                                }
                                            }, FALLBACK_SNAP_DELAY_MS);
                                        } catch (Exception e) {
                                            if (finished.compareAndSet(false, true)) {
                                                bgHandler.removeCallbacks(timeoutTask);
                                                cleanupCamera.run();
                                                busy.set(false);
                                                postResult(callback, "Camera preview failed to start.");
                                            }
                                        }
                                    }

                                    @Override
                                    public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                                        if (finished.compareAndSet(false, true)) {
                                            bgHandler.removeCallbacks(timeoutTask);
                                            cleanupCamera.run();
                                            busy.set(false);
                                            postResult(callback, "Could not configure the camera.");
                                        }
                                    }
                                },
                                bgHandler);
                    } catch (Exception e) {
                        if (finished.compareAndSet(false, true)) {
                            bgHandler.removeCallbacks(timeoutTask);
                            cleanupCamera.run();
                            busy.set(false);
                            postResult(callback, "Camera session error.");
                        }
                    }
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    if (finished.compareAndSet(false, true)) {
                        bgHandler.removeCallbacks(timeoutTask);
                        cleanupCamera.run();
                        busy.set(false);
                        postResult(callback, "Camera was disconnected.");
                    }
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    if (finished.compareAndSet(false, true)) {
                        bgHandler.removeCallbacks(timeoutTask);
                        cleanupCamera.run();
                        busy.set(false);
                        postResult(callback, "Android blocked background camera right now. Try with the app open.");
                    }
                }
            }, bgHandler);
        } catch (SecurityException se) {
            if (finished.compareAndSet(false, true)) {
                bgHandler.removeCallbacks(timeoutTask);
                cleanupCamera.run();
                busy.set(false);
                postResult(callback, "Camera permission is required. Please open the app to allow it.");
            }
        } catch (Exception e) {
            if (finished.compareAndSet(false, true)) {
                bgHandler.removeCallbacks(timeoutTask);
                cleanupCamera.run();
                busy.set(false);
                postResult(callback, "Could not open camera right now.");
            }
        }
    }

    private String findCameraId(CameraManager manager, boolean front) {
        int desired = front
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        try {
            String[] ids = manager.getCameraIdList();
            String firstMatch = null;
            for (String id : ids) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != desired) continue;
                StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                boolean hasJpeg = map != null && map.getOutputSizes(ImageFormat.JPEG) != null;
                boolean hasYuv = map != null && map.getOutputSizes(ImageFormat.YUV_420_888) != null;
                if (hasJpeg && hasYuv) {
                    if (!front && "0".equals(id)) return id;
                    if (firstMatch == null) firstMatch = id;
                }
            }
            if (firstMatch != null) return firstMatch;
            for (String id : ids) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == desired) {
                    return id;
                }
            }
            return ids.length > 0 ? ids[0] : null;
        } catch (Exception e) {
            return null;
        }
    }

    private Size chooseBestSize(Size[] sizes, int minTarget, int maxTarget) {
        Size best = sizes[0];
        for (Size s : sizes) {
            int maxDim = Math.max(s.getWidth(), s.getHeight());
            int bestMax = Math.max(best.getWidth(), best.getHeight());
            if (maxDim >= minTarget && maxDim <= maxTarget) {
                if (bestMax < minTarget || bestMax > maxTarget || maxDim < bestMax) {
                    best = s;
                }
            }
        }
        return best;
    }

    private byte[] rotateAndResize(byte[] jpegBytes, int sensorOrientation, boolean mirrorFront) {
        Bitmap decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length);
        if (decoded == null) return jpegBytes;

        int w = decoded.getWidth();
        int h = decoded.getHeight();
        float scale = Math.min(1.0f, (float) MAX_IMAGE_DIM / Math.max(w, h));
        Matrix matrix = new Matrix();
        if (scale < 1.0f) {
            matrix.postScale(scale, scale);
        }
        if (sensorOrientation != 0) {
            matrix.postRotate(sensorOrientation);
        }
        if (mirrorFront) {
            matrix.postScale(-1.0f, 1.0f);
        }

        Bitmap transformed = Bitmap.createBitmap(decoded, 0, 0, w, h, matrix, true);
        if (transformed != decoded) {
            decoded.recycle();
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        transformed.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos);
        transformed.recycle();
        return baos.toByteArray();
    }

    private void saveFaceBytes(byte[] bytes) {
        File f = new File(appContext.getFilesDir(), FACE_FILE_NAME);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
            fos.flush();
        } catch (Exception e) {
            Log.e(TAG, "Failed saving face reference: " + e.getMessage());
        }
    }

    private byte[] loadFaceBytes() {
        File f = new File(appContext.getFilesDir(), FACE_FILE_NAME);
        if (!f.exists() || f.length() < 1000) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private String uploadToVision(String prompt, byte[] liveBytes, byte[] refBytes, boolean saveFace)
            throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(visionUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setDoOutput(true);
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);

            JSONObject body = new JSONObject();
            body.put("message", prompt);
            body.put("saveFace", saveFace);

            JSONObject liveObj = new JSONObject();
            liveObj.put("data", Base64.encodeToString(liveBytes, Base64.NO_WRAP));
            liveObj.put("mimeType", "image/jpeg");
            body.put("image", liveObj);

            if (refBytes != null && refBytes.length > 0) {
                JSONObject refObj = new JSONObject();
                refObj.put("data", Base64.encodeToString(refBytes, Base64.NO_WRAP));
                refObj.put("mimeType", "image/jpeg");
                body.put("referenceImage", refObj);
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }

            if (code >= 400) {
                Log.e(TAG, "Vision HTTP " + code + ": " + sb);
                try {
                    String errReply = new JSONObject(sb.toString()).optString("reply", "").trim();
                    if (!errReply.isEmpty()) return errReply;
                } catch (Exception ignored) {}
                return "My vision backend returned an error. Try again in a moment.";
            }

            JSONObject resp = new JSONObject(sb.toString());
            return resp.optString("reply", "I took a look, but could not describe it clearly.");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void postResult(VisionCallback callback, String reply) {
        if (callback == null) return;
        mainHandler.post(() -> callback.onResult(reply));
    }
}
