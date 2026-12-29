package app.tunecloud.android;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Message;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.splashscreen.SplashScreen;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.util.Collections;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Окно приложения (26.12, владелец: «приложение, а не сайт»): плеер /app в своём WebView — без Chrome, без строки адреса,
 * заставка держится, пока страница не нарисует первую картинку. Окно живёт дольше экрана (static): музыка не обрывается,
 * когда система пересоздаёт экран или его смахнули из «Недавних» во время игры (служба PlayerService держит приложение).
 * Чужие ссылки (Telegram, оплата, реклама, файл обновления) — во внешних приложениях. Канал с плеером — только наш сайт
 * (addWebMessageListener с правилом источника): реклама в рамках страницы им не воспользуется; что приходит — проверяется
 * (обложка — только https и не больше 3 МБ, всплывающие окна — только по касанию).
 */
public class MainActivity extends Activity {
    static WebView web;
    static MutableContextWrapper holder;
    static volatile boolean painted;
    static JavaScriptReplyProxy page;

    private static final int PICK = 7;
    private ValueCallback<Uri[]> pick;
    private long started;

    @Override
    protected void onCreate(Bundle saved) {
        SplashScreen splash = SplashScreen.installSplashScreen(this);
        super.onCreate(saved);
        started = SystemClock.uptimeMillis();
        // до первой картинки страницы, но не дольше 6 с (нет сети — свою страницу «Нет соединения» покажем раньше)
        splash.setKeepOnScreenCondition(() -> !painted && SystemClock.uptimeMillis() - started < 6000);
        splash.setOnExitAnimationListener(v -> v.getView().animate().alpha(0f).setDuration(180).withEndAction(v::remove).start());

        boolean fresh = web == null;
        if (fresh) {
            holder = new MutableContextWrapper(this);
            web = build(holder);
        } else {
            holder.setBaseContext(this);
            if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
        }
        setContentView(web);
        if (fresh) moveFromOld(web, getString(R.string.launchUrl));
    }

    // ── ПЕРЕЕЗД НА СВОЙ АДРЕС (29.12, версия 3) ──
    // Вход и настройки окно хранит отдельно для каждого адреса — без переноса человек вошёл бы заново. Один раз: пустая страница
    // «старого» адреса (текст даём сами, в интернет не ходим — старый адрес отключён) → память → пустая страница нового → память туда.
    // Уже вошёл на новом — не трогаем. Скачанные песни зашифрованы ключом, который не вынуть, — докачаются сами (tc.offMeta не нужен).
    private static final String OLD_SITE = "https://tune-cloud-1.fly.dev";
    private static final String BLANK = "<!doctype html><title>TuneCloud</title>";

