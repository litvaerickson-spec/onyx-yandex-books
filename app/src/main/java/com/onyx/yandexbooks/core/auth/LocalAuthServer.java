package com.onyx.yandexbooks.core.auth;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.jspecify.annotations.Nullable;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Локальный легковесный HTTP-сервер для моментальной передачи токена со смартфона на ридер.
 * Позволяет войти без ввода паролей и длинных кодов на клавиатуре Onyx Boox.
 */
public class LocalAuthServer {

    private static final String TAG = "LocalAuthServer";
    public static final int DEFAULT_PORT = 8888;
    private static final String BOOKMATE_CLIENT_ID = "4483e97bab6e486a9822973109a14d05";
    private static final Pattern TOKEN_PATTERN = Pattern.compile("y0_[A-Za-z0-9_-]{15,}");
    private static final String NONCE_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    public interface ServerCallback {
        void onTokenReceived(String token);
    }

    private volatile @Nullable ServerSocket serverSocket;
    private java.util.concurrent.@Nullable Future<?> workerFuture;
    private volatile @Nullable ExecutorService clientExecutor;
    private volatile boolean isRunning = false;
    private final int port;
    private final ServerCallback callback;
    private final Handler mainHandler;
    private final String sessionNonce;

    public LocalAuthServer(ServerCallback callback) {
        this(DEFAULT_PORT, callback);
    }

    public LocalAuthServer(int port, ServerCallback callback) {
        this.port = port;
        this.callback = callback;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.sessionNonce = generateSessionNonce();
    }

    private static String generateSessionNonce() {
        SecureRandom rng = new SecureRandom();
        StringBuilder sb = new StringBuilder(24);
        for (int i = 0; i < 24; i++) {
            sb.append(NONCE_CHARS.charAt(rng.nextInt(NONCE_CHARS.length())));
        }
        return sb.toString();
    }

