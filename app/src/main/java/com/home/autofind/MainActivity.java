package com.home.autofind;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.DhcpInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 家庭服务器客户端：启动自动扫描局域网，找到运行聊天室(8081)/网盘(8083)的手机服务器，
 * IP 变动后无需手动改网址。支持手动指定 IP 兜底。
 */
public class MainActivity extends Activity {

    private static final int CHAT_PORT = 8081;
    private static final int DISK_PORT = 8083;
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_WRITE_PERM = 1002;
    private static final String PREFS_NAME = "autofind";
    private static final String KEY_HOST = "server_host";
    private static final String KEY_TAB = "last_tab";

    private WebView web;
    private TextView statusText;
    private Button tabChat, tabDisk, btnRescan, btnSetting;
    private ValueCallback<Uri[]> filePathCallback;
    private SharedPreferences prefs;
    private final ExecutorService pool = Executors.newFixedThreadPool(28);

    private String host = "";          // 已确认的服务器 IP（不含端口）
    private int currentTab = 0;        // 0=聊天 1=网盘
    private boolean scanning = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        currentTab = prefs.getInt(KEY_TAB, 0);
        host = prefs.getString(KEY_HOST, "");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xfff4f6fa);

        // ---- 顶部状态栏 ----
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(10), dp(8), dp(10), dp(8));
        top.setBackgroundColor(0xffffffff);

        statusText = new TextView(this);
        statusText.setText("正在寻找服务器…");
        statusText.setTextSize(13);
        statusText.setTextColor(0xff333844);
        LinearLayout.LayoutParams lpStatus = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statusText.setLayoutParams(lpStatus);

        btnRescan = smallBtn("重扫");
        btnSetting = smallBtn("设置");
        top.addView(statusText);
        top.addView(btnRescan);
        top.addView(btnSetting);
        root.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---- WebView ----
        web = new WebView(this);
        setupWebView(web);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- 底部导航 ----
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setBackgroundColor(0xffffffff);
        tabChat = tabBtn("💬 聊天", 0);
        tabDisk = tabBtn("📁 网盘", 1);
        LinearLayout.LayoutParams lpTab = new LinearLayout.LayoutParams(0, dp(52), 1f);
        tabChat.setLayoutParams(lpTab);
        tabDisk.setLayoutParams(new LinearLayout.LayoutParams(0, dp(52), 1f));
        bottom.addView(tabChat);
        bottom.addView(tabDisk);
        root.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        btnRescan.setOnClickListener(v -> startScan(true));
        btnSetting.setOnClickListener(v -> showHostDialog());

        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_PERM);
        }

        // 先快速验证上次记住的 IP，失效则全网段扫描
        if (!TextUtils.isEmpty(host)) {
            setStatus("连接上次服务器 " + host + " …");
            final String cached = host;
            pool.execute(() -> {
                boolean ok = checkHost(cached, 700);
                runOnUiThread(() -> {
                    if (ok) {
                        onHostFound(cached);
                    } else {
                        host = "";
                        startScan(false);
                    }
                });
            });
        } else {
            startScan(false);
        }
    }

    private Button smallBtn(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(12);
        b.setPadding(dp(8), dp(2), dp(8), dp(2));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private Button tabBtn(String label, int idx) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setOnClickListener(v -> switchTab(idx));
        return b;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void setStatus(String s) {
        statusText.setText(s);
    }

    private void setupWebView(WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE); // 每次取服务器最新文件，避免缓存旧页面
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        CookieManager.getInstance().setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, true);
        }

        w.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return false; // 站内跳转（含聊天室/网盘互跳按钮）都在 WebView 内打开
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 把聊天室/网盘页面顶部互跳按钮的网址同步为当前自动发现的 IP
                if (!TextUtils.isEmpty(host)) {
                    String js = "try{"
                            + "var need=0;"
                            + "if(localStorage.getItem('chat_peer_url_disk')!=='http://" + host + ":8083/'){"
                            + "localStorage.setItem('chat_peer_url_disk','http://" + host + ":8083/');need=1;}"
                            + "if(localStorage.getItem('nd_peer_url_chat')!=='http://" + host + ":8081/'){"
                            + "localStorage.setItem('nd_peer_url_chat','http://" + host + ":8081/');need=1;}"
                            + "if(need){location.reload();}"
                            + "}catch(e){}";
                    view.evaluateJavascript(js, null);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, android.webkit.WebResourceError err) {
                if (req.isForMainFrame()) {
                    setStatus("打不开 " + req.getUrl().getHost() + "，可点「重扫」或「设置」");
                }
            }
        });

        w.setWebChromeClient(new WebChromeClient() {
            // 支持多选文件（聊天室刚加的多选图片、网盘上传）
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = cb;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
                    return false;
                }
            }
        });

        w.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            try {
                String name = guessFilename(url, contentDisposition);
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                req.setTitle(name);
                ((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(req);
                Toast.makeText(MainActivity.this, "开始下载：" + name, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(MainActivity.this, "下载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }

    private String guessFilename(String url, String disposition) {
        String name = null;
        if (!TextUtils.isEmpty(disposition)) {
            String[] parts = disposition.split(";");
            for (String p : parts) {
                p = p.trim();
                if (p.toLowerCase().startsWith("filename*=")) {
                    String v = p.substring(p.indexOf('=') + 1).trim();
                    int idx = v.toLowerCase().indexOf("''");
                    if (idx >= 0) v = v.substring(idx + 2);
                    try { name = URLDecoder.decode(v, "UTF-8"); } catch (Exception ignored) {}
                    break;
                } else if (p.toLowerCase().startsWith("filename=")) {
                    name = p.substring(p.indexOf('=') + 1).trim().replace("\"", "");
                }
            }
        }
        if (TextUtils.isEmpty(name)) {
            try {
                String path = new URL(url).getPath();
                int slash = path.lastIndexOf('/');
                if (slash >= 0) name = URLDecoder.decode(path.substring(slash + 1), "UTF-8");
            } catch (Exception ignored) {}
        }
        if (TextUtils.isEmpty(name)) name = "download_" + System.currentTimeMillis();
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER && filePathCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    results = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        results[i] = clip.getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    private void switchTab(int idx) {
        currentTab = idx;
        prefs.edit().putInt(KEY_TAB, idx).apply();
        tabChat.setBackgroundColor(idx == 0 ? 0xffe8edff : 0xffffffff);
        tabDisk.setBackgroundColor(idx == 1 ? 0xffe8edff : 0xffffffff);
        tabChat.setTextColor(idx == 0 ? 0xff4f7cff : 0xff666c7a);
        tabDisk.setTextColor(idx == 1 ? 0xff4f7cff : 0xff666c7a);
        if (!TextUtils.isEmpty(host)) {
            loadPage();
        } else {
            startScan(false);
        }
    }

    private void onHostFound(String found) {
        host = found;
        prefs.edit().putString(KEY_HOST, found).apply();
        setStatus("服务器 " + found + "（IP 变了会自动找）");
        switchTab(currentTab);
    }

    private void loadPage() {
        int port = (currentTab == 0) ? CHAT_PORT : DISK_PORT;
        String url = "http://" + host + ":" + port + "/";
        setStatus("已连接 " + host + " · " + (currentTab == 0 ? "聊天室" : "网盘"));
        web.loadUrl(url);
    }

    // ==================== 局域网自动扫描 ====================

    private void startScan(boolean force) {
        if (scanning) return;
        scanning = true;
        setStatus("正在扫描局域网服务器…");
        pool.execute(() -> {
            String found = scanLan();
            runOnUiThread(() -> {
                scanning = false;
                if (!TextUtils.isEmpty(found)) {
                    onHostFound(found);
                } else if (!TextUtils.isEmpty(host)) {
                    // 重扫失败时回退到上次可用的 IP，不影响继续使用
                    setStatus("未发现新 IP，继续用上次服务器 " + host);
                    loadPage();
                } else {
                    setStatus("未找到服务器，点「设置」手动填 IP");
                    if (force) {
                        Toast.makeText(MainActivity.this, "未找到，请确认服务器手机连着同一 WiFi 且 WSToolbox 已启动", Toast.LENGTH_LONG).show();
                    }
                }
            });
        });
    }

    /** 先看本机 WiFi 网段，再并发探测 1~254 的 8081 / 8083 端口 */
    private String scanLan() {
        String subnet = "192.168.1.";
        String localIp = "";
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int ipInt = wm.getConnectionInfo().getIpAddress();
                if (ipInt != 0) {
                    localIp = String.format("%d.%d.%d.%d",
                            ipInt & 0xff, (ipInt >> 8) & 0xff, (ipInt >> 16) & 0xff, (ipInt >> 24) & 0xff);
                    int last = localIp.lastIndexOf('.');
                    if (last > 0) subnet = localIp.substring(0, last + 1);
                }
            }
        } catch (Exception e) {
            // 取不到 WiFi 信息就退回默认网段
        }
        final String prefix = subnet;
        final String me = localIp;

        List<Callable<HostScore>> tasks = new ArrayList<>();
        for (int i = 1; i <= 254; i++) {
            final String ip = prefix + i;
            if (ip.equals(me)) continue;
            tasks.add(() -> probeHost(ip, 500));
        }
        try {
            List<Future<HostScore>> futures = pool.invokeAll(tasks, 20, TimeUnit.SECONDS);
            HostScore best = null;
            for (Future<HostScore> f : futures) {
                if (f.isDone() && !f.isCancelled()) {
                    HostScore hs = f.get();
                    if (hs != null && hs.score > 0 && (best == null || hs.score > best.score)) {
                        best = hs;
                    }
                }
            }
            return best == null ? "" : best.ip;
        } catch (Exception e) {
            return "";
        }
    }

    /** 快速验证某个 IP 是否是我们的服务器 */
    private boolean checkHost(String ip, int timeout) {
        return probeHost(ip, timeout).score >= 2;
    }

    private HostScore probeHost(String ip, int timeout) {
        String chat = httpGet("http://" + ip + ":" + CHAT_PORT + "/", timeout);
        if (chat == null) return null;
        int score = 0;
        // 聊天室特征：聊天室页面 / 登录页（带密码时返回登录表单）
        if (chat.contains("fileInput") || chat.contains("api.php") || chat.contains("聊天室")
                || chat.contains("messages") || (chat.contains("密码") && chat.contains("pwd"))) {
            score += 3;
        }
        String disk = httpGet("http://" + ip + ":" + DISK_PORT + "/", timeout);
        if (disk != null) {
            if (disk.contains("nduser") || disk.contains("ajax=") || disk.contains("家庭网盘")
                    || disk.contains("files") || disk.contains("密码")) {
                score += 3;
            } else {
                score += 1; // 8083 有 HTTP 服务也算加分
            }
        }
        return score > 0 ? new HostScore(ip, score) : null;
    }

    private static class HostScore {
        final String ip;
        final int score;
        HostScore(String ip, int score) { this.ip = ip; this.score = score; }
    }

    /** 返回 HTTP 响应体前 8KB；非 2xx/3xx 或异常返回 null */
    private String httpGet(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 400) return null;
            InputStream in = conn.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[1024];
            int n;
            while (sb.length() < 8192 && (n = br.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
            br.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ==================== 手动设置 IP ====================

    private void showHostDialog() {
        EditText input = new EditText(this);
        input.setHint("例如 192.168.3.15");
        input.setText(host);
        input.setSingleLine(true);
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        new AlertDialog.Builder(this)
                .setTitle("指定服务器 IP")
                .setMessage("自动扫描失败时手动填写服务器手机当前 IP（在 WSToolbox 首页可看到）。留空则重新自动扫描。")
                .setView(input)
                .setPositiveButton("连接", (DialogInterface d, int which) -> {
                    String v = input.getText().toString().trim().replace("http://", "").replace("https://", "");
                    if (v.contains("/")) v = v.substring(0, v.indexOf('/'));
                    if (v.contains(":")) v = v.substring(0, v.indexOf(':'));
                    if (TextUtils.isEmpty(v)) {
                        host = "";
                        startScan(true);
                    } else {
                        onHostFound(v);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        pool.shutdownNow();
        super.onDestroy();
    }
}
