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
import android.media.AudioAttributes;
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
import android.telephony.TelephonyManager;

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
import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VamshiForegroundService extends Service implements RecognitionListener {

    public static final String ACTION_RESULT_BROADCAST = "com.vamshi.ai.ACTION_RESULT";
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
    private static final String CALL_RECEPTIONIST_URL =
            "https://vamshi-backend-y6ja.onrender.com/call-receptionist";

    private static volatile VamshiForegroundService instance;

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
    private String lastVoiceCommand = "";
    private boolean currentActionFromChatUi = false;

    private boolean callRinging = false;
    private boolean callActiveOffhook = false;
    private boolean autoReceptionistEnabled = false;
    private boolean receptionistSessionActive = false;
    private boolean awaitingReceptionistSpeech = false;
    private boolean receptionistListenAfterSpeech = false;
    private boolean receptionistEndAfterSpeech = false;
    private int receptionistTurn = 0;
    private int receptionistMicRetryCount = 0;
    private AudioAttributes defaultTtsAudioAttributes;
    private AudioAttributes callTtsAudioAttributes;
    private boolean pendingCallAnnounce = false;
    private String announcedCallerName = "";
    private int savedAlarmVolume = -1;
    private String lastReceptionistSpoken = "";
    private String lastCallerCapturedText = "";
    private boolean receptionistMicBlocked = false;
    private String currentCallerNumber = "";
    private String currentCallerName = "";
    private String lastMissedCallerSummary = "";
    private long lastRingingHandledAt = 0L;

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
            String stalledId = activeUtteranceId;
            if (jarvisVoicePlayer != null) {
                jarvisVoicePlayer.stop();
            }
            if (textToSpeech != null) {
                try {
                    textToSpeech.stop();
                } catch (Exception ignored) {}
            }
            if (stalledId.startsWith("vamshi_recep_") || stalledId.startsWith("vamshi_ring_")) {
                onSpeechFinished(stalledId);
                return;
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
        if ((listeningEnabled || callRinging) && !micPausedByUi && !isSpeaking && !isMediaOrCallActive()) {
            initSpeechRecognizer();
        }
    };

    private final Runnable autoReceptionistRunnable = () -> {
        if (callRinging && autoReceptionistEnabled) {
            startSpeakerphoneReceptionist();
        }
    };

    private final Runnable announceIncomingCallRunnable = () -> {
        if (!callRinging) {
            pendingCallAnnounce = false;
            return;
        }
        pendingCallAnnounce = false;
        refreshCallerIdentity("");
        String caller = getDisplayCaller();
        announcedCallerName = caller;
        if (autoReceptionistEnabled) {
            updateNotification("Auto-receptionist: " + caller);
            speakCallPrompt("Incoming call from " + caller + ". Answering shortly.",
                    false, false, true);
            handler.removeCallbacks(autoReceptionistRunnable);
            handler.postDelayed(autoReceptionistRunnable, 3400);
        } else {
            updateNotification("Incoming call: " + caller);
            speakCallPrompt("Incoming call from " + caller
                            + ". Say answer, speaker, decline, or take this call.",
                    false, false, true);
        }
    };

    private final Runnable receptionistSilenceTimeoutRunnable = () -> {
        if (receptionistSessionActive && callActiveOffhook && awaitingReceptionistSpeech) {
            awaitingReceptionistSpeech = false;
            speakCallPrompt(
                    "Okay, I have noted your call and Rakesh will call you back shortly. Goodbye.",
                    false,
                    true,
                    false);
        }
    };

    public static boolean dispatchCallState(String state, String number) {
        VamshiForegroundService svc = instance;
        if (svc == null || svc.handler == null) {
            return false;
        }
        svc.handler.post(() -> svc.handleIncomingCallState(state, number));
        return true;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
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

        defaultTtsAudioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        callTtsAudioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();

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

        if (intent != null && intent.hasExtra("call_state")) {
            String callState = safeExtra(intent, "call_state");
            String callNum = safeExtra(intent, "call_number");
            handleIncomingCallState(callState, callNum);
            return START_STICKY;
        }

        // Handle AI actions forwarded from MainActivity chat.
        if (intent != null && intent.hasExtra("ai_action_json")) {
            currentActionFromChatUi = intent.getBooleanExtra("from_chat_ui", false);
            String promptExtra = safeExtra(intent, "ai_prompt");
            if (!promptExtra.isEmpty()) {
                lastVoiceCommand = promptExtra;
            }
            String actionJson = safeExtra(intent, "ai_action_json");
            if (!actionJson.isEmpty()) {
                runAiAction(actionJson);
                return START_STICKY;
            }
        }
        if (intent != null && intent.hasExtra("ai_type")) {
            currentActionFromChatUi = intent.getBooleanExtra("from_chat_ui", false);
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

        if (utteranceId.startsWith("vamshi_ring_")) {
            if (callRinging) {
                scheduleRecreateAndListen(200);
            }
            return;
        }

        if (utteranceId.startsWith("vamshi_recep_")) {
            boolean shouldEnd = receptionistEndAfterSpeech;
            boolean shouldListen = receptionistListenAfterSpeech;
            receptionistEndAfterSpeech = false;
            receptionistListenAfterSpeech = false;

            if (shouldEnd) {
                handler.postDelayed(() -> CallUtil.endCall(this), 700);
                return;
            }
            if (shouldListen && receptionistSessionActive && callActiveOffhook) {
                awaitingReceptionistSpeech = true;
                receptionistMicRetryCount = 0;
                handler.removeCallbacks(receptionistSilenceTimeoutRunnable);
                handler.postDelayed(receptionistSilenceTimeoutRunnable, 8500);
                scheduleRecreateAndListen(250);
                return;
            }
        }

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

        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking) {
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
        // Allow AI Receptionist to listen over speakerphone when explicitly active.
        if (receptionistSessionActive && awaitingReceptionistSpeech) {
            return false;
        }
        // Allow quick voice control while phone is ringing.
        if (callRinging) {
            return false;
        }
        // Keep Instagram/YouTube/music videos from pausing while playing.
        if (audioManager.isMusicActive()) {
            return true;
        }
        // Pause during normal cellular calls.
        return callActiveOffhook || audioManager.getMode() == AudioManager.MODE_IN_CALL;
    }

    private void startListening() {
        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking) {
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
        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking) return;
        handler.removeCallbacks(startListeningRunnable);
        handler.postDelayed(startListeningRunnable, delayMillis);
    }

    private void scheduleRecreateAndListen(long delayMillis) {
        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking) return;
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

        String primaryRaw = matches.get(0).trim();
        String primary = primaryRaw.toLowerCase(Locale.US).trim();

        if (receptionistSessionActive && awaitingReceptionistSpeech && callActiveOffhook) {
            awaitingReceptionistSpeech = false;
            handler.removeCallbacks(receptionistSilenceTimeoutRunnable);
            handleReceptionistCallerUtterance(primaryRaw);
            return;
        }

        if (callRinging) {
            if (tryHandleRingingVoiceCommand(primary)) {
                return;
            }
        }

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
        if (command == null) {
            command = "";
        }
        command = command.trim();

        if (command.isEmpty()) {
            awaitingFollowUp = true;
            speak("Yes, sir?", listeningEnabled, true);
            return;
        }

        if (command.equals("debug screen") || command.equals("debug youtube")) {
            speak(VamshiAccessibilityService.debugCurrentScreen());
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
        if (spokenAppName == null || spokenAppName.trim().isEmpty()) {
            emitActionOutput("Which app do you want to open?", true);
            return;
        }
        String lower = spokenAppName.toLowerCase(Locale.US).trim();
        if (lower.contains("bluetooth") || lower.contains("wifi") || lower.contains("wi-fi")
                || lower.contains("hotspot") || lower.contains("battery") || lower.contains("location")
                || lower.contains("display") || lower.contains("dark mode") || lower.contains("setting")
                || lower.contains("sound") || lower.contains("brightness")) {
            emitActionOutput(DeviceControlHelper.changeSetting(this, lower, "open"), true);
            return;
        }
        if (lower.equals("files") || lower.equals("my files") || lower.equals("downloads")
                || lower.equals("download") || lower.equals("documents")) {
            String folder = (lower.equals("files") || lower.equals("my files")) ? "" : lower;
            emitActionOutput(FileControlHelper.listFiles(this, folder), true);
            return;
        }

        try {
            AppLauncherUtil.AppEntry match =
                    AppLauncherUtil.findBestMatch(this, spokenAppName);
            if (match == null) {
                emitActionOutput("I could not find an app called " + spokenAppName + ".", true);
                return;
            }
            boolean opened = VamshiAccessibilityService.isRunning()
                    ? VamshiAccessibilityService.launchApp(match.packageName)
                    : AppLauncherUtil.launch(this, match.packageName);
            if (opened) {
                emitActionOutput("Opening " + match.label + ".", true);
            } else {
                emitActionOutput("Sorry, I could not open " + match.label + ".", true);
            }
        } catch (Exception e) {
            emitActionOutput("Open app error: " + e.getClass().getSimpleName(), true);
        }
    }
    private void runVoiceVision(String prompt, boolean useFrontCamera, boolean saveAsMyFace) {
        boolean hasCamera = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (!hasCamera) {
            speak("Please open the Vamshi app and grant camera permission first, sir.",
                    listeningEnabled, true);
            return;
        }
        if (jarvisVisionHelper == null) {
            speak("Visual sensors are still warming up, sir.", listeningEnabled, true);
            return;
        }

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

    private String buildPhoneState() {
        boolean screenEye = JarvisScreenProjectionHelper.isActive();
        boolean accessibility = VamshiAccessibilityService.isRunning();
        boolean camGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        boolean storageAccess = FileControlHelper.hasStorageAccess(this);
        boolean writeSettings = DeviceControlHelper.canWriteSystemSettings(this);
        String fgPkg = accessibility ? VamshiAccessibilityService.getForegroundPackage() : "";
        String uiHints = accessibility ? VamshiAccessibilityService.extractInteractiveSummary() : "";
        if (uiHints.length() > 420) uiHints = uiHints.substring(0, 420);
        return "screenEye=" + screenEye
                + ", accessibility=" + accessibility
                + ", cameraPermission=" + camGranted
                + ", storageAccess=" + storageAccess
                + ", writeSettings=" + writeSettings
                + ", ringingFrom=" + (callRinging ? getDisplayCaller() : "none")
                + ", inCall=" + callActiveOffhook
                + ", autoReceptionist=" + autoReceptionistEnabled
                + (fgPkg.isEmpty() ? "" : ", fgApp=" + fgPkg)
                + (uiHints.isEmpty() ? "" : ", ui=" + uiHints);
    }

    private void broadcastResultToChat(String text) {
        if (!currentActionFromChatUi || text == null || text.trim().isEmpty()) return;
        try {
            Intent b = new Intent(ACTION_RESULT_BROADCAST);
            b.setPackage(getPackageName());
            b.putExtra("result_text", text.trim());
            sendBroadcast(b);
        } catch (Exception ignored) {}
    }

    private void emitActionOutput(String text, boolean continueConversation) {
        broadcastResultToChat(text);
        currentActionFromChatUi = false;
        speak(text, listeningEnabled, continueConversation);
    }

    private void summarizePhoneDataWithBrain(String contextPayload) {
        updateNotification("Reading data...");
        String followPrompt = "Rakesh asked: \"" + lastVoiceCommand + "\"\n\n"
                + contextPayload
                + "\n\nAnswer Rakesh naturally in 1 to 3 concise spoken sentences (zero markdown or emojis).";
        askBackend(CHAT_URL, followPrompt, false);
    }

    private void askAINative(String message) {
        currentActionFromChatUi = false;
        lastVoiceCommand = message != null ? message : "";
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
                if (allowActions) {
                    body.put("capabilities", "full_agent_v3");
                    body.put("phoneState", buildPhoneState());
                }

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
                    String out = finalReply != null ? finalReply : "I hit a snag there, sir.";
                    emitActionOutput(out, true);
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
                case "see_screen": {
                    String question = action.optString("question", "").trim();
                    if (question.isEmpty()) question = lastVoiceCommand;
                    handleScreenQuery(question);
                    return;
                }
                case "see_back_camera": {
                    String question = action.optString("question", "").trim();
                    if (question.isEmpty()) question = lastVoiceCommand;
                    runVoiceVision(question, false, false);
                    return;
                }
                case "see_front_camera": {
                    String question = action.optString("question", "").trim();
                    if (question.isEmpty()) question = lastVoiceCommand;
                    runVoiceVision(question, true, false);
                    return;
                }
                case "save_face": {
                    String question = action.optString("question", "").trim();
                    if (question.isEmpty()) question = "Remember Rakesh's face from this photo.";
                    runVoiceVision(question, true, true);
                    return;
                }
                case "forget_face":
                    if (jarvisVisionHelper != null) {
                        jarvisVisionHelper.forgetSavedFace();
                        speak("Done, Rakesh. I cleared your saved face photo.", listeningEnabled, true);
                    } else {
                        speak("Visual sensors are not ready yet, sir.", listeningEnabled, true);
                    }
                    return;
                case "stop_screen_share":
                    JarvisScreenProjectionHelper.stop();
                    updateNotification(listeningEnabled ? "Listening for \"Vamshi\"..." : "Ready");
                    speak("Screen eye turned off, sir.", listeningEnabled, true);
                    return;
                case "answer_call":
                    answerActiveCall(action.optBoolean("speaker", false));
                    return;
                case "end_call":
                    declineActiveCall("");
                    return;
                case "take_call_receptionist":
                    startSpeakerphoneReceptionist();
                    return;
                case "reject_call_with_message":
                    declineActiveCall(action.optString("message", "").trim());
                    return;
                case "set_receptionist_mode": {
                    boolean turnOn = !"off".equalsIgnoreCase(action.optString("state", "on"));
                    autoReceptionistEnabled = turnOn;
                    if (turnOn) {
                        updateNotification("Auto-receptionist ON");
                        speak("Call receptionist is on, sir. I will handle incoming calls on speakerphone and take messages for you.",
                                listeningEnabled, true);
                    } else {
                        updateNotification(listeningEnabled ? "Listening for \"Vamshi\"..." : "Ready");
                        speak("Call receptionist turned off, sir. Calls will come straight to you.",
                                listeningEnabled, true);
                    }
                    return;
                }
                case "youtube_search": {
                    String query = action.optString("query", "").trim();
                    if (query.isEmpty()) {
                        speak("What would you like to search for on YouTube?", listeningEnabled, true);
                    } else {
                        searchYouTube(query);
                    }
                    return;
                }
                case "flashlight": {
                    boolean on = !"off".equalsIgnoreCase(action.optString("state", "on"));
                    emitActionOutput(DeviceControlHelper.setFlashlight(this, on), true);
                    return;
                }
                case "volume":
                    emitActionOutput(DeviceControlHelper.adjustVolume(this, action.optString("direction", "up")), true);
                    return;
                case "battery":
                    emitActionOutput(DeviceControlHelper.getBatteryStatus(this), true);
                    return;
                case "alarm":
                    emitActionOutput(DeviceControlHelper.setAlarm(
                            this,
                            action.optInt("hour", -1),
                            action.optInt("minute", 0),
                            action.optString("label", "")), true);
                    return;
                case "timer":
                    emitActionOutput(DeviceControlHelper.setTimer(
                            this,
                            action.optInt("seconds", 0),
                            action.optString("label", "")), true);
                    return;
                case "lock_screen":
                    endConversationMode();
                    emitActionOutput(DeviceControlHelper.lockScreen(), false);
                    return;
                case "screenshot":
                    emitActionOutput(DeviceControlHelper.takeScreenshot(), true);
                    return;
                case "go_home":
                    emitActionOutput(DeviceControlHelper.goHome(this), true);
                    return;
                case "go_back":
                    emitActionOutput(DeviceControlHelper.goBack(), true);
                    return;
                case "open_url": {
                    String url = action.optString("url", "").trim();
                    emitActionOutput(DeviceControlHelper.openUrl(this, url), true);
                    return;
                }
                case "create_file": {
                    String fPath = action.optString("path", "").trim();
                    String fContent = action.optString("content", "");
                    boolean fAppend = action.optBoolean("append", false);
                    emitActionOutput(FileControlHelper.createOrWriteFile(this, fPath, fContent, fAppend), true);
                    return;
                }
                case "read_file": {
                    String fPath = action.optString("path", "").trim();
                    String fileData = FileControlHelper.readFile(this, fPath);
                    if (fileData.startsWith("FILE:") && (!currentActionFromChatUi || fileData.length() > 1800)) {
                        summarizePhoneDataWithBrain("Phone file data (" + fPath + "):\n" + fileData);
                    } else {
                        emitActionOutput(fileData.replaceFirst("^FILE:", "File "), true);
                    }
                    return;
                }
                case "list_files": {
                    String fPath = action.optString("path", "").trim();
                    String listData = FileControlHelper.listFiles(this, fPath);
                    if (listData.length() > 260 && !currentActionFromChatUi) {
                        summarizePhoneDataWithBrain("Phone folder listing:\n" + listData);
                    } else {
                        emitActionOutput(listData, true);
                    }
                    return;
                }
                case "search_files": {
                    String fQuery = action.optString("query", "").trim();
                    String fPath = action.optString("path", "").trim();
                    String searchData = FileControlHelper.searchFiles(this, fQuery, fPath);
                    if (searchData.startsWith("SEARCH_RESULTS:") && !currentActionFromChatUi) {
                        summarizePhoneDataWithBrain("Phone file search:\n" + searchData);
                    } else {
                        emitActionOutput(searchData.replaceFirst("^SEARCH_RESULTS:\\s*", ""), true);
                    }
                    return;
                }
                case "delete_file": {
                    String fPath = action.optString("path", "").trim();
                    emitActionOutput(FileControlHelper.deleteFile(this, fPath), true);
                    return;
                }
                case "change_setting": {
                    String sName = action.optString("setting", "").trim();
                    String sVal = action.optString("value", "").trim();
                    emitActionOutput(DeviceControlHelper.changeSetting(this, sName, sVal), true);
                    return;
                }
                case "tap_text": {
                    String target = action.optString("text", "").trim();
                    if (!VamshiAccessibilityService.isRunning()) {
                        emitActionOutput("Please enable the Vamshi accessibility service first.", true);
                    } else if (VamshiAccessibilityService.clickText(target)) {
                        emitActionOutput("Tapped " + target + ", sir.", true);
                    } else {
                        emitActionOutput("I could not find " + target + " on the screen.", true);
                    }
                    return;
                }
                case "tap_xy": {
                    int x = action.optInt("x", -1);
                    int y = action.optInt("y", -1);
                    if (!VamshiAccessibilityService.isRunning()) {
                        emitActionOutput("Please enable the Vamshi accessibility service first.", true);
                    } else if (VamshiAccessibilityService.tapXY(x, y)) {
                        emitActionOutput("Tapped that spot, sir.", true);
                    } else {
                        emitActionOutput("Could not tap those coordinates.", true);
                    }
                    return;
                }
                case "type_text": {
                    String txt = action.optString("text", "");
                    String fg = VamshiAccessibilityService.getForegroundPackage();
                    if (getPackageName().equals(fg)) {
                        emitActionOutput("You are inside Vamshi chat. Open another app first if you want me to type on screen.", true);
                    } else if (!VamshiAccessibilityService.isRunning()) {
                        emitActionOutput("Please enable the Vamshi accessibility service first.", true);
                    } else if (VamshiAccessibilityService.typeText(txt)) {
                        emitActionOutput("Typed it, sir.", true);
                    } else {
                        emitActionOutput("I could not find an active text box to type into.", true);
                    }
                    return;
                }
                case "scroll_screen": {
                    String dir = action.optString("direction", "down").trim();
                    if (!VamshiAccessibilityService.isRunning()) {
                        emitActionOutput("Please enable the Vamshi accessibility service first.", true);
                    } else if (VamshiAccessibilityService.scrollScreen(dir)) {
                        emitActionOutput("Scrolled " + dir + ", sir.", true);
                    } else {
                        emitActionOutput("Could not scroll " + dir + " right now.", true);
                    }
                    return;
                }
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
                if (contact == null || contact.trim().isEmpty()) {
                    awaitingWhatsAppName = true;
                    speak("Who should I send the WhatsApp message to?", listeningEnabled, true);
                } else if (msg.isEmpty()) {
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

    private String getDisplayCaller() {
        if (currentCallerName != null && !currentCallerName.isEmpty()) {
            return currentCallerName;
        }
        if (currentCallerNumber != null && !currentCallerNumber.isEmpty()) {
            return currentCallerNumber;
        }
        return "unknown caller";
    }

    private void refreshCallerIdentity(String rawNumber) {
        String num = rawNumber != null ? rawNumber.trim() : "";
        if (!num.isEmpty()) {
            currentCallerNumber = num;
            String resolved = CallUtil.lookupCallerName(this, num);
            if (!resolved.isEmpty()) {
                currentCallerName = resolved;
                return;
            }
        }
        if (!currentCallerNumber.isEmpty() && (currentCallerName.isEmpty() || currentCallerName.equals(currentCallerNumber))) {
            String resolved = CallUtil.lookupCallerName(this, currentCallerNumber);
            if (!resolved.isEmpty()) {
                currentCallerName = resolved;
                return;
            }
        }
        String[] logEntry = CallUtil.lookupRecentCallLogEntry(this);
        if (logEntry != null && logEntry.length == 2) {
            if (currentCallerNumber.isEmpty() && !logEntry[0].isEmpty()) {
                currentCallerNumber = logEntry[0];
            }
            if (!logEntry[1].isEmpty()) {
                currentCallerName = logEntry[1];
                return;
            }
        }
        String notifHint = VamshiNotificationListenerService.getRecentCallerName(20000L);
        if (!notifHint.isEmpty()) {
            currentCallerName = notifHint;
        } else if (currentCallerName.isEmpty() && !currentCallerNumber.isEmpty()) {
            currentCallerName = currentCallerNumber;
        }
    }

    private void boostAlarmVolumeForCall() {
        if (audioManager == null) return;
        try {
            if (savedAlarmVolume < 0) {
                savedAlarmVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM);
            }
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            int target = Math.max(1, (int) Math.round(max * 0.90));
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, target, 0);
        } catch (Exception ignored) {}
    }

    private void restoreAlarmVolumeAfterCall() {
        if (audioManager == null || savedAlarmVolume < 0) {
            savedAlarmVolume = -1;
            return;
        }
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0);
        } catch (Exception ignored) {}
        savedAlarmVolume = -1;
    }
    private void applyTtsAudioAttributes(boolean useCallAlarmStream) {
        if (textToSpeech == null) return;
        try {
            if (useCallAlarmStream && callTtsAudioAttributes != null) {
                textToSpeech.setAudioAttributes(callTtsAudioAttributes);
            } else if (!useCallAlarmStream && defaultTtsAudioAttributes != null) {
                textToSpeech.setAudioAttributes(defaultTtsAudioAttributes);
            }
        } catch (Exception ignored) {}
    }

    private void handleIncomingCallState(String state, String rawNumber) {
        if (state == null) return;
        String num = rawNumber != null ? rawNumber.trim() : "";

        if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            long now = System.currentTimeMillis();
            if (callRinging && (now - lastRingingHandledAt) < 12000) {
                refreshCallerIdentity(num);
                String updatedCaller = getDisplayCaller();
                updateNotification("Incoming call: " + updatedCaller);
                if (!pendingCallAnnounce
                        && "unknown caller".equals(announcedCallerName)
                        && !"unknown caller".equals(updatedCaller)
                        && !isSpeaking) {
                    announcedCallerName = updatedCaller;
                    speakCallPrompt("Call is from " + updatedCaller + ".", false, false, true);
                }
                return;
            }

            callRinging = true;
            callActiveOffhook = false;
            lastRingingHandledAt = now;
            currentCallerNumber = "";
            currentCallerName = "";
            announcedCallerName = "";
            lastReceptionistSpoken = "";
            lastCallerCapturedText = "";
            receptionistMicBlocked = false;
            pendingCallAnnounce = true;

            refreshCallerIdentity(num);
            String initialCaller = getDisplayCaller();
            updateNotification("Incoming call: " + initialCaller);

            handler.removeCallbacks(announceIncomingCallRunnable);
            handler.removeCallbacks(autoReceptionistRunnable);
            handler.removeCallbacks(receptionistSilenceTimeoutRunnable);
            handler.postDelayed(announceIncomingCallRunnable, 650);
            return;
        }

        if (TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state)) {
            handler.removeCallbacks(announceIncomingCallRunnable);
            handler.removeCallbacks(autoReceptionistRunnable);
            pendingCallAnnounce = false;
            callRinging = false;
            callActiveOffhook = true;

            if (receptionistSessionActive) {
                refreshCallerIdentity("");
                String caller = getDisplayCaller();
                String greetingTarget = !"unknown caller".equals(caller) ? caller : "";
                updateNotification("Receptionist active: " + caller);
                boostAlarmVolumeForCall();
                CallUtil.setSpeakerphone(this, true);
                handler.postDelayed(() -> {
                    if (receptionistSessionActive && callActiveOffhook) {
                        CallUtil.setSpeakerphone(this, true);
                    }
                }, 350);
                handler.postDelayed(() -> {
                    if (receptionistSessionActive && callActiveOffhook) {
                        CallUtil.setSpeakerphone(this, true);
                    }
                }, 850);
                handler.postDelayed(() -> {
                    if (receptionistSessionActive && callActiveOffhook) {
                        CallUtil.setSpeakerphone(this, true);
                        receptionistTurn = 0;
                        String greet = greetingTarget.isEmpty()
                                ? "Hello, Rakesh is busy right now and cannot take your call. Please tell me your message, or he will call you back soon."
                                : "Hello " + greetingTarget + ", Rakesh is busy right now and cannot take your call. Please tell me your message, or he will call you back soon.";
                        speakCallPrompt(greet, true, false, false);
                    }
                }, 1350);
                handler.postDelayed(() -> {
                    if (receptionistSessionActive && callActiveOffhook) {
                        CallUtil.setSpeakerphone(this, true);
                    }
                }, 2200);
            } else {
                clearListeningCallbacks();
                destroyRecognizerSafely();
                updateNotification("In call...");
            }
            return;
        }

        if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
            handler.removeCallbacks(announceIncomingCallRunnable);
            handler.removeCallbacks(autoReceptionistRunnable);
            handler.removeCallbacks(receptionistSilenceTimeoutRunnable);
            pendingCallAnnounce = false;
            boolean wasReceptionist = receptionistSessionActive;

            callRinging = false;
            callActiveOffhook = false;
            receptionistSessionActive = false;
            awaitingReceptionistSpeech = false;
            receptionistListenAfterSpeech = false;
            receptionistEndAfterSpeech = false;
            receptionistTurn = 0;
            receptionistMicRetryCount = 0;
            destroyRecognizerSafely();

            if (wasReceptionist) {
                refreshCallerIdentity("");
                String caller = getDisplayCaller();
                String callerReply = lastCallerCapturedText;
                boolean blocked = receptionistMicBlocked;
                lastCallerCapturedText = "";
                lastReceptionistSpoken = "";
                lastMissedCallerSummary = "";
                receptionistMicBlocked = false;

                restoreAlarmVolumeAfterCall();
                applyTtsAudioAttributes(false);
                CallUtil.setSpeakerphone(this, false);
                VamshiNotificationListenerService.clearRecentCallerName();

                final String summary;
                if (!callerReply.isEmpty()) {
                    summary = "Call from " + caller + " ended. I answered and told them you are busy. "
                            + caller + " said: " + callerReply;
                } else if (blocked) {
                    summary = "Call from " + caller + " ended. I answered on speakerphone and told them you are busy and will call back soon. Your phone blocked listening to their reply during the call.";
                } else {
                    summary = "Call from " + caller + " ended. I answered on speakerphone and told them you are busy, and no reply was captured.";
                }
                handler.postDelayed(() -> speak(summary, listeningEnabled, true), 1100);
            } else {
                VamshiNotificationListenerService.clearRecentCallerName();
                if (listeningEnabled && !micPausedByUi) {
                    scheduleRecreateAndListen(1000);
                }
            }
        }
    }

    private boolean tryHandleRingingVoiceCommand(String cmd) {
        if (cmd.contains("take this call") || cmd.contains("take the call")
                || cmd.contains("handle this call") || cmd.contains("receptionist")
                || cmd.contains("answer for me") || cmd.contains("talk to them")) {
            startSpeakerphoneReceptionist();
            return true;
        }
        if (cmd.contains("speaker") && (cmd.contains("answer") || cmd.contains("pick")
                || cmd.contains("accept") || cmd.equals("speaker") || cmd.equals("on speaker"))) {
            answerActiveCall(true);
            return true;
        }
        if (cmd.contains("answer") || cmd.contains("pick up") || cmd.contains("accept")) {
            answerActiveCall(false);
            return true;
        }
        if (cmd.contains("decline") || cmd.contains("reject") || cmd.contains("cut")
                || cmd.contains("hang up") || cmd.contains("ignore") || cmd.contains("dismiss")) {
            if (cmd.contains("tell") || cmd.contains("message") || cmd.contains("text")
                    || cmd.contains("sms") || cmd.contains("busy") || cmd.contains("driving")) {
                askAINative(cmd);
            } else {
                declineActiveCall("");
            }
            return true;
        }
        return false;
    }

    private void answerActiveCall(boolean onSpeaker) {
        handler.removeCallbacks(announceIncomingCallRunnable);
        handler.removeCallbacks(autoReceptionistRunnable);
        pendingCallAnnounce = false;
        receptionistSessionActive = false;
        boolean ok = CallUtil.answerCall(this);
        if (!ok) {
            speak("Please open the Vamshi app and grant phone call permissions so I can answer calls, sir.",
                    listeningEnabled, true);
            return;
        }
        callRinging = false;
        if (onSpeaker) {
            handler.postDelayed(() -> CallUtil.setSpeakerphone(this, true), 650);
            handler.postDelayed(() -> CallUtil.setSpeakerphone(this, true), 1300);
        }
        updateNotification(onSpeaker ? "Call answered (Speaker)" : "In call...");
    }

    private void declineActiveCall(String busyMessage) {
        handler.removeCallbacks(announceIncomingCallRunnable);
        handler.removeCallbacks(autoReceptionistRunnable);
        pendingCallAnnounce = false;
        receptionistSessionActive = false;
        awaitingReceptionistSpeech = false;
        refreshCallerIdentity("");
        String numToText = currentCallerNumber;
        String nameLabel = getDisplayCaller();
        boolean ok = CallUtil.endCall(this);
        callRinging = false;
        if (!ok) {
            speak("Please grant phone call permission in the Vamshi app so I can hang up calls, sir.",
                    listeningEnabled, true);
            return;
        }
        if (busyMessage != null && !busyMessage.isEmpty() && !numToText.isEmpty()) {
            boolean sent = CallUtil.sendSms(this, numToText, busyMessage);
            if (sent) {
                speak("Declined call from " + nameLabel + " and sent your message.", listeningEnabled, true);
            } else {
                speak("Declined call from " + nameLabel + ". Enable SMS permission to auto-text callers.",
                        listeningEnabled, true);
            }
        } else {
            speak("Call declined, sir.", listeningEnabled, true);
        }
    }

    private void startSpeakerphoneReceptionist() {
        handler.removeCallbacks(announceIncomingCallRunnable);
        handler.removeCallbacks(autoReceptionistRunnable);
        pendingCallAnnounce = false;
        if (!callRinging && !callActiveOffhook) {
            speak("There is no incoming call right now, sir. Say turn on call receptionist if you want me to handle future calls automatically.",
                    listeningEnabled, true);
            return;
        }
        refreshCallerIdentity("");
        receptionistSessionActive = true;
        receptionistTurn = 0;
        lastMissedCallerSummary = "";
        lastCallerCapturedText = "";
        lastReceptionistSpoken = "";
        receptionistMicBlocked = false;
        if (callRinging) {
            boolean ok = CallUtil.answerCall(this);
            if (!ok) {
                receptionistSessionActive = false;
                speak("Please open the Vamshi app and allow Phone Call permission so I can pick up calls, sir.",
                        listeningEnabled, true);
                return;
            }
            callRinging = false;
        } else if (callActiveOffhook) {
            String caller = getDisplayCaller();
            String greetingTarget = !"unknown caller".equals(caller) ? caller : "";
            boostAlarmVolumeForCall();
            CallUtil.setSpeakerphone(this, true);
            String greet = greetingTarget.isEmpty()
                    ? "Hello, Rakesh is busy right now and cannot take your call. Please tell me your message, or he will call you back soon."
                    : "Hello " + greetingTarget + ", Rakesh is busy right now and cannot take your call. Please tell me your message, or he will call you back soon.";
            speakCallPrompt(greet, true, false, false);
        }
    }

    private void speakCallPrompt(String text, boolean listenAfter, boolean endCallAfter, boolean isRingingPrompt) {
        if (text == null || text.trim().isEmpty()) {
            if (endCallAfter) CallUtil.endCall(this);
            return;
        }
        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();
        if (jarvisVoicePlayer != null) {
            jarvisVoicePlayer.stop();
        }
        final String prefix = isRingingPrompt ? "vamshi_ring_" : "vamshi_recep_";
        final String utteranceId = prefix + System.currentTimeMillis();
        activeUtteranceId = utteranceId;
        isSpeaking = true;
        restartAfterSpeech = false;
        keepConversationAfterSpeech = false;
        if (!isRingingPrompt) {
            lastReceptionistSpoken = text;
            receptionistListenAfterSpeech = listenAfter;
            receptionistEndAfterSpeech = endCallAfter;
        }
        handler.removeCallbacks(speechTimeoutRunnable);
        handler.postDelayed(speechTimeoutRunnable, 15000);
        speakWithLocalTts(text, utteranceId, true);
    }

    private void handleReceptionistCallerUtterance(String callerText) {
        refreshCallerIdentity("");
        String callerLabel = getDisplayCaller();
        lastCallerCapturedText = callerText;
        lastMissedCallerSummary = callerLabel + " said: " + callerText;

        new Thread(() -> {
            String replyText = "Got it, I will pass your message to Rakesh right away. Have a great day.";
            boolean done = true;
            HttpURLConnection conn = null;
            try {
                URL url = new URL(CALL_RECEPTIONIST_URL);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);

                JSONObject payload = new JSONObject();
                payload.put("callerName", callerLabel);
                payload.put("callerNumber", currentCallerNumber);
                payload.put("callerText", callerText);
                payload.put("turn", receptionistTurn);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
                }

                if (conn.getResponseCode() < 400 && conn.getInputStream() != null) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            sb.append(line);
                        }
                    }
                    JSONObject resp = new JSONObject(sb.toString());
                    String parsedReply = resp.optString("reply", "").trim();
                    if (!parsedReply.isEmpty()) replyText = parsedReply;
                    done = resp.optBoolean("done", true);
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }

            final String finalReply = replyText;
            final boolean finalDone = done || receptionistTurn >= 1;
            handler.post(() -> {
                if (!receptionistSessionActive || !callActiveOffhook) return;
                receptionistTurn++;
                speakCallPrompt(finalReply, !finalDone, finalDone, false);
            });
        }).start();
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
                    () -> speakWithLocalTts(text, utteranceId, false));
        } else {
            speakWithLocalTts(text, utteranceId, false);
        }
    }

    private void speakWithLocalTts(String text, String utteranceId, boolean useCallAlarmStream) {
        if (!activeUtteranceId.equals(utteranceId)) {
            return;
        }
        if (textToSpeech == null || !ttsReady) {
            pendingSpeech = text;
            onSpeechFinished(utteranceId);
            return;
        }
        applyTtsAudioAttributes(useCallAlarmStream);
        Bundle params = null;
        if (useCallAlarmStream) {
            params = new Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM);
        }
        int result = textToSpeech.speak(
                text,
                TextToSpeech.QUEUE_FLUSH,
                params,
                utteranceId);
        if (result != TextToSpeech.SUCCESS) {
            onSpeechFinished(utteranceId);
        }
    }

    @Override
    public void onError(int error) {
        handler.removeCallbacks(listenWatchdogRunnable);

        if (receptionistSessionActive && awaitingReceptionistSpeech && callActiveOffhook) {
            boolean hardwareMicLocked = (error == SpeechRecognizer.ERROR_AUDIO
                    || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    || error == SpeechRecognizer.ERROR_CLIENT);
            if (hardwareMicLocked || receptionistMicRetryCount >= 1) {
                awaitingReceptionistSpeech = false;
                handler.removeCallbacks(receptionistSilenceTimeoutRunnable);
                receptionistMicBlocked = hardwareMicLocked;
                handler.postDelayed(() -> {
                    if (receptionistSessionActive && callActiveOffhook) {
                        speakCallPrompt(
                                "I have noted your call. Rakesh will call you back soon. Goodbye.",
                                false,
                                true,
                                false);
                    }
                }, 1200);
                return;
            }
            receptionistMicRetryCount++;
            scheduleRecreateAndListen(500);
            return;
        }

        boolean allowForceListen = callRinging;
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking) {
            return;
        }

        // Destroy and recreate on recognizer/audio/busy errors so it never gets stuck.
        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                || error == SpeechRecognizer.ERROR_CLIENT
                || error == SpeechRecognizer.ERROR_AUDIO
                || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            scheduleRecreateAndListen(callRinging ? 650 : 1200);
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
        instance = null;
        JarvisScreenProjectionHelper.stop();
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        if (receptionistSessionActive) {
            restoreAlarmVolumeAfterCall();
            CallUtil.setSpeakerphone(this, false);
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
