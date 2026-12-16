package com.vamshi.ai;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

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

public class MainActivity extends AppCompatActivity implements RecognitionListener {

    private static final String BASE_URL = "https://vamshi-backend-y6ja.onrender.com";
    private static final String ASSIST_URL = BASE_URL + "/assist";
    private static final String VISION_URL = BASE_URL + "/vision";
    private static final String HISTORY_URL = BASE_URL + "/history?limit=50";
    private static final String PING_URL = BASE_URL + "/ping";
    private static final int PERMISSIONS_REQUEST = 100;
    private static final int HTTP_TIMEOUT_MS = 60000;
    private static final String ADB_AUTOHEAL_CMD =
            "adb shell pm grant com.vamshi.ai android.permission.WRITE_SECURE_SETTINGS";

    private LinearLayout rootContainer;
    private LinearLayout hudHeader;
    private LinearLayout inputBar;
    private JarvisOrbView jarvisOrb;
    private TextView hudTitle;
    private TextView statusText;
    private RecyclerView chatRecyclerView;
    private EditText messageInput;
    private ImageButton sendButton;
    private ImageButton micButton;
    private ChatAdapter chatAdapter;
    private ArrayList<ChatMessage> chatMessages;

    private Button btnAccessibility;
    private Button btnScreenShare;
    private Button btnVoiceMode;
    private Button btnBriefing;
    private Button btnNotifications;
    private Button btnSystemAccess;
    private ActivityResultLauncher<Intent> screenCaptureLauncher;
    private JarvisVisionHelper visionHelper;

    private SpeechRecognizer speechRecognizer;
    private boolean micActive = false;
    private String lastUserPrompt = "";
    private BroadcastReceiver actionResultReceiver;
    private BroadcastReceiver serviceStateReceiver;

