package com.vamshi.ai;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

public class JarvisSoundHelper {

    public static void playWakeChime() {
        playToneSequence(new double[]{587.33, 880.0}, new int[]{65, 95}, 0.14);
    }

    public static void playActionChime() {
        playToneSequence(new double[]{698.46, 1046.5}, new int[]{45, 70}, 0.11);
    }

    public static void playDoneChime() {
        playToneSequence(new double[]{523.25, 659.25, 783.99}, new int[]{50, 50, 90}, 0.12);
    }

    public static void playErrorChime() {
        playToneSequence(new double[]{330.0, 246.94}, new int[]{80, 120}, 0.13);
    }

    private static void playToneSequence(final double[] freqs, final int[] durationsMs, final double volume) {
        Thread t = new Thread(() -> {
            AudioTrack track = null;
            try {
                final int sampleRate = 22050;
                int totalSamples = 0;
                for (int d : durationsMs) {
                    totalSamples += (sampleRate * d) / 1000;
                }
                if (totalSamples <= 0) return;

                short[] pcm = new short[totalSamples];
                int offset = 0;
                for (int i = 0; i < freqs.length; i++) {
                    int count = (sampleRate * durationsMs[i]) / 1000;
                    double freq = freqs[i];
                    for (int n = 0; n < count && offset < totalSamples; n++) {
                        double env = 1.0;
                        int fade = Math.min(count / 4, 180);
                        if (n < fade) env = (double) n / fade;
                        else if (n > count - fade) env = (double) (count - n) / fade;
                        double sample = Math.sin(2.0 * Math.PI * freq * n / sampleRate) * env * volume;
                        pcm[offset++] = (short) (sample * Short.MAX_VALUE);
                    }
                }

                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setBufferSizeInBytes(pcm.length * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();

                track.write(pcm, 0, pcm.length);
                track.play();
                Thread.sleep(Math.max(180, (totalSamples * 1000L) / sampleRate + 40));
            } catch (Exception ignored) {
            } finally {
                if (track != null) {
                    try { track.stop(); } catch (Exception ignored) {}
                    try { track.release(); } catch (Exception ignored) {}
                }
            }
        }, "vamshi-earcon");
        t.setDaemon(true);
        t.start();
    }
}
