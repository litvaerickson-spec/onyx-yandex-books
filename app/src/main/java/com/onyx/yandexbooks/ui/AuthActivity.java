package com.onyx.yandexbooks.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.onyx.yandexbooks.R;
import com.onyx.yandexbooks.core.auth.LocalAuthServer;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.eink.EinkScrollView;
import com.onyx.yandexbooks.core.eink.EpdController;
import com.onyx.yandexbooks.core.network.HttpClientFactory;
import com.onyx.yandexbooks.core.storage.AppSettings;
import com.onyx.yandexbooks.core.ui.EinkNotice;
import com.onyx.yandexbooks.core.ui.EinkSystemBarsHelper;
import com.onyx.yandexbooks.core.ui.OrientationHelper;
import com.onyx.yandexbooks.core.ui.UiScaleHelper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.security.SecureRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Универсальный экран авторизации в Яндекс Книги.
 * Поддерживает 5 способов входа (не зависит от одной сети!):
 * 1. Встроенный браузер прямо на устройстве (включая QR-код Яндекс Ключа).
 * 2. Облачный мост через интернет (любая сеть со смартфона: 4G / LTE / другой Wi-Fi).
 * 3. Локальный Wi-Fi мост устройства (если устройства в одной сети или режим модема).
 * 4. Загрузка файла токена yandex_token.txt с внутренней памяти/SD-карты по USB.
 * 5. Прямой ввод токена или ссылки вручную.
 */
public class AuthActivity extends Activity {

    private static final String TAG = "AuthActivity";
    private static final int REQUEST_WEBVIEW = 1002;
    private static final int REQUEST_READ_STORAGE = 1003;
    private static final Pattern TOKEN_REGEX = Pattern.compile("y0_[A-Za-z0-9_-]{15,}");

    private EinkScrollView authScrollView;
    private ImageView qrImageView;
    private TextView localUrlTextView;
    private TextView statusTextView;
    private Button btnOpenWebView;
    private Button btnImportFile;
    private Button manualTokenButton;
    private Button retryButton;

    private TokenStorage tokenStorage;
    private LocalAuthServer localAuthServer;
    private boolean localServerStarted = false;
    private AlertDialog activeDialog;

    private String cloudSessionId;
    private volatile java.util.concurrent.Future<?> cloudPollFuture;
    private volatile Call activeCloudCall;
    private volatile boolean isCloudPolling = false;
    private volatile boolean cloudRelayOptIn = false;
    private static final String SESSION_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final long MAX_TOKEN_FILE_BYTES = 64L * 1024L;

    private static final String BOOKMATE_CLIENT_ID = "4483e97bab6e486a9822973109a14d05";
    private static final String DIRECT_AUTH_URL = "https://oauth.yandex.ru/authorize?response_type=token&client_id=" + BOOKMATE_CLIENT_ID + "&force_confirm=yes";

