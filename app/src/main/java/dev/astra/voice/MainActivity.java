package dev.astra.voice;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int PERMISSIONS = 20;
    private static final int OVERLAY_PERMISSION = 21;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private AppSettings preferences;
    private EditText address;
    private EditText code;
    private CheckBox developmentHttp;
    private TextView status;
    private Button pairButton;
    private boolean requestingStart;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = new AppSettings(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int margin = dp(22);
        column.setPadding(margin, margin, margin, margin);
        column.setBackgroundColor(Color.rgb(243, 246, 242));
        scroll.addView(column);
        setContentView(scroll);

        TextView title = label(column, "Астра — голос", 28);
        title.setTextColor(Color.rgb(36, 73, 56));
        label(column, "Голосовой агент поверх Minecraft Bedrock", 16);
        label(column, "1. В игре введи /astra pair.\n2. Введи адрес моста и код.\n3. Запусти кнопку и вернись в Minecraft.", 16);

        label(column, "Адрес голосового моста", 14);
        address = new EditText(this);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSingleLine(true);
        address.setHint("https://voice.example.org");
        address.setText(preferences.url());
        column.addView(address, fullWidth());

        developmentHttp = new CheckBox(this);
        developmentHttp.setText("Разрешить HTTP для разработки (без шифрования)");
        developmentHttp.setChecked(preferences.allowHttp());
        column.addView(developmentHttp, fullWidth());

        label(column, "Код из /astra pair", 14);
        code = new EditText(this);
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setSingleLine(true);
        code.setHint("8 цифр");
        code.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        column.addView(code, fullWidth());
        pairButton = button(column, "Связать с игроком", this::pair);
        status = label(column, "", 16);

        label(column, "Ответы Астры звучат только голосом. Текст ответов на экране и в игровом чате не показывается.", 15);
        label(column, "С правом astravoice.agent Астра создаёт плагины, изменяет файлы и выполняет задачи на сервере. Долгие задачи продолжаются, пока кнопка жёлтая. Нажатие останавливает задачу; уже сделанные изменения сохраняются.", 15);
        button(column, "Запустить кнопку поверх игры", this::requestStart);
        button(column, "Остановить кнопку и микрофон", () -> {
            stopService(new Intent(this, VoiceService.class));
            refreshStatus();
            toast("Кнопка и микрофон остановлены");
        });
        button(column, "Открыть Minecraft", () -> {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.mojang.minecraftpe");
            if (launch != null) startActivity(launch);
            else toast("Minecraft не найден. Открой игру вручную.");
        });
        button(column, "Новый разговор (/new)", () -> new AlertDialog.Builder(this)
                .setMessage("Очистить историю разговора с Астрой? Это не обновляет баланс или лимиты провайдера.")
                .setPositiveButton("Очистить", (dialog, which) -> resetConversation())
                .setNegativeButton("Отмена", null).show());

        TextView sizeLabel = label(column, "Размер кнопки: " + preferences.sizeDp() + " dp", 15);
        SeekBar size = new SeekBar(this);
        size.setMax(76);
        size.setProgress(preferences.sizeDp() - 64);
        size.setContentDescription("Размер плавающей кнопки");
        size.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                preferences.size(progress + 64);
                sizeLabel.setText("Размер кнопки: " + (progress + 64) + " dp");
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (VoiceService.running) startService(new Intent(MainActivity.this, VoiceService.class)
                        .setAction(VoiceService.ACTION_REFRESH));
            }
        });
        column.addView(size, fullWidth());

        label(column, "Кнопку можно перетаскивать. Серый — микрофон выключен; зелёный — слушает; жёлтый — ждёт ответ; синий — говорит. Нажми во время ответа, чтобы прервать Астру и сказать новое сообщение.", 15);
        label(column, "Распознавание речи и озвучка используют службы Android. Они могут отправлять речь своему провайдеру и требовать интернет. Мост получает распознанный текст, а не запись микрофона. Экран игры не записывается. Наушники помогут избежать эха.", 14);
        button(column, "Отвязать приложение", () -> new AlertDialog.Builder(this)
                .setMessage("Удалить привязку с этого телефона? Для повторного подключения понадобится новый код из игры.")
                .setPositiveButton("Отвязать", (dialog, which) -> {
                    stopService(new Intent(this, VoiceService.class));
                    preferences.forget();
                    refreshStatus();
                }).setNegativeButton("Отмена", null).show());
        refreshStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        if (status != null) refreshStatus();
    }

    private void pair() {
        String pairingCode = code.getText().toString().trim();
        if (!pairingCode.matches("[0-9]{8}")) { toast("Введи 8 цифр из команды /astra pair"); return; }
        final String url;
        final boolean allowHttp = developmentHttp.isChecked();
        try { url = BridgeClient.validateUrl(address.getText().toString(), allowHttp); }
        catch (Exception exception) { toast(exception.getMessage()); return; }
        stopService(new Intent(this, VoiceService.class));
        pairButton.setEnabled(false);
        status.setText("Проверяем код…");
        network.execute(() -> {
            try {
                JSONObject result = new BridgeClient(url, "", allowHttp).post("/v1/pair",
                        new JSONObject().put("code", pairingCode), false, false, null);
                String token = result.getString("token");
                String playerName = result.getString("player_name");
                if (token.isEmpty() || token.length() > 4096 || playerName.length() > 100) {
                    throw new java.io.IOException("Сервер вернул некорректную привязку");
                }
                preferences.connection(url, allowHttp);
                preferences.pairedAs(token, playerName);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    code.setText("");
                    address.setText(url);
                    pairButton.setEnabled(true);
                    refreshStatus();
                    toast("Приложение связано с " + playerName);
                });
            } catch (Exception exception) {
                String message = userError(exception);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    pairButton.setEnabled(true);
                    status.setText(message);
                });
            }
        });
    }

    private void requestStart() {
        if (!preferences.paired()) { toast("Сначала свяжи приложение с игроком"); return; }
        if (!preferences.consentGiven()) {
            new AlertDialog.Builder(this).setTitle("Голосовой помощник")
                    .setMessage("Нужны микрофон и кнопка поверх игры. Микрофон включается нажатием кнопки и выключается повторным нажатием во время прослушивания или ожидания. Во время ответа Астры микрофон приостановлен. Распознавание и озвучка могут использовать сетевые службы Android; мост получает текст твоих слов. Разрешить работу помощника?")
                    .setPositiveButton("Продолжить", (dialog, which) -> {
                        preferences.consent(); requestStart();
                    }).setNegativeButton("Отмена", null).show();
            return;
        }
        requestingStart = true;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS}, PERMISSIONS);
            else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSIONS);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())), OVERLAY_PERMISSION);
            } catch (Exception exception) {
                requestingStart = false;
                toast("Разреши показ поверх других приложений в настройках Android");
            }
            return;
        }
        requestingStart = false;
        try {
            // Android 14+ requires starting the microphone service from a visible Activity.
            startForegroundService(new Intent(this, VoiceService.class).setAction(VoiceService.ACTION_START));
            status.setText("Кнопка запущена. Вернись в Minecraft и нажми её, чтобы включить микрофон.");
        } catch (RuntimeException exception) {
            toast("Не удалось запустить службу. Проверь разрешения и повтори запуск из этого приложения.");
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == PERMISSIONS && requestingStart) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) requestStart();
            else { requestingStart = false; toast("Без разрешения на микрофон голосовой помощник не работает"); }
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == OVERLAY_PERMISSION && requestingStart) {
            if (Settings.canDrawOverlays(this)) requestStart();
            else { requestingStart = false; toast("Нужно разрешение на показ кнопки поверх игры"); }
        }
    }

    private void resetConversation() {
        if (!preferences.paired()) { toast("Сначала свяжи приложение с игроком"); return; }
        if (VoiceService.running) {
            startService(new Intent(this, VoiceService.class).setAction(VoiceService.ACTION_RESET));
            return;
        }
        network.execute(() -> {
            try {
                new BridgeClient(preferences).post("/v1/reset", new JSONObject(), true, false, null);
                runOnUiThread(() -> toast("Новый разговор начат"));
            } catch (Exception exception) {
                runOnUiThread(() -> toast(userError(exception)));
            }
        });
    }

    private void refreshStatus() {
        if (!preferences.paired()) status.setText("Игрок пока не подключён");
        else status.setText("Игрок: " + preferences.playerName() + "\n" + preferences.url()
                + (VoiceService.running ? "\nКнопка работает" : "\nКнопка остановлена"));
    }

    static String userError(Exception exception) {
        if (exception instanceof BridgeClient.ApiException) return exception.getMessage();
        if (exception instanceof java.net.SocketTimeoutException) return "Сервер не ответил. Проверь результат задачи перед повтором.";
        if (exception instanceof javax.net.ssl.SSLException) return "Не удалось проверить защищённое соединение с мостом.";
        return "Не удалось связаться с мостом. Проверь адрес, интернет и привязку игрока.";
    }

    private TextView label(LinearLayout parent, String text, int sp) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sp);
        view.setTextColor(Color.rgb(35, 47, 40));
        view.setPadding(0, dp(8), 0, dp(8));
        parent.addView(view, fullWidth());
        return view;
    }
    private Button button(LinearLayout parent, String text, Runnable action) {
        Button view = new Button(this);
        view.setText(text);
        view.setAllCaps(false);
        view.setOnClickListener(ignored -> action.run());
        parent.addView(view, fullWidth());
        return view;
    }
    private LinearLayout.LayoutParams fullWidth() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private void toast(String text) {
        if (!isDestroyed()) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
    @Override protected void onDestroy() {
        requestingStart = false;
        network.shutdown();
        super.onDestroy();
    }
}
