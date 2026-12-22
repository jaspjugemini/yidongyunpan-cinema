package com.musejasp.yunplayer;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLDecoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App 内嵌移动云盘网页版登录，登录成功后自动抓取 Authorization cookie，
 * 加密保存在手机本地。免电脑、免手动复制。
 *
 * 抓取来源（按顺序尝试，任一成功即可）：
 * 1. CookieManager 里 yun.139.com 的 authorization cookie
 * 2. 页面 JS 可见的 document.cookie
 * 3. localStorage / sessionStorage 里形似 pc:账号:token 的 Base64 值
 * 候选值都会用 YunClient 的解析规则校验，校验通过才保存。
 */
public class WebLoginActivity extends Activity {
    private WebView webView;
    private TextView statusView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean captured = false;
    private int pollCount = 0;

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (captured || isFinishing()) return;
            pollCount++;
            tryCapture(false);
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0B1220"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(10), dp(8), dp(6));
        Button backBtn = barButton("‹ 返回");
        backBtn.setOnClickListener(v -> finish());
        bar.addView(backBtn);
        TextView title = new TextView(this);
        title.setText("登录移动云盘");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button reloginBtn = barButton("清除重登");
        reloginBtn.setOnClickListener(v -> {
            CookieManager.getInstance().removeAllCookies(null);
            CookieManager.getInstance().flush();
            webView.clearCache(true);
            webView.clearHistory();
            setStatus("已清除登录状态，请重新登录");
            webView.loadUrl("https://yun.139.com/");
        });
        bar.addView(reloginBtn);
        Button captureBtn = barButton("抓取授权");
        captureBtn.setTextColor(Color.parseColor("#F59E0B"));
        captureBtn.setOnClickListener(v -> tryCapture(true));
        bar.addView(captureBtn);
        root.addView(bar);

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#9CA3AF"));
        statusView.setTextSize(13);
        statusView.setPadding(dp(14), dp(2), dp(14), dp(8));
        statusView.setText("请在下方网页里登录你的移动云盘账号（手机号+验证码或密码）。"
                + "登录成功进入云盘文件页后，App 会自动抓取授权；"
                + "如果没自动跳转，点右上角「抓取授权」。");
        root.addView(statusView);

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        // 用桌面 UA，避免被跳到移动版页面（移动版不下发网页版 authorization）
        settings.setUserAgentString(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, true);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return false;
                }
                // 拦截试图拉起其他 App 的 scheme（如移动云盘 App 唤起）
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                CookieManager.getInstance().flush();
                tryCapture(false);
            }
        });

        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        webView.loadUrl("https://yun.139.com/");
        handler.postDelayed(pollRunnable, 3000);
    }

    private void tryCapture(boolean manual) {
        if (captured) return;
        // 1) CookieManager
        String[] urls = {
                "https://yun.139.com",
                "https://yun.139.com/w/",
                "https://yun.139.com/w",
        };
        for (String url : urls) {
            String cookies = CookieManager.getInstance().getCookie(url);
            String candidate = extractAuthorization(cookies);
            if (candidate != null && accept(candidate)) return;
        }
        // 2) + 3) JS 扫描 document.cookie 与本地存储
        String js = "(function(){"
                + "var out=[];"
                + "try{out.push(document.cookie||'')}catch(e){}"
                + "try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);"
                + "out.push(k+'='+localStorage.getItem(k))}}catch(e){}"
                + "try{for(var i=0;i<sessionStorage.length;i++){var k=sessionStorage.key(i);"
                + "out.push(k+'='+sessionStorage.getItem(k))}}catch(e){}"
                + "return out.join('; ');"
                + "})()";
        webView.evaluateJavascript(js, value -> {
            if (captured || value == null) return;
            String unquoted = unquoteJs(value);
            String candidate = extractAuthorization(unquoted);
            if (candidate == null) candidate = findTokenLike(unquoted);
            if (candidate != null && accept(candidate)) return;
            if (manual) {
                setStatus("还没抓到授权。请确认已经登录成功并进入云盘文件列表页，"
                        + "然后再点「抓取授权」。当前页面：" + safeHost(webView.getUrl()));
                toast("还没抓到授权，确认已进入文件列表页");
            } else if (pollCount > 0 && pollCount % 15 == 0) {
                setStatus("等待登录中…登录成功进入文件列表页后会自动抓取，"
                        + "也可以点右上角「抓取授权」。");
            }
        });
    }

    /** 校验候选授权，成功则保存并返回主界面。 */
    private boolean accept(String candidate) {
        try {
            YunClient client = new YunClient(candidate);
            // 过期时间明显已过且续期无望的不要收，避免保存死授权
            AuthStore.saveAuthorization(this, client.getAuthorization());
            captured = true;
            handler.removeCallbacks(pollRunnable);
            toast("授权抓取成功，正在连接云盘…");
            setResult(RESULT_OK);
            finish();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 从 cookie 串里提取 authorization 的值。 */
    static String extractAuthorization(String cookies) {
        if (cookies == null || cookies.isEmpty()) return null;
        Matcher m = Pattern.compile("(?i)authorization\\s*=\\s*([^;]+)").matcher(cookies);
        if (!m.find()) return null;
        String value = m.group(1).trim();
        try {
            value = URLDecoder.decode(value, "UTF-8");
        } catch (Exception ignored) {
        }
        value = YunClient.normalize(value);
        return value.isEmpty() ? null : value;
    }

    /** 在任意文本里找形似 Base64(pc:账号:...) 的 token（以 cGM6 开头）。 */
    static String findTokenLike(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("cGM6[A-Za-z0-9+/=]{30,}").matcher(text);
        while (m.find()) {
            String candidate = m.group();
            // Base64 长度补齐到 4 的倍数
            int rem = candidate.length() % 4;
            if (rem != 0) candidate = candidate.substring(0, candidate.length() - rem);
            try {
                new YunClient(candidate);
                return candidate;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String unquoteJs(String value) {
        String s = value.trim();
        if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
            s = s.substring(1, s.length() - 1);
        }
        return s.replace("\\\"", "\"")
                .replace("\\/", "/")
                .replace("\\n", "\n")
                .replace("\\\\", "\\");
    }

    private static String safeHost(String url) {
        if (url == null) return "未知";
        try {
            return new java.net.URL(url).getHost();
        } catch (Exception e) {
            return "未知";
        }
    }

    private void setStatus(String s) {
        if (statusView != null) statusView.setText(s);
    }

    private Button barButton(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        return b;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(pollRunnable);
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