    @Override
    protected void attachBaseContext(Context newBase) {
        AppSettings settings = new AppSettings(newBase);
        super.attachBaseContext(UiScaleHelper.wrapBaseContext(newBase, settings.getUiScale()));
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        AppSettings settings = new AppSettings(this);
        UiScaleHelper.applyScale(this, settings.getUiScale());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppSettings settings = new AppSettings(this);
        UiScaleHelper.applyScale(this, settings.getUiScale());
        super.onCreate(savedInstanceState);
        OrientationHelper.applyLibraryOrientation(this, settings);
        EinkSystemBarsHelper.applyStatusBarTheme(this, false);
        setContentView(R.layout.activity_auth);
        UiScaleHelper.enhanceEinkContrast(findViewById(android.R.id.content));

        cloudRelayOptIn = (savedInstanceState != null && savedInstanceState.getBoolean("state_cloud_relay_opt_in", false));

        authScrollView = (EinkScrollView) findViewById(R.id.auth_scroll_view);
        qrImageView = (ImageView) findViewById(R.id.qr_image);
        localUrlTextView = (TextView) findViewById(R.id.local_url_text);
        statusTextView = (TextView) findViewById(R.id.status_text);
        btnOpenWebView = (Button) findViewById(R.id.btn_open_webview);
        btnImportFile = (Button) findViewById(R.id.btn_import_file);
        manualTokenButton = (Button) findViewById(R.id.manual_token_button);
        retryButton = (Button) findViewById(R.id.retry_button);

        tokenStorage = new TokenStorage(this);

        setupLocalServer();

        btnOpenWebView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = new Intent(AuthActivity.this, AuthWebViewActivity.class);
                startActivityForResult(intent, REQUEST_WEBVIEW);
            }
        });

        btnImportFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!hasStorageReadPermission()) {
                    requestStoragePermission();
                    return;
                }
                startBackgroundFileImport();
            }
        });

        retryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!cloudRelayOptIn) {
                    EinkNotice.showConfirm(
                            AuthActivity.this,
                            "Облачный мост (4G)",
                            "Включить авторизацию через внешний шлюз ntfy.sh?\n\nБудет создана случайная 24-символьная сессия, чтобы подтвердить вход со смартфона из любой сети.",
                            "Включить",
                            "Отмена",
                            new Runnable() {
                                @Override
                                public void run() {
                                    cloudRelayOptIn = true;
                                    startAuthorizationFlow();
                                    EinkNotice.show(AuthActivity.this, "Сетевой статус", "Облачный мост включен.");
                                }
                            },
                            null
                    );
                } else {
                    startAuthorizationFlow();
                    EinkNotice.show(AuthActivity.this, "Сетевой статус", "Сетевой статус обновлен.");
                }
            }
        });

        manualTokenButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showManualTokenDialog();
            }
        });

        startAuthorizationFlow();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        boolean isPageOrVolume = keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                || keyCode == KeyEvent.KEYCODE_PAGE_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP;
        if (isPageOrVolume) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && authScrollView != null) {
                boolean down = (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN);
                authScrollView.pageScrollEink(down);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void setupLocalServer() {
        localAuthServer = new LocalAuthServer(new LocalAuthServer.ServerCallback() {
            @Override
            public void onTokenReceived(String token) {
                onAuthSuccess(token, "Локальный Wi-Fi мост");
            }
        });
        localServerStarted = localAuthServer.start();
    }

    private static String generateSecureTopicId() {
        StringBuilder sb = new StringBuilder(28);
        sb.append("ybk_");
        for (int i = 0; i < 24; i++) {
            sb.append(SESSION_CHARS.charAt(SECURE_RANDOM.nextInt(SESSION_CHARS.length())));
        }
        return sb.toString();
    }

    private void startAuthorizationFlow() {
        stopCloudPolling();

        if (!localServerStarted && localAuthServer != null) {
            localServerStarted = localAuthServer.start();
        }
        final String localIp = LocalAuthServer.getLocalIpAddress();

        if (!cloudRelayOptIn) {
            if (localServerStarted && localIp != null) {
                String localBridgeUrl = "http://" + localIp + ":" + LocalAuthServer.DEFAULT_PORT;
                localUrlTextView.setText(localBridgeUrl);
                statusTextView.setText("Локальный Wi-Fi мост активен (" + localIp + ":8888).\nДля облачного моста 4G (ntfy.sh) нажмите «Повтор».");
                Bitmap qrBitmap = generateQrBitmap(localBridgeUrl, 240, 240);
                if (qrBitmap != null) {
                    qrImageView.setVisibility(View.VISIBLE);
                    qrImageView.setImageBitmap(qrBitmap);
                    EpdController.requestFullRefresh(AuthActivity.this, qrImageView);
                }
            } else {
                qrImageView.setVisibility(View.GONE);
                localUrlTextView.setText("Облачный мост отключен до вашего подтверждения");
                statusTextView.setText("Нажмите «1. Войти на этом устройстве»,\nили «Повтор» чтобы включить облачный QR (ntfy.sh).");
            }
            return;
        }

        // Генерируем криптостойкий облачный сессионный топик (>= 24 символов)
        cloudSessionId = generateSecureTopicId();
        final String cloudUrl = "https://ntfy.sh/" + cloudSessionId;

        if (localIp != null) {
            localUrlTextView.setText(cloudUrl);
            if (localServerStarted) {
                statusTextView.setText("Интернет-мост: активен | Локальный Wi-Fi: " + localIp + ":8888\nОжидание подтверждения со смартфона...");
            } else {
                statusTextView.setText("Интернет-мост: активен | Локальный Wi-Fi: порт 8888 занят\nОжидание подтверждения со смартфона...");
            }
        } else {
            localUrlTextView.setText(cloudUrl);
            statusTextView.setText("Подключите Wi-Fi на устройстве для облачного входа\nили используйте импорт из файла / ручной ввод.");
        }

        // QR-код ведет на облачный шлюз ntfy.sh, доступный из любой мобильной сети (4G/LTE)
        Bitmap qrBitmap = generateQrBitmap(cloudUrl, 240, 240);
        if (qrBitmap != null) {
            qrImageView.setVisibility(View.VISIBLE);
            qrImageView.setImageBitmap(qrBitmap);
            EpdController.requestFullRefresh(AuthActivity.this, qrImageView);
        }

        sendCloudWelcomeNotice(cloudSessionId);
        startCloudPolling(cloudSessionId);
    }

    private void sendCloudWelcomeNotice(final String topic) {
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    OkHttpClient client = HttpClientFactory.getClient();
                    org.json.JSONObject json = new org.json.JSONObject();
                    json.put("topic", topic);
                    json.put("title", "Вход в Яндекс Книги — Onyx Boox");
                    json.put("message", "1. Нажмите «Войти в Яндекс» ниже.\n2. Скопируйте адрес страницы.\n3. Отправьте ссылку сюда (стрелочка) — устройство авторизуется!");
                    json.put("priority", 4);

                    org.json.JSONArray actions = new org.json.JSONArray();
                    org.json.JSONObject action = new org.json.JSONObject();
                    action.put("action", "view");
                    action.put("label", "1. Нажмите для входа в Яндекс");
                    action.put("url", DIRECT_AUTH_URL);
                    actions.put(action);
                    json.put("actions", actions);

                    okhttp3.RequestBody body = okhttp3.RequestBody.create(
                            okhttp3.MediaType.parse("application/json; charset=utf-8"),
                            json.toString()
                    );

                    Request request = new Request.Builder()
                            .url("https://ntfy.sh")
                            .post(body)
                            .build();

                    Response response = null;
                    try {
                        response = client.newCall(request).execute();
                    } finally {
                        if (response != null) {
                            response.close();
                        }
                    }
                    Log.i(TAG, "Posted JSON welcome notice to cloud relay");
                } catch (Exception e) {
                    Log.w(TAG, "Failed to post cloud notice: " + e.getMessage());
                }
            }
        });
    }

    private void startCloudPolling(final String topic) {
        isCloudPolling = true;
        cloudPollFuture = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().submit(new Runnable() {
            @Override
            public void run() {
                OkHttpClient client = HttpClientFactory.getClient();
                String pollUrl = "https://ntfy.sh/" + topic + "/raw?poll=1&since=all";
                Log.i(TAG, "Starting cloud relay poll");

                while (isCloudPolling && !Thread.currentThread().isInterrupted()) {
                    Response response = null;
                    try {
                        Request request = new Request.Builder()
                                .url(pollUrl)
                                .get()
                                .build();
                        Call call = client.newCall(request);
                        activeCloudCall = call;
                        response = call.execute();
                        if (response.isSuccessful() && response.body() != null) {
                            String body = response.body().string().trim();
                            if (!body.isEmpty()) {
                                final String token = extractToken(body);
                                if (token != null) {
                                    isCloudPolling = false;
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!isFinishing()) {
                                                onAuthSuccess(token, "Облачный интернет-мост");
                                            }
                                        }
                                    });
                                    break;
                                }
                            }
                        }
                    } catch (Exception e) {
                        Log.d(TAG, "Cloud poll tick: " + e.getMessage());
                    } finally {
                        activeCloudCall = null;
                        if (response != null) {
                            response.close();
                        }
                    }

                    if (!isCloudPolling) {
                        break;
                    }
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        });
    }

    private void stopCloudPolling() {
        isCloudPolling = false;
        Call call = activeCloudCall;
        activeCloudCall = null;
        if (call != null) {
            com.onyx.yandexbooks.core.util.IoQuietly.cancel(call);
        }
        if (cloudPollFuture != null) {
            cloudPollFuture.cancel(true);
            cloudPollFuture = null;
        }
    }

    private void onAuthSuccess(String token, String source) {
        stopCloudPolling();
        if (localAuthServer != null) {
            localAuthServer.stop();
            localServerStarted = false;
        }
        tokenStorage.saveTokens(token, "", 31536000L);
        setResult(RESULT_OK);
        finish();
    }

    private void startBackgroundFileImport() {
        EinkNotice.show(AuthActivity.this, "Импорт токена", "Поиск файла yandex_token.txt...");
        com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().execute(new Runnable() {
            @Override
            public void run() {
                final String foundToken = findTokenInExternalFiles();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        if (foundToken != null) {
                            onAuthSuccess(foundToken, "Файл");
                        } else {
                            showFileNotFoundDialog();
                        }
                    }
                });
            }
        });
    }

    private String findTokenInExternalFiles() {
        java.util.List<File> candidates = new java.util.ArrayList<>();
        
        File extDir = android.os.Environment.getExternalStorageDirectory();
        if (extDir != null) {
            candidates.add(new File(extDir, "yandex_token.txt"));
            candidates.add(new File(extDir, "Download/yandex_token.txt"));
            candidates.add(new File(extDir, "Downloads/yandex_token.txt"));
            candidates.add(new File(extDir, "Books/yandex_token.txt"));
        }
        candidates.add(new File("/sdcard/yandex_token.txt"));
        candidates.add(new File("/sdcard/Download/yandex_token.txt"));
        candidates.add(new File("/storage/emulated/0/yandex_token.txt"));
        candidates.add(new File("/storage/emulated/0/Download/yandex_token.txt"));
        candidates.add(new File("/mnt/sdcard/yandex_token.txt"));
        candidates.add(new File("/mnt/extsd/yandex_token.txt"));
        candidates.add(new File("/mnt/sdcard/Download/yandex_token.txt"));

        for (File file : candidates) {
            if (file.exists() && file.canRead() && file.length() > 0 && file.length() <= MAX_TOKEN_FILE_BYTES) {
                BufferedReader br = null;
                try {
                    br = new BufferedReader(new java.io.InputStreamReader(
                            new java.io.FileInputStream(file), java.nio.charset.Charset.forName("UTF-8")));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    int totalRead = 0;
                    while ((line = br.readLine()) != null && totalRead < MAX_TOKEN_FILE_BYTES) {
                        sb.append(line).append(' ');
                        totalRead += line.length() + 1;
                    }

                    String token = extractToken(sb.toString());
                    if (token != null) {
                        return token;
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Failed to read token file: " + file.getName(), e);
                } finally {
                    if (br != null) {
                        com.onyx.yandexbooks.core.util.IoQuietly.close(br);
                    }
                }
            }
        }
        return null;
    }

    private boolean tryImportTokenFromFile() {
        String token = findTokenInExternalFiles();
        if (token != null) {
            onAuthSuccess(token, "Файл");
            return true;
        }
        return false;
    }

    private boolean hasStorageReadPermission() {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        try {
            java.lang.reflect.Method checkSelf = Context.class.getMethod("checkSelfPermission", String.class);
            Object res = checkSelf.invoke(this, "android.permission.READ_EXTERNAL_STORAGE");
            return res instanceof Integer && ((Integer) res) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return true;
        }
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                java.lang.reflect.Method reqPerms = Activity.class.getMethod("requestPermissions", String[].class, int.class);
                reqPerms.invoke(this, new Object[]{new String[]{"android.permission.READ_EXTERNAL_STORAGE"}, REQUEST_READ_STORAGE});
            } catch (Throwable t) {
                Log.w(TAG, "Failed to request storage permission: " + t.getMessage());
            }
        }
    }

    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQUEST_READ_STORAGE) {
            if (grantResults != null && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startBackgroundFileImport();
            } else {
                EinkNotice.show(this, "Нет доступа к памяти", "Разрешите доступ к хранилищу, чтобы прочитать yandex_token.txt.");
            }
        }
    }

    private void showCleanDialog(AlertDialog.Builder builder) {
        if (isFinishing()) return;
        if (activeDialog != null && activeDialog.isShowing()) {
            com.onyx.yandexbooks.core.util.IoQuietly.dismiss(activeDialog);
        }
        AlertDialog dialog = builder.create();
        Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        activeDialog = dialog;
        dialog.show();
    }

    private void showFileNotFoundDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("Файл yandex_token.txt не найден");
        builder.setMessage("1. Подключите устройство к компьютеру или телефону по USB кабелю.\n\n" +
                "2. Создайте в корне памяти устройства текстовый файл yandex_token.txt и вставьте туда токен (y0_...).\n\n" +
                "3. Нажмите кнопку «Загрузить токен из файла» снова.\n\n" +
                "Либо воспользуйтесь кнопкой «Войти на этом устройстве».");
        builder.setPositiveButton("Понятно", null);
        showCleanDialog(builder);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_WEBVIEW && resultCode == RESULT_OK) {
            setResult(RESULT_OK);
            finish();
        }
    }

    private void showManualTokenDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(R.string.auth_manual_token_title);
        builder.setMessage("1. Откройте на компьютере или смартфоне ссылку:\n" + DIRECT_AUTH_URL +
                "\n\n2. Нажмите «Разрешить» для аккаунта Яндекс.\n\n3. Скопируйте адрес страницы (или токен y0_...) и вставьте сюда:");

        final EditText input = new EditText(this);
        input.setHint("y0_AgAAAA... или скопированная ссылка");
        input.setSingleLine(false);
        input.setLines(3);
        builder.setView(input);

        builder.setPositiveButton(R.string.btn_save, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                String text = input.getText().toString().trim();
                String token = extractToken(text);
                if (token != null && !token.isEmpty()) {
                    onAuthSuccess(token, "Ручной ввод");
                } else {
                    EinkNotice.show(AuthActivity.this, "Ошибка токена", "Не удалось распознать токен.\nТокен Яндекса должен начинаться с y0_");
                }
            }
        });
        builder.setNegativeButton(R.string.btn_cancel, null);
        showCleanDialog(builder);
    }

    private String extractToken(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        try {
            text = java.net.URLDecoder.decode(text, "UTF-8");
        } catch (Exception ignored) {}
        Matcher m = TOKEN_REGEX.matcher(text);
        if (m.find()) {
            return m.group();
        }
        return null;
    }

    public static Bitmap generateQrBitmap(String text, int width, int height) {
        try {
            QRCodeWriter writer = new QRCodeWriter();
            java.util.Map<com.google.zxing.EncodeHintType, Object> hints = new java.util.HashMap<>();
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            BitMatrix bitMatrix = writer.encode(text, BarcodeFormat.QR_CODE, width, height, hints);
            int[] pixels = new int[width * height];
            for (int y = 0; y < height; y++) {
                int rowOffset = y * width;
                for (int x = 0; x < width; x++) {
                    pixels[rowOffset + x] = bitMatrix.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
            return bitmap;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getRepeatCount() > 0) {
                return true;
            }
            if (authScrollView != null) {
                authScrollView.pageScrollEink(true);
            }
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.getRepeatCount() > 0) {
                return true;
            }
            if (authScrollView != null) {
                authScrollView.pageScrollEink(false);
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (outState != null) {
            outState.putBoolean("state_cloud_relay_opt_in", cloudRelayOptIn);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (cloudRelayOptIn && cloudSessionId != null && !cloudSessionId.isEmpty() && !isCloudPolling) {
            startCloudPolling(cloudSessionId);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopCloudPolling();
    }

    @Override
    protected void onDestroy() {
        stopCloudPolling();
        if (activeDialog != null && activeDialog.isShowing()) {
            com.onyx.yandexbooks.core.util.IoQuietly.dismiss(activeDialog);
            activeDialog = null;
        }
        if (localAuthServer != null) {
            localAuthServer.stop();
            localAuthServer = null;
        }
        super.onDestroy();
    }
}
