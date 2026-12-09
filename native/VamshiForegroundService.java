package com.vamshi.ai;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VamshiForegroundService extends Service implements RecognitionListener {

    private static final String CHANNEL_ID = "vamshi_service_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final int HTTP_TIMEOUT_MS = 45000;
    private static final long SPEECH_TIMEOUT_MS = 25000;
    private static final long LISTEN_WATCHDOG_MS = 20000;
    private static final long CONVERSATION_TIMEOUT_MS = 12000;

    private static final String ASSIST_URL =
            "https://vamshi-backend-y6ja.onrender.com/assist";
    private static final String CHAT_URL =
            "https://vamshi-backend-y6ja.onrender.com/chat";
    private static final String TTS_URL =
            "https://vamshi-backend-y6ja.onrender.com/tts";
    private static final String VISION_URL =
            "https://vamshi-backend-y6ja.onrender.com/vision";

    private SpeechRecognizer speechRecognizer;
    private TextToSpeech textToSpeech;
    private JarvisVoicePlayer jarvisVoicePlayer;
    private JarvisVisionHelper jarvisVisionHelper;
    private AudioManager audioManager;
    private NotificationManager notificationManager;
    private Handler handler;
    private PowerManager.WakeLock wakeLock;

    private boolean listeningEnabled = false;
    private boolean micPausedByUi = false;
    private boolean ttsReady = false;
    private boolean isSpeaking = false;
    private boolean restartAfterSpeech = false;
    private String activeUtteranceId = "";
    private String pendingSpeech = null;
    private String lastNotificationText = "";

    private boolean awaitingFollowUp = false;
    private boolean awaitingCallName = false;
    private boolean awaitingWhatsAppName = false;
    private boolean inConversationMode = false;
    private boolean keepConversationAfterSpeech = false;

    private final Runnable startListeningRunnable = this::startListening;

    private final Runnable recreateAndListenRunnable = () -> {
        if (!listeningEnabled || micPausedByUi || isSpeaking) return;
        initSpeechRecognizer();
    };

    private final Runnable conversationTimeoutRunnable = () -> {
        if (inConversationMode && !isSpeaking) {
            endConversationMode();
            if (listeningEnabled && !micPausedByUi && !isMediaOrCallActive()) {
                updateNotification("Listening for \"Vamshi\"...");
            }
        }
    };

    private final Runnable speechTimeoutRunnable = () -> {
        if (isSpeaking) {
            if (jarvisVoicePlayer != null) {
                jarvisVoicePlayer.stop();
            }
            isSpeaking = false;
            keepConversationAfterSpeech = false;
            boolean shouldResume = restartAfterSpeech;
            restartAfterSpeech = false;
            if (shouldResume && listeningEnabled && !micPausedByUi) {
                scheduleRecreateAndListen(500);
            }
        }
    };

    private final Runnable listenWatchdogRunnable = () -> {
        if (listeningEnabled && !micPausedByUi && !isSpeaking && !isMediaOrCallActive()) {
            initSpeechRecognizer();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createNotificationChannel();
        handler = new Handler(Looper.getMainLooper());
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        PowerManager powerManager =
                (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (powerManager != null) {
            wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "VamshiAI:ForegroundWakeLock");
            wakeLock.acquire();
        }

        jarvisVoicePlayer = new JarvisVoicePlayer(this, TTS_URL);
        jarvisVoicePlayer.setVoice("jarvis");
        jarvisVisionHelper = new JarvisVisionHelper(this, VISION_URL);
        initTextToSpeech();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean hasMic = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        String controlExtra = intent != null ? intent.getStringExtra("control") : null;
        if ("stop_screen_share".equals(controlExtra)) {
            JarvisScreenProjectionHelper.stop();
        }

        boolean hasIncomingProj = intent != null && intent.hasExtra("media_proj_data");
        boolean keepProjType = hasIncomingProj || JarvisScreenProjectionHelper.isActive();

        String initialStatus = keepProjType
                ? "Screen Eye active • Listening..."
                : (hasMic
                        ? "Listening for \"Vamshi\"..."
                        : "Open app to grant microphone permission");
        Notification notification = buildNotification(initialStatus);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            int primaryType;
            if (keepProjType) {
                primaryType = hasMic
                        ? (ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            } else {
                primaryType = hasMic
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            }
            try {
                startForeground(NOTIFICATION_ID, notification, primaryType);
            } catch (Exception e) {
                try {
                    int fallbackType = keepProjType
                            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                            : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                    startForeground(NOTIFICATION_ID, notification, fallbackType);
                } catch (Exception e2) {
                    try {
                        startForeground(NOTIFICATION_ID, notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    } catch (Exception ignored) {
                        stopSelf();
                        return START_NOT_STICKY;
                    }
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        if (textToSpeech == null) {
            initTextToSpeech();
        }

        if (hasIncomingProj) {
            if (hasMic && !listeningEnabled) {
                listeningEnabled = true;
            }
            int projCode = intent.getIntExtra("media_proj_code", android.app.Activity.RESULT_CANCELED);
            Intent projData;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                projData = intent.getParcelableExtra("media_proj_data", Intent.class);
            } else {
                projData = intent.getParcelableExtra("media_proj_data");
            }
            boolean started = JarvisScreenProjectionHelper.start(this, projCode, projData);
            if (started) {
                updateNotification("Screen Eye active • Listening...");
                speak("Screen eye is active, sir. Ask me what is on your screen anytime.", listeningEnabled, false);
            } else {
                updateNotification("Screen Eye failed");
                speak("Could not start screen eye. Please tap Screen Eye and choose Entire screen.", listeningEnabled, false);
            }
            return START_STICKY;
        }

        // Handle pause/resume/screen-share control requests from MainActivity.
        if (controlExtra != null) {
            if ("pause_mic".equals(controlExtra)) {
                micPausedByUi = true;
                endConversationMode();
                if (jarvisVoicePlayer != null) jarvisVoicePlayer.stop();
                clearListeningCallbacks();
                destroyRecognizerSafely();
                updateNotification("Paused (using app mic)");
                return START_STICKY;
            } else if ("resume_mic".equals(controlExtra)) {
                micPausedByUi = false;
                if (hasMic) {
                    listeningEnabled = true;
                    if (!isSpeaking) {
                        scheduleRecreateAndListen(500);
                    }
                }
                return START_STICKY;
            } else if ("stop_screen_share".equals(controlExtra)) {
                updateNotification(hasMic ? "Listening for \"Vamshi\"..." : "Ready");
                return START_STICKY;
            }
        }

        // Ensure background listening is enabled whenever mic permission is granted.
        if (hasMic && !listeningEnabled) {
            listeningEnabled = true;
            initSpeechRecognizer();
        }

        // Handle AI actions forwarded from MainActivity chat.
        if (intent != null && intent.hasExtra("ai_type")) {
            String type = intent.getStringExtra("ai_type");
            if (type != null && !type.isEmpty()) {
                String contact = safeExtra(intent, "ai_contact");
                String msg = safeExtra(intent, "ai_message");
                String appName = safeExtra(intent, "ai_app");
                String destination = safeExtra(intent, "ai_destination");
                executeAction(type, contact, msg, appName, destination);
            }
            return START_STICKY;
        }

        if (hasMic && listeningEnabled && !micPausedByUi && !isSpeaking && speechRecognizer == null) {
            initSpeechRecognizer();
        }

        return START_STICKY;
    }

    private String safeExtra(Intent intent, String key) {
        String val = intent.getStringExtra(key);
        return val != null ? val : "";
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Vamshi AI",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Keeps Vamshi listening in the background");
            notificationManager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String statusText) {
        lastNotificationText = statusText;
        Intent openAppIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, openAppIntent, PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Vamshi AI")
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pendingIntent)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String statusText) {
        if (notificationManager == null || statusText == null) return;
        if (statusText.equals(lastNotificationText)) return;
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(statusText));
        } catch (Exception ignored) {}
    }

    private void initTextToSpeech() {
        ttsReady = false;
        textToSpeech = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS || textToSpeech == null) {
                return;
            }

            textToSpeech.setLanguage(Locale.US);
            boolean maleVoiceSet = false;

            try {
                Set<Voice> voices = textToSpeech.getVoices();
                if (voices != null) {
                    String[] malePatterns = {
                            "en-in-x-ene",
                            "en-us-x-iom",
                            "en-us-x-iog",
                            "en-us-x-its",
                            "en-us-x-iob",
                            "en-us-x-irr",
                            "male"
                    };

                    for (String pattern : malePatterns) {
                        for (Voice voice : voices) {
                            String name = voice.getName().toLowerCase(Locale.US);
                            if (name.contains(pattern) && name.startsWith("en")) {
                                textToSpeech.setVoice(voice);
                                maleVoiceSet = true;
                                break;
                            }
                        }
                        if (maleVoiceSet) break;
                    }

                    if (!maleVoiceSet) {
                        for (Voice voice : voices) {
                            String name = voice.getName().toLowerCase(Locale.US);
                            boolean isFemaleName = name.contains("female")
                                    || name.contains("woman")
                                    || name.contains("kal")
                                    || name.contains("heather")
                                    || name.contains("susan");

                            if (name.startsWith("en") && !isFemaleName) {
                                textToSpeech.setVoice(voice);
                                maleVoiceSet = true;
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            textToSpeech.setPitch(maleVoiceSet ? 1.0f : 0.85f);
            textToSpeech.setSpeechRate(1.0f);

            textToSpeech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) {
                    handler.post(() -> {
                        if (activeUtteranceId.equals(utteranceId)) {
                            isSpeaking = true;
                        }
                    });
                }

                @Override
                public void onDone(String utteranceId) {
                    handler.post(() -> onSpeechFinished(utteranceId));
                }

                @Override
                @SuppressWarnings("deprecation")
                public void onError(String utteranceId) {
                    handler.post(() -> onSpeechFinished(utteranceId));
                }

                @Override
                public void onError(String utteranceId, int errorCode) {
                    handler.post(() -> onSpeechFinished(utteranceId));
                }
            });

            ttsReady = true;

            if (pendingSpeech != null) {
                String toSpeak = pendingSpeech;
                pendingSpeech = null;
                speak(toSpeak, listeningEnabled);
            }
        });
    }

    private void endConversationMode() {
        inConversationMode = false;
        keepConversationAfterSpeech = false;
        if (handler != null) {
            handler.removeCallbacks(conversationTimeoutRunnable);
        }
    }

    private boolean isConversationExitPhrase(String text) {
        if (text == null) return false;
        String t = text.toLowerCase(Locale.US).replaceAll("[^a-z\\s']", "").trim();
        return t.equals("stop")
                || t.equals("thanks")
                || t.equals("thank you")
                || t.equals("thanks vamshi")
                || t.equals("thank you vamshi")
                || t.equals("bye")
                || t.equals("goodbye")
                || t.equals("never mind")
                || t.equals("nevermind")
                || t.equals("that's all")
                || t.equals("thats all")
                || t.equals("cancel")
                || t.equals("exit")
                || t.equals("no thanks")
                || t.equals("nothing");
    }

    private void onSpeechFinished(String utteranceId) {
        if (!activeUtteranceId.equals(utteranceId)) {
            return;
        }
        handler.removeCallbacks(speechTimeoutRunnable);
        isSpeaking = false;
        inConversationMode = keepConversationAfterSpeech;
        keepConversationAfterSpeech = false;
        if (restartAfterSpeech) {
            restartAfterSpeech = false;
            scheduleRecreateAndListen(350);
        }
    }

    private void clearListeningCallbacks() {
        handler.removeCallbacks(startListeningRunnable);
        handler.removeCallbacks(recreateAndListenRunnable);
        handler.removeCallbacks(listenWatchdogRunnable);
    }

    private void destroyRecognizerSafely() {
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
            } catch (Exception ignored) {}
            try {
                speechRecognizer.destroy();
            } catch (Exception ignored) {}
            speechRecognizer = null;
        }
    }

    private void initSpeechRecognizer() {
        clearListeningCallbacks();
        destroyRecognizerSafely();

        if (!listeningEnabled || micPausedByUi || isSpeaking) {
            return;
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateNotification("Speech recognition unavailable");
            return;
        }

        if (isMediaOrCallActive()) {
            updateNotification("Paused while media plays");
            scheduleRecreateAndListen(2000);
            return;
        }

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(this);
            startListening();
        } catch (Exception ignored) {
            scheduleRecreateAndListen(1500);
        }
    }

    private boolean isMediaOrCallActive() {
        if (audioManager == null) return false;

        // Keep Instagram/YouTube/music videos from pausing while playing.
        if (audioManager.isMusicActive()) {
            return true;
        }

        // Only pause for an active cellular phone call.
        return audioManager.getMode() == AudioManager.MODE_IN_CALL;
    }

    private void startListening() {
        if (!listeningEnabled || micPausedByUi || isSpeaking) {
            return;
        }

        if (isMediaOrCallActive()) {
            updateNotification("Paused while media plays");
            scheduleListening(2000);
            return;
        }

        if (speechRecognizer == null) {
            initSpeechRecognizer();
            return;
        }

        try {
            Intent recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            recognizerIntent.putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
            recognizerIntent.putExtra(
                    RecognizerIntent.EXTRA_CALLING_PACKAGE,
                    getPackageName());
            recognizerIntent.putExtra(
                    "android.speech.extra.SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS",
                    2500);
            recognizerIntent.putExtra(
                    "android.speech.extra.SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS",
                    2000);
            recognizerIntent.putExtra(
                    "android.speech.extra.SPEECH_INPUT_MINIMUM_LENGTH_MILLIS",
                    3000);

            if (inConversationMode) {
                updateNotification("In conversation... (say \"stop\" to end)");
                handler.removeCallbacks(conversationTimeoutRunnable);
                handler.postDelayed(conversationTimeoutRunnable, CONVERSATION_TIMEOUT_MS);
            } else {
                updateNotification("Listening for \"Vamshi\"...");
            }
            handler.removeCallbacks(listenWatchdogRunnable);
            handler.postDelayed(listenWatchdogRunnable, LISTEN_WATCHDOG_MS);

            speechRecognizer.startListening(recognizerIntent);
        } catch (Exception ignored) {
            scheduleRecreateAndListen(1500);
        }
    }

    private void scheduleListening(long delayMillis) {
        if (!listeningEnabled || micPausedByUi || isSpeaking) return;
        handler.removeCallbacks(startListeningRunnable);
        handler.postDelayed(startListeningRunnable, delayMillis);
    }

    private void scheduleRecreateAndListen(long delayMillis) {
        if (!listeningEnabled || micPausedByUi || isSpeaking) return;
        clearListeningCallbacks();
        handler.postDelayed(recreateAndListenRunnable, delayMillis);
    }

    private void restartListeningSoon() {
        scheduleListening(500);
    }
    @Override
    public void onResults(Bundle results) {
        handler.removeCallbacks(listenWatchdogRunnable);

        ArrayList<String> matches = results != null
                ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                : null;

        if (matches == null || matches.isEmpty()) {
            restartListeningSoon();
            return;
        }

        String primary = matches.get(0).toLowerCase(Locale.US).trim();

        if (awaitingWhatsAppName) {
            awaitingWhatsAppName = false;
            handleWhatsAppCommand("send whatsapp to " + primary);
            return;
        }

        if (awaitingCallName) {
            awaitingCallName = false;
            handleCallCommand(primary);
            return;
        }

        if (awaitingFollowUp) {
            awaitingFollowUp = false;
            handleCommand(primary);
            return;
        }

        // Check all STT alternatives for "vamshi" (including common transcriptions "vamsi"/"wamsi").
        String wakeHeard = null;
        for (String candidate : matches) {
            if (candidate == null) continue;
            String lower = candidate.toLowerCase(Locale.US).trim();
            if (lower.contains("vamshi") || lower.contains("vamsi") || lower.contains("wamsi")) {
                wakeHeard = lower;
                break;
            }
        }

        if (wakeHeard != null) {
            handler.removeCallbacks(conversationTimeoutRunnable);
            String command = wakeHeard
                    .replace("hey vamshi", "")
                    .replace("hey vamsi", "")
                    .replace("hey wamsi", "")
                    .replace("vamshi", "")
                    .replace("vamsi", "")
                    .replace("wamsi", "")
                    .trim();
            handleCommand(command);
            return;
        }

        if (inConversationMode) {
            handler.removeCallbacks(conversationTimeoutRunnable);
            if (isConversationExitPhrase(primary)) {
                endConversationMode();
                speak("Anytime, sir.", listeningEnabled, false);
                return;
            }
            handleCommand(primary);
            return;
        }

        restartListeningSoon();
    }

    private void searchYouTube(String query) {
        if (!VamshiAccessibilityService.isRunning()) {
            speak("Please enable the Vamshi accessibility service first.");
            return;
        }

        boolean started = VamshiAccessibilityService.searchYouTube(query);
        if (started) {
            speak("Searching YouTube for " + query);
        } else {
            speak("Sorry, I could not start the YouTube search.");
        }
    }

    private void handleCommand(String command) {
        if (command.isEmpty()) {
            awaitingFollowUp = true;
            speak("Yes, sir?", listeningEnabled, true);
            return;
        }

        if (command.contains("whatsapp")) {
            handleWhatsAppCommand(command);
            return;
        }

        if (command.startsWith("open maps") && command.contains("navigate to")) {
            String destination = command.substring(
                    command.indexOf("navigate to") + "navigate to".length()).trim();
            if (destination.isEmpty()) {
                speak("Where would you like to navigate?");
                return;
            }
            navigateWithMaps(destination);
            return;
        }

        if (command.startsWith("open youtube") && command.contains("search for")) {
            String query = command.substring(
                    command.indexOf("search for") + "search for".length()).trim();
            if (query.isEmpty()) {
                speak("What would you like to search for on YouTube?");
                return;
            }
            searchYouTube(query);
            return;
        }

        if (command.startsWith("call ")) {
            handleCallCommand(command.substring(5).trim());
            return;
        }

        if (command.equals("call")) {
            handleCallCommand("");
            return;
        }

        if (command.startsWith("open ")) {
            openAnyApp(command.substring(5).trim());
            return;
        }

        if (command.equals("time") || command.contains("what time")
                || command.contains("the time")) {
            String time = DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date());
            speak("It is " + time + ", sir.", listeningEnabled, true);
            return;
        }

        if (command.equals("date") || command.equals("today")
                || command.contains("today's date") || command.contains("todays date")
                || command.contains("what date") || command.contains("what day is today")
                || command.contains("what is the date")) {
            String date = DateFormat.getDateInstance(DateFormat.FULL).format(new Date());
            speak("Today is " + date + ".", listeningEnabled, true);
            return;
        }

        if (command.equals("hi") || command.equals("hello") || command.equals("hey")
                || command.startsWith("hi ") || command.startsWith("hello ")
                || command.startsWith("hey ")) {
            speak("Hello, sir. All systems ready.", listeningEnabled, true);
            return;
        }

        if (command.equals("debug screen") || command.equals("debug youtube")) {
            speak(VamshiAccessibilityService.debugCurrentScreen());
            return;
        }

        if (command.contains("stop screen share")
                || command.contains("turn off screen eye")
                || command.contains("stop screen eye")
                || command.contains("disable screen eye")) {
            JarvisScreenProjectionHelper.stop();
            speak("Screen eye turned off, sir.", listeningEnabled, true);
            return;
        }

        if (tryHandleInstantDeviceCommand(command)) {
            return;
        }

        if (isScreenQuery(command)) {
            handleScreenQuery(command);
            return;
        }

        if (tryHandleVisionCommand(command)) {
            return;
        }

        askAINative(command);
    }

    private void handleWhatsAppCommand(String command) {
        String text = command == null ? "" : command.trim();

        boolean hasTarget = text.matches(".*\\b(?:to|with)\\s+.+")
                || text.matches("^whatsapp\\s+.+");

        if (!hasTarget) {
            if (text.startsWith("open whatsapp") || text.equals("whatsapp")) {
                openAnyApp("whatsapp");
                return;
            }
            awaitingWhatsAppName = true;
            speak("Who should I send the WhatsApp message to?");
            return;
        }

        String contactName = null;
        String message = null;
        boolean openChatOnly = false;

        Matcher m = Pattern.compile(
                "send\\s+whatsapp(?:\\s+message)?\\s+to\\s+(.+?)\\s+(?:saying|telling|that)\\s+(.+)")
                .matcher(text);
        if (m.find()) {
            contactName = m.group(1).trim();
            message = m.group(2).trim();
        }

        if (contactName == null) {
            m = Pattern.compile("send\\s+whatsapp(?:\\s+message)?\\s+to\\s+(.+)").matcher(text);
            if (m.find()) {
                String rest = m.group(1).trim();
                String[] parts = rest.split("\\s+(?:saying|that)\\s+", 2);
                if (parts.length == 2) {
                    contactName = parts[0].trim();
                    message = parts[1].trim();
                } else {
                    String[] words = rest.split("\\s+", 2);
                    contactName = words[0].trim();
                    if (words.length > 1) {
                        message = words[1].trim();
                    }
                }
            }
        }

        if (contactName == null) {
            m = Pattern.compile("tell\\s+(.+?)\\s+on\\s+whatsapp\\s+(?:that\\s+)?(.+)").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = m.group(2).trim();
            }
        }

        if (contactName == null) {
            m = Pattern.compile("^whatsapp\\s+(.+?)\\s+(?:saying|that)\\s+(.+)").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = m.group(2).trim();
            }
        }

        if (contactName == null) {
            m = Pattern.compile("(?:open|start)\\s+whatsapp\\s+chat\\s+with\\s+(.+)").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = "";
                openChatOnly = true;
            }
        }

        if (contactName == null) {
            m = Pattern.compile("^whatsapp\\s+(.+)$").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = "";
                openChatOnly = true;
            }
        }

        if (contactName == null || contactName.isEmpty()) {
            awaitingWhatsAppName = true;
            speak("Who should I send the WhatsApp message to?");
            return;
        }

        contactName = contactName.replaceAll("\\s+(?:app|please|now)$", "").trim();

        if (openChatOnly || message == null || message.isEmpty()) {
            openWhatsAppChat(contactName);
            return;
        }

        sendWhatsAppToContact(contactName, message);
    }

    private void sendWhatsAppToContact(String spokenName, String message) {
        boolean hasContactsPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_CONTACTS)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasContactsPermission) {
            speak("I don't have contacts permission yet. Please open the app and grant the contacts permission.");
            return;
        }

        try {
            ContactLookupUtil.Contact contact =
                    ContactLookupUtil.findBestMatch(this, spokenName);
            if (contact == null) {
                speak("I could not find a contact named " + spokenName);
                return;
            }

            String digits = contact.number.replaceAll("[^0-9]", "");
            if (digits.isEmpty()) {
                speak(contact.name + " has no usable phone number.");
                return;
            }

            if (digits.length() == 10) {
                digits = "91" + digits;
            }

            String encodedText = Uri.encode(message);

            try {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setData(Uri.parse("https://wa.me/" + digits + "?text=" + encodedText));
                intent.setPackage("com.whatsapp");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                speakWhatsAppConfirmation(contact.name);
                return;
            } catch (Exception ignored) {}

            try {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setData(Uri.parse("https://wa.me/" + digits + "?text=" + encodedText));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                speakWhatsAppConfirmation(contact.name);
                return;
            } catch (Exception ignored) {}

            try {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setData(Uri.parse("whatsapp://send?phone=" + digits + "&text=" + encodedText));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                speakWhatsAppConfirmation(contact.name);
            } catch (Exception e) {
                speak("Sorry, I could not open WhatsApp.");
            }
        } catch (Exception e) {
            speak("WhatsApp error: " + e.getClass().getSimpleName());
        }
    }

    private void openWhatsAppChat(String spokenName) {
        sendWhatsAppToContact(spokenName, "");
    }

    private void speakWhatsAppConfirmation(String contactName) {
        speak("WhatsApp chat with " + contactName + " is open. Tap send when ready.");
    }

    private void navigateWithMaps(String destination) {
        try {
            Uri mapsUri = Uri.parse("google.navigation:q=" + Uri.encode(destination));
            Intent mapsIntent = new Intent(Intent.ACTION_VIEW, mapsUri);
            mapsIntent.setPackage("com.google.android.apps.maps");
            mapsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (mapsIntent.resolveActivity(getPackageManager()) != null) {
                startActivity(mapsIntent);
                speak("Opening Maps and navigating to " + destination);
            } else {
                Intent fallbackIntent = new Intent(Intent.ACTION_VIEW, mapsUri);
                fallbackIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(fallbackIntent);
                speak("Opening navigation for " + destination);
            }
        } catch (Exception e) {
            speak("Navigation error: " + e.getClass().getSimpleName());
        }
    }

    private void handleCallCommand(String spokenName) {
        if (spokenName == null || spokenName.isEmpty()) {
            awaitingCallName = true;
            speak("Who do you want to call?");
            return;
        }

        boolean hasContactsPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_CONTACTS)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasCallPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CALL_PHONE)
                == PackageManager.PERMISSION_GRANTED;

        if (!hasContactsPermission || !hasCallPermission) {
            speak("I don't have permission to make calls yet. Please open the app and grant the contacts and phone permissions.");
            return;
        }

        try {
            ContactLookupUtil.Contact contact =
                    ContactLookupUtil.findBestMatch(this, spokenName);
            if (contact == null) {
                speak("I could not find a contact named " + spokenName);
                return;
            }

            boolean called = CallUtil.placeCall(this, contact.number);
            if (called) {
                speak("Calling " + contact.name);
            } else {
                speak("Sorry, I could not place the call.");
            }
        } catch (Exception e) {
            speak("Call error: " + e.getClass().getSimpleName());
        }
    }

    private void openAnyApp(String spokenAppName) {
        if (spokenAppName == null || spokenAppName.isEmpty()) {
            speak("Which app do you want to open?");
            return;
        }

        try {
            AppLauncherUtil.AppEntry match =
                    AppLauncherUtil.findBestMatch(this, spokenAppName);
            if (match == null) {
                speak("I could not find an app called " + spokenAppName);
                return;
            }

            boolean opened = VamshiAccessibilityService.isRunning()
                    ? VamshiAccessibilityService.launchApp(match.packageName)
                    : AppLauncherUtil.launch(this, match.packageName);

            if (opened) {
                speak("Opening " + match.label);
            } else {
                speak("Sorry, I could not open " + match.label);
            }
        } catch (Exception e) {
            speak("Open app error: " + e.getClass().getSimpleName());
        }
    }

    private boolean tryHandleInstantDeviceCommand(String command) {
        if (command.contains("flashlight") || command.contains("torch")) {
            if (command.contains("off") || command.contains("stop") || command.contains("close")) {
                speak(DeviceControlHelper.setFlashlight(this, false), listeningEnabled, true);
                return true;
            }
            if (command.contains("on") || command.contains("start") || command.contains("open")) {
                speak(DeviceControlHelper.setFlashlight(this, true), listeningEnabled, true);
                return true;
            }
        }

        if (command.equals("mute") || command.contains("mute volume") || command.contains("silent volume")) {
            speak(DeviceControlHelper.adjustVolume(this, "mute"), listeningEnabled, true);
            return true;
        }
        if (command.equals("unmute") || command.contains("unmute volume")) {
            speak(DeviceControlHelper.adjustVolume(this, "unmute"), listeningEnabled, true);
            return true;
        }
        if (command.contains("volume up") || command.contains("increase volume")
                || command.contains("raise volume") || command.contains("turn up the volume")) {
            speak(DeviceControlHelper.adjustVolume(this, "up"), listeningEnabled, true);
            return true;
        }
        if (command.contains("volume down") || command.contains("decrease volume")
                || command.contains("lower volume") || command.contains("turn down the volume")) {
            speak(DeviceControlHelper.adjustVolume(this, "down"), listeningEnabled, true);
            return true;
        }
        if (command.contains("max volume") || command.contains("full volume") || command.contains("volume full")) {
            speak(DeviceControlHelper.adjustVolume(this, "max"), listeningEnabled, true);
            return true;
        }

        if (command.contains("battery level") || command.contains("battery percentage")
                || command.contains("how much battery") || command.equals("battery")
                || command.contains("check battery") || command.contains("battery status")) {
            speak(DeviceControlHelper.getBatteryStatus(this), listeningEnabled, true);
            return true;
        }

        if (command.equals("lock screen") || command.equals("lock my phone")
                || command.equals("lock the phone") || command.equals("lock the screen")) {
            endConversationMode();
            speak(DeviceControlHelper.lockScreen());
            return true;
        }

        if (command.contains("take screenshot") || command.contains("take a screenshot")
                || command.equals("screenshot")) {
            speak(DeviceControlHelper.takeScreenshot(), listeningEnabled, true);
            return true;
        }

        if (command.equals("go home") || command.equals("home screen") || command.equals("go to home")) {
            speak(DeviceControlHelper.goHome(this), listeningEnabled, true);
            return true;
        }

        if (command.equals("go back") || command.equals("press back") || command.equals("back screen")) {
            speak(DeviceControlHelper.goBack(), listeningEnabled, true);
            return true;
        }

        return false;
    }
    private boolean tryHandleVisionCommand(String command) {
        if (jarvisVisionHelper == null) return false;

        if (command.contains("forget my face") || command.contains("delete my face")) {
            jarvisVisionHelper.forgetSavedFace();
            speak("Done, Rakesh. I cleared your saved face photo.", listeningEnabled, true);
            return true;
        }

        if (command.contains("remember my face") || command.contains("save my face")
                || command.contains("learn my face") || command.contains("scan my face")
                || command.contains("remember this is me") || command.contains("remember how i look")) {
            runVoiceVision("Remember Rakesh's face from this photo.", true, true);
            return true;
        }

        boolean frontQuery = command.contains("can you see me")
                || command.contains("can u see me")
                || command.contains("do you see me")
                || command.contains("are you seeing me")
                || command.contains("look at me")
                || command.contains("how do i look")
                || command.contains("how am i looking")
                || command.contains("who is this")
                || command.contains("who am i")
                || command.contains("do you recognize me")
                || command.contains("do you know who i am")
                || command.contains("check my face")
                || command.contains("see my face")
                || command.contains("front camera");

        if (frontQuery) {
            runVoiceVision(command, true, false);
            return true;
        }

        boolean backQuery = command.equals("what is this")
                || command.startsWith("what is this ")
                || command.contains("what am i holding")
                || command.contains("what is in my hand")
                || command.contains("what's in my hand")
                || command.contains("what is in front of me")
                || command.contains("what's in front of me")
                || command.contains("whats in front of me")
                || command.contains("look at this")
                || command.contains("see this")
                || command.contains("read this paper")
                || command.contains("read this page")
                || command.contains("read this book")
                || command.contains("describe what you see")
                || command.contains("what can you see")
                || command.contains("back camera");

        if (backQuery) {
            runVoiceVision(command, false, false);
            return true;
        }

        return false;
    }

    private void runVoiceVision(String prompt, boolean useFrontCamera, boolean saveAsMyFace) {
        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();
        updateNotification(saveAsMyFace ? "Scanning your face..." : "Looking...");

        jarvisVisionHelper.captureAndAsk(prompt, useFrontCamera, saveAsMyFace, reply -> {
            String spoken = (reply != null && !reply.trim().isEmpty())
                    ? reply
                    : "I tried looking, but could not get a clear view.";
            speak(spoken, listeningEnabled, true);
        });
    }

    private boolean isScreenQuery(String command) {
        return command.contains("screen")
                || command.contains("this photo")
                || command.contains("this picture")
                || command.contains("this image")
                || command.contains("this post")
                || command.contains("this meme")
                || command.contains("this chat")
                || command.contains("this message")
                || command.contains("reply to this")
                || command.contains("what should i reply")
                || command.contains("suggest a reply");
    }

    private void handleScreenQuery(String command) {
        if (!JarvisScreenProjectionHelper.isActive() && !VamshiAccessibilityService.isRunning()) {
            speak("Open the Vamshi app and tap Screen Eye once so I can see your screen.");
            return;
        }

        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();
        updateNotification("Looking at screen...");

        JarvisScreenHelper.analyzeScreen(this, command, VISION_URL, CHAT_URL, reply -> {
            String spoken = (reply != null && !reply.trim().isEmpty())
                    ? reply
                    : "I looked at your screen, but could not describe it clearly.";
            speak(spoken, listeningEnabled, true);
        });
    }
    private void askAINative(String message) {
        updateNotification("Thinking...");
        askBackend(ASSIST_URL, message, true);
    }

    private void askBackend(String endpointUrl, String message, boolean allowActions) {
        new Thread(() -> {
            String actionJson = null;
            String reply = null;
            HttpURLConnection conn = null;

            try {
                URL url = new URL(endpointUrl);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);

                JSONObject body = new JSONObject();
                body.put("message", message);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }

                int statusCode = conn.getResponseCode();
                InputStream stream = statusCode >= 400
                        ? conn.getErrorStream()
                        : conn.getInputStream();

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

                String rawBody = sb.toString();
                if (statusCode >= 400) {
                    reply = "Backend returned error code " + statusCode;
                } else if (!rawBody.isEmpty()) {
                    JSONObject respJson = new JSONObject(rawBody);
                    if (allowActions && respJson.has("action") && !respJson.isNull("action")) {
                        actionJson = respJson.getJSONObject("action").toString();
                    } else {
                        reply = extractReply(respJson);
                    }
                } else {
                    reply = "Sorry, I could not get a reply.";
                }
            } catch (SocketTimeoutException e) {
                reply = "The request timed out.";
            } catch (UnknownHostException e) {
                reply = "There is no internet connection.";
            } catch (Exception e) {
                reply = "Error: " + e.getClass().getSimpleName();
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }

            final String finalAction = actionJson;
            final String finalReply = reply;

            handler.post(() -> {
                if (finalAction != null) {
                    endConversationMode();
                    runAiAction(finalAction);
                } else {
                    speak(
                            finalReply != null ? finalReply : "I hit a snag there, sir.",
                            listeningEnabled,
                            true);
                }
            });
        }).start();
    }

    private String extractReply(JSONObject respJson) {
        try {
            if (!respJson.has("reply") || respJson.isNull("reply")) {
                return "Sorry, I could not get a reply.";
            }
            Object replyObj = respJson.get("reply");
            if (replyObj instanceof JSONArray) {
                JSONArray arr = (JSONArray) replyObj;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    Object part = arr.get(i);
                    if (part instanceof JSONObject) {
                        sb.append(((JSONObject) part).optString("text", part.toString()));
                    } else {
                        sb.append(part.toString());
                    }
                    if (i < arr.length() - 1) sb.append(" ");
                }
                return sb.toString();
            }
            return replyObj.toString();
        } catch (Exception e) {
            return respJson.optString("reply", "Sorry, I could not get a reply.");
        }
    }

    private void runAiAction(String actionJson) {
        try {
            JSONObject action = new JSONObject(actionJson);
            String type = action.optString("type", "");
            switch (type) {
                case "flashlight": {
                    boolean on = !"off".equalsIgnoreCase(action.optString("state", "on"));
                    speak(DeviceControlHelper.setFlashlight(this, on), listeningEnabled, true);
                    return;
                }
                case "volume":
                    speak(DeviceControlHelper.adjustVolume(this, action.optString("direction", "up")),
                            listeningEnabled, true);
                    return;
                case "battery":
                    speak(DeviceControlHelper.getBatteryStatus(this), listeningEnabled, true);
                    return;
                case "alarm":
                    speak(DeviceControlHelper.setAlarm(
                            this,
                            action.optInt("hour", -1),
                            action.optInt("minute", 0),
                            action.optString("label", "")),
                            listeningEnabled, true);
                    return;
                case "timer":
                    speak(DeviceControlHelper.setTimer(
                            this,
                            action.optInt("seconds", 0),
                            action.optString("label", "")),
                            listeningEnabled, true);
                    return;
                case "lock_screen":
                    endConversationMode();
                    speak(DeviceControlHelper.lockScreen());
                    return;
                case "screenshot":
                    speak(DeviceControlHelper.takeScreenshot(), listeningEnabled, true);
                    return;
                case "go_home":
                    speak(DeviceControlHelper.goHome(this), listeningEnabled, true);
                    return;
                case "go_back":
                    speak(DeviceControlHelper.goBack(), listeningEnabled, true);
                    return;
                default:
                    executeAction(
                            type,
                            action.optString("contact", ""),
                            action.optString("message", ""),
                            action.optString("app", ""),
                            action.optString("destination", ""));
            }
        } catch (Exception e) {
            speak("Action error: " + e.getClass().getSimpleName());
        }
    }

    private void executeAction(
            String type,
            String contact,
            String msg,
            String appName,
            String destination) {
        switch (type) {
            case "whatsapp":
                if (msg.isEmpty()) {
                    openWhatsAppChat(contact);
                } else {
                    sendWhatsAppToContact(contact, msg);
                }
                break;
            case "call":
                handleCallCommand(contact);
                break;
            case "open_app":
                openAnyApp(appName);
                break;
            case "navigate":
                navigateWithMaps(destination);
                break;
            default:
                speak("Sorry, I could not perform that action.");
                break;
        }
    }

    private void speak(String text) {
        speak(text, listeningEnabled, false);
    }

    private void speak(String text, boolean resumeListeningAfter) {
        speak(text, resumeListeningAfter, false);
    }

    private void speak(String text, boolean resumeListeningAfter, boolean continueConversation) {
        if (text == null || text.trim().isEmpty()) {
            if (resumeListeningAfter) restartListeningSoon();
            return;
        }

        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();

        if (jarvisVoicePlayer != null) {
            jarvisVoicePlayer.stop();
        }
        if (textToSpeech != null) {
            try {
                textToSpeech.stop();
            } catch (Exception ignored) {}
        }

        final String utteranceId = "vamshi_utterance_" + System.currentTimeMillis();
        activeUtteranceId = utteranceId;
        isSpeaking = true;
        restartAfterSpeech = resumeListeningAfter;
        keepConversationAfterSpeech = continueConversation && resumeListeningAfter;
        updateNotification("Speaking...");

        // Safety timeout in case neural download or local TTS never completes.
        handler.removeCallbacks(speechTimeoutRunnable);
        handler.postDelayed(speechTimeoutRunnable, SPEECH_TIMEOUT_MS);

        if (jarvisVoicePlayer != null) {
            jarvisVoicePlayer.speak(
                    text,
                    () -> onSpeechFinished(utteranceId),
                    () -> speakWithLocalTts(text, utteranceId));
        } else {
            speakWithLocalTts(text, utteranceId);
        }
    }

    private void speakWithLocalTts(String text, String utteranceId) {
        if (!activeUtteranceId.equals(utteranceId)) {
            return;
        }

        if (textToSpeech == null || !ttsReady) {
            pendingSpeech = text;
            onSpeechFinished(utteranceId);
            return;
        }

        int result = textToSpeech.speak(
                text,
                TextToSpeech.QUEUE_FLUSH,
                null,
                utteranceId);

        if (result != TextToSpeech.SUCCESS) {
            onSpeechFinished(utteranceId);
        }
    }

    @Override
    public void onError(int error) {
        handler.removeCallbacks(listenWatchdogRunnable);
        if (!listeningEnabled || micPausedByUi || isSpeaking) {
            return;
        }

        // Destroy and recreate on recognizer/audio/busy errors so it never gets stuck.
        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                || error == SpeechRecognizer.ERROR_CLIENT
                || error == SpeechRecognizer.ERROR_AUDIO
                || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            scheduleRecreateAndListen(1200);
        } else {
            restartListeningSoon();
        }
    }

    @Override
    public void onBeginningOfSpeech() {
        handler.removeCallbacks(listenWatchdogRunnable);
        handler.removeCallbacks(conversationTimeoutRunnable);
    }

    @Override public void onReadyForSpeech(Bundle params) {}
    @Override public void onRmsChanged(float rmsdB) {}
    @Override public void onBufferReceived(byte[] buffer) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onPartialResults(Bundle partialResults) {}
    @Override public void onEvent(int eventType, Bundle params) {}

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            Intent restartIntent = new Intent(this, VamshiForegroundService.class);
            ContextCompat.startForegroundService(this, restartIntent);
        } catch (Exception ignored) {}
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        JarvisScreenProjectionHelper.stop();

        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }

        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            wakeLock = null;
        }

        destroyRecognizerSafely();

        if (jarvisVoicePlayer != null) {
            jarvisVoicePlayer.release();
            jarvisVoicePlayer = null;
        }

        if (textToSpeech != null) {
            try {
                textToSpeech.shutdown();
            } catch (Exception ignored) {}
            textToSpeech = null;
        }

        try {
            Intent restartIntent = new Intent(this, VamshiForegroundService.class);
            ContextCompat.startForegroundService(this, restartIntent);
        } catch (Exception ignored) {}

        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