    public synchronized boolean start() {
        if (isRunning) return true;
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            clientExecutor = Executors.newFixedThreadPool(
                    2, com.onyx.yandexbooks.core.concurrency.AppExecutors.namedDaemonFactory("LocalAuthClient"));
            isRunning = true;
            workerFuture = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().io().submit(new Runnable() {
                @Override
                public void run() {
                    listenLoop();
                }
            });
            Log.i(TAG, "Local auth server started on port " + port);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to start local auth server", e);
            stop();
            return false;
        }
    }

    private synchronized @Nullable ServerSocket getActiveServerSocket() {
        return serverSocket;
    }

    private synchronized @Nullable ExecutorService getActiveClientExecutor() {
        return clientExecutor;
    }

    public synchronized void stop() {
        isRunning = false;
        if (serverSocket != null) {
            com.onyx.yandexbooks.core.util.IoQuietly.close(serverSocket);
            serverSocket = null;
        }
        if (clientExecutor != null) {
            clientExecutor.shutdownNow();
            clientExecutor = null;
        }
        if (workerFuture != null) {
            workerFuture.cancel(true);
            workerFuture = null;
        }
    }

    private void listenLoop() {
        while (isRunning) {
            ServerSocket ss = getActiveServerSocket();
            if (ss == null || ss.isClosed()) {
                break;
            }
            try {
                final Socket clientSocket = ss.accept();
                ExecutorService exec = getActiveClientExecutor();
                if (exec != null && !exec.isShutdown()) {
                    exec.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(clientSocket);
                        }
                    });
                } else {
                    com.onyx.yandexbooks.core.util.IoQuietly.close(clientSocket);
                }
            } catch (Exception e) {
                if (!isRunning) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(10000);
            long deadlineNs = System.nanoTime() + 15_000_000_000L;
            java.io.InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            java.io.ByteArrayOutputStream headerBuf = new java.io.ByteArrayOutputStream(1024);
            int b;
            int crlfState = 0;
            while (headerBuf.size() < 16384 && (b = in.read()) != -1) {
                if (System.nanoTime() > deadlineNs) {
                    return;
                }
                headerBuf.write(b);
                if ((crlfState == 0 || crlfState == 2) && b == '\r') {
                    crlfState++;
                } else if ((crlfState == 1 || crlfState == 3) && b == '\n') {
                    crlfState++;
                    if (crlfState == 4) break;
                } else {
                    crlfState = (b == '\r') ? 1 : 0;
                }
            }
            if (headerBuf.size() == 0) {
                return;
            }

            String headerStr = headerBuf.toString("UTF-8");
            String[] headerLines = headerStr.split("\\r?\\n");
            String requestLine = headerLines.length > 0 ? headerLines[0] : "";
            if (requestLine.isEmpty()) {
                return;
            }

            int contentLength = 0;
            for (int hi = 1; hi < headerLines.length; hi++) {
                String line = headerLines[hi];
                if (line.toLowerCase(java.util.Locale.US).startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException ignored) {
                        contentLength = -1;
                    }
                }
            }

            if (requestLine.startsWith("POST /save")) {
                if (contentLength < 0 || contentLength > 65536) {
                    sendHtmlResponse(out, buildErrorHtmlPage());
                } else {
                    byte[] bodyBytes = new byte[contentLength];
                    int offset = 0;
                    while (offset < contentLength) {
                        if (System.nanoTime() > deadlineNs) {
                            return;
                        }
                        int r = in.read(bodyBytes, offset, contentLength - offset);
                        if (r <= 0) break;
                        offset += r;
                    }
                    String body = new String(bodyBytes, 0, offset, "UTF-8");
                    String extractedToken = null;
                    String submittedNonce = extractFormField(body, "nonce");
                    if (sessionNonce.equals(submittedNonce) && !body.isEmpty()) {
                        String decoded;
                        try {
                            decoded = URLDecoder.decode(body, "UTF-8");
                        } catch (IllegalArgumentException ignored) {
                            decoded = body;
                        }
                        Matcher m = TOKEN_PATTERN.matcher(decoded);
                        if (m.find()) {
                            extractedToken = m.group();
                        }
                    }
                    handleExtractedToken(out, extractedToken);
                }
            } else if (requestLine.startsWith("GET /") && !requestLine.startsWith("GET /save")) {
                sendHtmlResponse(out, buildAuthHtmlPage());
            } else if (requestLine.startsWith("GET /save") || requestLine.startsWith("OPTIONS ")) {
                send405Response(out);
            } else {
                send404Response(out);
            }

            out.flush();
        } catch (Exception e) {
            Log.e(TAG, "Error handling client request", e);
        } finally {
            com.onyx.yandexbooks.core.util.IoQuietly.close(socket);
        }
    }

    private static @Nullable String extractFormField(@Nullable String formBody, @Nullable String key) {
        if (formBody == null || key == null) return null;
        String[] pairs = formBody.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            if (key.equals(k)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return null;
    }

    private void handleExtractedToken(OutputStream out, @Nullable String extractedToken) throws Exception {
        if (extractedToken != null) {
            final String token = extractedToken;
            sendHtmlResponse(out, buildSuccessHtmlPage());
            stop();
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (callback != null) {
                        callback.onTokenReceived(token);
                    }
                }
            });
        } else {
            sendHtmlResponse(out, buildErrorHtmlPage());
        }
    }

    private void send405Response(OutputStream out) throws Exception {
        String header = "HTTP/1.1 405 Method Not Allowed\r\n" +
                "Allow: GET, POST\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n";
        out.write(header.getBytes("UTF-8"));
    }

    private void sendHtmlResponse(OutputStream out, String html) throws Exception {
        byte[] bytes = html.getBytes("UTF-8");
        String header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=UTF-8\r\n" +
                "Content-Length: " + bytes.length + "\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n";
        out.write(header.getBytes("UTF-8"));
        out.write(bytes);
    }

    private void send404Response(OutputStream out) throws Exception {
        String msg = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(msg.getBytes("UTF-8"));
    }

    private String buildAuthHtmlPage() {
        String yandexAuthUrl = "https://oauth.yandex.ru/authorize?response_type=token&client_id=" + BOOKMATE_CLIENT_ID;
        return "<!DOCTYPE html>\n" +
                "<html lang=\"ru\">\n" +
                "<head>\n" +
                "  <meta charset=\"UTF-8\">\n" +
                "  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n" +
                "  <title>Вход в Яндекс Книги — Onyx Boox</title>\n" +
                "  <style>\n" +
                "    body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; background: #f4f6f8; color: #222; margin: 0; padding: 16px; }\n" +
                "    .card { background: #fff; max-width: 520px; margin: 0 auto; padding: 24px; border-radius: 14px; box-shadow: 0 4px 16px rgba(0,0,0,0.08); }\n" +
                "    h2 { margin-top: 0; font-size: 22px; color: #111; text-align: center; }\n" +
                "    .badge { display: inline-block; background: #e8f5e9; color: #2e7d32; font-weight: bold; font-size: 13px; padding: 4px 10px; border-radius: 12px; margin-bottom: 12px; }\n" +
                "    p { font-size: 15px; line-height: 1.5; color: #444; }\n" +
                "    .step-box { background: #fdfdfd; border: 1px solid #e2e8f0; border-radius: 10px; padding: 16px; margin: 16px 0; }\n" +
                "    .step-num { font-weight: bold; color: #000; font-size: 16px; margin-bottom: 8px; }\n" +
                "    .btn-yandex { display: block; background: #fc0; color: #000; font-weight: bold; text-decoration: none; padding: 14px; border-radius: 8px; font-size: 16px; text-align: center; box-shadow: 0 2px 4px rgba(0,0,0,0.1); margin-top: 10px; }\n" +
                "    .btn-yandex:hover { background: #f5b800; }\n" +
                "    .input-field { width: 100%; box-sizing: border-box; padding: 12px; font-size: 15px; border: 1px solid #cbd5e1; border-radius: 6px; margin: 10px 0; }\n" +
                "    .btn-submit { width: 100%; background: #000; color: #fff; border: none; font-weight: bold; padding: 14px; border-radius: 8px; font-size: 16px; cursor: pointer; }\n" +
                "    .btn-submit:hover { background: #222; }\n" +
                "    .note { font-size: 13px; color: #64748b; margin-top: 8px; line-height: 1.4; }\n" +
                "  </style>\n" +
                "</head>\n" +
                "<body>\n" +
                "  <div class=\"card\">\n" +
                "    <div style=\"text-align: center;\"><span class=\"badge\">Связь с устройством Onyx Boox установлена</span></div>\n" +
                "    <h2>Авторизация в Яндекс Книгах</h2>\n" +
                "    <p>Для входа с аккаунтом (включая <b>Яндекс.Ключ / 2FA</b>) пароль вводить не нужно — всё подтверждается в 1 клик:</p>\n" +
                "    <div class=\"step-box\">\n" +
                "      <div class=\"step-num\">Шаг 1. Получите доступ в Яндексе</div>\n" +
                "      <div class=\"note\">Нажмите кнопку ниже. Яндекс откроет страницу подтверждения для вашего аккаунта:</div>\n" +
                "      <a class=\"btn-yandex\" href=\"" + yandexAuthUrl + "\" target=\"_blank\" rel=\"noopener noreferrer\">1. Открыть подтверждение в Яндекс ID</a>\n" +
                "    </div>\n" +
                "    <div class=\"step-box\">\n" +
                "      <div class=\"step-num\">Шаг 2. Передайте ключ на устройство</div>\n" +
                "      <div class=\"note\">После нажатия «Войти» или «Разрешить» скопируйте адрес страницы из браузера (или токен <code>y0_...</code>) и вставьте сюда:</div>\n" +
                "      <form method=\"POST\" action=\"/save\">\n" +
                "        <input type=\"hidden\" name=\"nonce\" value=\"" + sessionNonce + "\">\n" +
                "        <input class=\"input-field\" type=\"text\" name=\"token_input\" id=\"token_input\" placeholder=\"Вставьте скопированный адрес или токен...\" required autofocus>\n" +
                "        <button class=\"btn-submit\" type=\"submit\">2. Отправить на Onyx Boox</button>\n" +
                "      </form>\n" +
                "    </div>\n" +
                "  </div>\n" +
                "</body>\n" +
                "</html>";
    }

    private String buildSuccessHtmlPage() {
        return "<!DOCTYPE html>\n" +
                "<html lang=\"ru\">\n" +
                "<head>\n" +
                "  <meta charset=\"UTF-8\">\n" +
                "  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n" +
                "  <title>Успешно — Onyx Boox</title>\n" +
                "  <style>\n" +
                "    body { font-family: -apple-system, sans-serif; background: #f4f6f8; color: #222; text-align: center; padding: 40px 20px; }\n" +
                "    .card { background: #fff; max-width: 460px; margin: 0 auto; padding: 30px; border-radius: 14px; box-shadow: 0 4px 16px rgba(0,0,0,0.08); }\n" +
                "    h2 { color: #16a34a; margin-bottom: 12px; }\n" +
                "    p { font-size: 15px; color: #475569; line-height: 1.5; }\n" +
                "  </style>\n" +
                "</head>\n" +
                "<body>\n" +
                "  <div class=\"card\">\n" +
                "    <h2>Вход успешно выполнен!</h2>\n" +
                "    <p>Токен Яндекс Книг передан на устройство Onyx Boox.</p>\n" +
                "    <p>Приложение уже открывает вашу библиотеку и книжные полки.</p>\n" +
                "    <p style=\"color: #94a3b8; font-size: 13px;\">Эту страницу на смартфоне можно закрыть.</p>\n" +
                "  </div>\n" +
                "</body>\n" +
                "</html>";
    }

    private String buildErrorHtmlPage() {
        return "<!DOCTYPE html>\n" +
                "<html lang=\"ru\">\n" +
                "<head>\n" +
                "  <meta charset=\"UTF-8\">\n" +
                "  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\">\n" +
                "  <title>Ошибка — Onyx Boox</title>\n" +
                "  <style>\n" +
                "    body { font-family: -apple-system, sans-serif; background: #f4f6f8; color: #222; text-align: center; padding: 40px 20px; }\n" +
                "    .card { background: #fff; max-width: 460px; margin: 0 auto; padding: 30px; border-radius: 14px; box-shadow: 0 4px 16px rgba(0,0,0,0.08); }\n" +
                "    h2 { color: #dc2626; margin-bottom: 12px; }\n" +
                "    p { font-size: 15px; color: #475569; line-height: 1.5; }\n" +
                "    a { color: #2563eb; text-decoration: none; font-weight: bold; }\n" +
                "  </style>\n" +
                "</head>\n" +
                "<body>\n" +
                "  <div class=\"card\">\n" +
                "    <h2>Токен не распознан</h2>\n" +
                "    <p>В отправленном тексте не обнаружен OAuth-токен Яндекса (он должен начинаться с <code>y0_...</code>).</p>\n" +
                "    <p>Убедитесь, что скопировали адрес страницы целиком после подтверждения входа.</p>\n" +
                "    <p><a href=\"/\">Попробовать еще раз</a></p>\n" +
                "  </div>\n" +
                "</body>\n" +
                "</html>";
    }

    /**
     * Получение локального IPv4-адреса устройства в Wi-Fi сети.
     */
    public static @Nullable String getLocalIpAddress() {
        try {
            String fallback = null;
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements();) {
                NetworkInterface intf = en.nextElement();
                if (!intf.isUp() || intf.isLoopback() || intf.isVirtual() || intf.isPointToPoint()) continue;
                String ifaceName = intf.getName() != null ? intf.getName().toLowerCase(java.util.Locale.US) : "";
                if (ifaceName.startsWith("tun") || ifaceName.startsWith("tap")
                        || ifaceName.startsWith("ppp") || ifaceName.startsWith("wg")
                        || ifaceName.startsWith("p2p") || ifaceName.startsWith("rmnet")
                        || ifaceName.startsWith("ccmni") || ifaceName.startsWith("dummy")) {
                    continue;
                }
                for (Enumeration<InetAddress> enumIpAddr = intf.getInetAddresses(); enumIpAddr.hasMoreElements();) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress() && !inetAddress.isLinkLocalAddress()
                            && inetAddress instanceof Inet4Address) {
                        String host = inetAddress.getHostAddress();
                        if (ifaceName.startsWith("wlan") || ifaceName.startsWith("en") || ifaceName.startsWith("eth")) {
                            return host;
                        }
                        if (fallback == null) {
                            fallback = host;
                        }
                    }
                }
            }
            return fallback;
        } catch (Exception ignored) {}
        return null;
    }
}
