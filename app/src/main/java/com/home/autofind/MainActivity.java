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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 家庭服务器客户端：启动自动扫描局域网，找到运行聊天室(8081)/网盘(8083)的手机服务器，
 * IP 变动后无需手动改网址。支持自定义网页入口（可自定义名字，跟随服务器 IP 或固定网址）。
 */
public class MainActivity extends Activity {

    private static final int CHAT_PORT = 8081;
    private static final int DISK_PORT = 8083;
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_WRITE_PERM = 1002;

    private static final int MODE_CHAT = 0;
    private static final int MODE_DISK = 1;
    private static final int MODE_CUSTOM = 2;

    private static final String PREFS_NAME = "autofind";
    private static final String KEY_HOST = "server_host";
    private static final String KEY_TAB = "last_tab";
    private static final String KEY_MODE = "last_mode";
    private static final String KEY_ENTRIES = "custom_entries";
    private static final String KEY_LAST_CUSTOM = "last_custom_name";

    private WebView web;
    private TextView statusText;
    private Button tabChat, tabDisk, tabMore, btnRescan, btnSetting;
    private ValueCallback<Uri[]> filePathCallback;
    private SharedPreferences prefs;
    private final ExecutorService pool = Executors.newFixedThreadPool(28);

    private final List<Entry> entries = new ArrayList<>();
    private String host = "";              // 已确认的服务器 IP（不含端口）
    private int currentMode = MODE_CHAT;   // 0=聊天 1=网盘 2=自定义入口
    private Entry currentEntry = null;     // 当前自定义入口
    private boolean scanning = false;

