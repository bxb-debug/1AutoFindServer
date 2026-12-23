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
import android.widget.RadioButton;
import android.widget.RadioGroup;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 家庭服务器客户端：底部 1号位 / 2号位全部由用户自定义接口（名字 + 端口/路径 或 完整网址）。
 * 启动时优先验证上次成功连接的 IP，失败才扫描局域网 /24 网段重新找地址。
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_WRITE_PERM = 1002;
    private static final int SLOT_COUNT = 2;

    // 仅在用户未配置任何局域网端口时用于发现服务器的兜底探测端口（不是固定入口）
    private static final int[] FALLBACK_PORTS = {8081, 8083};

    private static final String PREFS_NAME = "autofind";
    private static final String KEY_HOST = "server_host";
    private static final String KEY_SLOTS = "slots";
    private static final String KEY_LAST_SLOT = "last_slot";
    private static final String KEY_OLD_ENTRIES = "custom_entries";

    /** 一个底部位置：显示名字 + 地址（端口/路径跟随 IP，或完整 http(s) 网址） */
    private static class Slot {
        String name = "";
        String spec = "";
        boolean empty() { return TextUtils.isEmpty(spec); }
    }

    private WebView web;
    private TextView statusText;
    private final Button[] slotBtns = new Button[SLOT_COUNT];
    private Button btnRescan, btnSetting;
    private ValueCallback<Uri[]> filePathCallback;
    private SharedPreferences prefs;
    private final ExecutorService pool = Executors.newFixedThreadPool(28);
    private final Slot[] slots = new Slot[SLOT_COUNT];

    private String host = "";             // 上次成功连接的服务器 IP（不含端口）
    private int currentSlot = 0;          // 当前打开的位置
    private boolean scanning = false;
    private boolean autoRetried = false;  // 防止加载失败时无限自动重扫

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        for (int i = 0; i < SLOT_COUNT; i++) slots[i] = new Slot();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        loadSlots();
        host = prefs.getString(KEY_HOST, "");
        currentSlot = prefs.getInt(KEY_LAST_SLOT, 0);
        if (currentSlot < 0 || currentSlot >= SLOT_COUNT) currentSlot = 0;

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
        statusText.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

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

        // ---- 底部：1号位 / 2号位 ----
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setBackgroundColor(0xffffffff);
        for (int i = 0; i < SLOT_COUNT; i++) {
            final int idx = i;
            slotBtns[i] = new Button(this);
            slotBtns[i].setTextSize(15);
            slotBtns[i].setAllCaps(false);
            slotBtns[i].setLayoutParams(new LinearLayout.LayoutParams(0, dp(52), 1f));
            slotBtns[i].setOnClickListener(v -> switchSlot(idx));
            slotBtns[i].setOnLongClickListener(v -> { showSlotEditor(idx); return true; });
            bottom.addView(slotBtns[i]);
        }
        root.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);

        btnRescan.setOnClickListener(v -> { autoRetried = false; startScan(true); });
        btnSetting.setOnClickListener(v -> showSettingsDialog());
        updateTabs();

        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_WRITE_PERM);
        }

        // 优先直连上次打开过的 IP：只要用户配置的端口还能通，就直接用，不扫描
        Slot cur = slots[currentSlot];
        if (cur != null && isExternal(cur)) {
            loadPage();
        } else if (!TextUtils.isEmpty(host)) {
            setStatus("优先连接上次服务器 " + host + " …");
            final String cached = host;
            pool.execute(() -> {
                boolean ok = checkHost(cached, 700);
                runOnUiThread(() -> {
                    if (ok) {
                        onHostFound(cached, true);
                    } else {
                        setStatus("上次 IP " + cached + " 已失效，正在重新寻找…");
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
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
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
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                autoRetried = false;
                // 如果自定义接口里包含聊天室(8081)/网盘(8083)，顺带同步页内互跳按钮的 IP
                if (!TextUtils.isEmpty(host) && (url.contains(":8081") || url.contains(":8083"))) {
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
                if (!req.isForMainFrame()) return;
                Slot cur = slots[currentSlot];
                boolean followIp = cur != null && !isExternal(cur) && !TextUtils.isEmpty(host)
                        && req.getUrl().toString().contains(host);
                if (followIp && !autoRetried) {
                    autoRetried = true;
                    setStatus("连接失败，正在重新寻找服务器地址…");
                    startScan(true);
                } else {
                    setStatus("打不开 " + req.getUrl().getHost() + "，可点「重扫」或「设置」");
                }
            }
        });

        w.setWebChromeClient(new WebChromeClient() {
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

    // ==================== 底部位置切换 ====================

    private String slotTitle(int idx) {
        Slot s = slots[idx];
        return s.empty() ? ("＋ " + (idx + 1) + "号位") : s.name;
    }

    private void updateTabs() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            boolean on = (currentSlot == i);
            slotBtns[i].setText(slotTitle(i));
            slotBtns[i].setBackgroundColor(on ? 0xffe8edff : 0xffffffff);
            slotBtns[i].setTextColor(on ? 0xff4f7cff : 0xff666c7a);
        }
    }

    private void switchSlot(int idx) {
        if (idx == currentSlot && !slots[idx].empty()) return;
        currentSlot = idx;
        prefs.edit().putInt(KEY_LAST_SLOT, idx).apply();
        autoRetried = false;
        updateTabs();
        Slot s = slots[idx];
        if (s.empty()) {
            setStatus((idx + 1) + "号位还没设置，请点「设置」或长按添加接口");
            web.loadUrl("about:blank");
            showSlotEditor(idx);
            return;
        }
        if (isExternal(s)) {
            loadPage();
        } else if (!TextUtils.isEmpty(host)) {
            // 同样优先尝试上次成功的 IP，失败时由 onReceivedError 自动重扫
            loadPage();
        } else {
            startScan(false);
        }
    }

    private void onHostFound(String found, boolean fromCache) {
        host = found;
        prefs.edit().putString(KEY_HOST, found).apply();
        autoRetried = false;
        setStatus((fromCache ? "已连上次服务器 " : "已找到服务器 ") + found);
        loadPage();
    }

    private void loadPage() {
        Slot s = slots[currentSlot];
        if (s == null || s.empty()) {
            setStatus("请先在「设置」里添加接口");
            return;
        }
        String url = resolveUrl(s);
        if (TextUtils.isEmpty(url)) {
            startScan(false);
            return;
        }
        setStatus("已连接 " + (isExternal(s) ? "网址" : host) + " · " + s.name);
        web.loadUrl(url);
    }

    // ==================== 接口配置持久化 ====================

    private void loadSlots() {
        for (int i = 0; i < SLOT_COUNT; i++) slots[i] = new Slot();
        String raw = prefs.getString(KEY_SLOTS, "");
        if (TextUtils.isEmpty(raw)) {
            // 兼容上一版自定义入口：把前两条迁移到 1号位、2号位
            String old = prefs.getString(KEY_OLD_ENTRIES, "");
            if (!TextUtils.isEmpty(old)) {
                try {
                    JSONArray arr = new JSONArray(old);
                    for (int i = 0; i < Math.min(arr.length(), SLOT_COUNT); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        String n = o.optString("name", "");
                        String u = o.optString("spec", "");
                        if (!TextUtils.isEmpty(u)) {
                            slots[i].name = TextUtils.isEmpty(n) ? u : n;
                            slots[i].spec = u;
                        }
                    }
                    saveSlots();
                } catch (Exception ignored) {}
            }
            return;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < Math.min(arr.length(), SLOT_COUNT); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                slots[i].name = o.optString("name", "");
                slots[i].spec = o.optString("spec", "");
            }
        } catch (Exception ignored) {}
    }

    private void saveSlots() {
        JSONArray arr = new JSONArray();
        try {
            for (int i = 0; i < SLOT_COUNT; i++) {
                JSONObject o = new JSONObject();
                o.put("name", slots[i].name);
                o.put("spec", slots[i].spec);
                arr.put(o);
            }
        } catch (Exception ignored) {}
        prefs.edit().putString(KEY_SLOTS, arr.toString()).apply();
    }

    private boolean isExternal(Slot s) {
        if (s == null || TextUtils.isEmpty(s.spec)) return false;
        String v = s.spec.trim().toLowerCase();
        return v.startsWith("http://") || v.startsWith("https://");
    }

    /** 端口/路径跟随服务器 IP；完整 http(s) 网址原样打开 */
    private String resolveUrl(Slot s) {
        if (s == null || TextUtils.isEmpty(s.spec)) return "";
        String spec = s.spec.trim();
        if (isExternal(s)) return spec;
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

    /** 从接口配置里提取要探测的端口；没配局域网端口时才用兜底端口做发现 */
    private int[] discoveryPorts() {
        LinkedHashSet<Integer> set = new LinkedHashSet<>();
        for (int i = 0; i < SLOT_COUNT; i++) {
            int p = leadingPort(slots[i].spec);
            if (p > 0) set.add(p);
        }
        if (set.isEmpty()) {
            for (int p : FALLBACK_PORTS) set.add(p);
        }
        int[] out = new int[set.size()];
        int k = 0;
        for (int p : set) out[k++] = p;
        return out;
    }

    private int leadingPort(String spec) {
        if (TextUtils.isEmpty(spec)) return -1;
        String s = spec.trim();
        if (s.startsWith("http://") || s.startsWith("https://")) return -1;
        while (s.startsWith("/")) s = s.substring(1);
        int slash = s.indexOf('/');
        String first = slash >= 0 ? s.substring(0, slash) : s;
        if (first.matches("\\d{1,5}")) {
            int p = Integer.parseInt(first);
            return (p > 0 && p <= 65535) ? p : -1;
        }
        return -1;
    }

    // ==================== 设置界面 ====================

    private void showSettingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(4), dp(8), dp(4));

        for (int i = 0; i < SLOT_COUNT; i++) {
            final int idx = i;
            Slot s = slots[idx];
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(8), dp(8), dp(8), dp(8));

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView t1 = new TextView(this);
            t1.setText((idx + 1) + "号位 · " + (s.empty() ? "未设置" : s.name));
            t1.setTextSize(15);
            t1.setTextColor(0xff222222);
            TextView t2 = new TextView(this);
            t2.setText(s.empty() ? "点右侧编辑，设置名字和地址" : s.spec);
            t2.setTextSize(12);
            t2.setTextColor(0xff666c7a);
            info.addView(t1);
            info.addView(t2);
            info.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            info.setOnClickListener(v -> showSlotEditor(idx));

            Button edit = smallBtn("✎ 编辑");
            edit.setOnClickListener(v -> showSlotEditor(idx));
            row.addView(info);
            row.addView(edit);
            box.addView(row);
        }

        Button manual = new Button(this);
        manual.setText("手动指定服务器 IP");
        manual.setAllCaps(false);
        manual.setOnClickListener(v -> showHostDialog());

        final AlertDialog[] dlgRef = new AlertDialog[1];
        box.addView(manual, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dlgRef[0] = new AlertDialog.Builder(this)
                .setTitle("接口与服务器设置")
                .setMessage("接口名随意起；地址填端口/路径（如 8081、8082/admin/）会跟随服务器 IP，填完整 http(s) 网址则固定打开。长按底部位置也可直接编辑。")
                .setView(box)
                .setPositiveButton("关闭", null)
                .create();
        dlgRef[0].show();
    }

    private void showSlotEditor(final int sourceSlot) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), dp(4));

        final EditText nameIn = new EditText(this);
        nameIn.setHint("接口名字，例如：聊天室 / 网盘 / 管理后台");
        nameIn.setText(slots[sourceSlot].name);
        nameIn.setSingleLine(true);

        final EditText urlIn = new EditText(this);
        urlIn.setHint("8081 或 8081/admin/，也可填 http://...");
        urlIn.setText(slots[sourceSlot].spec);
        urlIn.setSingleLine(true);

        TextView posLabel = new TextView(this);
        posLabel.setText("放到下方哪个位置：");
        posLabel.setTextSize(13);
        posLabel.setTextColor(0xff555b66);
        posLabel.setPadding(0, dp(8), 0, dp(2));

        RadioGroup posGroup = new RadioGroup(this);
        posGroup.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton[] radios = new RadioButton[SLOT_COUNT];
        for (int i = 0; i < SLOT_COUNT; i++) {
            radios[i] = new RadioButton(this);
            radios[i].setText((i + 1) + "号位");
            radios[i].setTextSize(14);
            radios[i].setId(i + 1);
            posGroup.addView(radios[i]);
        }
        posGroup.check(sourceSlot + 1);

        LinearLayout.LayoutParams lpIn = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        box.addView(nameIn, lpIn);
        box.addView(urlIn, lpIn);
        box.addView(posLabel, lpIn);
        box.addView(posGroup, lpIn);

        new AlertDialog.Builder(this)
                .setTitle("设置 " + (sourceSlot + 1) + "号位")
                .setView(box)
                .setPositiveButton("保存", (DialogInterface d, int which) -> {
                    String n = nameIn.getText().toString().trim();
                    String u = urlIn.getText().toString().trim();
                    int target = posGroup.getCheckedRadioButtonId() - 1;
                    if (target < 0 || target >= SLOT_COUNT) target = sourceSlot;

                    if (TextUtils.isEmpty(u)) {
                        slots[sourceSlot] = new Slot();
                        saveSlots();
                        updateTabs();
                        if (currentSlot == sourceSlot) {
                            web.loadUrl("about:blank");
                            setStatus((sourceSlot + 1) + "号位已清空");
                        }
                        Toast.makeText(MainActivity.this, "已清空 " + (sourceSlot + 1) + "号位", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (TextUtils.isEmpty(n)) n = u;

                    Slot edited = new Slot();
                    edited.name = n;
                    edited.spec = u;
                    slots[sourceSlot] = edited;
                    if (target != sourceSlot) {
                        // 换位置：交换两个槽位，不丢失另一位的配置
                        Slot tmp = slots[target];
                        slots[target] = slots[sourceSlot];
                        slots[sourceSlot] = tmp;
                    }
                    saveSlots();
                    updateTabs();
                    if (currentSlot == sourceSlot || currentSlot == target) {
                        autoRetried = false;
                        loadPage();
                    }
                    Toast.makeText(MainActivity.this, "已设置到 " + (target + 1) + "号位：" + n, Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("清空此位", (DialogInterface d, int which) -> {
                    slots[sourceSlot] = new Slot();
                    saveSlots();
                    updateTabs();
                    if (currentSlot == sourceSlot) {
                        web.loadUrl("about:blank");
                        setStatus((sourceSlot + 1) + "号位已清空");
                    }
                    Toast.makeText(MainActivity.this, "已清空 " + (sourceSlot + 1) + "号位", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showHostDialog() {
        EditText input = new EditText(this);
        input.setHint("例如 192.168.3.15");
        input.setText(host);
        input.setSingleLine(true);
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        new AlertDialog.Builder(this)
                .setTitle("指定服务器 IP")
                .setMessage("自动找地址失败时手动填写服务器手机当前 IP（在 WSToolbox 首页可看到）。留空则重新扫描。")
                .setView(input)
                .setPositiveButton("连接", (DialogInterface d, int which) -> {
                    String v = input.getText().toString().trim().replace("http://", "").replace("https://", "");
                    if (v.contains("/")) v = v.substring(0, v.indexOf('/'));
                    if (v.contains(":")) v = v.substring(0, v.indexOf(':'));
                    if (TextUtils.isEmpty(v)) {
                        host = "";
                        startScan(true);
                    } else {
                        onHostFound(v, false);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 局域网自动扫描（上次 IP 失败后才执行） ====================

    private void startScan(boolean force) {
        if (scanning) return;
        scanning = true;
        setStatus("正在扫描局域网服务器地址…");
        pool.execute(() -> {
            String found = scanLan();
            runOnUiThread(() -> {
                scanning = false;
                if (!TextUtils.isEmpty(found)) {
                    onHostFound(found, false);
                } else if (!TextUtils.isEmpty(host)) {
                    setStatus("未找到新 IP，继续用上次服务器 " + host);
                    loadPage();
                } else {
                    setStatus("未找到服务器，点「设置」手动填 IP");
                    if (force) {
                        Toast.makeText(MainActivity.this, "未找到，请确认服务器手机连着同一 WiFi 且服务已启动", Toast.LENGTH_LONG).show();
                    }
                }
            });
        });
    }

    /** 取本机 WiFi 网段，并发探测 1~254 上「已配置接口用到的端口」 */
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
        } catch (Exception ignored) {}

        final String prefix = subnet;
        final String me = localIp;
        final int[] ports = discoveryPorts();

        List<Callable<HostScore>> tasks = new ArrayList<>();
        for (int i = 1; i <= 254; i++) {
            final String ip = prefix + i;
            if (ip.equals(me)) continue;
            tasks.add(() -> probeHost(ip, ports, 500));
        }
        try {
            List<Future<HostScore>> futures = pool.invokeAll(tasks, 20, TimeUnit.SECONDS);
            HostScore best = null;
            for (Future<HostScore> f : futures) {
                if (f.isDone() && !f.isCancelled()) {
                    HostScore hs = f.get();
                    if (hs != null && (best == null || hs.score > best.score)) {
                        best = hs;
                    }
                }
            }
            return best == null ? "" : best.ip;
        } catch (Exception e) {
            return "";
        }
    }

    /** 上次 IP 快速校验：用户配置的端口还能通就算服务器仍在 */
    private boolean checkHost(String ip, int timeout) {
        return probeHost(ip, discoveryPorts(), timeout) != null;
    }

    private HostScore probeHost(String ip, int[] ports, int timeout) {
        int hit = 0;
        for (int p : ports) {
            if (httpGet("http://" + ip + ":" + p + "/", timeout) != null) hit++;
        }
        if (hit == 0) return null;
        boolean userPorts = leadingPort(slots[0].spec) > 0 || leadingPort(slots[1].spec) > 0;
        // 用兜底端口发现时，要求页面有 WSToolbox 特征，避免连到别的设备
        if (!userPorts) {
            String body = httpGet("http://" + ip + ":" + ports[0] + "/", timeout);
            boolean likeWs = body != null && (body.contains("聊天室") || body.contains("家庭网盘")
                    || body.contains("api.php") || body.contains("nduser") || body.contains("密码"));
            if (!likeWs) return null;
        }
        return new HostScore(ip, hit + (userPorts ? 10 : 0));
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
