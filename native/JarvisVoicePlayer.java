package com.vamshi.ai;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

public class JarvisVoicePlayer {

    private static final String TAG = "JarvisVoicePlayer";
    private static final int CONNECT_TIMEOUT_MS = 7000;
    private static final int READ_TIMEOUT_MS = 12000;

    private final Context appContext;
    private final String ttsUrl;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger requestSeq = new AtomicInteger(0);
    private final Object lock = new Object();

    private MediaPlayer activePlayer;
    private File activeFile;
    private volatile String voice = "jarvis";

    public JarvisVoicePlayer(Context context, String ttsUrl) {
        this.appContext = context.getApplicationContext();
        this.ttsUrl = ttsUrl;
    }

    public void setVoice(String voice) {
        if (voice != null && !voice.trim().isEmpty()) {
            this.voice = voice.trim().toLowerCase();
        }
    }

    public void speak(final String text, final Runnable onComplete, final Runnable onFallback) {
        final int token = requestSeq.incrementAndGet();
        stopPlayerOnly();

        if (text == null || text.trim().isEmpty()) {
            postOnMain(onComplete);
            return;
        }

        Thread worker = new Thread(() -> {
            HttpURLConnection conn = null;
            File outFile = null;
            try {
                URL url = new URL(ttsUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

                JSONObject payload = new JSONObject();
                payload.put("text", text);
                payload.put("voice", voice);

                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                    os.flush();
                }

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    Log.w(TAG, "TTS HTTP " + code + " -> fallback");
                    if (isCurrent(token)) {
                        postOnMain(onFallback);
                    }
                    return;
                }

                String contentType = conn.getContentType();
                String ext = (contentType != null && contentType.toLowerCase().contains("wav"))
                        ? ".wav"
                        : ".mp3";

                outFile = new File(appContext.getCacheDir(), "vamshi_tts_" + token + ext);
                try (InputStream is = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[8192];
                    int read;
                    while ((read = is.read(buf)) != -1) {
                        if (!isCurrent(token)) {
                            deleteQuietly(outFile);
                            return;
                        }
                        fos.write(buf, 0, read);
                    }
                    fos.flush();
                }

                if (!isCurrent(token)) {
                    deleteQuietly(outFile);
                    return;
                }

                if (outFile.length() < 100) {
                    Log.w(TAG, "TTS audio too small -> fallback");
                    deleteQuietly(outFile);
                    postOnMain(onFallback);
                    return;
                }

                final File readyFile = outFile;
                mainHandler.post(() -> playFile(token, readyFile, onComplete, onFallback));
            } catch (Exception e) {
                Log.w(TAG, "Neural TTS failed, falling back: " + e.getMessage());
                deleteQuietly(outFile);
                if (isCurrent(token)) {
                    postOnMain(onFallback);
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }, "vamshi-tts-" + token);
        worker.setDaemon(true);
        worker.start();
    }

    private void playFile(final int token, final File file, final Runnable onComplete, final Runnable onFallback) {
        if (!isCurrent(token)) {
            deleteQuietly(file);
            return;
        }

        stopPlayerOnly();
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mp.setDataSource(file.getAbsolutePath());

            mp.setOnCompletionListener(player -> {
                cleanupSpecific(player, file);
                if (isCurrent(token)) {
                    postOnMain(onComplete);
                }
            });

            mp.setOnErrorListener((player, what, extra) -> {
                Log.w(TAG, "MediaPlayer error " + what + "/" + extra + " -> fallback");
                cleanupSpecific(player, file);
                if (isCurrent(token)) {
                    postOnMain(onFallback);
                }
                return true;
            });

            synchronized (lock) {
                if (!isCurrent(token)) {
                    mp.release();
                    deleteQuietly(file);
                    return;
                }
                activePlayer = mp;
                activeFile = file;
            }

            mp.prepare();
            mp.start();
        } catch (Exception e) {
            Log.w(TAG, "Playback error -> fallback: " + e.getMessage());
            cleanupSpecific(mp, file);
            if (isCurrent(token)) {
                postOnMain(onFallback);
            }
        }
    }

    public void stop() {
        requestSeq.incrementAndGet();
        stopPlayerOnly();
    }

    public void release() {
        stop();
    }

    private boolean isCurrent(int token) {
        return requestSeq.get() == token;
    }

    private void stopPlayerOnly() {
        MediaPlayer mp;
        File file;
        synchronized (lock) {
            mp = activePlayer;
            file = activeFile;
            activePlayer = null;
            activeFile = null;
        }
        releasePlayer(mp);
        deleteQuietly(file);
    }

    private void cleanupSpecific(MediaPlayer player, File file) {
        synchronized (lock) {
            if (activePlayer == player) {
                activePlayer = null;
            }
            if (activeFile == file) {
                activeFile = null;
            }
        }
        releasePlayer(player);
        deleteQuietly(file);
    }

    private void releasePlayer(MediaPlayer mp) {
        if (mp == null) return;
        try {
            if (mp.isPlaying()) {
                mp.stop();
            }
        } catch (Exception ignored) {
        }
        try {
            mp.release();
        } catch (Exception ignored) {
        }
    }

    private void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            } catch (Exception ignored) {
            }
        }
    }

    private void postOnMain(Runnable action) {
        if (action == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }
}
