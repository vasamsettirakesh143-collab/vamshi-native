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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VamshiForegroundService extends Service implements RecognitionListener {

    public static final String ACTION_RESULT_BROADCAST = "com.vamshi.ai.ACTION_RESULT";
    public static final String ACTION_STATE_BROADCAST = "com.vamshi.ai.ACTION_STATE";

    private static final String CHANNEL_ID = "vamshi_service_channel";
    private static final int NOTIFICATION_ID = 1001;
    private static final int HTTP_TIMEOUT_MS = 60000;
    private static final long SPEECH_TIMEOUT_MS = 25000;
    private static final long LISTEN_WATCHDOG_MS = 20000;
    private static final long CONVERSATION_TIMEOUT_MS = 12000;
    private static final int MAX_AGENT_STEPS = 10;

    private static final String BASE_URL = "https://vamshi-backend-y6ja.onrender.com";
    private static final String ASSIST_URL = BASE_URL + "/assist";
    private static final String CHAT_URL = BASE_URL + "/chat";
    private static final String TTS_URL = BASE_URL + "/tts";
    private static final String VISION_URL = BASE_URL + "/vision";
    private static final String CALL_RECEPTIONIST_URL = BASE_URL + "/call-receptionist";
    private static final String AGENT_STEP_URL = BASE_URL + "/agent-step";
    private static final String BRIEFING_URL = BASE_URL + "/briefing";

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
    private boolean hasMicForegroundCap = false;
    private boolean forceCloudRecognizer = false;
    private int consecutiveMicErrors = 0;
    private volatile boolean visionHopInProgress = false;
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

    private volatile boolean agentRunning = false;
    private volatile boolean agentCancelled = false;
    private volatile int agentRunSeq = 0;
    private volatile boolean manualStopRequested = false;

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
        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking || agentRunning || visionHopInProgress) return;
        initSpeechRecognizer();
    };

    private final Runnable visionHopTimeoutRunnable = () -> {
        if (visionHopInProgress) {
            visionHopInProgress = false;
            if (listeningEnabled && !micPausedByUi && !isSpeaking && !agentRunning && speechRecognizer == null) {
                initSpeechRecognizer();
            }
        }
    };

    private final Runnable conversationTimeoutRunnable = () -> {
        if (inConversationMode && !isSpeaking) {
            endConversationMode();
            if (listeningEnabled && !micPausedByUi && !isMediaOrCallActive()) {
                emitOrbState(JarvisOrbView.STATE_IDLE, "Listening for \"Vamshi\"...");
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
            emitOrbState(JarvisOrbView.STATE_IDLE, listeningEnabled ? "Listening for \"Vamshi\"..." : "Ready");
            boolean shouldResume = restartAfterSpeech;
            restartAfterSpeech = false;
            if (shouldResume && listeningEnabled && !micPausedByUi) {
                scheduleRecreateAndListen(500);
            }
        }
    };

    private final Runnable listenWatchdogRunnable = () -> {
        if ((listeningEnabled || callRinging) && !micPausedByUi && !isSpeaking && !agentRunning && !visionHopInProgress && !isMediaOrCallActive()) {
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

        autoReceptionistEnabled = JarvisPrefs.isAutoReceptionistEnabled(this);

        jarvisVoicePlayer = new JarvisVoicePlayer(this, TTS_URL);
        jarvisVoicePlayer.setVoice(JarvisPrefs.getVoiceProfile(this));
        jarvisVoicePlayer.prewarmCommonPhrases();

        jarvisVisionHelper = new JarvisVisionHelper(this, VISION_URL);
        initTextToSpeech();

        VamshiAccessibilityService.tryAutoHealAccessibility(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean hasMic = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;

        String controlExtra = intent != null ? intent.getStringExtra("control") : null;
        if ("stop_service".equals(controlExtra)) {
            manualStopRequested = true;
            visionHopInProgress = false;
            stopAutonomousAgent(false);
            listeningEnabled = false;
            endConversationMode();
            clearListeningCallbacks();
            destroyRecognizerSafely();
            JarvisScreenProjectionHelper.stop();
            if (handler != null) {
                handler.removeCallbacksAndMessages(null);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        manualStopRequested = false;
        if ("stop_screen_share".equals(controlExtra)) {
            JarvisScreenProjectionHelper.stop();
        } else if ("stop_agent".equals(controlExtra)) {
            stopAutonomousAgent(true);
        }

        boolean hasCamera = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        boolean fromActivity = intent != null
                && (intent.getBooleanExtra("from_activity", false)
                || intent.getBooleanExtra("from_chat_ui", false));
        boolean hasIncomingProj = intent != null && intent.hasExtra("media_proj_data");
        boolean keepProjType = hasIncomingProj || JarvisScreenProjectionHelper.isActive();

        String initialStatus = keepProjType
                ? "Screen Eye active • Listening..."
                : (hasMic
                        ? "Listening for \"Vamshi\"..."
                        : "Open app to grant microphone permission");

        Notification notification = buildNotification(initialStatus);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            int baseType;
            if (keepProjType) {
                baseType = hasMic
                        ? (ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            } else {
                baseType = hasMic
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            }
            int primaryType = (hasCamera && fromActivity)
                    ? (baseType | ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                    : baseType;
            boolean micStarted = false;
            try {
                startForeground(NOTIFICATION_ID, notification, primaryType);
                micStarted = hasMic;
            } catch (Exception e) {
                try {
                    startForeground(NOTIFICATION_ID, notification, baseType);
                    micStarted = hasMic;
                } catch (Exception e1) {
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
            }
            hasMicForegroundCap = micStarted;
            if (hasMic && !hasMicForegroundCap) {
                updateNotification("Open Vamshi once to enable background mic");
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
            hasMicForegroundCap = hasMic;
        }

        if (fromActivity && hasMic && !"pause_mic".equals(controlExtra)) {
            micPausedByUi = false;
            consecutiveMicErrors = 0;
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
                emitOrbState(JarvisOrbView.STATE_IDLE, "Screen Eye active • Listening...");
                speak("Screen eye is active, sir. Ask me what is on your screen anytime.", listeningEnabled, false);
            } else {
                emitOrbState(JarvisOrbView.STATE_IDLE, "Screen Eye failed");
                speak("Could not start screen eye. Please tap Screen Eye and choose Entire screen.", listeningEnabled, false);
            }
            return START_STICKY;
        }

        if (controlExtra != null) {
            if ("pause_mic".equals(controlExtra)) {
                micPausedByUi = true;
                visionHopInProgress = false;
                if (handler != null) handler.removeCallbacks(visionHopTimeoutRunnable);
                endConversationMode();
                clearListeningCallbacks();
                destroyRecognizerSafely();
                emitOrbState(JarvisOrbView.STATE_LISTENING, "App mic active");
                return START_STICKY;
            } else if ("resume_mic".equals(controlExtra)) {
                micPausedByUi = false;
                visionHopInProgress = false;
                consecutiveMicErrors = 0;
                if (handler != null) handler.removeCallbacks(visionHopTimeoutRunnable);
                if (hasMic) {
                    listeningEnabled = true;
                    if (!isSpeaking && !agentRunning) {
                        scheduleRecreateAndListen(500);
                    }
                }
                return START_STICKY;
            } else if ("stop_screen_share".equals(controlExtra)) {
                emitOrbState(JarvisOrbView.STATE_IDLE, hasMic ? "Listening for \"Vamshi\"..." : "Ready");
                return START_STICKY;
            } else if ("refresh_prefs".equals(controlExtra)) {
                syncVoicePrefs();
                forceCloudRecognizer = false;
                consecutiveMicErrors = 0;
                if (hasMic && listeningEnabled && !micPausedByUi && !isSpeaking && !agentRunning && !visionHopInProgress) {
                    scheduleRecreateAndListen(250);
                }
                return START_STICKY;
            } else if ("speak_vision_reply".equals(controlExtra)) {
                visionHopInProgress = false;
                if (handler != null) handler.removeCallbacks(visionHopTimeoutRunnable);
                currentActionFromChatUi = false;
                String visionReply = safeExtra(intent, "reply_text").trim();
                if (visionReply.isEmpty()) {
                    visionReply = "I tried looking, but could not get a clear view.";
                }
                speak(visionReply, listeningEnabled, true);
                return START_STICKY;
            } else if ("briefing".equals(controlExtra)) {
                currentActionFromChatUi = intent.getBooleanExtra("from_chat_ui", false);
                fetchAndSpeakBriefing();
                return START_STICKY;
            } else if ("stop_agent".equals(controlExtra)) {
                return START_STICKY;
            }
        }

        if (hasMic && !listeningEnabled) {
            listeningEnabled = true;
            if (!micPausedByUi && !isSpeaking && !agentRunning && !visionHopInProgress) {
                initSpeechRecognizer();
            }
        }

        if (intent != null && intent.hasExtra("call_state")) {
            String callState = safeExtra(intent, "call_state");
            String callNum = safeExtra(intent, "call_number");
            handleIncomingCallState(callState, callNum);
            return START_STICKY;
        }

        if (intent != null && intent.hasExtra("agent_goal")) {
            currentActionFromChatUi = intent.getBooleanExtra("from_chat_ui", false);
            String goal = safeExtra(intent, "agent_goal").trim();
            String firstActionJson = safeExtra(intent, "ai_action_json").trim();
            String promptExtra = safeExtra(intent, "ai_prompt");
            if (!promptExtra.isEmpty()) {
                lastVoiceCommand = promptExtra;
            }
            if (!goal.isEmpty()) {
                runAutonomousAgentLoop(goal, firstActionJson);
                return START_STICKY;
            }
        }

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

        if (hasMic && listeningEnabled && !micPausedByUi && !isSpeaking && !agentRunning && !visionHopInProgress && speechRecognizer == null) {
            initSpeechRecognizer();
        }

        return START_STICKY;
    }

    private void syncVoicePrefs() {
        String profile = JarvisPrefs.getVoiceProfile(this);
        if (jarvisVoicePlayer != null) {
            jarvisVoicePlayer.setVoice(profile);
        }
        autoReceptionistEnabled = JarvisPrefs.isAutoReceptionistEnabled(this);
        applyLocalTtsLocaleForText("");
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

    private boolean ensureCameraForegroundType() {
        boolean hasCamera = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (!hasCamera) return false;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true;
        boolean hasMic = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean keepProjType = JarvisScreenProjectionHelper.isActive();
        int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                | ((hasMic && hasMicForegroundCap) ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0)
                | (keepProjType ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0);
        try {
            String status = (lastNotificationText != null && !lastNotificationText.isEmpty())
                    ? lastNotificationText
                    : "Looking through camera...";
            startForeground(NOTIFICATION_ID, buildNotification(status), types);
            return true;
        } catch (Exception e) {
            android.util.Log.w("VamshiForeground", "Could not promote camera FGS type: " + e.getMessage());
            return false;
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

    private void emitOrbState(String orbState, String statusText) {
        if (statusText != null) {
            updateNotification(statusText);
        }
        try {
            Intent b = new Intent(ACTION_STATE_BROADCAST);
            b.setPackage(getPackageName());
            b.putExtra("orb_state", orbState != null ? orbState : JarvisOrbView.STATE_IDLE);
            if (statusText != null) {
                b.putExtra("status_text", statusText);
            }
            sendBroadcast(b);
        } catch (Exception ignored) {}
    }

    private void initTextToSpeech() {
        ttsReady = false;
        textToSpeech = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS || textToSpeech == null) {
                return;
            }
            applyLocalTtsLocaleForText("");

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

    private void applyLocalTtsLocaleForText(String text) {
        if (textToSpeech == null) return;
        boolean hasTeluguScript = text != null && text.matches(".*[\\u0C00-\\u0C7F].*");
        String profile = JarvisPrefs.getVoiceProfile(this);
        boolean wantTelugu = hasTeluguScript || profile.startsWith("telugu") || "te".equals(JarvisPrefs.getLanguagePref(this));

        try {
            if (wantTelugu) {
                Locale te = new Locale("te", "IN");
                int res = textToSpeech.setLanguage(te);
                if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                    selectVoiceByPrefix("te", profile.contains("female"));
                    textToSpeech.setPitch(profile.contains("female") ? 1.05f : 0.92f);
                    textToSpeech.setSpeechRate(0.98f);
                    return;
                }
            }

            if ("indian".equals(profile)) {
                Locale enIn = new Locale("en", "IN");
                int res = textToSpeech.setLanguage(enIn);
                if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                    selectVoiceByPrefix("en-in", false);
                    textToSpeech.setPitch(0.95f);
                    textToSpeech.setSpeechRate(1.0f);
                    return;
                }
            }

            textToSpeech.setLanguage(Locale.UK);
            boolean maleSet = selectMaleEnglishVoice();
            textToSpeech.setPitch(maleSet ? 0.96f : 0.85f);
            textToSpeech.setSpeechRate(1.0f);
        } catch (Exception ignored) {}
    }

    private void selectVoiceByPrefix(String prefix, boolean preferFemale) {
        try {
            Set<Voice> voices = textToSpeech.getVoices();
            if (voices == null) return;
            for (Voice voice : voices) {
                String name = voice.getName().toLowerCase(Locale.US);
                if (!name.startsWith(prefix)) continue;
                boolean isFemale = name.contains("female") || name.contains("f00") || name.contains("te-in-x-tei");
                if (preferFemale == isFemale) {
                    textToSpeech.setVoice(voice);
                    return;
                }
            }
        } catch (Exception ignored) {}
    }

    private boolean selectMaleEnglishVoice() {
        try {
            Set<Voice> voices = textToSpeech.getVoices();
            if (voices == null) return false;
            String[] malePatterns = {
                    "en-gb-x-rjs",
                    "en-gb-x-gbd",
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
                        return true;
                    }
                }
            }
            for (Voice voice : voices) {
                String name = voice.getName().toLowerCase(Locale.US);
                boolean isFemaleName = name.contains("female")
                        || name.contains("woman")
                        || name.contains("kal")
                        || name.contains("heather")
                        || name.contains("susan");
                if (name.startsWith("en") && !isFemaleName) {
                    textToSpeech.setVoice(voice);
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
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
        if (!agentRunning) {
            emitOrbState(JarvisOrbView.STATE_IDLE,
                    inConversationMode ? "In conversation..." : (listeningEnabled ? "Listening for \"Vamshi\"..." : "Ready"));
        }
        if (restartAfterSpeech && !agentRunning) {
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
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking || agentRunning || visionHopInProgress) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasMicForegroundCap) {
            emitOrbState(JarvisOrbView.STATE_IDLE, "Open Vamshi once to enable background mic");
            return;
        }
        if (!VamshiAccessibilityService.isRunning()) {
            VamshiAccessibilityService.tryAutoHealAccessibility(this);
        }
        boolean useOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && !forceCloudRecognizer
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(this);
        if (!useOnDevice && !SpeechRecognizer.isRecognitionAvailable(this)) {
            emitOrbState(JarvisOrbView.STATE_IDLE, "Speech recognition unavailable");
            return;
        }
        if (isMediaOrCallActive()) {
            emitOrbState(JarvisOrbView.STATE_IDLE, "Paused while media plays");
            scheduleRecreateAndListen(2000);
            return;
        }
        try {
            if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    speechRecognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
                } catch (Exception onDevErr) {
                    forceCloudRecognizer = true;
                    if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                        emitOrbState(JarvisOrbView.STATE_IDLE, "Speech recognition unavailable");
                        return;
                    }
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
                }
            } else {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            }
            speechRecognizer.setRecognitionListener(this);
            startListening();
        } catch (Exception ignored) {
            consecutiveMicErrors++;
            scheduleRecreateAndListen(Math.min(5000L, 1200L + (consecutiveMicErrors * 600L)));
        }
    }

    private boolean isMediaOrCallActive() {
        if (audioManager == null) return false;
        if (receptionistSessionActive && awaitingReceptionistSpeech) {
            return false;
        }
        if (callRinging) {
            return false;
        }
        if (audioManager.isMusicActive()) {
            return true;
        }
        return callActiveOffhook || audioManager.getMode() == AudioManager.MODE_IN_CALL;
    }

    private void startListening() {
        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking || agentRunning || visionHopInProgress) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasMicForegroundCap) {
            emitOrbState(JarvisOrbView.STATE_IDLE, "Open Vamshi once to enable background mic");
            return;
        }
        if (isMediaOrCallActive()) {
            emitOrbState(JarvisOrbView.STATE_IDLE, "Paused while media plays");
            scheduleListening(2000);
            return;
        }
        if (speechRecognizer == null) {
            initSpeechRecognizer();
            return;
        }
        try {
            String sttLang = JarvisPrefs.getSttLanguage(this);
            Intent recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            recognizerIntent.putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, sttLang);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, sttLang);
            recognizerIntent.putExtra(
                    RecognizerIntent.EXTRA_CALLING_PACKAGE,
                    getPackageName());
            recognizerIntent.putExtra(
                    "android.speech.extra.SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS",
                    1500);
            recognizerIntent.putExtra(
                    "android.speech.extra.SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS",
                    1200);

            if (inConversationMode) {
                emitOrbState(JarvisOrbView.STATE_LISTENING, "In conversation... (say \"stop\" to end)");
                handler.removeCallbacks(conversationTimeoutRunnable);
                handler.postDelayed(conversationTimeoutRunnable, CONVERSATION_TIMEOUT_MS);
            } else {
                emitOrbState(JarvisOrbView.STATE_IDLE, "Listening for \"Vamshi\"...");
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
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking || agentRunning) return;
        handler.removeCallbacks(startListeningRunnable);
        handler.postDelayed(startListeningRunnable, delayMillis);
    }

    private void scheduleRecreateAndListen(long delayMillis) {
        boolean allowForceListen = callRinging || (receptionistSessionActive && awaitingReceptionistSpeech);
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking || agentRunning) return;
        clearListeningCallbacks();
        handler.postDelayed(recreateAndListenRunnable, delayMillis);
    }

    private void restartListeningSoon() {
        scheduleListening(500);
    }

    @Override
    public void onResults(Bundle results) {
        handler.removeCallbacks(listenWatchdogRunnable);
        consecutiveMicErrors = 0;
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
            handleWhatsAppCommand("send whatsapp to " + primaryRaw);
            return;
        }
        if (awaitingCallName) {
            awaitingCallName = false;
            handleCallCommand(primaryRaw);
            return;
        }
        if (awaitingFollowUp) {
            awaitingFollowUp = false;
            handleCommand(primaryRaw);
            return;
        }

        String wakeHeardRaw = null;
        String wakeMatchedLower = null;
        for (String candidate : matches) {
            if (candidate == null) continue;
            String lower = candidate.toLowerCase(Locale.US).trim();
            if (lower.contains("vamshi") || lower.contains("vamsi")
                    || lower.contains("wamsi") || lower.contains("jarvis")
                    || candidate.contains("వంశీ")) {
                wakeHeardRaw = candidate.trim();
                wakeMatchedLower = lower;
                break;
            }
        }

        if (wakeHeardRaw != null && wakeMatchedLower != null) {
            handler.removeCallbacks(conversationTimeoutRunnable);
            JarvisSoundHelper.playWakeChime();
            String command = wakeHeardRaw
                    .replaceAll("(?i)\\b(?:hey\\s+)?(?:vamshi|vamsi|wamsi|jarvis)\\b", "")
                    .replace("వంశీ", "")
                    .replaceAll("^[\\s,.:!?-]+", "")
                    .trim();
            if (command.isEmpty()) {
                awaitingFollowUp = true;
                speak("Yes, sir?", listeningEnabled, true);
                return;
            }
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
            handleCommand(primaryRaw);
            return;
        }

        restartListeningSoon();
    }

