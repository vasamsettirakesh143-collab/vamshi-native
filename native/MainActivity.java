package com.vamshi.ai;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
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
import android.util.Base64;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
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
import java.io.ByteArrayOutputStream;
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

    private static final String ASSIST_URL =
            "https://vamshi-backend-y6ja.onrender.com/assist";
    private static final String VISION_URL =
            "https://vamshi-backend-y6ja.onrender.com/vision";
    private static final String HISTORY_URL =
            "https://vamshi-backend-y6ja.onrender.com/history?limit=50";

    private static final int PERMISSIONS_REQUEST = 100;
    private static final int HTTP_TIMEOUT_MS = 45000;
    private static final int MAX_VISION_DIMENSION = 1280;

    private RecyclerView chatRecyclerView;
    private EditText messageInput;
    private ImageButton sendButton;
    private ImageButton micButton;
    private TextView statusText;

    private ChatAdapter chatAdapter;
    private ArrayList<ChatMessage> chatMessages;

    private Button btnScreenShare;
    private ActivityResultLauncher<Intent> screenCaptureLauncher;
    private SpeechRecognizer speechRecognizer;
    private boolean micActive = false;
    private String lastUserPrompt = "";
    private BroadcastReceiver actionResultReceiver;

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

            chatRecyclerView = findViewById(R.id.chatRecyclerView);
            messageInput = findViewById(R.id.messageInput);
            sendButton = findViewById(R.id.sendButton);
            micButton = findViewById(R.id.micButton);
            statusText = findViewById(R.id.statusText);

            chatMessages = new ArrayList<>();
            chatAdapter = new ChatAdapter(chatMessages);
            chatRecyclerView.setLayoutManager(new LinearLayoutManager(this));
            chatRecyclerView.setAdapter(chatAdapter);

            sendButton.setOnClickListener(v -> sendMessage());
            micButton.setOnClickListener(v -> toggleMic());

            Button btnAccessibility = findViewById(R.id.btnAccessibility);
            Button btnNotifications = findViewById(R.id.btnNotifications);
            btnScreenShare = findViewById(R.id.btnScreenShare);

            btnAccessibility.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Exception ignored) {}
            });

            btnNotifications.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                } catch (Exception ignored) {}
            });

            if (btnScreenShare != null) {
                refreshScreenShareButton();
                btnScreenShare.setOnClickListener(v -> toggleScreenShare());
            }

            Button btnSystemAccess = findViewById(R.id.btnSystemAccess);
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
                        setStatus("Ready", 0xFF8BC34A);
                    }
                }
            };
            ContextCompat.registerReceiver(
                    this,
                    actionResultReceiver,
                    new IntentFilter(VamshiForegroundService.ACTION_RESULT_BROADCAST),
                    ContextCompat.RECEIVER_NOT_EXPORTED);

            requestNeededPermissions();
            startBackgroundService();
            checkAccessibilityPrompt();
            requestIgnoreBatteryOptimization();
            loadChatHistory();

        } catch (Throwable e) {
            android.widget.LinearLayout root = new android.widget.LinearLayout(this);
            root.setOrientation(android.widget.LinearLayout.VERTICAL);
            TextView errorView = new TextView(this);
            errorView.setTextColor(0xFFFF3333);
            errorView.setTextSize(16);
            errorView.setPadding(40, 100, 40, 40);
            errorView.setText("STARTUP ERROR:\n\n" + android.util.Log.getStackTraceString(e));
            setContentView(root, new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(errorView);
        }
    }

    private void loadChatHistory() {
        setStatus("Syncing memory...", 0xFFFFD54F);

        new Thread(() -> {
            ArrayList<ChatMessage> loaded = new ArrayList<>();
            HttpURLConnection conn = null;

            try {
                URL url = new URL(HISTORY_URL);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);

                int statusCode = conn.getResponseCode();
                if (statusCode < 400) {
                    InputStream stream = conn.getInputStream();
                    if (stream != null) {
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(
                                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                sb.append(line);
                            }
                        }
                        JSONObject json = new JSONObject(sb.toString());
                        JSONArray arr = json.optJSONArray("messages");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject item = arr.optJSONObject(i);
                                if (item == null) continue;
                                String role = item.optString("role", "user");
                                String content = item.optString("content", "").trim();
                                if (!content.isEmpty()) {
                                    loaded.add(new ChatMessage(content, "user".equals(role)));
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Offline or backend waking up — fail silently.
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;

                if (!loaded.isEmpty()) {
                    boolean wasEmpty = chatMessages.isEmpty();
                    chatMessages.addAll(0, loaded);
                    chatAdapter.notifyDataSetChanged();
                    if (wasEmpty) {
                        chatRecyclerView.scrollToPosition(chatMessages.size() - 1);
                    }
                }

                if (statusText != null && "Syncing memory...".equals(statusText.getText().toString())) {
                    setStatus("😈 Vamshi AI", 0xFFFF1744);
                }
            });
        }).start();
    }

    private void startBackgroundService() {
        try {
            Intent serviceIntent = new Intent(this, VamshiForegroundService.class);
            ContextCompat.startForegroundService(this, serviceIntent);
        } catch (Exception ignored) {}
    }

    private void sendServiceControl(String control) {
        try {
            Intent intent = new Intent(this, VamshiForegroundService.class);
            intent.putExtra("control", control);
            ContextCompat.startForegroundService(this, intent);
        } catch (Exception ignored) {}
    }

    private void checkAccessibilityPrompt() {
        if (VamshiAccessibilityService.isRunning()) return;

        new AlertDialog.Builder(this)
                .setTitle("Enable Vamshi Assistant")
                .setMessage("Vamshi needs the Accessibility service to open apps, search YouTube, and read the screen.\n\nTap ENABLE, find \"Vamshi AI\" in the list, and turn it ON.")
                .setPositiveButton("ENABLE", (dialog, which) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (Exception ignored) {}
                })
                .setNegativeButton("Later", null)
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
                setStatus("Ready", 0xFF8BC34A);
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
        setStatus("Thinking...", 0xFFFFD54F);
        askBackend(text);
    }

    private boolean isVisionQuery(String text) {
        String lower = text.toLowerCase(Locale.US);
        return lower.contains("see me") || lower.contains("look at") || lower.contains("dress")
                || lower.contains("wearing") || lower.contains("what do you see")
                || lower.contains("front of you");
    }

    private void askBackend(String message) {
        if (isVisionQuery(message)) {
            boolean hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED;
            if (!hasCamera) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, PERMISSIONS_REQUEST);
                appendMessage("Camera permission is needed to see. Please allow it and try again.", false);
                setStatus("Ready", 0xFF8BC34A);
                return;
            }
            captureAndAskVision(message);
            return;
        }

        new Thread(() -> {
            String actionJson = null;
            String reply = null;

            try {
                JSONObject body = new JSONObject();
                body.put("message", message);
                body.put("capabilities", "full_agent_v3");
                body.put("phoneState", "screenEye=" + JarvisScreenProjectionHelper.isActive()
                        + ", accessibility=" + VamshiAccessibilityService.isRunning()
                        + ", storageAccess=" + FileControlHelper.hasStorageAccess(this)
                        + ", writeSettings=" + DeviceControlHelper.canWriteSystemSettings(this));

                HttpResult result = postJson(ASSIST_URL, body);
                JSONObject respJson = result.body.isEmpty() ? null : new JSONObject(result.body);

                if (result.statusCode >= 400) {
                    reply = respJson != null
                            ? extractReply(respJson)
                            : "Backend returned error code " + result.statusCode;
                } else if (respJson != null) {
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
            final String finalReply = reply;

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (finalReply != null && !finalReply.isEmpty()) {
                    appendMessage(finalReply, false);
                }
                if (finalAction != null) {
                    runAiAction(finalAction);
                } else if (finalReply == null || finalReply.isEmpty()) {
                    appendMessage("Sorry, I could not get a reply.", false);
                }
                setStatus("Ready", 0xFF8BC34A);
            });
        }).start();
    }
    @SuppressWarnings("deprecation")
    private void captureAndAskVision(String message) {
        setStatus("Looking...", 0xFFFFD54F);

        new Thread(() -> {
            Camera cam = null;
            SurfaceTexture previewTexture = null;

            try {
                cam = Camera.open(Camera.CameraInfo.CAMERA_FACING_FRONT);
                if (cam == null) {
                    postBotMessage("Could not open front camera.");
                    return;
                }

                previewTexture = new SurfaceTexture(10);
                cam.setPreviewTexture(previewTexture);
                cam.startPreview();

                Thread.sleep(600);

                final SurfaceTexture textureToRelease = previewTexture;
                cam.takePicture(null, null, (data, camera) -> {
                    try {
                        camera.stopPreview();
                    } catch (Exception ignored) {}
                    try {
                        camera.release();
                    } catch (Exception ignored) {}
                    try {
                        textureToRelease.release();
                    } catch (Exception ignored) {}

                    uploadVisionFrame(message, data);
                });
            } catch (Exception camEx) {
                if (cam != null) {
                    try { cam.stopPreview(); } catch (Exception ignored) {}
                    try { cam.release(); } catch (Exception ignored) {}
                }
                if (previewTexture != null) {
                    try { previewTexture.release(); } catch (Exception ignored) {}
                }
                postBotMessage("Camera error: " + camEx.getClass().getSimpleName());
            }
        }).start();
    }

    private void uploadVisionFrame(String message, byte[] data) {
        new Thread(() -> {
            String reply;
            try {
                if (data == null || data.length == 0) {
                    postBotMessage("Could not capture an image.");
                    return;
                }

                Bitmap rawBitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (rawBitmap == null) {
                    postBotMessage("Could not read captured image.");
                    return;
                }

                Bitmap bitmap = scaleBitmapIfNeeded(rawBitmap, MAX_VISION_DIMENSION);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, baos);
                if (bitmap != rawBitmap) {
                    rawBitmap.recycle();
                }
                bitmap.recycle();

                String encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);

                JSONObject imgObj = new JSONObject();
                imgObj.put("data", "data:image/jpeg;base64," + encoded);
                imgObj.put("mimeType", "image/jpeg");

                JSONObject vBody = new JSONObject();
                vBody.put("message", message);
                vBody.put("image", imgObj);

                HttpResult result = postJson(VISION_URL, vBody);
                if (result.statusCode >= 400) {
                    try {
                        JSONObject errJson = new JSONObject(result.body);
                        reply = errJson.optString("reply", "Vision error code " + result.statusCode);
                    } catch (Exception ignored) {
                        reply = "Vision error code " + result.statusCode;
                    }
                } else {
                    JSONObject vResp = new JSONObject(result.body);
                    reply = vResp.optString("reply", "I cannot see clearly.");
                }
            } catch (SocketTimeoutException e) {
                reply = "Vision request timed out.";
            } catch (UnknownHostException e) {
                reply = "There is no internet connection.";
            } catch (Exception e) {
                reply = "Vision error: " + e.getClass().getSimpleName();
            }

            postBotMessage(reply);
        }).start();
    }

    private Bitmap scaleBitmapIfNeeded(Bitmap source, int maxDimension) {
        int width = source.getWidth();
        int height = source.getHeight();
        if (width <= maxDimension && height <= maxDimension) {
            return source;
        }
        float ratio = Math.min((float) maxDimension / width, (float) maxDimension / height);
        int newWidth = Math.max(1, Math.round(width * ratio));
        int newHeight = Math.max(1, Math.round(height * ratio));
        return Bitmap.createScaledBitmap(source, newWidth, newHeight, true);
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
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }

            return new HttpResult(statusCode, sb.toString());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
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
                    if (i < arr.length() - 1) sb.append("\n");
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
            setStatus("Ready", 0xFF8BC34A);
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
        sendServiceControl("pause_mic");

        try {
            if (speechRecognizer != null) {
                speechRecognizer.destroy();
                speechRecognizer = null;
            }

            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            speechRecognizer.setRecognitionListener(this);

            Intent recognizerIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            recognizerIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");

            setStatus("Listening...", 0xFF42A5F5);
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
            try {
                speechRecognizer.destroy();
            } catch (Exception ignored) {}
            speechRecognizer = null;
        }

        if (wasActive) {
            sendServiceControl("resume_mic");
        }

        if (resetStatus) {
            setStatus("Ready", 0xFF8BC34A);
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
        setStatus("Thinking...", 0xFFFFD54F);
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
        boolean filesOk = FileControlHelper.hasStorageAccess(this);
        boolean sysOk = DeviceControlHelper.canWriteSystemSettings(this);
        boolean dndOk = DeviceControlHelper.hasDndPolicyAccess(this);

        String[] items = new String[]{
                (filesOk ? "✓ " : "○ ") + "All Files Access (create/read/delete files)",
                (sysOk ? "✓ " : "○ ") + "Modify System Settings (brightness/rotate)",
                (dndOk ? "✓ " : "○ ") + "Do Not Disturb Access (silent ringer mode)"
        };

        new AlertDialog.Builder(this)
                .setTitle("Vamshi Phone Body Permissions")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        if (!FileControlHelper.openStoragePermissionSettings(this)) {
                            Toast.makeText(this, "Storage permission already handled below Android 11", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 1) {
                        DeviceControlHelper.openWriteSettingsPermission(this);
                    } else if (which == 2) {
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
            btnScreenShare.setTextColor(0xFF4CAF50);
            btnScreenShare.setBackgroundTintList(ColorStateList.valueOf(0xFF0D2614));
        } else {
            btnScreenShare.setText("Screen Eye");
            btnScreenShare.setTextColor(0xFFFF5252);
            btnScreenShare.setBackgroundTintList(ColorStateList.valueOf(0xFF1A0000));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshScreenShareButton();
    }

    @Override
    protected void onDestroy() {
        if (actionResultReceiver != null) {
            try {
                unregisterReceiver(actionResultReceiver);
            } catch (Exception ignored) {}
            actionResultReceiver = null;
        }
        stopMic(false);
        super.onDestroy();
    }
}