    private static class HttpResult {
        final int statusCode;
        final String body;
        HttpResult(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        visionHelper = new JarvisVisionHelper(this, VISION_URL);
        screenCaptureLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Intent projIntent = new Intent(this, VamshiForegroundService.class);
                        projIntent.putExtra("media_proj_code", result.getResultCode());
                        projIntent.putExtra("media_proj_data", result.getData());
                        ContextCompat.startForegroundService(this, projIntent);
                        updateScreenShareButtonUi(true);
                        new Handler(Looper.getMainLooper())
                                .postDelayed(this::refreshScreenShareButton, 700);
                        Toast.makeText(this,
                                "Screen Eye ON! Open any app and ask Vamshi.",
                                Toast.LENGTH_LONG).show();
                    } else {
                        refreshScreenShareButton();
                        Toast.makeText(this, "Screen Eye cancelled", Toast.LENGTH_SHORT).show();
                    }
                });

        try {
            setContentView(R.layout.activity_main);

            rootContainer = findViewById(R.id.rootContainer);
            hudHeader = findViewById(R.id.hudHeader);
            inputBar = findViewById(R.id.inputBar);
            jarvisOrb = findViewById(R.id.jarvisOrb);
            hudTitle = findViewById(R.id.hudTitle);
            statusText = findViewById(R.id.statusText);
            chatRecyclerView = findViewById(R.id.chatRecyclerView);
            messageInput = findViewById(R.id.messageInput);
            sendButton = findViewById(R.id.sendButton);
            micButton = findViewById(R.id.micButton);
            btnAccessibility = findViewById(R.id.btnAccessibility);
            btnScreenShare = findViewById(R.id.btnScreenShare);
            btnVoiceMode = findViewById(R.id.btnVoiceMode);
            btnBriefing = findViewById(R.id.btnBriefing);
            btnNotifications = findViewById(R.id.btnNotifications);
            btnSystemAccess = findViewById(R.id.btnSystemAccess);

            chatMessages = new ArrayList<>();
            chatAdapter = new ChatAdapter(chatMessages);
            chatRecyclerView.setLayoutManager(new LinearLayoutManager(this));
            chatRecyclerView.setAdapter(chatAdapter);

            sendButton.setOnClickListener(v -> sendMessage());
            micButton.setOnClickListener(v -> toggleMic());

            if (jarvisOrb != null) {
                jarvisOrb.setOnClickListener(v -> {
                    boolean devil = JarvisPrefs.toggleDevilTheme(this);
                    applyHudTheme(devil);
                    JarvisSoundHelper.playWakeChime();
                    Toast.makeText(this,
                            devil ? "Devil HUD Mode" : "JARVIS HUD Mode",
                            Toast.LENGTH_SHORT).show();
                });
            }

            if (btnBriefing != null) {
                btnBriefing.setOnClickListener(v -> triggerBriefing());
            }

            if (btnVoiceMode != null) {
                refreshVoiceButtonUi();
                btnVoiceMode.setOnClickListener(v -> {
                    String next = JarvisPrefs.cycleVoiceMode(this);
                    refreshVoiceButtonUi();
                    sendServiceControl("refresh_prefs");
                    JarvisSoundHelper.playActionChime();
                    String msg = "telugu".equals(next)
                            ? "Voice: తెలుగు (Mohan Neural)"
                            : ("indian".equals(next) ? "Voice: Indian English" : "Voice: British JARVIS");
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                });
            }

            if (btnAccessibility != null) {
                btnAccessibility.setOnClickListener(v -> handleAccessibilityClick());
            }
            if (btnNotifications != null) {
                btnNotifications.setOnClickListener(v -> showNotificationsDialog());
            }
            if (btnScreenShare != null) {
                refreshScreenShareButton();
                btnScreenShare.setOnClickListener(v -> toggleScreenShare());
            }
            if (btnSystemAccess != null) {
                btnSystemAccess.setOnClickListener(v -> showSystemAccessDialog());
            }

            actionResultReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String resultText = intent.getStringExtra("result_text");
                    if (resultText != null && !resultText.trim().isEmpty()) {
                        appendMessage(resultText.trim(), false);
                        setStatus("Systems Online • Listening", getReadyStatusColor());
                        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_IDLE);
                    }
                }
            };
            ContextCompat.registerReceiver(
                    this,
                    actionResultReceiver,
                    new IntentFilter(VamshiForegroundService.ACTION_RESULT_BROADCAST),
                    ContextCompat.RECEIVER_NOT_EXPORTED);

            serviceStateReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String orbState = intent.getStringExtra("orb_state");
                    String stText = intent.getStringExtra("status_text");
                    if (jarvisOrb != null && orbState != null) {
                        jarvisOrb.setState(orbState);
                    }
                    if (stText != null && !stText.isEmpty()) {
                        setStatus(stText, getOrbStatusColor(orbState));
                    }
                }
            };
            ContextCompat.registerReceiver(
                    this,
                    serviceStateReceiver,
                    new IntentFilter(VamshiForegroundService.ACTION_STATE_BROADCAST),
                    ContextCompat.RECEIVER_NOT_EXPORTED);

            applyHudTheme(JarvisPrefs.isDevilTheme(this));
            refreshAccessibilityButton();
            pingBackendWarmup();
            loadChatHistory();

            boolean isBgVisionHop = getIntent() != null && getIntent().getBooleanExtra("bg_vision_hop", false);
            if (!isBgVisionHop) {
                requestNeededPermissions();
                requestIgnoreBatteryOptimization();
            }
            startBackgroundService();

            if (!VamshiAccessibilityService.isRunning()) {
                VamshiAccessibilityService.tryAutoHealAccessibility(this);
            }
            if (!isBgVisionHop) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    refreshAccessibilityButton();
                    checkAccessibilityPrompt();
                }, 650);
            } else {
                handleBackgroundVisionIntent(getIntent());
            }
        } catch (Exception e) {
            Toast.makeText(this, "Init error: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void applyHudTheme(boolean devil) {
        if (jarvisOrb != null) {
            jarvisOrb.setDevilTheme(devil);
        }
        int accent = devil ? 0xFFFF1744 : 0xFF00E5FF;
        int rootBg = devil ? 0xFF0B0507 : 0xFF05080F;
        int barBg = devil ? 0xFF16090D : 0xFF0B1220;
        if (rootContainer != null) rootContainer.setBackgroundColor(rootBg);
        if (hudHeader != null) hudHeader.setBackgroundColor(barBg);
        if (inputBar != null) inputBar.setBackgroundColor(barBg);
        if (chatRecyclerView != null) chatRecyclerView.setBackgroundColor(rootBg);
        if (hudTitle != null) {
            hudTitle.setText(devil ? "VAMSHI // DEVIL CORE" : "VAMSHI // J.A.R.V.I.S");
            hudTitle.setTextColor(accent);
        }
        if (btnBriefing != null) btnBriefing.setTextColor(accent);
        if (micButton != null) micButton.setImageTintList(ColorStateList.valueOf(accent));
        if (sendButton != null) sendButton.setImageTintList(ColorStateList.valueOf(accent));
    }

    private int getReadyStatusColor() {
        return JarvisPrefs.isDevilTheme(this) ? 0xFFFF5252 : 0xFF94A3B8;
    }

    private int getOrbStatusColor(String orbState) {
        if (JarvisOrbView.STATE_ACTING.equals(orbState)) return 0xFFFFB300;
        if (JarvisOrbView.STATE_THINKING.equals(orbState)) return 0xFF818CF8;
        if (JarvisOrbView.STATE_SPEAKING.equals(orbState)) return 0xFF00E5FF;
        if (JarvisOrbView.STATE_LISTENING.equals(orbState)) return 0xFF22C55E;
        return getReadyStatusColor();
    }

    private void pingBackendWarmup() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(PING_URL).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                conn.getResponseCode();
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    private void loadChatHistory() {
        new Thread(() -> {
            HttpURLConnection conn = null;
            final ArrayList<ChatMessage> loaded = new ArrayList<>();
            try {
                conn = (HttpURLConnection) new URL(HISTORY_URL).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                if (conn.getResponseCode() < 400) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                    }
                    JSONObject json = new JSONObject(sb.toString());
                    JSONArray arr = json.optJSONArray("messages");
                    if (arr == null) {
                        arr = json.optJSONArray("history");
                    }
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject item = arr.optJSONObject(i);
                            if (item == null) continue;
                            String role = item.optString("role", "");
                            String msg = item.optString("content", item.optString("message", "")).trim();
                            if (!msg.isEmpty()) {
                                loaded.add(new ChatMessage(msg, "user".equals(role)));
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!loaded.isEmpty() && chatMessages.isEmpty()) {
                    chatMessages.addAll(loaded);
                    chatAdapter.notifyDataSetChanged();
                    scrollToBottom();
                } else if (chatMessages.isEmpty()) {
                    appendMessage("Systems online, sir. Say \"Vamshi\" anytime, tap Brief for your daily briefing, or command me to control any app.", false);
                }
            });
        }).start();
    }

    private void startBackgroundService() {
        try {
            Intent serviceIntent = new Intent(this, VamshiForegroundService.class);
            serviceIntent.putExtra("from_activity", true);
            ContextCompat.startForegroundService(this, serviceIntent);
        } catch (Exception ignored) {}
    }

    private void sendServiceControl(String control) {
        Intent intent = new Intent(this, VamshiForegroundService.class);
        intent.putExtra("control", control);
        try {
            startService(intent);
        } catch (Exception e) {
            try {
                ContextCompat.startForegroundService(this, intent);
            } catch (Exception ignored) {}
        }
    }

    private void triggerBriefing() {
        JarvisSoundHelper.playWakeChime();
        setStatus("Preparing briefing...", 0xFF818CF8);
        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_THINKING);
        try {
            Intent intent = new Intent(this, VamshiForegroundService.class);
            intent.putExtra("control", "briefing");
            intent.putExtra("from_chat_ui", true);
            ContextCompat.startForegroundService(this, intent);
        } catch (Exception e) {
            Toast.makeText(this, "Could not start briefing", Toast.LENGTH_SHORT).show();
        }
    }

    private void handleAccessibilityClick() {
        if (VamshiAccessibilityService.isRunning()) {
            showAccessibilityKeepAliveDialog(true);
            return;
        }
        if (VamshiAccessibilityService.tryAutoHealAccessibility(this)) {
            refreshAccessibilityButton();
            JarvisSoundHelper.playDoneChime();
            Toast.makeText(this, "Accessibility auto-healed and turned ON!", Toast.LENGTH_SHORT).show();
            return;
        }
        showAccessibilityKeepAliveDialog(false);
    }

    private void showAccessibilityKeepAliveDialog(boolean alreadyOn) {
        boolean autoHealReady = VamshiAccessibilityService.canAutoHeal(this);
        String msg = (alreadyOn
                ? "Accessibility is currently ON.\n\n"
                : "Accessibility is currently OFF.\n\n")
                + "Why Android turns it off & how to stop it permanently:\n"
                + "1. Enable \"Vamshi AI\" in Accessibility settings.\n"
                + "2. Open App Info -> 3-dots (top right) -> \"Allow restricted settings\" (Android 13/14/15).\n"
                + "3. Set Battery to \"Unrestricted\" + Lock Vamshi in Recents.\n"
                + "4. Auto-Heal (" + (autoHealReady ? "ACTIVE!" : "Needs 1-time ADB command") + "): lets Vamshi turn itself back ON automatically.";
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Vamshi Accessibility Shield")
                .setMessage(msg)
                .setPositiveButton("Accessibility Settings", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (Exception ignored) {}
                })
                .setNeutralButton("App Info (Restricted)", (d, w) -> openAppInfoSettings());
        if (!autoHealReady) {
            b.setNegativeButton("Copy ADB Auto-Heal", (d, w) -> copyAdbCommand());
        } else {
            b.setNegativeButton("Close", null);
        }
        b.show();
    }

    private void openAppInfoSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception ignored) {}
    }

    private void copyAdbCommand() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Vamshi ADB Auto-Heal", ADB_AUTOHEAL_CMD));
                Toast.makeText(this, "Copied ADB command:\n" + ADB_AUTOHEAL_CMD, Toast.LENGTH_LONG).show();
            }
        } catch (Exception ignored) {}
    }

    private void checkAccessibilityPrompt() {
        if (VamshiAccessibilityService.isRunning()) return;
        showAccessibilityKeepAliveDialog(false);
    }

    private void refreshAccessibilityButton() {
        if (btnAccessibility == null) return;
        boolean on = VamshiAccessibilityService.isRunning();
        if (on) {
            btnAccessibility.setText("Access: ON");
            btnAccessibility.setTextColor(0xFF4ADE80);
            btnAccessibility.setBackgroundTintList(ColorStateList.valueOf(0xFF0D2618));
        } else {
            btnAccessibility.setText("Access: OFF");
            btnAccessibility.setTextColor(0xFFFF5252);
            btnAccessibility.setBackgroundTintList(ColorStateList.valueOf(0xFF231015));
        }
    }

    private void refreshVoiceButtonUi() {
        if (btnVoiceMode == null) return;
        btnVoiceMode.setText(JarvisPrefs.getVoiceShortLabel(this));
    }

    private void showNotificationsDialog() {
        boolean smart = JarvisPrefs.isSmartNotifsEnabled(this);
        String[] items = new String[]{
                (smart ? "✓ " : "○ ") + "Smart Notification Filter (Skip OTP/spam, highlight urgent)",
                "Open Notification Access Settings"
        };
        new AlertDialog.Builder(this)
                .setTitle("JARVIS Notification Shield")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        boolean next = !smart;
                        JarvisPrefs.setSmartNotifsEnabled(this, next);
                        Toast.makeText(this,
                                next ? "Smart Filtering ON" : "Reading All Notifications",
                                Toast.LENGTH_SHORT).show();
                    } else if (which == 1) {
                        try {
                            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                        } catch (Exception ignored) {}
                    }
                })
                .setPositiveButton("Close", null)
                .show();
    }

    private void requestIgnoreBatteryOptimization() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        if (!pm.isIgnoringBatteryOptimizations(getPackageName())) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        }
    }

    private void requestNeededPermissions() {
        ArrayList<String> needed = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CONTACTS);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CALL_PHONE);
        }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_PHONE_STATE);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CALL_LOG);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ANSWER_PHONE_CALLS);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.SEND_SMS);
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), PERMISSIONS_REQUEST);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSIONS_REQUEST) {
            boolean micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            if (micGranted) {
                startBackgroundService();
                setStatus("Systems Online • Listening", getReadyStatusColor());
            } else {
                setStatus("Microphone permission needed for voice", 0xFFFF7043);
            }
        }
    }

    private void sendMessage() {
        String text = messageInput.getText().toString().trim();
        if (text.isEmpty()) return;
        messageInput.setText("");
        lastUserPrompt = text;
        appendMessage(text, true);
        setStatus("Thinking...", 0xFF818CF8);
        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_THINKING);
        askBackend(text);
    }

    private boolean isVisionQuery(String text) {
        String lower = text.toLowerCase(Locale.US);
        if (lower.contains("screen") || lower.contains("screenshot")
                || lower.contains("display") || lower.contains("camera app")) {
            return false;
        }
        return lower.contains("see me") || lower.contains("look at me")
                || lower.contains("look at my face") || lower.contains("remember my face")
                || lower.contains("save my face") || lower.contains("scan my face")
                || lower.contains("who am i") || lower.contains("recognize me")
                || lower.contains("dress") || lower.contains("wearing")
                || lower.contains("front of you") || lower.contains("what am i holding")
                || lower.contains("front camera") || lower.contains("front cam")
                || lower.contains("back camera") || lower.contains("back cam")
                || lower.contains("rear camera") || lower.contains("rear cam")
                || lower.contains("with camera") || lower.contains("through camera")
                || lower.contains("via camera");
    }

    private void askBackend(String message) {
        if (isVisionQuery(message)) {
            boolean hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED;
            if (!hasCamera) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, PERMISSIONS_REQUEST);
                appendMessage("Camera permission is needed to see. Please allow it and try again.", false);
                setStatus("Systems Online • Listening", getReadyStatusColor());
                if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_IDLE);
                return;
            }
            captureAndAskVision(message);
            return;
        }

        new Thread(() -> {
            String actionJson = null;
            String agentGoal = "";
            String reply = null;
            try {
                JSONObject body = new JSONObject();
                body.put("message", message);
                body.put("capabilities", "full_agent_v3");
                body.put("languagePref", JarvisPrefs.getLanguagePref(this));
                body.put("notifications", VamshiNotificationListenerService.getRecentNotificationsSummary());
                body.put("phoneState", "screenEye=" + JarvisScreenProjectionHelper.isActive()
                        + ", accessibility=" + VamshiAccessibilityService.isRunning()
                        + ", overlay=" + JarvisOverlayHelper.canDrawOverlays(this)
                        + ", voiceProfile=" + JarvisPrefs.getVoiceProfile(this)
                        + ", storageAccess=" + FileControlHelper.hasStorageAccess(this)
                        + ", writeSettings=" + DeviceControlHelper.canWriteSystemSettings(this));

                HttpResult result = postJson(ASSIST_URL, body);
                JSONObject respJson = result.body.isEmpty() ? null : new JSONObject(result.body);
                if (result.statusCode >= 400) {
                    reply = respJson != null
                            ? extractReply(respJson)
                            : "Backend returned error code " + result.statusCode;
                } else if (respJson != null) {
                    agentGoal = respJson.optString("agentGoal", "").trim();
                    if (respJson.has("action") && !respJson.isNull("action")) {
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
            }

            final String finalAction = actionJson;
            final String finalAgentGoal = agentGoal;
            final String finalReply = reply;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (finalReply != null && !finalReply.isEmpty()) {
                    appendMessage(finalReply, false);
                }
                if (!finalAgentGoal.isEmpty()) {
                    runAgentGoal(finalAgentGoal, finalAction);
                } else if (finalAction != null) {
                    runAiAction(finalAction);
                } else if (finalReply == null || finalReply.isEmpty()) {
                    appendMessage("Sorry, I could not get a reply.", false);
                }
                if (finalAgentGoal.isEmpty() && finalAction == null) {
                    setStatus("Systems Online • Listening", getReadyStatusColor());
                    if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_IDLE);
                }
            });
        }).start();
    }

    private void runAgentGoal(String goal, String firstActionJson) {
        appendMessage("🤖 Autonomous Agent: " + goal, false);
        setStatus("Executing task...", 0xFFFFB300);
        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_ACTING);
        try {
            Intent intent = new Intent(this, VamshiForegroundService.class);
            intent.putExtra("agent_goal", goal);
            if (firstActionJson != null) {
                intent.putExtra("ai_action_json", firstActionJson);
            }
            intent.putExtra("ai_prompt", lastUserPrompt);
            intent.putExtra("from_chat_ui", true);
            ContextCompat.startForegroundService(this, intent);
        } catch (Exception e) {
            appendMessage("Agent launch error: " + e.getClass().getSimpleName(), false);
        }
    }

    private void captureAndAskVision(String message) {
        setStatus("Looking...", 0xFFFFD54F);
        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_THINKING);
        String lower = message != null ? message.toLowerCase(Locale.US) : "";
        boolean useFront = !lower.contains("back camera") && !lower.contains("back cam")
                && !lower.contains("rear camera") && !lower.contains("rear cam");
        boolean saveFace = lower.contains("remember my face")
                || lower.contains("save my face")
                || lower.contains("scan my face");
        if (visionHelper == null) {
            visionHelper = new JarvisVisionHelper(this, VISION_URL);
        }
        visionHelper.captureAndAsk(message, useFront, saveFace, this::postBotMessage);
    }

    private HttpResult postJson(String urlString, JSONObject body) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int statusCode = conn.getResponseCode();
            InputStream stream = statusCode >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
            }
            return new HttpResult(statusCode, sb.toString());
        } finally {
            if (conn != null) conn.disconnect();
        }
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
            if ("set_voice".equals(type)) {
                String v = action.optString("voice", "jarvis");
                JarvisPrefs.setVoiceProfile(this, v);
                refreshVoiceButtonUi();
            }
            String contact = action.optString("contact", "");
            String msg = action.optString("message", "");
            String appName = action.optString("app", "");
            String destination = action.optString("destination", "");
            appendMessage(
                    "⚡ Action: " + type
                            + (contact.isEmpty() ? "" : " → " + contact)
                            + (appName.isEmpty() ? "" : " → " + appName)
                            + (destination.isEmpty() ? "" : " → " + destination),
                    false);
            setStatus("Executing " + type + "...", 0xFFFFB300);
            if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_ACTING);

            Intent intent = new Intent(this, VamshiForegroundService.class);
            intent.putExtra("ai_type", type);
            intent.putExtra("ai_contact", contact);
            intent.putExtra("ai_message", msg);
            intent.putExtra("ai_app", appName);
            intent.putExtra("ai_destination", destination);
            intent.putExtra("ai_action_json", actionJson);
            intent.putExtra("ai_prompt", lastUserPrompt);
            intent.putExtra("from_chat_ui", true);
            ContextCompat.startForegroundService(this, intent);
        } catch (Exception e) {
            appendMessage("Action error: " + e.getClass().getSimpleName(), false);
        }
    }

    private void appendMessage(String text, boolean isUser) {
        chatMessages.add(new ChatMessage(text, isUser));
        chatAdapter.notifyItemInserted(chatMessages.size() - 1);
        scrollToBottom();
    }

    private void postBotMessage(String text) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            appendMessage(text, false);
            setStatus("Systems Online • Listening", getReadyStatusColor());
            if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_IDLE);
        });
    }

    private void setStatus(String text, int color) {
        if (statusText != null) {
            statusText.setText(text);
            statusText.setTextColor(color);
        }
    }

    private void scrollToBottom() {
        if (!chatMessages.isEmpty()) {
            chatRecyclerView.smoothScrollToPosition(chatMessages.size() - 1);
        }
    }

    private void toggleMic() {
        if (micActive) {
            stopMic(true);
            return;
        }
        boolean hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (!hasMic) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSIONS_REQUEST);
            Toast.makeText(this, "Microphone permission needed", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition not available on this phone", Toast.LENGTH_SHORT).show();
            return;
        }
        micActive = true;
        JarvisSoundHelper.playWakeChime();
        sendServiceControl("pause_mic");

        try {
            if (speechRecognizer != null) {
                speechRecognizer.destroy();
                speechRecognizer = null;
            }
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(this);

            String sttLang = JarvisPrefs.getSttLanguage(this);
            Intent recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, sttLang);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, sttLang);

            setStatus("Listening (" + sttLang + ")...", 0xFF22C55E);
            if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_LISTENING);
            speechRecognizer.startListening(recognizerIntent);
        } catch (Exception e) {
            stopMic(true);
            Toast.makeText(this, "Could not start mic", Toast.LENGTH_SHORT).show();
        }
    }

    private void stopMic(boolean resetStatus) {
        boolean wasActive = micActive;
        micActive = false;
        if (speechRecognizer != null) {
            try { speechRecognizer.destroy(); } catch (Exception ignored) {}
            speechRecognizer = null;
        }
        if (wasActive) {
            sendServiceControl("resume_mic");
        }
        if (resetStatus) {
            setStatus("Systems Online • Listening", getReadyStatusColor());
            if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_IDLE);
        }
    }

    @Override
    public void onResults(Bundle results) {
        ArrayList<String> matches = results != null
                ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                : null;
        if (matches == null || matches.isEmpty()) {
            stopMic(true);
            return;
        }
        String heard = matches.get(0);
        stopMic(false);
        lastUserPrompt = heard;
        appendMessage(heard, true);
        setStatus("Thinking...", 0xFF818CF8);
        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_THINKING);
        askBackend(heard);
    }

    @Override
    public void onError(int error) {
        stopMic(true);
        Toast.makeText(this, "Mic error: " + error, Toast.LENGTH_SHORT).show();
    }

    @Override public void onReadyForSpeech(Bundle params) {}
    @Override public void onBeginningOfSpeech() {}
    @Override public void onRmsChanged(float rmsdB) {}
    @Override public void onBufferReceived(byte[] buffer) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onPartialResults(Bundle partialResults) {}
    @Override public void onEvent(int eventType, Bundle params) {}

    private void showSystemAccessDialog() {
        boolean overlayOk = JarvisOverlayHelper.canDrawOverlays(this);
        boolean filesOk = FileControlHelper.hasStorageAccess(this);
        boolean sysOk = DeviceControlHelper.canWriteSystemSettings(this);
        boolean dndOk = DeviceControlHelper.hasDndPolicyAccess(this);
        boolean autoHealOk = VamshiAccessibilityService.canAutoHeal(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean battOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());

        String[] items = new String[]{
                (overlayOk ? "✓ " : "○ ") + "Display Over Other Apps (Floating JARVIS HUD)",
                (battOk ? "✓ " : "○ ") + "Unrestricted Battery (Never Kill Service)",
                "App Info -> 3-Dots -> Allow Restricted Settings",
                (autoHealOk ? "✓ " : "○ ") + "Copy 1-Time ADB Auto-Heal Accessibility Command",
                (filesOk ? "✓ " : "○ ") + "All Files Access (create/read/delete files)",
                (sysOk ? "✓ " : "○ ") + "Modify System Settings (brightness/rotate)",
                (dndOk ? "✓ " : "○ ") + "Do Not Disturb Access (silent ringer mode)"
        };
        new AlertDialog.Builder(this)
                .setTitle("JARVIS System Shield")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            try {
                                startActivity(new Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:" + getPackageName())));
                            } catch (Exception ignored) {}
                        }
                    } else if (which == 1) {
                        requestIgnoreBatteryOptimization();
                    } else if (which == 2) {
                        openAppInfoSettings();
                    } else if (which == 3) {
                        copyAdbCommand();
                    } else if (which == 4) {
                        if (!FileControlHelper.openStoragePermissionSettings(this)) {
                            Toast.makeText(this, "Storage permission already handled below Android 11", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 5) {
                        DeviceControlHelper.openWriteSettingsPermission(this);
                    } else if (which == 6) {
                        DeviceControlHelper.openDndPolicySettings(this);
                    }
                })
                .setPositiveButton("Close", null)
                .show();
    }

    private void toggleScreenShare() {
        if (JarvisScreenProjectionHelper.isActive()) {
            sendServiceControl("stop_screen_share");
            updateScreenShareButtonUi(false);
            Toast.makeText(this, "Screen Eye turned off", Toast.LENGTH_SHORT).show();
            return;
        }
        MediaProjectionManager mpm = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "Screen share not supported", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "Select \"Entire screen\" and tap Start", Toast.LENGTH_SHORT).show();
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent());
    }

    private void refreshScreenShareButton() {
        updateScreenShareButtonUi(JarvisScreenProjectionHelper.isActive());
    }

    private void updateScreenShareButtonUi(boolean active) {
        if (btnScreenShare == null) return;
        if (active) {
            btnScreenShare.setText("Screen Eye: ON");
            btnScreenShare.setTextColor(0xFF4ADE80);
            btnScreenShare.setBackgroundTintList(ColorStateList.valueOf(0xFF0D2618));
        } else {
            btnScreenShare.setText("Screen Eye");
            btnScreenShare.setTextColor(0xFF38BDF8);
            btnScreenShare.setBackgroundTintList(ColorStateList.valueOf(0xFF0F1C2E));
        }
    }

    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleBackgroundVisionIntent(intent);
    }

    private void handleBackgroundVisionIntent(Intent intent) {
        if (intent == null || !intent.getBooleanExtra("bg_vision_hop", false)) return;
        intent.removeExtra("bg_vision_hop");
        boolean hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasCamera) {
            if (!isFinishing() && !isDestroyed()) {
                moveTaskToBack(true);
            }
            return;
        }
        String prompt = intent.getStringExtra("bg_vision_prompt");
        if (prompt == null || prompt.trim().isEmpty()) prompt = "Describe what you see.";
        boolean useFront = intent.getBooleanExtra("bg_vision_front", false);
        boolean saveFace = intent.getBooleanExtra("bg_vision_save_face", false);
        setStatus("Looking...", 0xFFFFD54F);
        if (jarvisOrb != null) jarvisOrb.setState(JarvisOrbView.STATE_THINKING);
        if (visionHelper == null) {
            visionHelper = new JarvisVisionHelper(this, VISION_URL);
        }
        final boolean[] movedBack = new boolean[]{false};
        visionHelper.captureAndAsk(prompt, useFront, saveFace, reply -> {
            String safeReply = (reply != null && !reply.trim().isEmpty())
                    ? reply.trim()
                    : "I tried looking, but could not get a clear view.";
            postBotMessage(safeReply);
            Intent speakIntent = new Intent(this, VamshiForegroundService.class);
            speakIntent.putExtra("control", "speak_vision_reply");
            speakIntent.putExtra("reply_text", safeReply);
            try {
                startService(speakIntent);
            } catch (Exception e) {
                try {
                    ContextCompat.startForegroundService(this, speakIntent);
                } catch (Exception ignored) {}
            }
            if (!movedBack[0] && !isFinishing() && !isDestroyed()) {
                movedBack[0] = true;
                moveTaskToBack(true);
            }
        });
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (!movedBack[0] && !isFinishing() && !isDestroyed()) {
                movedBack[0] = true;
                moveTaskToBack(true);
            }
        }, 2800);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!VamshiAccessibilityService.isRunning()) {
            VamshiAccessibilityService.tryAutoHealAccessibility(this);
        }
        if (!micActive && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            startBackgroundService();
        }
        refreshAccessibilityButton();
        refreshScreenShareButton();
        refreshVoiceButtonUi();
    }

    @Override
    protected void onStop() {
        if (micActive) {
            stopMic(true);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (actionResultReceiver != null) {
            try { unregisterReceiver(actionResultReceiver); } catch (Exception ignored) {}
            actionResultReceiver = null;
        }
        if (serviceStateReceiver != null) {
            try { unregisterReceiver(serviceStateReceiver); } catch (Exception ignored) {}
            serviceStateReceiver = null;
        }
        stopMic(false);
        super.onDestroy();
    }
}
