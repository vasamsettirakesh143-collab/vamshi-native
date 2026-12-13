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
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 18000;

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
            this.voice = voice.trim();
        }
    }

    public void prewarmCommonPhrases() {
        final String v = this.voice;
        String[] phrases = new String[]{"Yes, sir?", "On it, Rakesh."};
        Thread t = new Thread(() -> {
            for (String p : phrases) {
                File cache = getPermanentCacheFile(v, p);
                if (cache.exists() && cache.length() > 500) continue;
                downloadTtsToFile(p, v, cache, -1);
            }
        }, "vamshi-tts-prewarm");
        t.setDaemon(true);
        t.start();
    }

    public void speak(final String text, final Runnable onComplete, final Runnable onFallback) {
        final int token = requestSeq.incrementAndGet();
        stopPlayerOnly();

        if (text == null || text.trim().isEmpty()) {
            postOnMain(onComplete);
            return;
        }

        final String trimmed = text.trim();
        final String currentVoice = this.voice;

        File permCache = getPermanentCacheFile(currentVoice, trimmed);
        if (permCache.exists() && permCache.length() > 500) {
            mainHandler.post(() -> playFile(token, permCache, false, onComplete, onFallback));
            return;
        }

        Thread worker = new Thread(() -> {
            File outFile = new File(appContext.getCacheDir(), "vamshi_tts_" + token + ".mp3");
            boolean ok = downloadTtsToFile(trimmed, currentVoice, outFile, token);
            if (!ok) {
                deleteQuietly(outFile);
                if (isCurrent(token)) {
                    postOnMain(onFallback);
                }
                return;
            }
            if (!isCurrent(token)) {
                deleteQuietly(outFile);
                return;
            }
            mainHandler.post(() -> playFile(token, outFile, true, onComplete, onFallback));
        }, "vamshi-tts-" + token);
        worker.setDaemon(true);
        worker.start();
    }

    private boolean downloadTtsToFile(String text, String voiceName, File destFile, int token) {
        HttpURLConnection conn = null;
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
            payload.put("voice", voiceName);
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
                os.flush();
            }

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "TTS HTTP " + code);
                return false;
            }

            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(destFile)) {
                byte[] buf = new byte[8192];
                int read;
                while ((read = is.read(buf)) != -1) {
                    if (token >= 0 && !isCurrent(token)) {
                        return false;
                    }
                    fos.write(buf, 0, read);
                }
                fos.flush();
            }
            return destFile.length() >= 100;
        } catch (Exception e) {
            Log.w(TAG, "Neural TTS download failed: " + e.getMessage());
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private File getPermanentCacheFile(String v, String text) {
        String key = (v + "_" + text.toLowerCase()).replaceAll("[^a-z0-9_]", "");
        if (key.length() > 48) key = key.substring(0, 48);
        return new File(appContext.getCacheDir(), "perm_tts_" + key + ".mp3");
    }

    private void playFile(
            final int token,
            final File file,
            final boolean deleteWhenDone,
            final Runnable onComplete,
            final Runnable onFallback) {
        if (!isCurrent(token)) {
            if (deleteWhenDone) deleteQuietly(file);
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
                cleanupSpecific(player, deleteWhenDone ? file : null);
                if (isCurrent(token)) postOnMain(onComplete);
            });
            mp.setOnErrorListener((player, what, extra) -> {
                cleanupSpecific(player, deleteWhenDone ? file : null);
                if (isCurrent(token)) postOnMain(onFallback);
                return true;
            });

            synchronized (lock) {
                if (!isCurrent(token)) {
                    mp.release();
                    if (deleteWhenDone) deleteQuietly(file);
                    return;
                }
                activePlayer = mp;
                activeFile = deleteWhenDone ? file : null;
            }
            mp.prepare();
            mp.start();
        } catch (Exception e) {
            cleanupSpecific(mp, deleteWhenDone ? file : null);
            if (isCurrent(token)) postOnMain(onFallback);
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
            if (activePlayer == player) activePlayer = null;
            if (activeFile == file) activeFile = null;
        }
        releasePlayer(player);
        deleteQuietly(file);
    }

    private void releasePlayer(MediaPlayer mp) {
        if (mp == null) return;
        try {
            if (mp.isPlaying()) mp.stop();
        } catch (Exception ignored) {}
        try {
            mp.release();
        } catch (Exception ignored) {}
    }

    private void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            } catch (Exception ignored) {}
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
