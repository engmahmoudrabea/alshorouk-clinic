package com.shorouk.clinic;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    static volatile boolean visible;
    private WebView wv;
    private SharedPreferences sp;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("shorouk", MODE_PRIVATE);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        String mode = sp.getString("mode", null);
        if (mode == null) chooser(); else open(mode);
    }

    private void chooser() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setPadding(48, 48, 48, 48);
        l.setBackgroundColor(Color.parseColor("#FBF5F6"));
        TextView t = new TextView(this);
        t.setText("عيادة الشروق");
        t.setTextSize(28);
        t.setTextColor(Color.parseColor("#3A1C26"));
        t.setGravity(Gravity.CENTER);
        TextView s = new TextView(this);
        s.setText("اختار نوع الموبايل ده (مرة واحدة بس)");
        s.setTextSize(16);
        s.setTextColor(Color.parseColor("#80626B"));
        s.setGravity(Gravity.CENTER);
        l.addView(t);
        l.addView(s);
        l.addView(modeButton("موبايل السكرتارية", "sec"));
        l.addView(modeButton("موبايل الدكتور", "doc"));
        setContentView(l);
    }

    private Button modeButton(String label, final String mode) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(20);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor("#D32C50"));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = 32;
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> {
            sp.edit().putString("mode", mode).apply();
            open(mode);
        });
        return b;
    }

    private void open(final String mode) {
        final String url;
        if (mode.equals("sec")) {
            startForegroundService(new Intent(this, ServerService.class));
            url = "http://127.0.0.1:8000/";
        } else {
            url = "file:///android_asset/index.html";
        }
        wv = new WebView(this);
        WebSettings st = wv.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setAllowFileAccess(true);
        st.setAllowUniversalAccessFromFileURLs(true);
        st.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        st.setMediaPlaybackRequiresUserGesture(false);
        wv.setWebChromeClient(new WebChromeClient());
        wv.setWebViewClient(new WebViewClient() {
            private int tries = 0;

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                // السيرفر بياخد ثواني يشتغل أول ما التطبيق يفتح: نعيد المحاولة
                if (r.isForMainFrame() && mode.equals("sec") && tries++ < 15) {
                    v.postDelayed(() -> v.loadUrl(url), 600);
                }
            }
        });
        setContentView(wv);
        wv.postDelayed(() -> wv.loadUrl(url), mode.equals("sec") ? 500 : 0);
    }

    @Override
    protected void onResume() { super.onResume(); visible = true; }

    @Override
    protected void onPause() { visible = false; super.onPause(); }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }
}
