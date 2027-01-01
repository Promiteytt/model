package dev.astra.voice;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Foreground service owns capture and overlay; neither is started by a boot receiver. */
public final class VoiceService extends Service {
    static final String ACTION_START = "dev.astra.voice.START";
    static final String ACTION_STOP = "dev.astra.voice.STOP";
    static final String ACTION_RESET = "dev.astra.voice.RESET";
    static final String ACTION_REFRESH = "dev.astra.voice.REFRESH";
    private static final String CHANNEL = "astra_microphone";
    private static final int NOTIFICATION = 41;
    static volatile boolean running;

    private enum State { OFF, LISTENING, WAITING, SPEAKING }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService turns = Executors.newSingleThreadExecutor();
    private final ExecutorService controls = Executors.newSingleThreadExecutor();
    private AppSettings preferences;
    private WindowManager windows;
    private WindowManager.LayoutParams layout;
    private TextView bubble;
    private SpeechRecognizer recognizer;
    private TextToSpeech speaker;
    private AudioManager audio;
    private AudioFocusRequest speechFocus;
    private long speechFocusCycle;
    private boolean speakerReady;
    private boolean destroyed;
    private volatile boolean active;
    private volatile long generation;
    private long recognitionCycle;
    private State state = State.OFF;
    private int recognitionRetries;
    private String finalUtterance;
    private BridgeClient.Call pendingCall;
    private String pendingRequestId;
    private Future<?> turnTask;
    private Future<?> controlBarrier;
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) deactivate(true);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        preferences = new AppSettings(this);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        NotificationManager notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Голосовой помощник",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Показывает состояние микрофона и позволяет остановить помощника");
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver,
                new IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_STOP : intent.getAction();
        if (ACTION_STOP.equals(action)) { stopSelf(); return START_NOT_STICKY; }
        if (!preferences.paired() || !Settings.canDrawOverlays(this)
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Сначала открой приложение, подключи игрока и выдай разрешения");
            stopSelf(); return START_NOT_STICKY;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            else startForeground(NOTIFICATION, notification());
            if (!running) {
                running = true;
                initializeVoice();
                createOverlay();
            }
            if (ACTION_RESET.equals(action)) resetConversation();
            if (ACTION_REFRESH.equals(action)) resizeOverlay();
        } catch (RuntimeException exception) {
            toast("Не удалось запустить кнопку. Проверь разрешения и открой приложение заново.");
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void initializeVoice() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Нет службы распознавания речи. Установи или включи речевые службы Android.");
        } else {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        }
        speaker = new TextToSpeech(this, result -> main.post(() -> {
            if (destroyed || speaker == null) return;
            if (result != TextToSpeech.SUCCESS) {
                toast("Не удалось включить озвучку. Проверь настройки синтеза речи Android.");
                return;
            }
            int language = speaker.setLanguage(Locale.forLanguageTag("ru-RU"));
            speakerReady = language != TextToSpeech.LANG_MISSING_DATA && language != TextToSpeech.LANG_NOT_SUPPORTED;
            if (!speakerReady) toast("Установи русский голос в настройках синтеза речи Android.");
            speaker.setSpeechRate(1.05f);
            speaker.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
        }));
        speaker.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) { }
            @Override public void onDone(String utteranceId) {
                main.post(() -> {
                    if (active && state == State.SPEAKING && utteranceId.equals(finalUtterance)) {
                        finalUtterance = null;
                        releaseSpeechFocus();
                        main.postDelayed(VoiceService.this::listen, 550);
                    }
                });
            }
            @Override public void onError(String utteranceId) {
                main.post(() -> {
                    if (active && finalUtterance != null && utteranceId.startsWith("reply-" + generation + "-")) {
                        deactivate(false);
                        toast("Не удалось озвучить ответ. Проверь речевые службы Android.");
                    }
                });
            }
        });
    }

    private void createOverlay() {
        windows = (WindowManager) getSystemService(WINDOW_SERVICE);
        bubble = new TextView(this);
        bubble.setGravity(Gravity.CENTER);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(13);
        bubble.setElevation(dp(8));
        bubble.setPadding(dp(5), dp(5), dp(5), dp(5));
        layout = new WindowManager.LayoutParams(dp(preferences.sizeDp()), dp(preferences.sizeDp()),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.TOP | Gravity.START;
        layout.x = preferences.overlayX();
        layout.y = preferences.overlayY();
        clampPosition();
        bubble.setOnClickListener(view -> toggle());
        bubble.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int originalX, originalY;
            private boolean moved;
            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX(); downY = event.getRawY();
                        originalX = layout.x; originalY = layout.y; moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (Math.abs(dx) + Math.abs(dy) > dp(8)) moved = true;
                        if (moved) {
                            layout.x = originalX + Math.round(dx);
                            layout.y = originalY + Math.round(dy);
                            clampPosition(); updateLayout();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved) preferences.position(layout.x, layout.y);
                        else view.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        preferences.position(layout.x, layout.y);
                        return true;
                    default: return true;
                }
            }
        });
        windows.addView(bubble, layout);
        updateState(State.OFF);
    }

    private void toggle() {
        if (state == State.SPEAKING && active) {
            // Tap interrupts playback; capture resumes only after playback is stopped.
            generation++;
            finalUtterance = null;
            speaker.stop();
            releaseSpeechFocus();
            main.removeCallbacksAndMessages(null);
            main.postDelayed(this::listen, 250);
            return;
        }
        if (active) { deactivate(true); return; }
        if (!speakerReady) { toast("Русский голос ещё не готов. Проверь синтез речи Android."); return; }
        if (recognizer == null) { toast("Нет службы распознавания речи Android"); return; }
        active = true;
        generation++;
        recognitionRetries = 0;
        listen();
    }

    private void listen() {
        if (destroyed || !active || recognizer == null) return;
        // Audio focus controls playback, not microphone access. The recognizer
        // may request its own focus; competing with it can stop capture instantly.
        releaseSpeechFocus();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            deactivate(true); toast("Разрешение на микрофон отозвано"); return;
        }
        final long cycle = ++recognitionCycle;
        recognizer.setRecognitionListener(new RecognitionListener() {
            private boolean current() { return active && !destroyed && cycle == recognitionCycle && state == State.LISTENING; }
            @Override public void onReadyForSpeech(Bundle params) { }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float rmsDb) { }
            @Override public void onBufferReceived(byte[] buffer) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onPartialResults(Bundle partial) { }
            @Override public void onEvent(int type, Bundle params) { }
            @Override public void onResults(Bundle results) {
                if (!current()) return;
                ArrayList<String> candidates = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                String text = candidates == null || candidates.isEmpty() ? "" : candidates.get(0).trim();
                if (text.isEmpty()) { retryListening(800); return; }
                recognitionRetries = 0;
                requestReply(text);
            }
            @Override public void onError(int error) {
                if (!current()) return;
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    retryListening(900);
                } else if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && recognitionRetries++ < 3) {
                    retryListening(1600);
                } else {
                    deactivate(false);
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) toast("Проверь разрешение на микрофон");
                    else if (error == SpeechRecognizer.ERROR_AUDIO) {
                        toast("Служба распознавания не получила звук. Проверь доступ к микрофону и голосовой чат игры.");
                    }
                    else if (error == SpeechRecognizer.ERROR_NETWORK || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) {
                        toast("Служба распознавания недоступна. Проверь интернет и нажми кнопку снова.");
                    } else toast("Распознавание остановлено. Проверь речевые службы и нажми кнопку снова.");
                }
            }
        });
        Intent speech = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        speech.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        speech.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU");
        speech.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        speech.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        speech.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true); // Preference; providers may ignore it.
        speech.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L);
        updateState(State.LISTENING);
        try { recognizer.startListening(speech); }
        catch (RuntimeException exception) {
            deactivate(false); toast("Не удалось включить распознавание речи");
        }
    }

    private void retryListening(long delay) {
        recognitionCycle++;
        recognizer.cancel();
        main.postDelayed(this::listen, delay);
    }

    private void requestReply(String text) {
        final long requestGeneration = generation;
        final BridgeClient client;
        try { client = new BridgeClient(preferences); }
        catch (Exception exception) { deactivate(false); toast("Проверь адрес моста в приложении"); return; }
        recognitionCycle++;
        recognizer.cancel();
        updateState(State.WAITING);
        BridgeClient.Call call = new BridgeClient.Call();
        pendingCall = call;
        final String requestId = UUID.randomUUID().toString();
        pendingRequestId = requestId;
        Future<?> barrier = controlBarrier;
        turnTask = turns.submit(() -> {
            try {
                // Serialize a previous cancellation/reset before the next paid request.
                if (barrier != null) barrier.get(12, TimeUnit.SECONDS);
                if (Thread.currentThread().isInterrupted() || generation != requestGeneration || !active) return;
                JSONObject response = client.post("/v1/jobs", new JSONObject()
                        .put("text", text).put("request_id", requestId), true, false, call);
                String jobId = response.getString("job_id");
                if (generation != requestGeneration || !active || Thread.currentThread().isInterrupted()) return;
                // Short HTTP requests let coding tasks run for minutes without a long socket timeout.
                long deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.HOURS.toMillis(2);
                while ("queued".equals(response.optString("status")) || "running".equals(response.optString("status"))) {
                    if (generation != requestGeneration || !active || Thread.currentThread().isInterrupted()) return;
                    if (android.os.SystemClock.elapsedRealtime() > deadline) {
                        client.post("/v1/cancel", new JSONObject().put("job_id", jobId), true, false, null);
                        throw new BridgeClient.ApiException(408, "Задача превысила время ожидания. Проверь результат на сервере.");
                    }
                    String progress = response.optString("progress", "Выполняет");
                    main.post(() -> {
                        if (!destroyed && active && generation == requestGeneration && state == State.WAITING) {
                            bubble.setText("Астра\n" + progress);
                            bubble.setContentDescription("Астра: " + progress + ". Нажми, чтобы остановить задачу.");
                        }
                    });
                    Thread.sleep(1000);
                    response = client.post("/v1/jobs/status", new JSONObject().put("job_id", jobId), true, false, call);
                }
                if (!"completed".equals(response.optString("status"))) {
                    throw new BridgeClient.ApiException(409, response.optString("message", "Задача остановлена"));
                }
                String reply = response.getString("reply").trim();
                if (reply.isEmpty()) throw new java.io.IOException("Пустой ответ");
                main.post(() -> {
                    if (destroyed || !active || generation != requestGeneration) return;
                    pendingCall = null;
                    pendingRequestId = null;
                    speakReply(reply);
                });
            } catch (Exception exception) {
                main.post(() -> {
                    if (destroyed || !active || generation != requestGeneration) return;
                    pendingCall = null;
                    deactivate(true);
                    toast(MainActivity.userError(exception));
                });
            }
        });
    }

    private void speakReply(String reply) {
        updateState(State.SPEAKING);
        if (!requestSpeechFocus()) {
            deactivate(false);
            toast("Сейчас не удалось включить озвучку. Заверши звонок или другое воспроизведение и нажми кнопку снова.");
            return;
        }
        // The reply is never assigned to a TextView, Toast, notification or log.
        int maximum = Math.min(3000, TextToSpeech.getMaxSpeechInputLength() - 1);
        String idBase = "reply-" + generation + "-" + UUID.randomUUID() + "-";
        int chunks = (reply.length() + maximum - 1) / maximum;
        finalUtterance = idBase + (chunks - 1);
        for (int i = 0; i < chunks; i++) {
            int begin = i * maximum;
            int end = Math.min(reply.length(), begin + maximum);
            int result = speaker.speak(reply.substring(begin, end), i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD,
                    null, idBase + i);
            if (result == TextToSpeech.ERROR) {
                deactivate(false); toast("Не удалось озвучить ответ"); return;
            }
        }
    }

    private boolean requestSpeechFocus() {
        releaseSpeechFocus();
        if (audio == null) return false;
        final long cycle = ++speechFocusCycle;
        speechFocus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(change -> {
                    // Ignore delayed callbacks from previous replies. Playback
                    // interruptions must not be reported as microphone failures.
                    if (destroyed || !active || cycle != speechFocusCycle || speechFocus == null
                            || state != State.SPEAKING) return;
                    if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        deactivate(false);
                        toast("Озвучка прервана другим приложением. Нажми кнопку, чтобы продолжить разговор.");
                    }
                }, main).build();
        try {
            if (audio.requestAudioFocus(speechFocus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return true;
        } catch (RuntimeException ignored) { }
        releaseSpeechFocus();
        return false;
    }

    private void releaseSpeechFocus() {
        // Invalidate queued callbacks before abandoning focus.
        speechFocusCycle++;
        AudioFocusRequest previous = speechFocus;
        speechFocus = null;
        if (audio != null && previous != null) {
            try { audio.abandonAudioFocusRequest(previous); }
            catch (RuntimeException ignored) { }
        }
    }

    private void deactivate(boolean cancelRemote) {
        boolean wasWaiting = state == State.WAITING;
        final String requestToCancel = pendingRequestId;
        pendingRequestId = null;
        active = false;
        generation++;
        recognitionCycle++;
        finalUtterance = null;
        main.removeCallbacksAndMessages(null);
        if (recognizer != null) recognizer.cancel();
        if (speaker != null) speaker.stop();
        if (pendingCall != null) { pendingCall.cancel(); pendingCall = null; }
        if (turnTask != null) { turnTask.cancel(true); turnTask = null; }
        releaseSpeechFocus();
        updateState(State.OFF);
        if (cancelRemote && wasWaiting && preferences.paired()) {
            try {
                BridgeClient client = new BridgeClient(preferences);
                controlBarrier = controls.submit(() -> {
                    try {
                        JSONObject request = new JSONObject();
                        if (requestToCancel != null) request.put("request_id", requestToCancel);
                        client.post("/v1/cancel", request, true, false, null);
                    }
                    catch (Exception ignored) { /* Local microphone is stopped regardless of network. */ }
                });
            } catch (Exception ignored) { }
        }
    }

    private void resetConversation() {
        deactivate(false);
        try {
            BridgeClient client = new BridgeClient(preferences);
            controlBarrier = controls.submit(() -> {
                try {
                    client.post("/v1/reset", new JSONObject(), true, false, null);
                    main.post(() -> toast("Новый разговор начат. Нажми кнопку, чтобы говорить."));
                } catch (Exception exception) {
                    main.post(() -> toast(MainActivity.userError(exception)));
                }
            });
        } catch (Exception exception) { toast("Проверь привязку игрока в приложении"); }
    }

    private void updateState(State next) {
        state = next;
        if (bubble == null) return;
        String text;
        int color;
        switch (next) {
            case LISTENING: text = "Голос\nСлушаю"; color = Color.rgb(31, 118, 75); break;
            case WAITING: text = "Астра\nДумает"; color = Color.rgb(133, 94, 12); break;
            case SPEAKING: text = "Астра\nГоворит"; color = Color.rgb(38, 86, 156); break;
            default: text = "Голос\nВыкл."; color = Color.rgb(80, 87, 89);
        }
        bubble.setText(text);
        bubble.setContentDescription(text.replace('\n', ' ') + ". Нажмите для управления микрофоном, перетащите для перемещения.");
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(24));
        background.setStroke(dp(2), Color.WHITE);
        bubble.setBackground(background);
        if (!destroyed) getSystemService(NotificationManager.class).notify(NOTIFICATION, notification());
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, VoiceService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent reset = PendingIntent.getService(this, 2, new Intent(this, VoiceService.class).setAction(ACTION_RESET), PendingIntent.FLAG_IMMUTABLE);
        String text;
        switch (state) {
            case LISTENING: text = "Микрофон включён — слушаю"; break;
            case WAITING: text = "Ожидаю Астру — микрофон приостановлен"; break;
            case SPEAKING: text = "Астра говорит — микрофон приостановлен"; break;
            default: text = "Микрофон выключен — нажми плавающую кнопку";
        }
        return new Notification.Builder(this, CHANNEL).setSmallIcon(dev.astra.voice.R.drawable.ic_mic)
                .setContentTitle("Астра — голосовой помощник").setContentText(text)
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, "Новый разговор", reset).build())
                .addAction(new Notification.Action.Builder(null, "Остановить", stop).build()).build();
    }

    private void resizeOverlay() {
        if (layout == null) return;
        layout.width = dp(preferences.sizeDp());
        layout.height = dp(preferences.sizeDp());
        clampPosition(); updateLayout();
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (layout != null) { clampPosition(); updateLayout(); }
    }
    private void clampPosition() {
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        layout.x = Math.max(0, Math.min(layout.x, Math.max(0, metrics.widthPixels - layout.width)));
        layout.y = Math.max(0, Math.min(layout.y, Math.max(0, metrics.heightPixels - layout.height - dp(48))));
    }
    private void updateLayout() {
        try { windows.updateViewLayout(bubble, layout); }
        catch (RuntimeException exception) { stopSelf(); }
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private void toast(String message) {
        if (!destroyed) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
    @Override public void onTaskRemoved(Intent rootIntent) { stopSelf(); }
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        deactivate(true);
        destroyed = true;
        running = false;
        try { unregisterReceiver(screenReceiver); } catch (IllegalArgumentException ignored) { }
        if (recognizer != null) recognizer.destroy();
        if (speaker != null) speaker.shutdown();
        if (windows != null && bubble != null) {
            try { windows.removeView(bubble); } catch (RuntimeException ignored) { }
        }
        turns.shutdownNow();
        controls.shutdown(); // Permit a queued bounded cancellation request to finish.
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
