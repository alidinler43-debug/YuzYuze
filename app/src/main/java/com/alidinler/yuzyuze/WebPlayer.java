package com.alidinler.yuzyuze;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.net.Uri;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.util.Collections;
import java.util.Set;

/**
 * Birlikte izle: herhangi bir web sayfasını uygulama içinde açar, sayfadaki (iframe'ler dahil)
 * video öğesini bulur ve oynat/durdur/sar olaylarını uygulamaya, uygulamanın komutlarını videoya iletir.
 * Tüm çağrılar ana iş parçacığında yapılmalıdır.
 */
public final class WebPlayer {
    private WebPlayer() { }

    /** Her çerçeveye sayfa betiklerinden önce eklenir. */
    static final String SCRIPT =
            "(function(){if(window.__yyw)return;window.__yyw=1;var B=window.yyBridge;if(!B)return;var v=null,sup=0;" +
            "function score(n){var r=n.getBoundingClientRect();return r.width*r.height+(n.paused?0:1e8)+(n.duration>0?1e6:0);}" +
            "function pick(){var vs=document.getElementsByTagName('video'),b=null,bs=0;for(var i=0;i<vs.length;i++){var s=score(vs[i]);if(s>bs){bs=s;b=vs[i];}}return b;}" +
            "function send(ev){if(!v)return;try{B.postMessage(JSON.stringify({ev:ev,t:v.currentTime||0,d:isFinite(v.duration)?v.duration:0,p:!v.paused&&!v.ended,s:Date.now()<sup?1:0}));}catch(e){}}" +
            "function hook(n){if(!n||n===v)return;v=n;['play','playing','pause','seeked','loadedmetadata','ended'].forEach(function(e){n.addEventListener(e,function(){send(e);});});send('found');}" +
            "setInterval(function(){var n=pick();if(n&&(!v||!document.contains(v)||(v.paused&&!n.paused)))hook(n);if(v)send('tick');},1000);" +
            "B.onmessage=function(m){var c;try{c=JSON.parse(m.data);}catch(e){return;}if(!v)return;sup=Date.now()+900;" +
            "if(c.c==='play'){var p=v.play();if(p&&p.catch)p.catch(function(){});}else if(c.c==='pause'){v.pause();}" +
            "else if(c.c==='seek'){try{v.currentTime=c.t;}catch(e){}}else if(c.c==='rate'){v.playbackRate=c.r||1;}};" +
            "})();";

    private static WebView wv;
    private static JavaScriptReplyProxy active;
    private static boolean docStart;

    private static WebHost host;

    private static void emit(String json) {
        if (host == null) return;
        host.js("window.__webEv && window.__webEv(" + JSONObject.quote(json) + ")");
    }

    @SuppressLint("SetJavaScriptEnabled")
    static void open(MainActivity a, FrameLayout holder, String url, int topPx, int bottomPx) {
        close();
        active = null;
        host = WebHost.get(a);
        wv = new WebView(a);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportMultipleWindows(false);
        try { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true); } catch (Exception ignored) { }
        wv.setBackgroundColor(0xFF000000);

        Set<String> any = Collections.singleton("*");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(wv, "yyBridge", any, new WebViewCompat.WebMessageListener() {
                @Override
                public void onPostMessage(@NonNull WebView view, @NonNull WebMessageCompat message, @NonNull Uri sourceOrigin,
                                          boolean isMainFrame, @NonNull JavaScriptReplyProxy replyProxy) {
                    String data = message.getData();
                    if (data == null || data.length() > 2000) return;
                    try {
                        JSONObject o = new JSONObject(data);
                        String ev = o.optString("ev");
                        boolean playing = o.optBoolean("p");
                        // Kullanıcının oynattığı (ya da ilk bulunan) videonun çerçevesi "etkin" olur
                        if (active == null || ((ev.equals("play") || ev.equals("playing")) && replyProxy != active)) active = replyProxy;
                        else if (ev.equals("found") && active != replyProxy && playing) active = replyProxy;
                        if (replyProxy != active) return;
                        emit(data);
                    } catch (Exception ignored) { }
                }
            });
        }
        docStart = false;
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try { WebViewCompat.addDocumentStartJavaScript(wv, SCRIPT, any); docStart = true; } catch (Exception ignored) { }
        }
        final java.lang.ref.WeakReference<MainActivity> ar = new java.lang.ref.WeakReference<>(a);
        wv.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                MainActivity m = ar.get();
                if (m == null) { try { callback.onCustomViewHidden(); } catch (Exception ignored) { } return; }
                m.showCustomView(view, callback);
            }

            @Override
            public void onHideCustomView() {
                MainActivity m = ar.get();
                if (m != null) m.hideCustomView();
            }
        });
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String sc = request.getUrl() == null ? "" : String.valueOf(request.getUrl().getScheme());
                return !("http".equals(sc) || "https".equals(sc)); // uygulama açma linklerini yok say
            }

            @Override
            public void onPageStarted(WebView view, String u, Bitmap favicon) {
                active = null;
                emit("{\"ev\":\"page\"}");
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                if (!docStart) view.evaluateJavascript(SCRIPT, null); // eski WebView: yalnız ana çerçeve
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lp.topMargin = Math.max(0, topPx);
        lp.bottomMargin = Math.max(0, bottomPx);
        holder.addView(wv, lp);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) emit("{\"ev\":\"nobridge\"}");
        wv.loadUrl(url);
    }

    static void bounds(int topPx, int bottomPx) {
        if (wv == null) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) wv.getLayoutParams();
        if (lp == null) return;
        lp.topMargin = Math.max(0, topPx);
        lp.bottomMargin = Math.max(0, bottomPx);
        wv.setLayoutParams(lp);
    }

    static void show(boolean on) {
        if (wv == null) return;
        wv.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    static void cmd(String json) {
        if (active == null || json == null) return;
        try { active.postMessage(json); } catch (Exception ignored) { }
    }

    static void close() {
        active = null;
        if (wv == null) return;
        WebView w = wv;
        wv = null;
        try {
            if (w.getParent() instanceof FrameLayout) ((FrameLayout) w.getParent()).removeView(w);
            w.loadUrl("about:blank");
            w.destroy();
        } catch (Exception ignored) { }
    }
}