private void searchYouTube(String query) {
        if (!VamshiAccessibilityService.isRunning()) {
            VamshiAccessibilityService.tryAutoHealAccessibility(this);
        }
        if (!VamshiAccessibilityService.isRunning()) {
            speak("Please enable the Vamshi accessibility service first.");
            return;
        }
        JarvisSoundHelper.playActionChime();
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
        if (command.equalsIgnoreCase("debug screen") || command.equalsIgnoreCase("debug youtube")) {
            speak(VamshiAccessibilityService.debugCurrentScreen());
            return;
        }
        if (command.equalsIgnoreCase("stop agent") || command.equalsIgnoreCase("cancel task")) {
            stopAutonomousAgent(true);
            return;
        }
        askAINative(command);
    }
    private void handleWhatsAppCommand(String command) {
        String text = command == null ? "" : command.trim();
        String lower = text.toLowerCase(Locale.US);
        boolean hasTarget = lower.matches(".*\\b(?:to|with)\\s+.+")
                || lower.matches("^whatsapp\\s+.+");

        if (!hasTarget) {
            if (lower.startsWith("open whatsapp") || lower.equals("whatsapp")) {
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
                "(?i)send\\s+whatsapp(?:\\s+message)?\\s+to\\s+(.+?)\\s+(?:saying|telling|that)\\s+(.+)")
                .matcher(text);
        if (m.find()) {
            contactName = m.group(1).trim();
            message = m.group(2).trim();
        }

        if (contactName == null) {
            m = Pattern.compile("(?i)send\\s+whatsapp(?:\\s+message)?\\s+to\\s+(.+)").matcher(text);
            if (m.find()) {
                String rest = m.group(1).trim();
                String[] parts = rest.split("(?i)\\s+(?:saying|that)\\s+", 2);
                if (parts.length == 2) {
                    contactName = parts[0].trim();
                    message = parts[1].trim();
                } else {
                    String[] words = rest.split("\\s+", 2);
                    if (words.length == 2) {
                        contactName = words[0].trim();
                        message = words[1].trim();
                    } else {
                        contactName = rest;
                        message = "";
                        openChatOnly = true;
                    }
                }
            }
        }

        if (contactName == null) {
            m = Pattern.compile("(?i)tell\\s+(.+?)\\s+on\\s+whatsapp\\s+(?:that\\s+)?(.+)").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = m.group(2).trim();
            }
        }

        if (contactName == null) {
            m = Pattern.compile("(?i)^whatsapp\\s+(.+?)\\s+(?:saying|that)\\s+(.+)").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = m.group(2).trim();
            }
        }

        if (contactName == null) {
            m = Pattern.compile("(?i)(?:open|start)\\s+whatsapp\\s+chat\\s+with\\s+(.+)").matcher(text);
            if (m.find()) {
                contactName = m.group(1).trim();
                message = "";
                openChatOnly = true;
            }
        }

        if (contactName == null) {
            m = Pattern.compile("(?i)^whatsapp\\s+(.+)$").matcher(text);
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

        contactName = contactName.replaceAll("(?i)\\s+(?:app|please|now)$", "").trim();

        if (openChatOnly || message == null || message.isEmpty()) {
            openWhatsAppChat(contactName);
            return;
        }

        sendWhatsAppToContact(contactName, message);
    }

    private void sendWhatsAppToContact(String spokenName, String message) {
        String cleanName = spokenName == null ? "" : spokenName.trim();
        String cleanMsg = message == null ? "" : message.trim();
        if (!VamshiAccessibilityService.isRunning()) {
            VamshiAccessibilityService.tryAutoHealAccessibility(this);
        }
        boolean hasContactsPermission = ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_CONTACTS)
                == PackageManager.PERMISSION_GRANTED;

        if (!hasContactsPermission) {
            if (!cleanMsg.isEmpty() && !cleanName.isEmpty() && VamshiAccessibilityService.isRunning()) {
                runAutonomousAgentLoop("Open WhatsApp, search for " + cleanName + ", and send message: " + cleanMsg, "");
                return;
            }
            emitActionOutput("I don't have contacts permission yet. Please open the app and grant the contacts permission.", true);
            return;
        }

        try {
            ContactLookupUtil.Contact contact =
                    ContactLookupUtil.findBestMatch(this, cleanName);
            if (contact == null) {
                if (!cleanMsg.isEmpty() && !cleanName.isEmpty() && VamshiAccessibilityService.isRunning()) {
                    runAutonomousAgentLoop("Open WhatsApp, search for " + cleanName + ", and send message: " + cleanMsg, "");
                    return;
                }
                emitActionOutput("I could not find a contact named " + cleanName, true);
                return;
            }

            String digits = contact.number.replaceAll("[^0-9]", "");
            if (digits.isEmpty()) {
                emitActionOutput(contact.name + " has no usable phone number.", true);
                return;
            }

            if (digits.length() == 10) {
                digits = "91" + digits;
            }

            String encodedText = Uri.encode(cleanMsg);
            Context starter = (!android.provider.Settings.canDrawOverlays(this)
                    && VamshiAccessibilityService.getInstance() != null)
                    ? VamshiAccessibilityService.getInstance()
                    : this;
            boolean launched = false;

            try {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setData(Uri.parse("https://wa.me/" + digits + "?text=" + encodedText));
                intent.setPackage("com.whatsapp");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                starter.startActivity(intent);
                launched = true;
            } catch (Exception ignored) {}

            if (!launched) {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setData(Uri.parse("https://wa.me/" + digits + "?text=" + encodedText));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    starter.startActivity(intent);
                    launched = true;
                } catch (Exception ignored) {}
            }

            if (!launched) {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setData(Uri.parse("whatsapp://send?phone=" + digits + "&text=" + encodedText));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    starter.startActivity(intent);
                    launched = true;
                } catch (Exception ignored) {}
            }

            if (!launched) {
                emitActionOutput("Sorry, I could not open WhatsApp.", true);
                return;
            }

            if (!cleanMsg.isEmpty() && VamshiAccessibilityService.isRunning()) {
                autoClickWhatsAppSend(contact.name);
            } else {
                speakWhatsAppConfirmation(contact.name);
            }
        } catch (Exception e) {
            emitActionOutput("WhatsApp error: " + e.getClass().getSimpleName(), true);
        }
    }

    private void autoClickWhatsAppSend(final String contactName) {
        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();
        emitOrbState(JarvisOrbView.STATE_ACTING, "Sending WhatsApp to " + contactName + "...");
        new Thread(() -> {
            boolean sent = false;
            try {
                long deadline = System.currentTimeMillis() + 5500L;
                boolean inWhatsApp = false;
                while (System.currentTimeMillis() < deadline) {
                    String pkg = VamshiAccessibilityService.getForegroundPackage();
                    if ("com.whatsapp".equals(pkg) || "com.whatsapp.w4b".equals(pkg)) {
                        inWhatsApp = true;
                        break;
                    }
                    Thread.sleep(250L);
                }
                if (inWhatsApp) {
                    Thread.sleep(650L);
                    for (int attempt = 0; attempt < 4; attempt++) {
                        if (VamshiAccessibilityService.clickWhatsAppSend()) {
                            sent = true;
                            break;
                        }
                        Thread.sleep(450L);
                    }
                }
            } catch (InterruptedException ignored) {}
            final boolean wasSent = sent;
            handler.post(() -> {
                if (wasSent) {
                    JarvisSoundHelper.playDoneChime();
                    emitActionOutput("Sent your WhatsApp message to " + contactName + ", sir.", true);
                } else {
                    speakWhatsAppConfirmation(contactName);
                }
            });
        }, "vamshi-wa-send").start();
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

    private boolean launchAppInternal(String spokenAppName) {
        if (spokenAppName == null || spokenAppName.trim().isEmpty()) return false;
        AppLauncherUtil.AppEntry match = AppLauncherUtil.findBestMatch(this, spokenAppName);
        if (match == null) return false;
        return VamshiAccessibilityService.isRunning()
                ? VamshiAccessibilityService.launchApp(match.packageName)
                : AppLauncherUtil.launch(this, match.packageName);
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
                JarvisSoundHelper.playActionChime();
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

        boolean camReady = ensureCameraForegroundType();
        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();
        emitOrbState(JarvisOrbView.STATE_THINKING, saveAsMyFace ? "Scanning your face..." : "Looking...");
        if (!camReady) {
            launchBackgroundCameraHop(prompt, useFrontCamera, saveAsMyFace);
            return;
        }

        jarvisVisionHelper.captureAndAsk(prompt, useFrontCamera, saveAsMyFace, reply -> {
            String spoken = (reply != null && !reply.trim().isEmpty())
                    ? reply
                    : "I tried looking, but could not get a clear view.";
            speak(spoken, listeningEnabled, true);
        });
    }

    private void launchBackgroundCameraHop(String prompt, boolean useFrontCamera, boolean saveAsMyFace) {
        visionHopInProgress = true;
        handler.removeCallbacks(visionHopTimeoutRunnable);
        handler.postDelayed(visionHopTimeoutRunnable, 30000L);
        try {
            Intent hop = new Intent(this, MainActivity.class);
            hop.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            hop.putExtra("bg_vision_hop", true);
            hop.putExtra("bg_vision_prompt", prompt != null ? prompt : "");
            hop.putExtra("bg_vision_front", useFrontCamera);
            hop.putExtra("bg_vision_save_face", saveAsMyFace);
            Context starter = (!android.provider.Settings.canDrawOverlays(this)
                    && VamshiAccessibilityService.getInstance() != null)
                    ? VamshiAccessibilityService.getInstance()
                    : this;
            starter.startActivity(hop);
        } catch (Exception e) {
            visionHopInProgress = false;
            handler.removeCallbacks(visionHopTimeoutRunnable);
            android.util.Log.w("VamshiForeground", "Background camera hop failed: " + e.getMessage());
            speak("Android blocked background camera access. Please open Vamshi once and ask again, sir.",
                    listeningEnabled, true);
        }
    }

    private void handleScreenQuery(String command) {
        if (!VamshiAccessibilityService.isRunning()) {
            VamshiAccessibilityService.tryAutoHealAccessibility(this);
        }
        if (!JarvisScreenProjectionHelper.isActive() && !VamshiAccessibilityService.isRunning()) {
            speak("Open the Vamshi app and tap Screen Eye or Accessibility once so I can see your screen.");
            return;
        }
        handler.removeCallbacks(conversationTimeoutRunnable);
        clearListeningCallbacks();
        destroyRecognizerSafely();
        emitOrbState(JarvisOrbView.STATE_THINKING, "Looking at screen...");
        JarvisScreenHelper.captureAndAsk(
                this,
                VamshiAccessibilityService.getInstance(),
                command,
                VISION_URL,
                CHAT_URL,
                reply -> {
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
        if (uiHints.length() > 600) uiHints = uiHints.substring(0, 600);
        return "screenEye=" + screenEye
                + ", accessibility=" + accessibility
                + ", cameraPermission=" + camGranted
                + ", storageAccess=" + storageAccess
                + ", writeSettings=" + writeSettings
                + ", voiceProfile=" + JarvisPrefs.getVoiceProfile(this)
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
        emitOrbState(JarvisOrbView.STATE_THINKING, "Reading data...");
        String followPrompt = "Rakesh asked: \"" + lastVoiceCommand + "\"\n\n"
                + contextPayload
                + "\n\nAnswer Rakesh naturally in 1 to 3 concise spoken sentences (zero markdown or emojis).";
        askBackend(CHAT_URL, followPrompt, false);
    }

    private void fetchAndSpeakBriefing() {
        clearListeningCallbacks();
        destroyRecognizerSafely();
        emitOrbState(JarvisOrbView.STATE_THINKING, "Preparing JARVIS briefing...");
        new Thread(() -> {
            String reply = "I could not reach my servers for a briefing right now, sir.";
            HttpURLConnection conn = null;
            try {
                URL url = new URL(BRIEFING_URL);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setDoOutput(true);
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);

                JSONObject body = new JSONObject();
                body.put("phoneState", buildPhoneState());
                body.put("notifications", VamshiNotificationListenerService.getRecentNotificationsSummary());
                body.put("languagePref", JarvisPrefs.getLanguagePref(this));

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }

                int code = conn.getResponseCode();
                InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                StringBuilder sb = new StringBuilder();
                if (stream != null) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                }
                if (code < 400 && sb.length() > 0) {
                    JSONObject json = new JSONObject(sb.toString());
                    String r = extractReply(json);
                    if (r != null && !r.trim().isEmpty()) {
                        reply = r.trim();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }

            final String finalReply = reply;
            handler.post(() -> {
                JarvisSoundHelper.playActionChime();
                emitActionOutput(finalReply, true);
            });
        }, "vamshi-briefing").start();
    }
    private void stopAutonomousAgent(boolean speakStatus) {
        agentRunSeq++;
        agentCancelled = true;
        agentRunning = false;
        JarvisOverlayHelper.hide();
        if (speakStatus) {
            JarvisSoundHelper.playErrorChime();
            emitOrbState(JarvisOrbView.STATE_IDLE, "Task stopped");
            emitActionOutput("Stopped, sir.", true);
        }
    }

    private String captureAgentScreenshotBase64() {
        final String[] resultHolder = new String[]{null};
        final CountDownLatch latch = new CountDownLatch(1);
        JarvisScreenHelper.captureBase64ForAgent(this, base64 -> {
            resultHolder[0] = base64;
            latch.countDown();
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
        return resultHolder[0];
    }

    private void waitForAppLaunchSettle(int runId, String prevFgPkg, long maxWaitMs) {
        long start = System.currentTimeMillis();
        String selfPkg = getPackageName();
        while ((System.currentTimeMillis() - start) < maxWaitMs) {
            if (agentCancelled || runId != agentRunSeq) return;
            String cur = VamshiAccessibilityService.getForegroundPackage();
            boolean outsideSelf = !cur.isEmpty() && !selfPkg.equals(cur);
            boolean pkgChanged = prevFgPkg != null && !prevFgPkg.isEmpty() && !prevFgPkg.equals(cur);
            if (outsideSelf && (selfPkg.equals(prevFgPkg) || pkgChanged || prevFgPkg == null || prevFgPkg.isEmpty())) {
                try {
                    Thread.sleep(550);
                } catch (InterruptedException ignored) {}
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                return;
            }
        }
    }

    private boolean isStepFailureOutcome(String outcome) {
        if (outcome == null) return true;
        String lower = outcome.toLowerCase(Locale.US);
        return lower.contains("not found")
                || lower.contains("failed")
                || lower.contains("no active input")
                || lower.contains("could not")
                || lower.contains("unsupported")
                || lower.contains("missing")
                || lower.contains("error")
                || lower.contains("unavailable")
                || lower.contains("permission");
    }

    private void runAutonomousAgentLoop(final String goal, final String initialActionJson) {
        if (!VamshiAccessibilityService.isRunning()) {
            VamshiAccessibilityService.tryAutoHealAccessibility(this);
        }
        if (!VamshiAccessibilityService.isRunning()) {
            emitActionOutput("Accessibility is turned off, so I cannot touch inside apps yet. Open Vamshi and tap Access to enable it.", true);
            return;
        }
        final int runId = ++agentRunSeq;
        agentRunning = true;
        agentCancelled = false;
        endConversationMode();
        clearListeningCallbacks();
        destroyRecognizerSafely();

        JarvisSoundHelper.playActionChime();
        emitOrbState(JarvisOrbView.STATE_ACTING, "Agent: " + goal);
        JarvisOverlayHelper.show(this, "JARVIS: " + goal, () -> stopAutonomousAgent(true));

        new Thread(() -> {
            JSONArray history = new JSONArray();
            String finalReply = null;
            boolean succeeded = false;
            boolean lastStepFailed = false;
            int nullActionCount = 0;

            try {
                if (initialActionJson != null && !initialActionJson.isEmpty()
                        && !agentCancelled && runId == agentRunSeq) {
                    try {
                        JSONObject initAct = new JSONObject(initialActionJson);
                        String initType = initAct.optString("type", "");
                        if (!initType.isEmpty() && !"done".equals(initType) && !"fail".equals(initType)) {
                            String fgBefore = VamshiAccessibilityService.getForegroundPackage();
                            String stepOutcome = executeAgentStepAction(initAct);
                            lastStepFailed = isStepFailureOutcome(stepOutcome);
                            history.put("Initial " + initAct.toString() + " => " + stepOutcome);
                            if ("youtube_search".equals(initType)) {
                                waitForAppLaunchSettle(runId, fgBefore, 3500L);
                                Thread.sleep(1600);
                            } else if ("open_app".equals(initType)
                                    || "open_url".equals(initType)) {
                                waitForAppLaunchSettle(runId, fgBefore, 3200L);
                            } else {
                                Thread.sleep(900);
                            }
                        }
                    } catch (Exception ignored) {}
                }

                for (int step = 1; step <= MAX_AGENT_STEPS && !agentCancelled && runId == agentRunSeq; step++) {
                    String fgPkg = VamshiAccessibilityService.getForegroundPackage();
                    String uiTree = VamshiAccessibilityService.extractInteractiveSummary();
                    String screenText = JarvisScreenHelper.extractAllScreenText(VamshiAccessibilityService.getInstance());
                    int[] dims = VamshiAccessibilityService.getScreenDimensions();
                    String screenshotB64 = null;

                    if (uiTree.length() < 160 || lastStepFailed) {
                        screenshotB64 = captureAgentScreenshotBase64();
                    }

                    JSONObject payload = new JSONObject();
                    payload.put("goal", goal);
                    payload.put("step", step);
                    payload.put("maxSteps", MAX_AGENT_STEPS);
                    payload.put("history", history);
                    payload.put("fgPackage", fgPkg);
                    payload.put("uiTree", uiTree);
                    payload.put("screenText", screenText);
                    if (dims != null && dims.length == 2) {
                        payload.put("screenWidth", dims[0]);
                        payload.put("screenHeight", dims[1]);
                    }
                    payload.put("languagePref", JarvisPrefs.getLanguagePref(this));
                    if (screenshotB64 != null && !screenshotB64.isEmpty()) {
                        payload.put("image", screenshotB64);
                    }

                    JarvisOverlayHelper.update(this, "Step " + step + "/" + MAX_AGENT_STEPS + ": Thinking...");

                    String respStr = postJsonSync(AGENT_STEP_URL, payload);
                    if (agentCancelled || runId != agentRunSeq) break;

                    if (respStr == null || respStr.isEmpty()) {
                        finalReply = "Lost connection to brain mid-task, sir.";
                        break;
                    }

                    JSONObject resp = new JSONObject(respStr);
                    boolean done = resp.optBoolean("done", false);
                    String thought = resp.optString("thought", "").trim();
                    String reply = resp.optString("reply", "").trim();
                    JSONObject action = resp.optJSONObject("action");

                    if (!thought.isEmpty()) {
                        JarvisOverlayHelper.update(this, "Step " + step + ": " + thought);
                    }

                    if (done) {
                        succeeded = true;
                        finalReply = !reply.isEmpty() ? reply : "Done, sir.";
                        break;
                    }
                    if (action == null) {
                        nullActionCount++;
                        if (nullActionCount == 1) {
                            lastStepFailed = true;
                            history.put("Step " + step + ": Planner returned empty action; waited 1s");
                            Thread.sleep(1000);
                            continue;
                        }
                        succeeded = false;
                        finalReply = !reply.isEmpty()
                                ? reply
                                : "I could not figure out the next tap on this screen, sir.";
                        break;
                    }
                    nullActionCount = 0;

                    String actType = action.optString("type", "");
                    if ("done".equals(actType)) {
                        succeeded = true;
                        finalReply = !reply.isEmpty() ? reply : "Done, sir.";
                        break;
                    }
                    if ("fail".equals(actType)) {
                        succeeded = false;
                        finalReply = !reply.isEmpty() ? reply : "Could not complete that on this screen, sir.";
                        break;
                    }

                    String fgBefore = VamshiAccessibilityService.getForegroundPackage();
                    String outcome = executeAgentStepAction(action);
                    lastStepFailed = isStepFailureOutcome(outcome);
                    history.put("Step " + step + ": " + action.toString() + " => " + outcome);

                    if ("youtube_search".equals(actType)) {
                        waitForAppLaunchSettle(runId, fgBefore, 3500L);
                        Thread.sleep(1600);
                    } else if ("open_app".equals(actType) || "open_url".equals(actType)) {
                        waitForAppLaunchSettle(runId, fgBefore, 3200L);
                    } else if ("youtube_play_first".equals(actType)) {
                        Thread.sleep(1800);
                    } else if ("wait".equals(actType)) {
                        long waitMs = Math.min(3500, Math.max(500, action.optLong("ms", 1400)));
                        Thread.sleep(waitMs);
                    } else if ("type_text".equals(actType) || "tap_text".equals(actType) || "tap_xy".equals(actType)) {
                        Thread.sleep(1350);
                    } else {
                        Thread.sleep(1100);
                    }
                }
            } catch (Exception e) {
                finalReply = "Agent error: " + e.getClass().getSimpleName();
            } finally {
                boolean isCurrentRun = (runId == agentRunSeq);
                boolean wasCancelled = agentCancelled || !isCurrentRun;
                if (isCurrentRun) {
                    agentRunning = false;
                    JarvisOverlayHelper.hide();
                }
                if (!wasCancelled) {
                    final String outText = (finalReply != null && !finalReply.isEmpty())
                            ? finalReply
                            : (succeeded
                                    ? "Done, sir."
                                    : "I could not finish the whole task automatically, sir. Stopped on the current screen.");
                    final boolean okChime = succeeded;
                    handler.post(() -> {
                        if (okChime) {
                            JarvisSoundHelper.playDoneChime();
                        } else {
                            JarvisSoundHelper.playErrorChime();
                        }
                        emitActionOutput(outText, true);
                    });
                }
            }
        }, "vamshi-agent-loop").start();
    }

    private String executeAgentStepAction(JSONObject action) {
        String type = action.optString("type", "");
        switch (type) {
            case "open_app": {
                String app = action.optString("app", "").trim();
                boolean ok = launchAppInternal(app);
                return ok ? ("Opened " + app) : ("Could not find/open " + app);
            }
            case "tap_text": {
                String txt = action.optString("text", "").trim();
                boolean ok = VamshiAccessibilityService.clickText(txt);
                return ok ? ("Clicked '" + txt + "'") : ("Text '" + txt + "' not found");
            }
            case "tap_xy": {
                int x = action.optInt("x", -1);
                int y = action.optInt("y", -1);
                boolean ok = VamshiAccessibilityService.tapXY(x, y);
                return ok ? ("Tapped (" + x + "," + y + ")") : ("Tap failed at (" + x + "," + y + ")");
            }
            case "type_text": {
                String txt = action.optString("text", "");
                int x = action.optInt("x", -1);
                int y = action.optInt("y", -1);
                boolean submit = action.optBoolean("submit", true);
                boolean ok = VamshiAccessibilityService.typeText(txt, x, y, submit);
                return ok ? ("Typed '" + txt + "'") : "No active input field";
            }
            case "scroll_screen": {
                String dir = action.optString("direction", "down").trim();
                boolean ok = VamshiAccessibilityService.scrollScreen(dir);
                return ok ? ("Scrolled " + dir) : ("Could not scroll " + dir);
            }
            case "go_back": {
                return DeviceControlHelper.goBack();
            }
            case "go_home": {
                return DeviceControlHelper.goHome(this);
            }
            case "wait": {
                return "Waited";
            }
            case "youtube_search": {
                String q = action.optString("query", "").trim();
                boolean ok = VamshiAccessibilityService.searchYouTube(q);
            return ok ? ("Searched YouTube for " + q) : "YouTube search failed";
            }
            case "youtube_play_first": {
                boolean ok = VamshiAccessibilityService.playFirstYouTubeVideo();
                return ok ? "Clicked first YouTube video result" : "Could not find playable YouTube video on screen";
            }
            case "change_setting": {
                String sName = action.optString("setting", "").trim();
                String sVal = action.optString("value", "").trim();
                return DeviceControlHelper.changeSetting(this, sName, sVal);
            }
            case "open_url": {
                String u = action.optString("url", "").trim();
                return DeviceControlHelper.openUrl(this, u);
            }
            case "flashlight": {
                boolean on = !"off".equalsIgnoreCase(action.optString("state", "on"));
                return DeviceControlHelper.setFlashlight(this, on);
            }
            case "volume": {
                return DeviceControlHelper.adjustVolume(this, action.optString("direction", "up"));
            }
            case "battery": {
                return DeviceControlHelper.getBatteryStatus(this);
            }
            case "alarm": {
                return DeviceControlHelper.setAlarm(
                        this,
                        action.optInt("hour", -1),
                        action.optInt("minute", 0),
                        action.optString("label", ""));
            }
            case "timer": {
                return DeviceControlHelper.setTimer(
                        this,
                        action.optInt("seconds", 0),
                        action.optString("label", ""));
            }
            case "screenshot": {
                return DeviceControlHelper.takeScreenshot();
            }
            case "create_file": {
                return FileControlHelper.createOrWriteFile(
                        this,
                        action.optString("path", "").trim(),
                        action.optString("content", ""),
                        action.optBoolean("append", false));
            }
            case "read_file": {
                return FileControlHelper.readFile(this, action.optString("path", "").trim());
            }
            case "list_files": {
                return FileControlHelper.listFiles(this, action.optString("path", "").trim());
            }
            case "search_files": {
                return FileControlHelper.searchFiles(
                        this,
                        action.optString("query", "").trim(),
                        action.optString("path", "").trim());
            }
            case "delete_file": {
                return FileControlHelper.deleteFile(this, action.optString("path", "").trim());
            }
            default:
                return "Unsupported step type: " + type;
        }
    }

    private String postJsonSync(String endpointUrl, JSONObject body) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (stream == null) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void askAINative(String message) {
        currentActionFromChatUi = false;
        lastVoiceCommand = message != null ? message : "";
        emitOrbState(JarvisOrbView.STATE_THINKING, "Thinking...");
        askBackend(ASSIST_URL, message, true);
    }

private void askBackend(String endpointUrl, String message, boolean allowActions) {
        new Thread(() -> {
            String actionJson = null;
            String agentGoal = "";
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
                body.put("languagePref", JarvisPrefs.getLanguagePref(this));
                if (allowActions) {
                    body.put("capabilities", "full_agent_v3");
                    body.put("phoneState", buildPhoneState());
                    body.put("notifications", VamshiNotificationListenerService.getRecentNotificationsSummary());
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
                    String parsedErr = null;
                    if (!rawBody.isEmpty()) {
                        try {
                            JSONObject errJson = new JSONObject(rawBody);
                            String r = extractReply(errJson);
                            if (r != null && !r.trim().isEmpty() && !"Sorry, I could not get a reply.".equals(r.trim())) {
                                parsedErr = r.trim();
                            }
                        } catch (Exception ignored) {}
                    }
                    reply = parsedErr != null ? parsedErr : ("Backend returned error code " + statusCode);
                } else if (!rawBody.isEmpty()) {
                    JSONObject respJson = new JSONObject(rawBody);
                    agentGoal = respJson.optString("agentGoal", "").trim();
                    if (allowActions && respJson.has("action") && !respJson.isNull("action")) {
                        actionJson = respJson.getJSONObject("action").toString();
                    }
                    if (respJson.has("reply") && !respJson.isNull("reply")) {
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
            final String finalAgentGoal = agentGoal;
            final String finalReply = reply;

            handler.post(() -> {
                if (!finalAgentGoal.isEmpty()) {
                    endConversationMode();
                    runAutonomousAgentLoop(finalAgentGoal, finalAction != null ? finalAction : "");
                } else if (finalAction != null) {
                    endConversationMode();
                    runAiAction(finalAction, finalReply);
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
        runAiAction(actionJson, null);
    }

    private void runAiAction(String actionJson, String fallbackReply) {
        try {
            JSONObject action = new JSONObject(actionJson);
            String type = action.optString("type", "");
            emitOrbState(JarvisOrbView.STATE_ACTING, "Executing " + type + "...");
            switch (type) {
                case "set_voice": {
                    String voice = action.optString("voice", "jarvis").trim().toLowerCase(Locale.US);
                    JarvisPrefs.setVoiceProfile(this, voice);
                    syncVoicePrefs();
                    JarvisSoundHelper.playDoneChime();
                    if (voice.startsWith("telugu")) {
                        emitActionOutput("సరే సార్, నేను ఇకపై తెలుగులో మాట్లాడతాను.", true);
                    } else if ("indian".equals(voice)) {
                        emitActionOutput("Switched to Indian English voice, sir.", true);
                    } else {
                        emitActionOutput("Jarvis British voice active, sir.", true);
                    }
                    return;
                }
                case "morning_briefing": {
                    fetchAndSpeakBriefing();
                    return;
                }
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
                    emitOrbState(JarvisOrbView.STATE_IDLE, listeningEnabled ? "Listening for \"Vamshi\"..." : "Ready");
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
                    JarvisPrefs.setAutoReceptionistEnabled(this, turnOn);
                    if (turnOn) {
                        emitOrbState(JarvisOrbView.STATE_IDLE, "Auto-receptionist ON");
                        speak("Call receptionist is on, sir. I will handle incoming calls on speakerphone and take messages for you.",
                                listeningEnabled, true);
                    } else {
                        emitOrbState(JarvisOrbView.STATE_IDLE, listeningEnabled ? "Listening for \"Vamshi\"..." : "Ready");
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
                        VamshiAccessibilityService.tryAutoHealAccessibility(this);
                    }
                    if (!VamshiAccessibilityService.isRunning()) {
                        emitActionOutput("Please enable the Vamshi accessibility service first.", true);
                    } else if (VamshiAccessibilityService.clickText(target)) {
                        JarvisSoundHelper.playActionChime();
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
                        JarvisSoundHelper.playActionChime();
                        emitActionOutput("Tapped that spot, sir.", true);
                    } else {
                        emitActionOutput("Could not tap those coordinates.", true);
                    }
                    return;
                }
                case "type_text": {
                    String txt = action.optString("text", "");
                    int x = action.optInt("x", -1);
                    int y = action.optInt("y", -1);
                    boolean submit = action.optBoolean("submit", false);
                    String fg = VamshiAccessibilityService.getForegroundPackage();
                    if (getPackageName().equals(fg)) {
                        emitActionOutput("You are inside Vamshi chat. Open another app first if you want me to type on screen.", true);
                    } else if (!VamshiAccessibilityService.isRunning()) {
                        emitActionOutput("Please enable the Vamshi accessibility service first.", true);
                    } else if (VamshiAccessibilityService.typeText(txt, x, y, submit)) {
                        JarvisSoundHelper.playActionChime();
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
                        JarvisSoundHelper.playActionChime();
                        emitActionOutput("Scrolled " + dir + ", sir.", true);
                    } else {
                        emitActionOutput("Could not scroll " + dir + " right now.", true);
                    }
                    return;
                }
                case "wait": {
                    emitActionOutput("Waiting, sir.", true);
                    return;
                }
                default:
                    if (("none".equalsIgnoreCase(type) || type.isEmpty())
                            && fallbackReply != null && !fallbackReply.trim().isEmpty()) {
                        emitActionOutput(fallbackReply.trim(), true);
                        return;
                    }
                    executeAction(
                            type,
                            action.optString("contact", ""),
                            action.optString("message", ""),
                            action.optString("app", ""),
                            action.optString("destination", ""),
                            fallbackReply);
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
        executeAction(type, contact, msg, appName, destination, null);
    }

    private void executeAction(
            String type,
            String contact,
            String msg,
            String appName,
            String destination,
            String fallbackReply) {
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
                if (fallbackReply != null && !fallbackReply.trim().isEmpty()) {
                    emitActionOutput(fallbackReply.trim(), true);
                } else {
                    emitActionOutput("Sorry, I could not perform that action.", true);
                }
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
        pendingSpeech = null;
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
        emitOrbState(JarvisOrbView.STATE_SPEAKING, "Speaking...");

        handler.removeCallbacks(speechTimeoutRunnable);
        handler.postDelayed(speechTimeoutRunnable, SPEECH_TIMEOUT_MS);

        if (jarvisVoicePlayer != null) {
            jarvisVoicePlayer.setVoice(JarvisPrefs.getVoiceProfile(this));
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
        applyLocalTtsLocaleForText(text);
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
        if ((!listeningEnabled && !allowForceListen) || micPausedByUi || isSpeaking || agentRunning) {
            return;
        }
        if (error == SpeechRecognizer.ERROR_NO_MATCH
                || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            consecutiveMicErrors = 0;
            scheduleRecreateAndListen(450);
            return;
        }
        if ((error == 12 || error == 13) && !forceCloudRecognizer) {
            forceCloudRecognizer = true;
            scheduleRecreateAndListen(350);
            return;
        }
        if ((error == SpeechRecognizer.ERROR_AUDIO
                || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && !hasMicForegroundCap) {
            destroyRecognizerSafely();
            clearListeningCallbacks();
            emitOrbState(JarvisOrbView.STATE_IDLE, "Open Vamshi once to enable background mic");
            return;
        }
        consecutiveMicErrors++;
        long backoffMs = callRinging
                ? 650L
                : Math.min(5000L, 900L + (consecutiveMicErrors * 600L));
        scheduleRecreateAndListen(backoffMs);
    }

    @Override
    public void onBeginningOfSpeech() {
        handler.removeCallbacks(listenWatchdogRunnable);
        handler.removeCallbacks(conversationTimeoutRunnable);
        emitOrbState(JarvisOrbView.STATE_LISTENING, "Listening...");
    }

    @Override public void onReadyForSpeech(Bundle params) { consecutiveMicErrors = 0; }
    @Override public void onRmsChanged(float rmsdB) {}
    @Override public void onBufferReceived(byte[] buffer) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onPartialResults(Bundle partialResults) {}
    @Override public void onEvent(int eventType, Bundle params) {}

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!manualStopRequested) {
            try {
                Intent restartIntent = new Intent(this, VamshiForegroundService.class);
                ContextCompat.startForegroundService(this, restartIntent);
            } catch (Exception ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        visionHopInProgress = false;
        agentCancelled = true;
        agentRunning = false;
        JarvisOverlayHelper.hide();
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
        if (!manualStopRequested) {
            try {
                Intent restartIntent = new Intent(this, VamshiForegroundService.class);
                ContextCompat.startForegroundService(this, restartIntent);
            } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