    private void moveFromOld(WebView v, String start) {
        SharedPreferences prefs = getSharedPreferences("address", MODE_PRIVATE);
        if (prefs.getBoolean("moved", false)) {
            v.loadUrl(start);
            return;
        }
        v.setWebViewClient(new WebViewClient() {
            private int step;

            private void open() {
                if (step == 9) return;
                step = 9;
                v.setWebViewClient(new Client());
                v.loadUrl(start);
                v.postDelayed(v::clearHistory, 1500); // «Назад» не ведёт на пустые страницы переезда
            }

            {
                v.postDelayed(this::open, 5000); // не вышло — войдёт заново, следующий запуск попробует ещё раз
            }

            @Override
            public void onPageFinished(WebView w, String url) {
                if (step == 0) {
                    step = 1;
                    w.evaluateJavascript("Object.entries(localStorage).filter(function(e){return e[0]!=='tc.offMeta'})", data -> {
                        if (step != 1) return;
                        step = 2;
                        saved = data == null || "null".equals(data) ? "[]" : data;
                        w.loadDataWithBaseURL(BuildConfig.SITE + "/", BLANK, "text/html", "utf-8", null);
                    });
                } else if (step == 2) {
                    step = 3;
                    w.evaluateJavascript("(function(d){if(!localStorage.getItem('tc.homeToken'))d.forEach(function(e){localStorage.setItem(e[0],e[1])});"
                            + "return true})(" + saved + ")", ok -> {
                        if ("true".equals(ok)) {
                            prefs.edit().putBoolean("moved", true).apply();
                            WebStorage.getInstance().deleteOrigin(OLD_SITE);
                        }
                        open();
                    });
                }
            }

            private String saved = "[]";
        });
        v.loadDataWithBaseURL(OLD_SITE + "/", BLANK, "text/html", "utf-8", null);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView build(MutableContextWrapper ctx) {
        WebView v = new WebView(ctx);
        v.setBackgroundColor(getColor(R.color.bg));
        v.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false); // следующая песня в фоне — без касания
        s.setTextZoom(100); // как на iPhone: крупный шрифт системы не ломает вёрстку плеера
        s.setSupportMultipleWindows(true); // window.open → внешнее приложение (onCreateWindow)
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUserAgentString(s.getUserAgentString() + " TuneCloudAndroid/" + BuildConfig.VERSION_CODE);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
            androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, false);
        // свёрнуто/экран погашен — страница с музыкой не теряет приоритет (иначе система глушит её процесс)
        if (Build.VERSION.SDK_INT >= 26) v.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(v, true);
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
            WebViewCompat.addWebMessageListener(v, "TCAndroid", Collections.singleton(BuildConfig.SITE), MainActivity::onPage);
        v.setWebViewClient(new Client());
        v.setWebChromeClient(new Chrome());
        v.setDownloadListener((url, ua, cd, mime, len) -> outside(Uri.parse(url)));
        return v;
    }

    // ── сообщения плеера (music-android-bridge.js) ──
    private static final Pattern RGB = Pattern.compile("rgba?\\((\\d+),\\s*(\\d+),\\s*(\\d+)");

    private static void onPage(WebView v, WebMessageCompat msg, Uri origin, boolean main, JavaScriptReplyProxy reply) {
        if (!main) return;
        page = reply;
        try {
            JSONObject m = new JSONObject(msg.getData());
            String t = m.optString("t");
            if ("media".equals(t)) PlayerService.update(v.getContext().getApplicationContext(), m);
            else if ("keep".equals(t)) keepScreen(m.optBoolean("on"));
            else if ("bars".equals(t)) bars(m.optString("color"));
            else if ("hello".equals(t)) painted = true;
        } catch (Exception ignored) {
            // чужое или битое сообщение — молча
        }
    }

    /** Нажатие из уведомления / экрана блокировки / наушников → обработчик navigator.mediaSession плеера. */
    static void toPage(String action, double time) {
        if (page == null || web == null) return;
        try {
            JSONObject m = new JSONObject().put("a", action);
            if (time >= 0) m.put("time", time);
            page.postMessage(m.toString());
        } catch (Exception ignored) {
            // страница перезагружается — следующее нажатие дойдёт
        }
    }

    private static Activity front() {
        return holder != null && holder.getBaseContext() instanceof Activity ? (Activity) holder.getBaseContext() : null;
    }

    private static void keepScreen(boolean on) {
        Activity a = front();
        if (a == null) return;
        if (on) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private static void bars(String css) {
        Activity a = front();
        Matcher mm = RGB.matcher(css == null ? "" : css);
        if (a == null || !mm.find()) return;
        int c = Color.rgb(Integer.parseInt(mm.group(1)), Integer.parseInt(mm.group(2)), Integer.parseInt(mm.group(3)));
        a.getWindow().setStatusBarColor(c);
        a.getWindow().setNavigationBarColor(c);
        web.setBackgroundColor(c);
    }

    // ── ссылки ──
    static boolean ours(Uri u) {
        Uri site = Uri.parse(BuildConfig.SITE);
        return u != null && "https".equals(u.getScheme()) && site.getHost().equalsIgnoreCase(u.getHost());
    }

    private static final java.util.Set<String> SCHEMES =
            new java.util.HashSet<>(java.util.Arrays.asList("https", "http", "intent", "tg", "market", "mailto", "tel"));
    private static final int GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;

    /** Чужая ссылка — во внешнее приложение: только знакомые схемы, только экраны «для ссылок», без выдачи прав на файлы. */
    void outside(Uri u) {
        if (u == null || u.getScheme() == null || !SCHEMES.contains(u.getScheme().toLowerCase(java.util.Locale.ROOT))) return;
        try {
            Intent i;
            if ("intent".equalsIgnoreCase(u.getScheme())) {
                i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME);
                i.setComponent(null);
                i.setSelector(null);
                Uri d = i.getData();
                if (d != null && "file".equalsIgnoreCase(d.getScheme())) return;
            } else {
                i = new Intent(Intent.ACTION_VIEW, u);
            }
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setFlags((i.getFlags() & ~GRANTS) | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.noApp, Toast.LENGTH_SHORT).show();
        } catch (java.net.URISyntaxException | RuntimeException e) {
            // кривая или запрещённая ссылка — не падаем
        }
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            if (!r.isForMainFrame() || ours(r.getUrl())) return false;
            outside(r.getUrl());
            return true;
        }

        @Override
        public void onPageCommitVisible(WebView v, String url) {
            painted = true;
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (!r.isForMainFrame()) return;
            painted = true;
            String retry = getString(R.string.launchUrl);
            v.loadDataWithBaseURL(null, "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
                    + "<body style='margin:0;background:#000;color:#fff;font-family:sans-serif;display:flex;flex-direction:column;"
                    + "align-items:center;justify-content:center;height:100vh;text-align:center'>"
                    + "<div style='font-size:20px;font-weight:700'>" + getString(R.string.noNet) + "</div>"
                    + "<div style='opacity:.6;margin:10px 32px 28px;font-size:15px'>" + getString(R.string.noNetSub) + "</div>"
                    + "<a href='" + retry + "' style='background:#fff;color:#000;border-radius:24px;padding:12px 28px;"
                    + "text-decoration:none;font-weight:700'>" + getString(R.string.retry) + "</a></body>", "text/html", "utf-8", null);
        }

        @Override
        public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
            // страница упала (мало памяти) — новое окно с плеером, приложение не закрывается
            if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
            v.destroy();
            if (web == v) {
                web = null;
                page = null;
                PlayerService.pageGone(getApplicationContext());
                if (!isFinishing()) recreate();
            }
            return true;
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public boolean onCreateWindow(WebView v, boolean dialog, boolean gesture, Message result) {
            // без касания человека — не открываем (реклама сама не уведёт в магазин/чужое приложение)
            if (!gesture) return false;
            // window.open / target=_blank: адрес узнаём у временного окна и отдаём внешнему приложению
            WebView tmp = new WebView(v.getContext());
            tmp.setWebViewClient(new WebViewClient() {
                boolean done;

                private void go(WebView w, Uri u) {
                    if (done) return;
                    done = true;
                    outside(u);
                    w.post(w::destroy);
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView w, WebResourceRequest r) {
                    go(w, r.getUrl());
                    return true;
                }

                @Override
                public void onPageStarted(WebView w, String url, Bitmap icon) {
                    w.stopLoading();
                    go(w, Uri.parse(url));
                }
            });
            ((WebView.WebViewTransport) result.obj).setWebView(tmp);
            result.sendToTarget();
            return true;
        }

        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
            if (pick != null) pick.onReceiveValue(null);
            pick = cb;
            try {
                startActivityForResult(p.createIntent(), PICK);
            } catch (ActivityNotFoundException e) {
                pick = null;
                return false;
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int code, int res, Intent data) {
        if (code == PICK && pick != null) {
            pick.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            pick = null;
            return;
        }
        super.onActivityResult(code, res, data);
    }

    @Override
    public void onBackPressed() {
        // «Назад» плеера (история страницы); на первом экране — свернуть, музыка играет дальше (как Spotify)
        if (web != null && web.canGoBack()) web.goBack();
        else moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (web != null && web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
        if (holder != null) holder.setBaseContext(getApplicationContext());
        if (isFinishing() && !PlayerService.playing && web != null) {
            web.destroy();
            web = null;
            page = null;
            painted = false;
            PlayerService.pageGone(getApplicationContext());
        }
        super.onDestroy();
    }
}