    /** 一条自定义入口：显示名字 + 地址（端口/路径 或 完整 http 网址） */
    private static class Entry {
        String name;
        String spec;
        Entry(String name, String spec) { this.name = name; this.spec = spec; }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        loadEntries();
        currentMode = prefs.getInt(KEY_MODE, prefs.getInt(KEY_TAB, MODE_CHAT));
        host = prefs.getString(KEY_HOST, "");
        if (currentMode == MODE_CUSTOM) {
            restoreLastCustom();
            if (currentEntry == null) currentMode = MODE_CHAT;
        }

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
        tabChat = tabBtn("💬 聊天", MODE_CHAT);
        tabDisk = tabBtn("📁 网盘", MODE_DISK);
        tabMore = tabBtn("☰ 更多", MODE_CUSTOM);
        LinearLayout.LayoutParams lpTab = new LinearLayout.LayoutParams(0, dp(52), 1f);
        tabChat.setLayoutParams(new LinearLayout.LayoutParams(0, dp(52), 1f));
        tabDisk.setLayoutParams(new LinearLayout.LayoutParams(0, dp(52), 1f));
        tabMore.setLayoutParams(new LinearLayout.LayoutParams(0, dp(52), 1f));
        bottom.addView(tabChat);
        bottom.addView(tabDisk);
        bottom.addView(tabMore);
        root.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        btnRescan.setOnClickListener(v -> startScan(true));
        btnSetting.setOnClickListener(v -> showHostDialog());
        updateTabs();

        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_PERM);
        }

        // 有自定义固定网址时可直接打开；否则先快速验证上次记住的 IP，失效则全网段扫描
        if (currentMode == MODE_CUSTOM && currentEntry != null && isExternal(currentEntry)) {
            loadPage();
        } else if (!TextUtils.isEmpty(host)) {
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

    private Button tabBtn(String label, int mode) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setOnClickListener(v -> switchMode(mode));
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
                return false; // 站内跳转都在 WebView 内打开
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 把聊天室/网盘页面顶部互跳按钮的网址同步为当前自动发现的 IP
                if (!TextUtils.isEmpty(host)
                        && (url.contains(":" + CHAT_PORT) || url.contains(":" + DISK_PORT))) {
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
            // 支持多选文件（聊天室多选图片、网盘上传）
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

    // ==================== 底部导航与入口切换 ====================

    private void updateTabs() {
        int[] modes = {MODE_CHAT, MODE_DISK, MODE_CUSTOM};
        Button[] tabs = {tabChat, tabDisk, tabMore};
        for (int i = 0; i < tabs.length; i++) {
            boolean on = (currentMode == modes[i]);
            tabs[i].setBackgroundColor(on ? 0xffe8edff : 0xffffffff);
            tabs[i].setTextColor(on ? 0xff4f7cff : 0xff666c7a);
        }
        tabMore.setText(entries.isEmpty() ? "☰ 更多" : "☰ 更多(" + entries.size() + ")");
    }

    private void switchMode(int mode) {
        if (mode == MODE_CUSTOM) {
            showMoreDialog();
            return;
        }
        currentMode = mode;
        currentEntry = null;
        saveMode();
        updateTabs();
        if (!TextUtils.isEmpty(host)) {
            loadPage();
        } else {
            startScan(false);
        }
    }

    private void openCustom(Entry e) {
        currentMode = MODE_CUSTOM;
        currentEntry = e;
        saveMode();
        prefs.edit().putString(KEY_LAST_CUSTOM, e.name).apply();
        updateTabs();
        if (isExternal(e)) {
            setStatus("已打开 " + e.name);
            web.loadUrl(resolveUrl(e));
        } else if (TextUtils.isEmpty(host)) {
            setStatus("正在寻找服务器…");
            startScan(false);
        } else {
            loadPage();
        }
    }

    private void onHostFound(String found) {
        host = found;
        prefs.edit().putString(KEY_HOST, found).apply();
        setStatus("服务器 " + found + "（IP 变了会自动找）");
        updateTabs();
        loadPage();
    }

    private void loadPage() {
        String url, label;
        if (currentMode == MODE_CUSTOM && currentEntry != null) {
            url = resolveUrl(currentEntry);
            label = currentEntry.name;
            if (TextUtils.isEmpty(url)) {
                startScan(false);
                return;
            }
        } else {
            if (TextUtils.isEmpty(host)) {
                startScan(false);
                return;
            }
            int port = (currentMode == MODE_CHAT) ? CHAT_PORT : DISK_PORT;
            url = "http://" + host + ":" + port + "/";
            label = (currentMode == MODE_CHAT) ? "聊天室" : "网盘";
        }
        setStatus("已连接 " + (TextUtils.isEmpty(host) ? "网址" : host) + " · " + label);
        web.loadUrl(url);
    }

    // ==================== 自定义入口管理 ====================

    private void loadEntries() {
        entries.clear();
        String raw = prefs.getString(KEY_ENTRIES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String n = o.optString("name", "");
                String u = o.optString("spec", "");
                if (!TextUtils.isEmpty(u)) entries.add(new Entry(TextUtils.isEmpty(n) ? u : n, u));
            }
        } catch (Exception ignored) {}
    }

    private void saveEntries() {
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : entries) {
                JSONObject o = new JSONObject();
                o.put("name", e.name);
                o.put("spec", e.spec);
                arr.put(o);
            }
        } catch (Exception ignored) {}
        prefs.edit().putString(KEY_ENTRIES, arr.toString()).apply();
    }

    private void saveMode() {
        prefs.edit().putInt(KEY_MODE, currentMode).apply();
    }

    private void restoreLastCustom() {
        String lastName = prefs.getString(KEY_LAST_CUSTOM, "");
        for (Entry e : entries) {
            if (e.name.equals(lastName)) { currentEntry = e; return; }
        }
        if (!entries.isEmpty()) currentEntry = entries.get(0);
    }

    private boolean isExternal(Entry e) {
        if (e == null || TextUtils.isEmpty(e.spec)) return false;
        String s = e.spec.trim().toLowerCase();
        return s.startsWith("http://") || s.startsWith("https://");
    }

    /** 端口/路径跟随服务器 IP；完整 http(s) 网址原样打开 */
    private String resolveUrl(Entry e) {
        if (e == null || TextUtils.isEmpty(e.spec)) return "";
        String spec = e.spec.trim();
        if (isExternal(e)) return spec;
        if (TextUtils.isEmpty(host)) return "";
        while (spec.startsWith("/")) spec = spec.substring(1);
        if (spec.isEmpty()) return "http://" + host + "/";
        String first = spec, rest = "";
        int slash = spec.indexOf('/');
        if (slash >= 0) {
            first = spec.substring(0, slash);
            rest = spec.substring(slash);
        }
        if (first.matches("\\d{1,5}")) {
            if (rest.isEmpty()) rest = "/";
            return "http://" + host + ":" + first + rest;
        }
        return "http://" + host + "/" + spec;
    }

    private void showMoreDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(4), dp(8), dp(4));

        if (entries.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有自定义入口，点下方「＋ 添加入口」新建一个");
            empty.setTextSize(14);
            empty.setTextColor(0xff666c7a);
            empty.setPadding(dp(8), dp(16), dp(8), dp(16));
            box.addView(empty);
        }

        final AlertDialog[] dlgRef = new AlertDialog[1];
        for (int i = 0; i < entries.size(); i++) {
            final Entry e = entries.get(i);
            final int idx = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(4), dp(4), dp(4));

            TextView name = new TextView(this);
            boolean active = (currentMode == MODE_CUSTOM && currentEntry == e);
            name.setText((active ? "▶ " : "🌐 ") + e.name);
            name.setTextSize(15);
            name.setTextColor(active ? 0xff4f7cff : 0xff222222);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            name.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                openCustom(e);
            });

            Button edit = smallBtn("✎");
            edit.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                showEntryEditor(e);
            });
            Button del = smallBtn("×");
            del.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                confirmDelete(idx);
            });

            row.addView(name);
            row.addView(edit);
            row.addView(del);
            box.addView(row);
        }

        Button add = new Button(this);
        add.setText("＋ 添加入口");
        add.setAllCaps(false);
        add.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            showEntryEditor(null);
        });
        box.addView(add, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dlgRef[0] = new AlertDialog.Builder(this)
                .setTitle("自定义入口")
                .setMessage("填端口/路径会跟随服务器 IP；填完整网址则固定打开。")
                .setView(box)
                .setNegativeButton("关闭", null)
                .create();
        dlgRef[0].show();
    }

    private void showEntryEditor(final Entry editing) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(4));

        final EditText nameIn = new EditText(this);
        nameIn.setHint("入口名字，例如：WSToolbox 管理");
        nameIn.setText(editing == null ? "" : editing.name);
        nameIn.setSingleLine(true);

        final EditText urlIn = new EditText(this);
        urlIn.setHint("8082 或 8082/admin/，也可填 http://...");
        urlIn.setText(editing == null ? "" : editing.spec);
        urlIn.setSingleLine(true);

        LinearLayout.LayoutParams lpIn = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        box.addView(nameIn, lpIn);
        box.addView(urlIn, lpIn);

        new AlertDialog.Builder(this)
                .setTitle(editing == null ? "添加入口" : "编辑入口")
                .setMessage("名字随意起；地址填端口/路径会自动跟随服务器 IP，填完整 http(s) 网址则固定打开该地址。")
                .setView(box)
                .setPositiveButton("保存", (DialogInterface d, int which) -> {
                    String n = nameIn.getText().toString().trim();
                    String u = urlIn.getText().toString().trim();
                    if (TextUtils.isEmpty(u)) {
                        Toast.makeText(MainActivity.this, "请填写地址", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (TextUtils.isEmpty(n)) n = u;
                    if (editing == null) {
                        Entry ne = new Entry(n, u);
                        entries.add(ne);
                        saveEntries();
                        updateTabs();
                        Toast.makeText(MainActivity.this, "已添加「" + n + "」", Toast.LENGTH_SHORT).show();
                    } else {
                        editing.name = n;
                        editing.spec = u;
                        saveEntries();
                        updateTabs();
                        if (currentMode == MODE_CUSTOM && currentEntry == editing) loadPage();
                        Toast.makeText(MainActivity.this, "已保存「" + n + "」", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDelete(final int idx) {
        if (idx < 0 || idx >= entries.size()) return;
        final Entry e = entries.get(idx);
        new AlertDialog.Builder(this)
                .setTitle("删除入口")
                .setMessage("确定删除「" + e.name + "」吗？")
                .setPositiveButton("删除", (DialogInterface d, int which) -> {
                    boolean wasCurrent = (currentMode == MODE_CUSTOM && currentEntry == e);
                    entries.remove(idx);
                    saveEntries();
                    if (wasCurrent) {
                        if (!entries.isEmpty()) {
                            openCustom(entries.get(0));
                        } else {
                            switchMode(MODE_CHAT);
                        }
                    } else {
                        updateTabs();
                    }
                    Toast.makeText(MainActivity.this, "已删除「" + e.name + "」", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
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
        HostScore hs = probeHost(ip, timeout);
        return hs != null && hs.score >= 2;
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
