package ru.rustoredl;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.annotation.SuppressLint;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class MainActivity extends Activity {

    static final String API = "https://backapi.rustore.ru/applicationData";
    static final String DONATE_URL = "https://spasibomir.ru/pay/35348";
    static final Pattern P_LINK = Pattern.compile("rustore\\.ru/catalog/app/([A-Za-z0-9._]+)");
    static final Pattern P_SHARED_LINK = Pattern.compile("(?i)(?:https?://(?:www\\.)?rustore\\.ru/catalog/app/|https?://apps\\.rustore\\.ru/app/|rustore://apps\\.rustore\\.ru/app/)([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)");
    static final Pattern P_PKG = Pattern.compile("^[a-zA-Z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+$");
    static final String LINK_HANDLER_ALIAS = "ru.rustoredl.LinkHandlerActivity";
    private static final android.util.LruCache<String, Bitmap> CATALOG_ICON_CACHE =
            new android.util.LruCache<String, Bitmap>(4 * 1024 * 1024) {
                @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
            };
    private static final java.util.Set<String> CATALOG_ICON_REQUESTS =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static final java.util.concurrent.ExecutorService CATALOG_ICON_EXECUTOR =
            java.util.concurrent.Executors.newFixedThreadPool(3);

    static MainActivity instance;

    Handler ui;
    EditText input;
    android.webkit.WebView webView;      // встроенный браузер RuStore
    android.view.View browserBox;
    android.widget.TextView webToggle;
    android.widget.ProgressBar webProgress;
    boolean webUp = false;               // браузер развёрнут?
    Object backCb;                       // OnBackInvokedCallback (API 33+)
    Button findBtn, dlBtn, pauseBtn, cancelBtn;
    CheckBox saveCopyCb, preferWithoutSplitsCb;
    ProgressBar progress, dlProgress;
    TextView statusTv, dlStatusTv, nameTv, devTv, metaTv, pkgTv;
    OtaChecker.Info otaInfo;
    android.view.View whatsNewBox;
    TextView whatsNewTitle, whatsNewText, whatsNewMore;
    boolean whatsNewOpen;
    ImageView iconIv;
    View card, dlControls, scrim, drawer;

    SharedPreferences prefs;

    String pkg;
    String appName = "?";
    long appId = 0;
    String version = "?";
    int appMinSdkVersion;

    private static int minAndroidMajorToApi(int major) {
        if (major >= 19) return major;
        switch (major) {
            case 16: return 36;
            case 15: return 35;
            case 14: return 34;
            case 13: return 33;
            case 12: return 31;
            case 11: return 30;
            case 10: return 29;
            case 9: return 28;
            case 8: return 26;
            case 7: return 24;
            case 6: return 23;
            case 5: return 21;
            case 4: return 19;
            default: return 0;
        }
    }

    // ---- состояние загрузки (static: переживает пересоздание Activity) ----
    static final int DL_SEGMENTS = 8;      // параллельные соединения (проверено: ~4x прирост)
    static final Object pauseLock = new Object();
    static volatile boolean dlPaused = false, dlCancelled = false, dlActive = false;
    static volatile Thread dlThread = null;   // живой поток загрузки (от «залипшего» флага)
    static volatile long dlTotal = -1;
    static final java.util.concurrent.atomic.AtomicLong dlDone =
            new java.util.concurrent.atomic.AtomicLong();
    // состояние сегментов (каждый пишет только свой поток)
    static volatile long[] segStart, segEnd, segPos;

    /** Исключение «пользователь отменил скачивание». */
    static class Cancelled extends Exception {}
    /** Резервный однопоточный режим: 206 не поддерживается / сервер рвёт соединение. */
    static class Fallback extends Exception {}

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        ui = new Handler(Looper.getMainLooper());
        prefs = getSharedPreferences("cfg", MODE_PRIVATE);

        // ---- самозащита: подпись → окружение → анти-отладка
        if (!SecurityUtil.signatureOk(this)) {
            SecurityUtil.fatal(this, "Подпись приложения не совпадает — APK был модифицирован");
            return;
        }
        if (SecurityUtil.hookedEnvironment(this)) {
            SecurityUtil.fatal(this, "Обнаружены инструменты модификации (Xposed/Frida) — работа остановлена");
            return;
        }
        if (SecurityUtil.rooted) {
            Toast.makeText(this, "Устройство с root — защита работает в ограниченном режиме", Toast.LENGTH_LONG).show();
        }
        SecurityUtil.startWatchdog();

        // ---- лицензия: при первом запуске потребовать согласие
        boolean licenseNeeded = !prefs.getBoolean("licenseOk", false);
        if (licenseNeeded) ui.post(() -> showLicense(true));

        getWindow().setStatusBarColor(0xFF0B0E13);
        getWindow().setNavigationBarColor(0xFF0B0E13);
        setContentView(R.layout.activity_main);
        input = findViewById(R.id.input);
        findBtn = findViewById(R.id.find);
        dlBtn = findViewById(R.id.download);
        saveCopyCb = findViewById(R.id.saveCopy);
        preferWithoutSplitsCb = findViewById(R.id.preferWithoutSplits);
        progress = findViewById(R.id.progress);
        dlProgress = findViewById(R.id.dlProgress);
        dlProgress.setMax(10000); // шкала = 100.00%, чтобы полоса шла в ногу с процентами
        dlControls = findViewById(R.id.dlControls);
        pauseBtn = findViewById(R.id.pauseBtn);
        cancelBtn = findViewById(R.id.cancelBtn);
        statusTv = findViewById(R.id.status);
        dlStatusTv = findViewById(R.id.dlStatus);
        nameTv = findViewById(R.id.appname);
        devTv = findViewById(R.id.dev);
        metaTv = findViewById(R.id.meta);
        whatsNewBox = findViewById(R.id.whatsNewBox);
        whatsNewTitle = findViewById(R.id.whatsNewTitle);
        whatsNewText = findViewById(R.id.whatsNewText);
        whatsNewMore = findViewById(R.id.whatsNewMore);
        // проверка обрезки — строго после реальной разметки (post() гонится с layout)
        whatsNewText.addOnLayoutChangeListener((v, l2, t2, r2, b2, ol, ot2, or2, ob2) ->
                updateWhatsNewMore());
        whatsNewMore.setOnClickListener(v -> {
            whatsNewOpen = !whatsNewOpen;
            if (whatsNewOpen) {
                whatsNewText.setMaxLines(Integer.MAX_VALUE);
                whatsNewText.setEllipsize(null);
                whatsNewMore.setText("Свернуть");
            } else {
                whatsNewText.setMaxLines(4);
                whatsNewText.setEllipsize(android.text.TextUtils.TruncateAt.END);
                whatsNewMore.setText("Показать полностью");
            }
        });
        pkgTv = findViewById(R.id.pkg);
        iconIv = findViewById(R.id.icon);
        card = findViewById(R.id.card);
        findBtn.setOnClickListener(v -> onFind());
        dlBtn.setOnClickListener(v -> onDownload());
        pauseBtn.setOnClickListener(v -> onPauseToggle());
        cancelBtn.setOnClickListener(v -> onCancelDownload());

        // загрузка шла до пересоздания экрана — восстановим управление
        if (dlActive) {
            busy(true);
            dlUiShow(dlPaused);
            setDlStatus(dlPaused ? "Пауза" : "Скачиваю…");
        }

        saveCopyCb.setChecked(prefs.getBoolean("saveCopy", false));
        if (preferWithoutSplitsCb != null) {
            preferWithoutSplitsCb.setChecked(prefs.getBoolean("preferWithoutSplits", false));
            preferWithoutSplitsCb.setOnCheckedChangeListener((btn, on) ->
                    prefs.edit().putBoolean("preferWithoutSplits", on).apply());
        }
        UpdatesJobService.cancelOta(this); // уведомлений нет — только диалог при запуске
        findViewById(android.R.id.content).postDelayed(() -> {
            // ВАЖНО: в checkQuiet ходит сеть — только из фонового потока,
            // иначе NetworkOnMainThreadException и тихий null (диалог не покажется)
            new Thread(() -> {
                final OtaChecker.Info i = OtaChecker.checkQuiet(getApplicationContext());
                if (i == null) return;
                ui.post(() -> { if (!isFinishing() && !isDestroyed()) showOtaDialog(i); });
            }, "ota-check").start();
        }, 3000);
        saveCopyCb.setOnCheckedChangeListener((btn, on) ->
                prefs.edit().putBoolean("saveCopy", on).apply());
        // ---- боковое меню
        scrim = findViewById(R.id.scrim);
        drawer = findViewById(R.id.drawer);
        findViewById(R.id.menuBtn).setOnClickListener(v -> openDrawer());
        scrim.setOnClickListener(v -> closeDrawer());
        findViewById(R.id.mHome).setOnClickListener(v -> closeDrawer());
        findViewById(R.id.mHistory).setOnClickListener(v -> {
            closeDrawer();
            startActivity(new Intent(this, HistoryActivity.class));
        });
        findViewById(R.id.mSettings).setOnClickListener(v -> {
            closeDrawer();
            startActivity(new Intent(this, SettingsActivity.class));
        });
        findViewById(R.id.mUpdates).setOnClickListener(v -> {
            closeDrawer();
            startActivity(new Intent(this, UpdatesActivity.class));
        });
        findViewById(R.id.mAbout).setOnClickListener(v -> { closeDrawer(); showAbout(); });
        findViewById(R.id.mLicense).setOnClickListener(v -> { closeDrawer(); showLicense(false); });
        findViewById(R.id.mDonate).setOnClickListener(v -> { closeDrawer(); openDonate(); });
        ((TextView) findViewById(R.id.drawerVersion)).setText("Версия " + appVersion());
        drawer.post(() -> drawer.setTranslationX(-(drawer.getWidth() + 40)));

        // подвал «Сделано Trykath», прибит к низу → окно «О программе»
        TextView made = findViewById(R.id.madeBy);
        String pre = "Сделано ", name = "Trykath";
        SpannableStringBuilder sb = new SpannableStringBuilder(pre + name);
        int ns = pre.length();
        sb.setSpan(new StyleSpan(Typeface.BOLD), ns, sb.length(), 0);
        sb.setSpan(new ForegroundColorSpan(0xFF6E9BF0), ns, sb.length(), 0);
        made.setText(sb);
        made.setOnClickListener(v -> showAbout());

        // блок поддержки на главной
        View donateCard = findViewById(R.id.donateCard);
        View donateBtn = findViewById(R.id.donateBtn);
        View.OnClickListener donateClick = v -> openDonate();
        if (donateCard != null) donateCard.setOnClickListener(donateClick);
        if (donateBtn != null) donateBtn.setOnClickListener(donateClick);

        setupWebBrowser();

        // Android 13+/predictive back: onBackPressed не вызывается —
        // обрабатываем «назад» через системный dispatcher
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            backCb = new android.window.OnBackInvokedCallback() {
                @Override public void onBackInvoked() { handleBack(); }
            };
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    (android.window.OnBackInvokedCallback) backCb);
        }

        // автообновление приложений (если включено в Настройках)
        AutoUpdater.maybeRun(this);
        handleExternalAppLink(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleExternalAppLink(intent);
    }

    private void handleExternalAppLink(Intent intent) {
        if (intent == null) return;
        String packageName = null;
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            packageName = packageFromRuStoreUri(intent.getData());
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (shared == null) shared = intent.getCharSequenceExtra(Intent.EXTRA_HTML_TEXT);
            if (shared == null) shared = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
            packageName = packageFromSharedText(shared == null ? null : shared.toString());
        }
        if (packageName == null) return;
        input.setText(packageName);
        input.clearFocus();
        onFind();
    }

    private static String packageFromSharedText(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        String direct = packageFromRuStoreUri(Uri.parse(text.trim()));
        if (direct != null) return direct;
        Matcher matcher = P_SHARED_LINK.matcher(text);
        while (matcher.find()) {
            String packageName = matcher.group(1);
            if (P_PKG.matcher(packageName).matches()) return packageName;
        }
        return null;
    }

    private static String packageFromRuStoreUri(Uri uri) {
        if (uri == null) return null;
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) return null;
        scheme = scheme.toLowerCase(java.util.Locale.ROOT);
        host = host.toLowerCase(java.util.Locale.ROOT);
        List<String> path = uri.getPathSegments();
        String packageName = null;
        if ("rustore".equals(scheme) && "apps.rustore.ru".equals(host)) {
            if (path.size() >= 2 && "app".equals(path.get(0))) packageName = path.get(1);
        } else if (("https".equals(scheme) || "http".equals(scheme))
                && ("rustore.ru".equals(host) || "www.rustore.ru".equals(host))) {
            if (path.size() >= 3 && "catalog".equals(path.get(0))
                    && "app".equals(path.get(1))) packageName = path.get(2);
        } else if (("https".equals(scheme) || "http".equals(scheme))
                && "apps.rustore.ru".equals(host)) {
            if (path.size() >= 2 && "app".equals(path.get(0))) packageName = path.get(1);
        }
        return packageName != null && P_PKG.matcher(packageName).matches()
                ? packageName : null;
    }

    float density() { return getResources().getDisplayMetrics().density; }

    void openDrawer() {
        drawer.setVisibility(View.VISIBLE);
        drawer.animate().translationX(0).setDuration(200).start();
        scrim.setVisibility(View.VISIBLE);
        scrim.animate().alpha(1f).setDuration(200).start();
    }

    void closeDrawer() {
        drawer.animate().translationX(-(drawer.getWidth() + 40)).setDuration(180)
                .withEndAction(() -> drawer.setVisibility(View.GONE)).start();
        scrim.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> scrim.setVisibility(View.GONE)).start();
    }

    boolean drawerOpen() {
        return drawer.getVisibility() == View.VISIBLE
                && drawer.getTranslationX() > -(drawer.getWidth() / 2f);
    }

    static void status(final Activity a, final String s) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        a.runOnUiThread(() -> {
            try {
                TextView st = a.findViewById(R.id.status);
                if (st != null) st.setText(s);
            } catch (Exception ignore) {}
        });
    }

    static String appVersionStatic() {
        MainActivity m = instance;
        if (m != null) return m.appVersion();
        try {
            return getStaticContext().getPackageManager()
                    .getPackageInfo(getStaticContext().getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    private static android.content.Context getStaticContext() {
        MainActivity m = instance;
        if (m != null) return m;
        throw new IllegalStateException("app not running");
    }

    String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    void handleBack() {
        if (drawerOpen()) { closeDrawer(); return; }
        if (webUp) {
            if (webView.canGoBack()) { webView.goBack(); return; }
            toggleWeb(); // свернуть браузер, а не выходить
            return;
        }
        showExitDialog();
    }

    void showExitDialog() {
        View v = getLayoutInflater().inflate(R.layout.dialog_exit, null);
        AlertDialog d = new AlertDialog.Builder(this).setView(v).create();
        if (d.getWindow() != null) d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        v.findViewById(R.id.exitStay).setOnClickListener(x -> d.dismiss());
        v.findViewById(R.id.exitLeave).setOnClickListener(x -> { d.dismiss(); finish(); });
        d.show();
    }

    @Override
    public void onBackPressed() {
        handleBack(); // до API 32 (на 33+ работает OnBackInvokedCallback)
    }

    /** Лицензия: first=true — принять/отклонить (первый запуск); false — просмотр. */
    static final String PDA_URL = "https://4pda.to/forum/index.php?showuser=5594067";

    /** 4PDA: профиль внутри приложения → домашний экран приложения → сайт. */
    void open4pda() {
        Uri url = Uri.parse(PDA_URL);
        String pkg = "ru.fourpda.client";

        // 1) открыть ссылку прямо в приложении 4PDA (если оно обрабатывает ссылки 4pda.to)
        try {
            Intent inApp = new Intent(Intent.ACTION_VIEW, url);
            inApp.setPackage(pkg);
            if (getPackageManager().resolveActivity(inApp, 0) != null) {
                startActivity(inApp);
                return;
            }
        } catch (Exception ignore) {}

        // 2) просто запустить приложение 4PDA
        try {
            Intent home = getPackageManager().getLaunchIntentForPackage(pkg);
            if (home != null) { startActivity(home); return; }
        } catch (Exception ignore) {}

        // 3) другой обработчик 4pda.to (не браузер)? откроем через него
        try {
            java.util.List<android.content.pm.ResolveInfo> acts =
                    getPackageManager().queryIntentActivities(
                            new Intent(Intent.ACTION_VIEW, url), 0);
            String self = getPackageName();
            for (android.content.pm.ResolveInfo ri : acts) {
                String q = ri.activityInfo.packageName.toLowerCase();
                if (!q.equals(self) && !q.contains("browser") && !q.contains("chrome")
                        && !q.contains("firefox") && !q.contains("opera")
                        && !q.contains("yandex") && !q.contains("edge")
                        && !q.contains("internet") && !q.contains("globalbrowser")) {
                    Intent i = new Intent(Intent.ACTION_VIEW, url);
                    i.setPackage(ri.activityInfo.packageName);
                    startActivity(i);
                    return;
                }
            }
        } catch (Exception ignore) {}

        // 4) остался браузер
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, url));
        } catch (Exception e) {
            Toast.makeText(this, "Нет браузера для открытия ссылки", Toast.LENGTH_SHORT).show();
        }
    }

    void openDonate() {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(DONATE_URL));
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "Нет браузера для открытия ссылки", Toast.LENGTH_SHORT).show();
        }
    }

    void showLicense(final boolean first) {
        View v = getLayoutInflater().inflate(R.layout.dialog_license, null);
        ((TextView) v.findViewById(R.id.licenseText)).setText(R.string.license_text);
        AlertDialog d = new AlertDialog.Builder(this).setView(v).setCancelable(!first).create();
        if (d.getWindow() != null)
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        v.findViewById(R.id.btnDecline).setVisibility(first ? View.VISIBLE : View.GONE);
        Button ok = v.findViewById(R.id.btnAccept);
        ok.setText(first ? "Принимаю" : "Закрыть");
        ok.setOnClickListener(x -> {
            if (first) prefs.edit().putBoolean("licenseOk", true).apply();
            d.dismiss();
        });
        if (first) {
            v.findViewById(R.id.btnDecline).setOnClickListener(x -> {
                Toast.makeText(this, "Без принятия лицензии приложение не работает",
                        Toast.LENGTH_LONG).show();
                finishAffinity();
            });
        }
        d.show();
    }

    void showAbout() {
        View v = getLayoutInflater().inflate(R.layout.dialog_about, null);
        ((TextView) v.findViewById(R.id.aboutVersion)).setText("Версия " + appVersion());
        v.findViewById(R.id.pdaRow).setOnClickListener(x -> open4pda());
        AlertDialog d = new AlertDialog.Builder(this).setView(v).create();
        if (d.getWindow() != null)
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        d.show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (preferWithoutSplitsCb != null && prefs != null) {
            preferWithoutSplitsCb.setChecked(prefs.getBoolean("preferWithoutSplits", false));
        }
        if (saveCopyCb != null && prefs != null) {
            saveCopyCb.setChecked(prefs.getBoolean("saveCopy", false));
        }
    }

    @Override
    protected void onDestroy() {
        if (backCb != null && android.os.Build.VERSION.SDK_INT >= 33)
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (android.window.OnBackInvokedCallback) backCb);
        if (webView != null) webView.destroy();
        super.onDestroy();
        if (instance == this) instance = null;
    }

    public void busy(boolean b) {
        progress.setVisibility(b ? View.VISIBLE : View.GONE);
        findBtn.setEnabled(!b);
        dlBtn.setEnabled(!b);
    }

    public void status(String s) {
        statusTv.setText(s);
        statusTv.setVisibility(View.VISIBLE);
    }

    // ---------------------------------------------------------- поиск карточки

    // ================================================== встроенный браузер

    @SuppressLint("SetJavaScriptEnabled")
    void setupWebBrowser() {
        browserBox = findViewById(R.id.browserBox);
        webToggle = findViewById(R.id.webToggle);
        webProgress = findViewById(R.id.webProgress);
        // WebView создаётся ЛЕНИВО (createWeb при первом развороте):
        // первый запуск Chromium-движка тяжёлый, на холодном старте под
        // нагрузкой он может подвесить UI-поток и дать ANR
        webToggle.setOnClickListener(v -> toggleWeb());
        View browserClose = findViewById(R.id.browserClose);
        browserClose.setOnClickListener(v -> toggleWeb());
        // Android 15+ draws edge-to-edge when targeting the new SDK. Keep the
        // browser toolbar below the status icons instead of painting underneath them.
        if (Build.VERSION.SDK_INT >= 35) {
            final int baseHeight = browserClose.getLayoutParams().height;
            final int baseTopMargin = ((android.widget.LinearLayout.LayoutParams)
                    browserClose.getLayoutParams()).topMargin;
            browserClose.setOnApplyWindowInsetsListener((v, insets) -> {
                int topInset = insets.getInsets(android.view.WindowInsets.Type.statusBars()).top;
                android.widget.LinearLayout.LayoutParams params =
                        (android.widget.LinearLayout.LayoutParams) v.getLayoutParams();
                params.height = baseHeight;
                params.topMargin = baseTopMargin + topInset;
                v.setLayoutParams(params);
                return insets;
            });
            browserClose.requestApplyInsets();
        }
    }

    /** Создание WebView при первом развороте браузера. */
    void createWeb() {
        if (webView != null) return;
        // Сайт принудительно в СВЕТЛОЙ теме: WebView с конфигурацией «не ночь» —
        // иначе сайт включает свою тёмную тему (тёмный текст на тёмном фоне).
        android.content.res.Configuration wc = new android.content.res.Configuration(
                getResources().getConfiguration());
        wc.uiMode = (wc.uiMode & ~android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                | android.content.res.Configuration.UI_MODE_NIGHT_NO;
        webView = new android.webkit.WebView(createConfigurationContext(wc));
        ((android.widget.LinearLayout) browserBox).addView(webView,
                new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        // RuStore has a few fixed-width controls on app pages; use the page viewport
        // and scale wide content down so install buttons and metadata stay within the WebView.
        webView.getSettings().setUseWideViewPort(true);
        webView.getSettings().setLoadWithOverviewMode(true);
        webView.setBackgroundColor(0xFFFFFFFF);
        webView.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(android.webkit.WebView w, String url) {
                if (url == null) return true;
                // мобильный сайт любит фирменную схему rustore://… — превращаем в https
                if (url.startsWith("rustore://")) {
                    // страницу НЕ перезагружаем: сайт сам зовёт rustore://,
                    // конвертация обратно привела бы к циклу перезагрузок
                    // (и постоянным «прыжкам» вёрстки)
                    String https = rustoreToHttps(url);
                    if (https != null) {
                        java.util.regex.Matcher mp = java.util.regex.Pattern
                                .compile("/catalog/app/([A-Za-z0-9._]+)")
                                .matcher(https);
                        if (mp.find()) {
                            webProgress.setVisibility(View.GONE);
                            onAppFoundInWeb(mp.group(1)); // карточка сразу
                        }
                    }
                    return true;
                }
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    try { // intent://, market:// и прочее — наружу
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignore) {}
                    return true;
                }
                java.net.URI u;
                try { u = new java.net.URI(url); } catch (Exception e) { return true; }
                String host = u.getHost() == null ? "" : u.getHost();
                if (!host.endsWith("rustore.ru")) {
                    try { // чужой домен — только наружу, в браузер системы
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignore) {}
                    return true;
                }
                // страница приложения? /catalog/app/<package>
                String path = u.getPath() == null ? "" : u.getPath();
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/catalog/app/([A-Za-z0-9._]+)")
                        .matcher(path);
                if (m.find()) onAppFoundInWeb(m.group(1));
                return false; // грузим в нашем WebView (пины *.rustore.ru действуют)
            }

            @Override
            public void onReceivedError(android.webkit.WebView w,
                                        android.webkit.WebResourceRequest req,
                                        android.webkit.WebResourceError err) {
                if (req.isForMainFrame()) showErrorPage(w, String.valueOf(err.getDescription()));
            }

            @Override
            public void onPageFinished(android.webkit.WebView w, String url) {
                webProgress.setVisibility(View.GONE);
            }
        });
        webView.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override
            public void onProgressChanged(android.webkit.WebView w, int newProgress) {
                if (newProgress < 100) {
                    webProgress.setVisibility(View.VISIBLE);
                    webProgress.setProgress(newProgress);
                } else {
                    webProgress.setVisibility(View.GONE);
                }
            }
        });
    }

    /** rustore://apps.rustore.ru/app/pkg → https://www.rustore.ru/catalog/app/pkg. */
    static String rustoreToHttps(String url) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("rustore://[^/]+/app/([A-Za-z0-9._]+)")
                .matcher(url);
        if (m.find()) return "https://www.rustore.ru/catalog/app/" + m.group(1);
        int i = url.indexOf("://");
        return i > 0 ? "https://" + url.substring(i + 3) : null;
    }

    /** Тёмная страница ошибки в стиле приложения (вместо чёрной дефолтной). */
    void showErrorPage(android.webkit.WebView w, String reason) {
        webProgress.setVisibility(View.GONE);
        String html = "<html><body style=\"background:#0B0E13;color:#E7EAF2;"
                + "font-family:sans-serif;padding:28px;text-align:center;\">"
                + "<p style=\"font-size:17px;font-weight:bold;margin-top:36px;\">"
                + "Не удалось загрузить страницу</p>"
                + "<p style=\"color:#8B93A7;font-size:13px;\">" + reason + "</p>"
                + "<a href=\"javascript:location.reload()\" style=\"display:inline-block;"
                + "margin-top:22px;background:#5B7CE0;color:#fff;text-decoration:none;"
                + "padding:11px 26px;border-radius:12px;font-size:14px;\">Повторить</a>"
                + "</body></html>";
        w.loadData(html, "text/html; charset=utf-8", "utf-8");
    }

    /** Разворот/сворачивание браузера. В открытом состоянии он занимает весь экран приложения. */
    void toggleWeb() {
        webUp = !webUp;
        if (webUp) {
            createWeb(); // ленивая инициализация браузера
            findViewById(R.id.content).setVisibility(View.GONE);
            webToggle.setVisibility(View.GONE);
            findViewById(R.id.madeBy).setVisibility(View.GONE);

            android.widget.LinearLayout.LayoutParams params =
                    (android.widget.LinearLayout.LayoutParams) browserBox.getLayoutParams();
            params.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
            params.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
            params.weight = 0;
            params.setMargins(0, 0, 0, 0);
            browserBox.setLayoutParams(params);
            browserBox.setBackgroundColor(0xFFFFFFFF);
            browserBox.setVisibility(View.VISIBLE);
            if (Build.VERSION.SDK_INT >= 35) findViewById(R.id.browserClose).requestApplyInsets();
            if (webView.getUrl() == null) webView.loadUrl("https://www.rustore.ru/catalog");
        } else {
            browserBox.setVisibility(View.GONE);
            android.widget.LinearLayout.LayoutParams params =
                    (android.widget.LinearLayout.LayoutParams) browserBox.getLayoutParams();
            params.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
            params.height = 0;
            params.weight = 3;
            params.setMargins(dp(12), 0, dp(12), dp(4));
            browserBox.setLayoutParams(params);
            browserBox.setBackgroundResource(R.drawable.bg_card);
            findViewById(R.id.content).setVisibility(View.VISIBLE);
            webToggle.setVisibility(View.VISIBLE);
            findViewById(R.id.madeBy).setVisibility(View.VISIBLE);
            webToggle.setText("Браузер RuStore  ▾");
        }
    }

    /** Открыли страницу приложения в браузере — сами подставим пакет и найдём. */
    void onAppFoundInWeb(final String pkg) {
        runOnUiThread(() -> {
            if (pkg.equals(input.getText().toString().trim())) return;
            input.setText(pkg);
            input.clearFocus(); // без этого выскакивает клавиатура и дёргает экран
            onFind();
            // карточка сверху — покажем её
            findViewById(R.id.content).post(() -> ((ScrollView) findViewById(R.id.content)).smoothScrollTo(0, 0));
        });
    }

    void onFind() {
        final String q = input.getText().toString().trim();
        if (q.isEmpty()) { status("Введи название, пакет или ссылку на приложение RuStore"); return; }
        final String directPkg = parsePkg(q);
        final String query = directPkg == null ? q : directPkg;
        busy(true);
        card.setVisibility(View.GONE);
        status("Ищу приложение в RuStore…");
        new Thread(() -> {
            if (directPkg != null) {
                try {
                    fetchAndShowApp(directPkg);
                    return;
                } catch (RuStoreApi.NotFound notFound) {
                    // Пакет мог быть указан неверно или приложение опубликовано под другим ID.
                    // Ищем по введённому пакету и дадим выбрать подходящую карточку каталога.
                } catch (Exception e) {
                    lookupFailed(e);
                    return;
                }
            }
            searchCatalog(query, directPkg != null);
        }, "rustore-search").start();
    }

    /** Ищет приложения в каталоге по названию или пакету, чтобы находить TV-варианты и aliases. */
    private void searchCatalog(String query, boolean packageQuery) {
        try {
            String encoded = URLEncoder.encode(query, "UTF-8");
            JSONObject response = api("GET", API + "/apps?query=" + encoded
                    + "&pageNumber=0&pageSize=20", null);
            JSONObject body = response.optJSONObject("body");
            org.json.JSONArray content = body == null ? null : body.optJSONArray("content");
            final List<JSONObject> candidates = new ArrayList<>();
            final java.util.Set<String> seenPackages = new java.util.HashSet<>();
            if (content != null) {
                for (int i = 0; i < content.length(); i++) {
                    JSONObject item = content.optJSONObject(i);
                    String packageName = item == null ? "" : item.optString("packageName", "").trim();
                    if (item != null && item.optLong("appId", 0) > 0 && !packageName.isEmpty()
                            && seenPackages.add(packageName.toLowerCase(java.util.Locale.ROOT))) {
                        candidates.add(item);
                    }
                }
            }
            if (packageQuery) {
                candidates.sort((a, b) -> Integer.compare(
                        packageDistance(query, a.optString("packageName", "")),
                        packageDistance(query, b.optString("packageName", ""))));
            } else {
                final String normalizedQuery = normalizeCatalogText(query);
                candidates.removeIf(item -> !matchesCatalogQuery(normalizedQuery,
                        item.optString("appName", ""), item.optString("packageName", "")));
                candidates.sort((a, b) -> Integer.compare(
                        catalogSearchScore(normalizedQuery, b), catalogSearchScore(normalizedQuery, a)));
                if (candidates.size() > 12)
                    candidates.subList(12, candidates.size()).clear();
            }
            ui.post(() -> showCatalogCandidates(query, candidates));
        } catch (Exception e) {
            lookupFailed(e);
        }
    }

    /** Normalize Russian/Latin VK spellings and punctuation for strict catalog relevance. */
    private static String normalizeCatalogText(String value) {
        if (value == null) return "";
        String normalized = Normalizer.normalize(value.toLowerCase(java.util.Locale.ROOT)
                .replace('ё', 'е'), Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        normalized = normalized.replace("вконтакте", "vk").replace("вк", "vk");
        return normalized.replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    private static String[] catalogQueryTerms(String normalizedQuery) {
        return normalizedQuery == null || normalizedQuery.isEmpty()
                ? new String[0] : normalizedQuery.split("\\s+");
    }

    private static boolean hasCatalogTerm(String normalizedText, String term) {
        if (normalizedText == null || normalizedText.isEmpty()) return false;
        for (String token : normalizedText.split("\\s+")) {
            if (token.equals(term)) return true;
            // RuStore often writes VK as the start of «ВКонтакте» in one word.
            if ("vk".equals(term) && token.startsWith("vk")) return true;
            if (term.length() >= 3 && token.contains(term)) return true;
        }
        return false;
    }

    private static boolean matchesCatalogQuery(String normalizedQuery, String appName, String packageName) {
        String name = normalizeCatalogText(appName);
        String pkg = normalizeCatalogText(packageName);
        String[] terms = catalogQueryTerms(normalizedQuery);
        if (terms.length == 0) return false;
        for (String term : terms)
            if (!hasCatalogTerm(name, term) && !hasCatalogTerm(pkg, term)) return false;
        return true;
    }

    private static int catalogSearchScore(String normalizedQuery, JSONObject item) {
        String name = normalizeCatalogText(item.optString("appName", ""));
        String pkg = normalizeCatalogText(item.optString("packageName", ""));
        String compactQuery = normalizedQuery.replace(" ", "");
        String compactName = name.replace(" ", "");
        String compactPkg = pkg.replace(" ", "");
        int score = 0;
        if (compactName.equals(compactQuery)) score += 10000;
        else if (compactName.startsWith(compactQuery)) score += 6000;
        else if (compactName.contains(compactQuery)) score += 3500;
        if (compactPkg.equals(compactQuery)) score += 2500;
        else if (compactPkg.startsWith(compactQuery)) score += 1500;
        for (String term : catalogQueryTerms(normalizedQuery)) {
            if (hasCatalogTerm(name, term)) score += 500;
            else if (hasCatalogTerm(pkg, term)) score += 250;
        }
        return score;
    }

    /** У package-поиска ранжируем похожие packageName выше случайных совпадений по ключевым словам. */
    private static int packageDistance(String query, String packageName) {
        String a = query.replaceAll("[^A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
        String b = packageName.replaceAll("[^A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
        if (a.isEmpty() || b.isEmpty()) return Integer.MAX_VALUE;
        if (a.equals(b)) return 0;
        if (a.startsWith(b) || b.startsWith(a)) return Math.abs(a.length() - b.length());
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            previous = current;
        }
        return previous[b.length()];
    }

    private void showCatalogCandidates(String query, List<JSONObject> candidates) {
        busy(false);
        if (candidates.isEmpty()) {
            status("В каталоге RuStore ничего не найдено. Попробуй название приложения или ссылку на его карточку.");
            return;
        }
        if (candidates.size() == 1) {
            loadAppByPackage(candidates.get(0).optString("packageName"));
            return;
        }

        status("Найдено приложений: " + candidates.size() + " · выбери нужное по названию и пакету");
        View content = getLayoutInflater().inflate(R.layout.dialog_catalog_results, null);
        TextView subtitle = content.findViewById(R.id.catalogDialogSubtitle);
        subtitle.setText("Запрос: «" + query + "»  ·  найдено: " + candidates.size());
        android.widget.ListView results = content.findViewById(R.id.catalogResultsList);
        results.setAdapter(new CatalogResultsAdapter(candidates));

        Dialog dialog = new Dialog(this);
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(true);
        content.findViewById(R.id.catalogDialogCancel).setOnClickListener(v -> dialog.dismiss());
        results.setOnItemClickListener((parent, view, position, id) -> {
            String selectedPackage = candidates.get(position).optString("packageName", "");
            dialog.dismiss();
            loadAppByPackage(selectedPackage);
        });
        dialog.show();
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            int width = Math.min(metrics.widthPixels - dp(32), dp(560));
            int height = Math.min(metrics.heightPixels - dp(96), dp(720));
            window.setLayout(Math.max(dp(280), width), Math.max(dp(360), height));
            window.setDimAmount(0.68f);
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private class CatalogResultsAdapter extends android.widget.BaseAdapter {
        private final List<JSONObject> items;
        CatalogResultsAdapter(List<JSONObject> items) { this.items = items; }
        @Override public int getCount() { return items.size(); }
        @Override public JSONObject getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, android.view.ViewGroup parent) {
            View row = convertView == null
                    ? getLayoutInflater().inflate(R.layout.item_catalog_result, parent, false)
                    : convertView;
            JSONObject item = getItem(position);
            String packageName = item.optString("packageName", "");
            String name = item.optString("appName", "").trim();
            if (name.isEmpty()) name = packageName;
            String downloads = item.optString("roundedDownloadsText", "").trim();

            TextView avatar = row.findViewById(R.id.catalogResultAvatar);
            ImageView icon = row.findViewById(R.id.catalogResultIcon);
            avatar.setText(name.isEmpty() ? "?"
                    : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT));
            avatar.setVisibility(View.VISIBLE);
            icon.setImageDrawable(null);
            icon.setTag(packageName);
            icon.setVisibility(View.GONE);
            String iconUrl = catalogIconUrl(item);
            loadCatalogIcon(packageName, iconUrl, icon, avatar);

            ((TextView) row.findViewById(R.id.catalogResultName)).setText(name);
            ((TextView) row.findViewById(R.id.catalogResultPackage)).setText(packageName);
            TextView downloadsView = row.findViewById(R.id.catalogResultDownloads);
            if (downloads.isEmpty()) {
                downloadsView.setVisibility(View.GONE);
            } else {
                downloadsView.setVisibility(View.VISIBLE);
                downloadsView.setText("Загрузок: " + downloads);
            }
            return row;
        }
    }

    private static String catalogIconUrl(JSONObject item) {
        String[] keys = {"iconUrl", "iconURL", "iconLink", "appIconUrl"};
        for (String key : keys) {
            String url = item.optString(key, "").trim();
            if (url.startsWith("https://") || url.startsWith("http://")) return url;
        }
        Object icon = item.opt("icon");
        if (icon instanceof String) {
            String url = ((String) icon).trim();
            if (url.startsWith("https://") || url.startsWith("http://")) return url;
        } else if (icon instanceof JSONObject) {
            JSONObject iconObject = (JSONObject) icon;
            for (String key : new String[] {"url", "iconUrl", "src"}) {
                String url = iconObject.optString(key, "").trim();
                if (url.startsWith("https://") || url.startsWith("http://")) return url;
            }
        }
        return "";
    }

    private void loadCatalogIcon(String packageName, String iconUrl, ImageView target, TextView fallback) {
        if (packageName.isEmpty()) return;
        Bitmap cached = CATALOG_ICON_CACHE.get(packageName);
        if (cached != null) {
            target.setImageBitmap(cached);
            target.setVisibility(View.VISIBLE);
            fallback.setVisibility(View.GONE);
            return;
        }
        if (!CATALOG_ICON_REQUESTS.add(packageName)) return;
        CATALOG_ICON_EXECUTOR.execute(() -> {
            Bitmap bitmap = null;
            String resolvedUrl = iconUrl;
            try {
                // Search results may omit iconUrl; fall back to the full app record.
                if (resolvedUrl.isEmpty()) {
                    JSONObject response = api("GET", API + "/overallInfo/" + packageName, null);
                    JSONObject body = response.optJSONObject("body");
                    if (body != null) resolvedUrl = catalogIconUrl(body);
                }
                if (resolvedUrl.startsWith("https://") || resolvedUrl.startsWith("http://")) {
                    try (InputStream stream = openStream(resolvedUrl, 12000)) {
                        bitmap = BitmapFactory.decodeStream(stream);
                    }
                }
            } catch (Exception ignored) {}
            if (bitmap != null) CATALOG_ICON_CACHE.put(packageName, bitmap);
            final Bitmap result = bitmap;
            ui.post(() -> {
                if (result != null && packageName.equals(target.getTag())) {
                    target.setImageBitmap(result);
                    target.setVisibility(View.VISIBLE);
                    fallback.setVisibility(View.GONE);
                }
            });
        });
    }

    private void loadAppByPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        busy(true);
        card.setVisibility(View.GONE);
        status("Загружаю карточку приложения…");
        new Thread(() -> {
            try {
                fetchAndShowApp(packageName);
            } catch (Exception e) {
                lookupFailed(e);
            }
        }, "rustore-app-info").start();
    }

    /** Загружает полные сведения по packageName и обновляет карточку (вызывается из фонового потока). */
    private void fetchAndShowApp(String packageName) throws Exception {
        JSONObject response = api("GET", API + "/overallInfo/" + packageName, null);
        JSONObject body = response.optJSONObject("body");
        if (body == null || body.optLong("appId", 0) <= 0)
            throw new RuStoreApi.NotFound("приложение не найдено");
        pkg = body.optString("packageName", packageName);
        appId = body.optLong("appId", 0);
        version = body.optString("versionName", "?");
        appName = body.optString("appName", pkg);
        final String dev = body.optString("companyName", "");
        final long size = body.optLong("fileSize", 0);
        final int minSdk = body.optInt("minSdkVersion", 0);
        final int minAndroid = body.optInt("minAndroidVersion", 0); // готовая версия «9», «6»…
        appMinSdkVersion = Math.max(minSdk, minAndroidMajorToApi(minAndroid));
        JSONObject rt = body.optJSONObject("rating");
        final double rating = rt == null ? 0 : rt.optDouble("average", 0);
        final String whatsNew = body.optString("whatsNew", "").trim();
        Bitmap icon = null;
        try {
            String iconUrl = body.optString("iconUrl", "");
            if (!iconUrl.isEmpty()) {
                InputStream is = openStream(iconUrl, 15000);
                icon = BitmapFactory.decodeStream(is);
                is.close();
            }
        } catch (Exception ignore) {}
        final Bitmap fIcon = icon;
        final String fPkg = pkg;
        ui.post(() -> {
            nameTv.setText(appName);
            devTv.setText(dev);
            String meta = "Версия: " + version + "   •   " + human(size);
            int effectiveApi = appMinSdkVersion > 0 ? appMinSdkVersion
                    : (minSdk > 0 ? minSdk : minAndroidMajorToApi(minAndroid));
            if (effectiveApi > 0)
                meta += "   •   Android: " + UpdatesActivity.minSdkVersionName(effectiveApi) + "+";
            if (rating > 0) meta += "   •   ★ " + rating;
            metaTv.setText(meta);
            setupWhatsNew(whatsNew, version);
            pkgTv.setText(fPkg);
            if (fIcon != null) iconIv.setImageBitmap(fIcon);
            card.setVisibility(View.VISIBLE);
            status(appMinSdkVersion > Build.VERSION.SDK_INT
                    ? "Внимание: требуется Android " + UpdatesActivity.minSdkVersionName(appMinSdkVersion)
                            + "+. Скачать APK можно, установить на этом устройстве — нет."
                    : "Готово к скачиванию");
            busy(false);
        });
    }

    private void lookupFailed(Exception e) {
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) message = e.getClass().getSimpleName();
        final String error = message;
        ui.post(() -> { busy(false); status("Ошибка: " + error); });
    }

    /** «Что нового» → аккуратный список: каждый пункт с новой строки, «• текст».
     *  Нумерацию («1.», «2)») и чужие маркеры заменяем своим буллетом. */
    static String formatWhatsNew(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : raw.replace("\r", "").split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            t = t.replaceFirst("^(\\d+[.)\\]]|[-–—*•])\\s+", "");
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n");
            sb.append("• ").append(t);
        }
        return sb.toString();
    }

    /** Блок «Что нового»: свёрнут до 4 строк, кнопка видна только если текст длиннее. */
    void setupWhatsNew(String text, String ver) {
        text = formatWhatsNew(text);
        if (text.isEmpty()) {
            whatsNewBox.setVisibility(android.view.View.GONE);
            return;
        }
        whatsNewBox.setVisibility(android.view.View.VISIBLE);
        whatsNewTitle.setText("Что нового в версии " + ver);
        whatsNewText.setText(text);
        whatsNewOpen = false;
        whatsNewText.setMaxLines(4);
        whatsNewText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        whatsNewMore.setText("Показать полностью");
        whatsNewMore.setVisibility(android.view.View.GONE);
        updateWhatsNewMore(); // точный вердикт придёт от слушателя раскладки
    }

    /** «Показать полностью» — только если в свёрнутом виде текст обрезан многоточием.
     *  Вызывается из слушателя раскладки: до реальной разметки Layout ещё null. */
    void updateWhatsNewMore() {
        if (whatsNewOpen) return; // развёрнутый текст: кнопка уже «Свернуть»
        android.text.Layout l = whatsNewText.getLayout();
        // при maxLines=4 getLineCount() возвращает обрезанное число (<=4),
        // поэтому спрашиваем у раскладки, поставила ли она многоточие
        boolean truncated = l != null
                && l.getEllipsisCount(l.getLineCount() - 1) > 0;
        whatsNewMore.setVisibility(truncated
                ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    // ---------------------------------------------------------- скачивание + установка

    /** Интерфейс прогресса загрузки для любого экрана. */
    interface DlUi {
        void status(String s);
        void progress(boolean indeterminate, int percent, long done, long total);
        void finished(String msg, boolean ok);
        default int threads() { return 8; }
    }

    /** Запрос ссылок на скачивание через API v2 с параметрами ABI, SDK, плотности экрана и withoutSplits. */
    static List<String> requestV2DownloadUrls(Context ctx, long appId, int appMinSdk, boolean withoutSplits) throws Exception {
        JSONArray abis = new JSONArray();
        for (String abi : Build.SUPPORTED_ABIS) abis.put(abi);
        int targetSdk = Math.max(Build.VERSION.SDK_INT, appMinSdk);
        int density = ctx.getResources().getDisplayMetrics().densityDpi;

        JSONObject request = new JSONObject()
                .put("appId", appId)
                .put("firstInstall", true)
                .put("screenDensity", density)
                .put("sdkVersion", targetSdk)
                .put("withoutSplits", withoutSplits)
                .put("supportedAbis", abis);

        JSONObject response = RuStoreApi.request(ctx, "POST", API + "/v2/download-link", request, null);
        return parseDownloadUrls(response);
    }

    static List<String> requestV2DownloadUrls(Context ctx, long appId, int appMinSdk) throws Exception {
        boolean preferWithoutSplits = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
                .getBoolean("preferWithoutSplits", false);
        return requestV2DownloadUrls(ctx, appId, appMinSdk, preferWithoutSplits);
    }

    private static List<String> parseDownloadUrls(JSONObject response) {
        List<String> urls = new ArrayList<>();
        if (response == null) return urls;
        JSONObject body = response.optJSONObject("body");
        if (body == null) return urls;
        JSONArray links = body.optJSONArray("downloadUrls");
        if (links != null) {
            for (int i = 0; i < links.length(); i++) {
                JSONObject link = links.optJSONObject(i);
                String url = link == null ? "" : link.optString("url", "").trim();
                if (url.startsWith("https://") || url.startsWith("http://")) urls.add(url);
            }
        }
        return urls;
    }

    static List<String> resolveDownloadUrls(Context ctx, long appId, int catalogMinSdk, DlUi ui)
            throws Exception {
        boolean preferWithoutSplits = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
                .getBoolean("preferWithoutSplits", false);
        return resolveDownloadUrls(ctx, appId, catalogMinSdk, preferWithoutSplits, ui);
    }

    /**
     * Разрешение ссылок на скачивание APK с серверов RuStore:
     * - При preferWithoutSplits = true сначала запрашивает цельный универсальный fat-APK (withoutSplits: true),
     *   а если сервер RuStore не предоставляет его (404 / пусто) — автоматически скачивает сплиты.
     * - При preferWithoutSplits = false запрашивает сплиты под текущее устройство (withoutSplits: false),
     *   с fallback на withoutSplits: true при отсутствии сплитов.
     * - В качестве запасного варианта опрашивается устаревший эндпоинт v1 (/download-link).
     */
    static List<String> resolveDownloadUrls(Context ctx, long appId, int catalogMinSdk,
                                            boolean preferWithoutSplits, DlUi ui) throws Exception {
        Exception lastError = null;

        if (preferWithoutSplits) {
            if (ui != null) ui.status("Запрашиваю универсальный APK (без сплитов)…");
            try {
                List<String> urls = requestV2DownloadUrls(ctx, appId, catalogMinSdk, true);
                if (!urls.isEmpty()) return urls;
            } catch (Exception e) {
                lastError = e;
            }

            // Автоматический фолбэк: цельный APK отсутствует на сервере RuStore, скачиваем сплиты
            if (ui != null) ui.status("Универсальный APK недоступен, скачиваю сплиты…");
            try {
                List<String> urls = requestV2DownloadUrls(ctx, appId, catalogMinSdk, false);
                if (!urls.isEmpty()) return urls;
            } catch (Exception e) {
                if (lastError == null) lastError = e;
            }
        } else {
            if (ui != null) {
                ui.status(catalogMinSdk > Build.VERSION.SDK_INT
                        ? "Запрашиваю APK для Android " + UpdatesActivity.minSdkVersionName(catalogMinSdk) + "…"
                        : "Запрашиваю ссылку через API v2…");
            }
            try {
                List<String> urls = requestV2DownloadUrls(ctx, appId, catalogMinSdk, false);
                if (!urls.isEmpty()) return urls;
            } catch (Exception e) {
                lastError = e;
            }

            // Фолбэк на цельный APK
            try {
                List<String> urls = requestV2DownloadUrls(ctx, appId, catalogMinSdk, true);
                if (!urls.isEmpty()) return urls;
            } catch (Exception e) {
                if (lastError == null) lastError = e;
            }
        }

        // Запасной фолбэк на устаревший эндпоинт v1 (/download-link)
        try {
            JSONObject r = RuStoreApi.request(ctx, "POST", API + "/download-link",
                    new JSONObject().put("appId", appId).put("firstInstall", true),
                    s -> { if (ui != null) ui.status(s); });
            String apkUrl = r.optJSONObject("body") == null ? ""
                    : r.getJSONObject("body").optString("apkUrl", "");
            if (!apkUrl.isEmpty()) {
                List<String> urls = new ArrayList<>();
                urls.add(apkUrl);
                return urls;
            }
        } catch (Exception e) {
            if (lastError == null) lastError = e;
        }

        if (lastError instanceof RuStoreApi.NotFound || lastError == null) {
            throw new Exception("RuStore не предоставил ссылку на APK для Android "
                    + UpdatesActivity.minSdkVersionName(catalogMinSdk) + "+", lastError);
        } else {
            throw new Exception("Не удалось получить ссылку на APK: " + lastError.getMessage(), lastError);
        }
    }

    /** Полный цикл: ссылка → скачивание → (копия) → история → установка. */
    static void performDownload(Context ctx, String pkg, String appName, long appId,
                                String version, boolean saveCopy, int catalogMinSdk, DlUi uiRaw) {
        dlPaused = false; dlCancelled = false; dlDone.set(0); dlTotal = -1;
        // защита от параллельных скачиваний (общий .part-файл).
        // «Залипший» флаг (поток умер, не успев прибраться) не блокирует:
        // загрузкой считаем только живой поток
        if (dlActive && dlThread != null && dlThread.isAlive()) {
            uiRaw.finished("Уже идёт другая загрузка — подожди её окончания", false);
            return;
        }
        // все колбэки — строго в UI-поток (поток скачивания не трогает view)
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        final DlUi ui = new DlUi() {
            @Override public void status(String s) { main.post(() -> uiRaw.status(s)); }
            @Override public void progress(boolean i, int p, long d, long t) {
                main.post(() -> uiRaw.progress(i, p, d, t));
            }
            @Override public void finished(String m, boolean ok) { main.post(() -> uiRaw.finished(m, ok)); }
            @Override public int threads() { return uiRaw.threads(); }
        };
        Thread t = new Thread(() -> {
            dlThread = Thread.currentThread();
            dlActive = true;
            File part = new File(ctx.getCacheDir(), "rustore_dl.zip.part");
            File zip = new File(ctx.getCacheDir(), "rustore_dl.zip");
            try {
                // Never append a new app download to leftovers from an earlier failed request.
                if (part.exists() && !part.delete()) throw new Exception("Не удалось очистить временную загрузку");
                if (zip.exists() && !zip.delete()) throw new Exception("Не удалось очистить предыдущий архив");
                List<String> apkUrls = resolveDownloadUrls(ctx, appId, catalogMinSdk, ui);

                List<File> apks = new ArrayList<>();
                List<File> obbs = new ArrayList<>();
                for (int i = 0; i < apkUrls.size(); i++) {
                    if (part.exists() && !part.delete())
                        throw new Exception("Не удалось очистить временную загрузку");
                    if (zip.exists() && !zip.delete())
                        throw new Exception("Не удалось очистить предыдущий архив");
                    ui.status(apkUrls.size() > 1
                            ? "Скачиваю файл " + (i + 1) + " из " + apkUrls.size() + "…"
                            : "Скачиваю…");
                    downloadControlled(apkUrls.get(i), part, ui);
                    if (!part.isFile() || part.length() == 0)
                        throw new Exception("RuStore вернул пустой файл загрузки");
                    if (!part.renameTo(zip))
                        throw new Exception("Не удалось подготовить файл загрузки RuStore");
                    ui.status("Распаковываю…");
                    try {
                        apks.addAll(extractFiles(ctx, zip, obbs));
                    } finally {
                        zip.delete();
                    }
                }
                part.delete();
                dlActive = false;
                if (apks.isEmpty()) throw new Exception("RuStore-файл не содержит APK");

                int extractedMinSdk = apkMinSdk(ctx, apks);
                int requiredSdk = extractedMinSdk > 0 ? extractedMinSdk : catalogMinSdk;
                boolean allowIncompatible = ctx.getSharedPreferences("cfg", MODE_PRIVATE)
                        .getBoolean("allowIncompatibleDownloads", true);
                if (requiredSdk > Build.VERSION.SDK_INT && !allowIncompatible) {
                    for (File apk : apks) apk.delete();
                    for (File obb : obbs) obb.delete();
                    throw new Exception("Скачивание APK для более новой Android выключено в Настройках");
                }
                boolean saveCopyForTransfer = saveCopy || requiredSdk > Build.VERSION.SDK_INT;
                JSONArray saved = new JSONArray();
                if (saveCopyForTransfer) {
                    String savingMsg = !obbs.isEmpty()
                            ? "Упаковываю в XAPK и сохраняю в Загрузки…"
                            : (apks.size() > 1 ? "Упаковываю в APKS и сохраняю в Загрузки…" : "Сохраняю копию в Загрузки…");
                    ui.status(savingMsg);
                    try {
                        saved = saveToDownloads(ctx, pkg, appName, version, apks, obbs);
                    } catch (Exception copyError) {
                        android.util.Log.w("RuStoreDL", "Could not save copy to Downloads", copyError);
                    }
                }
                List<File> allFiles = new ArrayList<>(apks);
                allFiles.addAll(obbs);
                HistoryActivity.addRecord(ctx, pkg, appName, version, allFiles, saved);
                if (ctx.getPackageManager().canRequestPackageInstalls()) {
                    if (!obbs.isEmpty()) {
                        installObbFiles(ctx, pkg, obbs);
                    }
                    String installStatus = requiredSdk > Build.VERSION.SDK_INT
                            ? "Запускаю установщик · требуется Android "
                                    + UpdatesActivity.minSdkVersionName(requiredSdk) + "+…"
                            : "Устанавливаю (" + apks.size()
                                    + (apks.size() == 1 ? " файл)…" : " файлов)…");
                    ui.status(installStatus);
                    install(ctx, apks, pkg, version);
                    ui.finished(requiredSdk > Build.VERSION.SDK_INT
                            ? "Загрузка завершена · передал APK системному установщику; Android может отказать из-за версии ОС"
                            : "Скачано · запрос отправлен установщику", true);
                } else {
                    String needsInstallPermission = requiredSdk > Build.VERSION.SDK_INT
                            ? "Файлы сохранены; требуется Android "
                                    + UpdatesActivity.minSdkVersionName(requiredSdk)
                                    + "+, после разрешения RuStoreDL запустит системный установщик"
                            : "Файлы сохранены в Истории; разрешение нужно только для установки";
                    ui.finished("Скачано · " + needsInstallPermission, true);
                }
            } catch (Cancelled c) {
                dlActive = false;
                part.delete();
                ui.finished("Скачивание отменено", false);
            } catch (Exception e) {
                dlActive = false;
                ui.finished("Ошибка: " + e.getMessage(), false);
            }
        });
        t.start();
    }

    void onDownload() {
        if (pkg == null || appId == 0) { status("Сначала найди приложение"); return; }
        if (appMinSdkVersion > Build.VERSION.SDK_INT
                && !prefs.getBoolean("allowIncompatibleDownloads", true)) {
            status("Скачивание APK для более новой Android выключено в Настройках");
            return;
        }
        if (appMinSdkVersion > Build.VERSION.SDK_INT) {
            String required = UpdatesActivity.minSdkVersionName(appMinSdkVersion);
            new AlertDialog.Builder(this)
                    .setTitle("Требуется Android " + required + "+")
                    .setMessage("RuStoreDL скачает APK и передаст его системному установщику. На этом устройстве Android "
                            + Build.VERSION.RELEASE + ", а приложению требуется Android " + required
                            + "+ — поэтому система, вероятно, откажет в установке. APK будет сохранён в «Загрузки».")
                    .setPositiveButton("Скачать APK", (d, w) -> prepareDownload())
                    .setNegativeButton("Отмена", null)
                    .show();
            return;
        }
        prepareDownload();
    }

    private void prepareDownload() {
        if (preferWithoutSplitsCb != null && prefs != null) {
            prefs.edit().putBoolean("preferWithoutSplits", preferWithoutSplitsCb.isChecked()).apply();
        }
        if (appMinSdkVersion > Build.VERSION.SDK_INT && !saveCopyCb.isChecked()) {
            saveCopyCb.setChecked(true);
        }
        final boolean saveCopy = saveCopyCb.isChecked();
        if (saveCopy && Build.VERSION.SDK_INT <= 28 && checkSelfPermission(
                "android.permission.WRITE_EXTERNAL_STORAGE") != PackageManager.PERMISSION_GRANTED) {
            status("Дай разрешение на запись — сохраню копию в Загрузки, затем нажми «Скачать» ещё раз");
            requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, 1);
            return;
        }
        // Android 13+: попросим разрешение на уведомления — виден прогресс в шторке
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);

        // «Уже скачано»: эта версия лежит в истории с живыми файлами — предложим установить
        JSONObject already = HistoryActivity.findRecord(this, pkg, version);
        if (already != null) { offerAlready(already, saveCopy); return; }
        startDownload(saveCopy);
    }

    void startDownload(boolean saveCopy) {
        busy(true);
        dlProgress.setProgress(0);
        dlUiShow(false);
        setDlStatus("Получаю ссылку…");
        final String fPkg = pkg, fVer = version, fName = appName;
        final long fAppId = appId;
        final int fMinSdk = appMinSdkVersion;
        DownloadService.start(this, fPkg, fName, fAppId, fVer, saveCopy, fMinSdk, new DlUi() {
            @Override public void status(String s) { setDlStatus(s); }
            @Override public void progress(boolean indet, int pct, long done, long total) {
                dlProgress.setVisibility(View.VISIBLE);
                dlProgress.setIndeterminate(indet);
                if (!indet) dlProgress.setProgress(pct * 100);
                setDlStatus(indet
                        ? "Скачиваю… " + human(done)
                        : "Скачиваю… " + pct + "%  (" + human(done) + " из " + human(total) + ")");
            }
            @Override public void finished(String msg, boolean ok) {
                dlUiHide(); busy(false); status(msg);
            }
            @Override public int threads() { return prefs.getInt("dlThreads", DL_SEGMENTS); }
        });
    }

    /** Красивый диалог «Доступно обновление» — в фирменном стиле bg_card. */
    void showOtaDialog(final OtaChecker.Info i) {
        otaInfo = i;
        View v = getLayoutInflater().inflate(R.layout.dialog_ota, null);
        TextView ver = v.findViewById(R.id.otaVersion);
        View notesBox = v.findViewById(R.id.otaNotesBox);
        TextView notesTv = v.findViewById(R.id.otaNotes);
        String verText = "Версия " + i.version + (i.size > 0 ? "  ·  " + human(i.size) : "");
        ver.setText(verText);
        if (i.notes != null && !i.notes.trim().isEmpty()) {
            String b = bulletize(i.notes);
            // в макете уже есть заголовок «Что нового:» — убираем дубль из notes
            if (b.startsWith("Что нового:")) {
                b = b.substring("Что нового:".length()).trim();
            } else if (b.startsWith("Что нового")) {
                int nl = b.indexOf('\n');
                if (nl > 0 && b.substring(0, nl).trim().equalsIgnoreCase("Что нового")) {
                    b = b.substring(nl + 1).trim();
                }
            }
            if (b.isEmpty()) {
                notesBox.setVisibility(View.GONE);
            } else {
                notesBox.setVisibility(View.VISIBLE);
                notesTv.setText(b);
            }
        } else {
            notesBox.setVisibility(View.GONE);
        }
        AlertDialog d = new AlertDialog.Builder(this).setView(v).create();
        if (d.getWindow() != null) d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        v.findViewById(R.id.otaLater).setOnClickListener(x -> d.dismiss());
        v.findViewById(R.id.otaUpdate).setOnClickListener(x -> { d.dismiss(); startOtaDownload(); });
        d.show();
    }

    /** Каждый пункт с новой строки; буллет ставим сами, если его нет. Заголовок «Что нового:» — без буллета. */
    static String bulletize(String s) {
        StringBuilder b = new StringBuilder();
        for (String line : s.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (b.length() > 0) b.append('\n');
            if (t.equalsIgnoreCase("Что нового:") || t.equalsIgnoreCase("Что нового")) {
                b.append(t);
            } else {
                b.append(t.startsWith("•") || t.startsWith("-") || t.startsWith("*") ? t : "• " + t);
            }
        }
        return b.toString();
    }

    /** Скачивание собственной свежей версии с хостинга + установка.
     *  Прогресс — внутри диалога; «Отменить» прерывает загрузку. */
    void startOtaDownload() {
        final OtaChecker.Info inf = otaInfo;
        if (inf == null) return;
        if (DownloadService.busy()) { status("Сначала дождись текущую загрузку"); return; }

        View pv = getLayoutInflater().inflate(R.layout.dialog_ota_progress, null);
        final TextView verTv = pv.findViewById(R.id.otaProgressVersion);
        final TextView pct = pv.findViewById(R.id.otaPct);
        final TextView details = pv.findViewById(R.id.otaDetails);
        final android.widget.ProgressBar bar = pv.findViewById(R.id.otaBar);
        verTv.setText("Версия " + inf.version + (inf.size > 0 ? "  ·  " + human(inf.size) : ""));
        pct.setText("0%");
        details.setText("Подготовка…");
        bar.setProgress(0);
        final AlertDialog dlg = new AlertDialog.Builder(this).setView(pv).create();
        if (dlg.getWindow() != null) dlg.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
        pv.findViewById(R.id.otaCancel).setOnClickListener(x -> { onCancelDownload(); dlg.dismiss(); });
        dlg.setCanceledOnTouchOutside(false);
        dlg.show();

        android.util.Log.d("RuStoreOTA", "startOtaDownload ver=" + inf.version + " vc=" + inf.verCode + " url=" + inf.url);
        status("Скачиваю обновление " + inf.version + "…");
        final File apk = new File(getCacheDir(), "ota_update.apk");
        new Thread(() -> {
            dlThread = Thread.currentThread(); // пауза/отмена работают и тут
            dlActive = true;
            try {
                android.util.Log.d("RuStoreOTA", "ota download start -> " + apk.getAbsolutePath());
                downloadControlled(inf.url, apk, new DlUi() {
                    @Override public void status(String st) { }
                    @Override public void progress(boolean indet, int p, long done, long total) {
                        ui.post(() -> {
                            bar.setIndeterminate(indet);
                            if (indet) {
                                bar.setProgress(0);
                                pct.setText("…");
                                details.setText(human(done));
                            } else {
                                bar.setProgress(p * 100);
                                pct.setText(p + "%");
                                details.setText(human(done) + " из " + human(total));
                            }
                        });
                    }
                    @Override public void finished(String m, boolean ok) {}
                    @Override public int threads() { return prefs.getInt("dlThreads", DL_SEGMENTS); }
                });
                ui.post(() -> { pct.setText("✓"); details.setText("Подготовка к установке…"); bar.setIndeterminate(true); });
                android.util.Log.d("RuStoreOTA", "ota apk downloaded " + apk.length() + " bytes, calling install");
                if (!getPackageManager().canRequestPackageInstalls()) {
                    File installDir = new File(getCacheDir(), "install");
                    if (!installDir.exists() && !installDir.mkdirs())
                        throw new Exception("не удалось сохранить APK обновления");
                    File savedApk = new File(installDir, "self_update_v" + inf.version.replaceAll("[^A-Za-z0-9._-]", "_")
                            + "_" + System.currentTimeMillis() + ".apk");
                    try (InputStream input = new FileInputStream(apk);
                         FileOutputStream output = new FileOutputStream(savedApk)) {
                        copy(input, output);
                        output.getFD().sync();
                    }
                    String label = getPackageName();
                    try {
                        label = String.valueOf(getPackageManager().getApplicationLabel(
                                getPackageManager().getApplicationInfo(getPackageName(), 0)));
                    } catch (Exception ignore) {}
                    org.json.JSONArray savedCopy = new org.json.JSONArray();
                    if (prefs.getBoolean("saveCopy", false)) {
                        try {
                            savedCopy = saveToDownloads(this, getPackageName(), label, inf.version,
                                    java.util.Collections.singletonList(savedApk));
                        } catch (Exception copyError) {
                            android.util.Log.w("RuStoreOTA", "Could not save OTA copy to Downloads", copyError);
                        }
                    }
                    HistoryActivity.addRecord(this, getPackageName(), label, inf.version,
                            java.util.Collections.singletonList(savedApk), savedCopy);
                    apk.delete();
                    dlActive = false;
                    ui.post(() -> {
                        dlg.dismiss();
                        status("Обновление скачано и сохранено в Истории. Разрешение понадобится только для установки.");
                    });
                    return;
                }
                install(this, java.util.Collections.singletonList(apk));
                dlActive = false;
                android.util.Log.d("RuStoreOTA", "install() committed, waiting for system dialog");
                ui.post(() -> {
                    dlg.dismiss();
                    status("Запрошено обновление до " + inf.version + " — подтверди на экране. Если окна нет — смотри уведомление и Настройки → Всплывающие окна → Разрешить для RuStoreDL");
                });
            } catch (Cancelled c) {
                android.util.Log.d("RuStoreOTA", "ota cancelled");
                dlActive = false;
                apk.delete();
                ui.post(() -> { dlg.dismiss(); status("Обновление отменено"); });
            } catch (Exception e) {
                android.util.Log.e("RuStoreOTA", "ota failed", e);
                dlActive = false;
                apk.delete();
                ui.post(() -> { dlg.dismiss(); status("Ошибка обновления: " + e.getMessage()); });
            }
        }, "ota-dl").start();
    }

    /** Эта версия уже в истории — установить сохранённое или скачать заново? */
    void offerAlready(JSONObject rec, boolean saveCopy) {
        final List<File> fs = HistoryActivity.recordFiles(this, rec);
        new AlertDialog.Builder(this)
                .setTitle(appName)
                .setMessage("Версия " + version + " уже скачана ("
                        + human(HistoryActivity.filesSize(fs))
                        + " в кэше). Установить сохранённый файл или скачать заново?")
                .setPositiveButton("Установить", (d, w) -> {
                    if (appMinSdkVersion > Build.VERSION.SDK_INT) {
                        Toast.makeText(this, "Для этой версии нужен Android "
                                + UpdatesActivity.minSdkVersionName(appMinSdkVersion) + "+", Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (!ensureInstallPermission(this)) return;
                    busy(true);
                    status("Устанавливаю сохранённый файл…");
                    HistoryActivity.installFiles(this, fs, rec);
                })
                .setNegativeButton("Скачать заново", (d, w) -> startDownload(saveCopy))
                .setNeutralButton("Отмена", null)
                .show();
    }

    // ---------------------------------------------------------- пауза / отмена загрузки

    void onPauseToggle() {
        if (!dlActive) return;
        boolean paused = togglePauseDownload();
        pauseBtn.setText(paused ? "▶  Продолжить" : "❚❚  Пауза");
        setDlStatus(paused ? "Пауза" : "Скачиваю…");
    }

    /** Синхронизация кнопки и статуса, когда паузу переключили из уведомления. */
    void syncPauseUi() {
        if (!dlActive) return;
        pauseBtn.setText(dlPaused ? "▶  Продолжить" : "❚❚  Пауза");
        setDlStatus(dlPaused ? "Пауза" : "Скачиваю…");
    }

    /** Пауза/продолжение из любого места (экран, уведомление). Возвращает новое состояние. */
    static boolean togglePauseDownload() {
        if (!dlActive) return dlPaused;
        dlPaused = !dlPaused;
        if (!dlPaused) synchronized (pauseLock) { pauseLock.notifyAll(); }
        return dlPaused;
    }

    static void onCancelDownload() {
        if (!dlActive) return;
        dlCancelled = true;
        dlPaused = false;
        synchronized (pauseLock) { pauseLock.notifyAll(); }
    }

    /** Панель управления загрузкой вместо кнопки «Скачать». */
    void dlUiShow(boolean paused) {
        statusTv.setVisibility(View.GONE);
        dlStatusTv.setTextColor(getResources().getColor(R.color.textSecondary));
        dlStatusTv.setVisibility(View.VISIBLE);
        dlControls.setVisibility(View.VISIBLE);
        dlBtn.setVisibility(View.GONE);
        dlProgress.setVisibility(View.VISIBLE);
        pauseBtn.setText(paused ? "▶  Продолжить" : "❚❚  Пауза");
        findBtn.setEnabled(false);
    }

    void dlUiHide() {
        dlStatusTv.setVisibility(View.GONE);
        dlControls.setVisibility(View.GONE);
        dlProgress.setVisibility(View.GONE);
        dlBtn.setVisibility(View.VISIBLE);
        if (!dlActive) findBtn.setEnabled(true);
    }

    /** Блокируется, пока стоит пауза; бросает Cancelled при отмене. */
    static void awaitResume() throws Cancelled {
        long deadline = System.currentTimeMillis() + 10L * 60 * 1000; // пауза ≠ навсегда
        while (dlPaused && !dlCancelled) {
            synchronized (pauseLock) {
                try { pauseLock.wait(1000); } catch (InterruptedException ignore) {}
            }
            if (dlPaused && !dlCancelled && System.currentTimeMillis() > deadline)
                throw new Cancelled(); // 10 минут на паузе — завершаем
        }
        if (dlCancelled) throw new Cancelled();
    }

    static void updateDlProgress(DlUi ui) {
        final long d = dlDone.get(), t = dlTotal;
        if (t > 0) {
            int pct = (int) (d * 100 / t);
            ui.progress(false, pct, d, t);
        } else {
            ui.progress(true, 0, d, -1);
        }
    }

    static long probeTotal(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            SecurityUtil.applyTo(c);
            c.setConnectTimeout(20000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Range", "bytes=0-0");
            int code = c.getResponseCode();
            long total = -1;
            if (code == 206) {
                String cr = c.getHeaderField("Content-Range");
                if (cr != null && cr.contains("/"))
                    try { total = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1)); } catch (Exception ignore) {}
            }
            c.disconnect();
            return total;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Скачивание с паузой/отменой. Если сервер поддерживает Range (CDN RuStore
     * отвечает 206) — файл делится на DL_SEGMENTS частей, части качаются
     * параллельно (до ~4–5x быстрее). Иначе — одним соединением.
     */
    static void downloadControlled(String url, File part, DlUi ui) throws Exception {
        long total = probeTotal(url);
        dlTotal = total;
        part.delete();
        if (total > 1_000_000) {
            try {
                downloadSegmented(url, part, total, ui);
                return;
            } catch (Fallback f) {
                // сервер перестал отдавать 206 — начнём заново одним потоком
            }
        }
        dlTotal = -1;
        dlDone.set(0);
        part.delete(); // после сегментов в файле могут быть «дыры» — начинаем честно
        downloadSingle(url, part, ui);
    }

    static void downloadSegmented(String url, File part, long total, DlUi ui) throws Exception {
        int n = Math.max(1, Math.min(16, ui.threads()));
        long chunk = (total + n - 1) / n;
        segStart = new long[n];
        segEnd = new long[n];
        segPos = new long[n];
        for (int i = 0; i < n; i++) {
            segStart[i] = (long) i * chunk;
            segEnd[i] = Math.min(total, (long) (i + 1) * chunk) - 1;
            segPos[i] = segStart[i];
        }
        final Object[] err = new Object[1];
        for (int attempt = 1; ; attempt++) {
            Thread[] th = new Thread[n];
            for (int i = 0; i < n; i++) {
                final int k = i;
                th[k] = new Thread(() -> runSegment(url, part, k, err, ui), "dl-" + k);
                th[k].start();
            }
            for (Thread t : th) t.join();
            if (err[0] instanceof Cancelled) throw (Cancelled) err[0];
            if (err[0] instanceof Fallback) throw (Fallback) err[0];
            if (err[0] instanceof Exception) {
                if (attempt >= 4) throw (Exception) err[0];
                // обрыв сети: куски уже на диске — продолжаем с тех же позиций
                ui.status("Сеть пропала, докачиваю с места разрыва…");
                try { Thread.sleep(1500L * attempt); } catch (InterruptedException ie) {}
                err[0] = null;
                continue;
            }
            break;
        }
        updateDlProgress(ui);
    }

    /** Тело одного сегмента: докачка со своего места, ретраи, пауза, отмена. */
    private static void runSegment(String url, File part, int k, Object[] err, DlUi ui) {
        byte[] buf = new byte[65536];
        long lastUi = 0;
        int fails = 0;
        try {
            while (true) {
                if (dlCancelled) throw new Cancelled();
                if (err[0] != null) return;
                if (dlPaused) { synchronized (pauseLock) { pauseLock.wait(); } continue; }
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                SecurityUtil.applyTo(c);
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setRequestProperty("Range", "bytes=" + segPos[k] + "-" + segEnd[k]);
                int code;
                InputStream in;
                try {
                    code = c.getResponseCode();
                    if (code != 206) { c.disconnect(); throw new Fallback(); }
                    in = c.getInputStream();
                } catch (Fallback e) {
                    throw e;
                } catch (Exception e) {
                    c.disconnect();
                    if (++fails > 10) { synchronized (err) { if (err[0] == null) err[0] = e; } return; }
                    Thread.sleep(400L * fails);
                    continue;
                }
                RandomAccessFile raf = new RandomAccessFile(part, "rw");
                try {
                    raf.seek(segPos[k]);
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        if (dlCancelled) throw new Cancelled();
                        if (dlPaused) break;                       // пауза: выйдем и закроем соединение
                        if (err[0] != null) return;
                        raf.write(buf, 0, r);
                        segPos[k] += r;
                        dlDone.addAndGet(r);
                        long now = System.currentTimeMillis();
                        if (now - lastUi > 300) { lastUi = now; updateDlProgress(ui); }
                    }
                } finally {
                    raf.close();
                    in.close();
                    c.disconnect();
                }
                if (segPos[k] > segEnd[k]) return;                 // сегмент докачан
                fails = 0;                                          // соединение оборвалось — переподключимся
            }
        } catch (Cancelled e) {
            synchronized (err) { if (err[0] == null) err[0] = e; }
        } catch (Fallback e) {
            synchronized (err) { if (err[0] == null) err[0] = e; }
        } catch (Exception e) {
            synchronized (err) { if (err[0] == null) err[0] = e; }
        }
    }

    static boolean ensureInstallPermission(Activity a) {
        if (a.getPackageManager().canRequestPackageInstalls()) return true;
        try {
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + a.getPackageName())));
            Toast.makeText(a, "Разреши установку — и нажми «Скачать» ещё раз", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(a, "Настройки → Приложения → Установка неизвестных приложений", Toast.LENGTH_LONG).show();
        }
        return false;
    }

    /**
     * Сохраняет APK в общую папку «Загрузки».
     * Один APK — файлом AppName_Версия.apk; split — в подпапку RuStoreDL/AppName_Версия/.
     * Android 10+: через MediaStore (без разрешений). Android 8–9: напрямую (нужно WRITE_EXTERNAL_STORAGE).
     * Возвращает идентификаторы (content: URI или path:...) для последующего удаления.
     */
    /**
     * Сохраняет установочные файлы в общую папку «Загрузки/RuStoreDL»:
     * - Если есть OBB-файлы кэша -> упаковывает в единый .xapk архив с manifest.json и каталогом Android/obb/
     * - Если приложение со сплитами (без OBB) -> упаковывает в единый .apks архив со всеми сплитами (base.apk, config.*.apk)
     * - Если одиночный цельный APK -> сохраняет файл AppName_Версия.apk
     *
     * Android 10+: через MediaStore (без разрешений). Android 8–9: напрямую (нужно WRITE_EXTERNAL_STORAGE).
     * Возвращает идентификаторы (content: URI или path:...) для последующего удаления/отслеживания.
     */
    static JSONArray saveToDownloads(Context ctx, String pkgName, String appName, String ver,
                                    List<File> apks, List<File> obbs) throws Exception {
        JSONArray saved = new JSONArray();
        String title = sanitizeFileName(appName);
        if (title.isEmpty()) title = sanitizeFileName(pkgName);
        if (title.isEmpty()) title = "app";
        String cleanVer = ver == null ? "" : ver.trim();
        if (cleanVer.startsWith("v") || cleanVer.startsWith("V")) {
            cleanVer = cleanVer.substring(1).trim();
        }
        cleanVer = sanitizeFileName(cleanVer);
        String base = cleanVer.isEmpty() ? title : (title + "_" + cleanVer);

        boolean hasObb = obbs != null && !obbs.isEmpty();
        boolean isSplit = apks != null && apks.size() > 1;

        File fileToSave;
        File tempArchive = null;
        String fname;
        String mimeType;

        File installDir = new File(ctx.getCacheDir(), "install");
        if (!installDir.exists()) installDir.mkdirs();

        if (hasObb) {
            // Формат XAPK: содержит split/base APKs, manifest.json и директорию Android/obb/<pkg>/
            fname = base + ".xapk";
            mimeType = "application/octet-stream";
            tempArchive = new File(installDir, "pack_" + System.currentTimeMillis() + "_" + System.nanoTime() + ".xapk");
            buildXapkArchive(ctx, pkgName, appName, ver, apks, obbs, tempArchive);
            fileToSave = tempArchive;
        } else if (isSplit) {
            // Формат APKS: ZIP-контейнер со всеми split-APK (base.apk, config.*.apk) для SAI, MT Manager, bundletool
            fname = base + ".apks";
            mimeType = "application/octet-stream";
            tempArchive = new File(installDir, "pack_" + System.currentTimeMillis() + "_" + System.nanoTime() + ".apks");
            buildApksArchive(apks, tempArchive);
            fileToSave = tempArchive;
        } else {
            // Одиночный универсальный или обычный APK
            fname = base + ".apk";
            mimeType = "application/vnd.android.package-archive";
            fileToSave = (apks != null && !apks.isEmpty()) ? apks.get(0) : null;
        }

        if (fileToSave == null || !fileToSave.isFile()) {
            if (tempArchive != null) tempArchive.delete();
            return saved;
        }

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fname);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RuStoreDL");
                Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new Exception("Не удалось создать файл в Загрузках");
                try (OutputStream o = ctx.getContentResolver().openOutputStream(uri);
                     InputStream in = new FileInputStream(fileToSave)) {
                    copy(in, o);
                }
                saved.put(uri.toString());
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), "RuStoreDL");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, fname);
                try (InputStream in = new FileInputStream(fileToSave);
                     OutputStream o = new FileOutputStream(out)) {
                    copy(in, o);
                }
                saved.put("path:" + out.getAbsolutePath());
            }
        } finally {
            if (tempArchive != null) {
                tempArchive.delete();
            }
        }
        return saved;
    }

    static JSONArray saveToDownloads(Context ctx, String pkgName, String appName, String ver, List<File> apks) throws Exception {
        return saveToDownloads(ctx, pkgName, appName, ver, apks, Collections.emptyList());
    }

    static JSONArray saveToDownloads(Context ctx, String pkgName, String ver, List<File> apks) throws Exception {
        return saveToDownloads(ctx, pkgName, null, ver, apks, Collections.emptyList());
    }

    /** Сборка ZIP-контейнера формата APKS для сторонних установщиков (SAI, MT Manager, bundletool). */
    static void buildApksArchive(List<File> apks, File outArchive) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outArchive)))) {
            Set<String> added = new HashSet<>();
            List<File> ordered = new ArrayList<>(apks != null ? apks : Collections.emptyList());
            Collections.sort(ordered, (f1, f2) -> {
                boolean b1 = "base".equals(apkSplitName(f1));
                boolean b2 = "base".equals(apkSplitName(f2));
                if (b1 && !b2) return -1;
                if (!b1 && b2) return 1;
                return f1.getName().compareTo(f2.getName());
            });

            int counter = 0;
            for (File apk : ordered) {
                String role = apkSplitName(apk);
                if (role == null || role.trim().isEmpty()) {
                    role = (counter == 0) ? "base" : ("split_" + counter);
                }
                String entryName = role.endsWith(".apk") ? role : (role + ".apk");
                if (added.contains(entryName)) {
                    String stem = entryName.endsWith(".apk")
                            ? entryName.substring(0, entryName.length() - 4)
                            : entryName;
                    entryName = stem + "_" + (++counter) + ".apk";
                }
                added.add(entryName);

                ZipEntry ze = new ZipEntry(entryName);
                ze.setTime(apk.lastModified());
                zos.putNextEntry(ze);
                try (InputStream in = new FileInputStream(apk)) {
                    copy(in, zos);
                }
                zos.closeEntry();
            }
        }
    }

    /** Сборка контейнера формата XAPK (APK-файлы + manifest.json + кэш Android/obb/<pkg>/). */
    static void buildXapkArchive(Context ctx, String pkgName, String appName, String ver,
                                 List<File> apks, List<File> obbs, File outArchive) throws Exception {
        JSONObject manifest = new JSONObject();
        manifest.put("xapk_version", 2);
        manifest.put("package_name", pkgName != null ? pkgName : "");
        manifest.put("name", appName != null ? appName : (pkgName != null ? pkgName : "App"));
        manifest.put("version_name", ver != null ? ver : "");

        long verCode = 1;
        int minSdk = 26;
        if (apks != null && !apks.isEmpty()) {
            try {
                android.content.pm.PackageInfo pi = ctx.getPackageManager()
                        .getPackageArchiveInfo(apks.get(0).getAbsolutePath(), 0);
                if (pi != null) {
                    if (Build.VERSION.SDK_INT >= 28) verCode = pi.getLongVersionCode();
                    else verCode = pi.versionCode;
                    if (pi.applicationInfo != null && pi.applicationInfo.minSdkVersion > 0) {
                        minSdk = pi.applicationInfo.minSdkVersion;
                    }
                }
            } catch (Throwable ignore) {}
        }
        manifest.put("version_code", verCode);
        manifest.put("min_sdk_version", minSdk);

        JSONArray splitApksJson = new JSONArray();
        Set<String> addedNames = new HashSet<>();
        List<File> ordered = new ArrayList<>(apks != null ? apks : Collections.emptyList());
        Collections.sort(ordered, (f1, f2) -> {
            boolean b1 = "base".equals(apkSplitName(f1));
            boolean b2 = "base".equals(apkSplitName(f2));
            if (b1 && !b2) return -1;
            if (!b1 && b2) return 1;
            return f1.getName().compareTo(f2.getName());
        });

        List<String> apkEntryNames = new ArrayList<>();
        int counter = 0;
        for (File apk : ordered) {
            String role = apkSplitName(apk);
            if (role == null || role.trim().isEmpty()) {
                role = (counter == 0) ? "base" : ("split_" + counter);
            }
            String entryName = role.endsWith(".apk") ? role : (role + ".apk");
            if (addedNames.contains(entryName)) {
                String stem = entryName.endsWith(".apk")
                        ? entryName.substring(0, entryName.length() - 4)
                        : entryName;
                entryName = stem + "_" + (++counter) + ".apk";
            }
            addedNames.add(entryName);
            apkEntryNames.add(entryName);

            JSONObject apkObj = new JSONObject();
            apkObj.put("file", entryName);
            apkObj.put("id", role.endsWith(".apk") ? role.substring(0, role.length() - 4) : role);
            splitApksJson.put(apkObj);
        }
        manifest.put("split_apks", splitApksJson);

        JSONArray obbJson = new JSONArray();
        List<String> obbEntryPaths = new ArrayList<>();
        if (obbs != null) {
            for (File obb : obbs) {
                String obbName = getCleanObbName(obb, pkgName, verCode);
                String obbPath = "Android/obb/" + (pkgName != null ? pkgName : "app") + "/" + obbName;
                obbEntryPaths.add(obbPath);

                JSONObject obbObj = new JSONObject();
                obbObj.put("file", obbPath);
                obbObj.put("install_location", "EXTERNAL_STORAGE");
                obbObj.put("install_path", obbPath);
                obbJson.put(obbObj);
            }
        }
        manifest.put("obb", obbJson);

        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outArchive)))) {
            // 1. manifest.json
            ZipEntry mEntry = new ZipEntry("manifest.json");
            zos.putNextEntry(mEntry);
            byte[] mBytes = manifest.toString(2).getBytes("UTF-8");
            zos.write(mBytes);
            zos.closeEntry();

            // 2. APKs
            for (int i = 0; i < ordered.size(); i++) {
                File apk = ordered.get(i);
                String entryName = apkEntryNames.get(i);
                ZipEntry ze = new ZipEntry(entryName);
                ze.setTime(apk.lastModified());
                zos.putNextEntry(ze);
                try (InputStream in = new FileInputStream(apk)) {
                    copy(in, zos);
                }
                zos.closeEntry();
            }

            // 3. OBBs
            if (obbs != null) {
                for (int i = 0; i < obbs.size(); i++) {
                    File obb = obbs.get(i);
                    String obbPath = obbEntryPaths.get(i);
                    ZipEntry ze = new ZipEntry(obbPath);
                    ze.setTime(obb.lastModified());
                    zos.putNextEntry(ze);
                    try (InputStream in = new FileInputStream(obb)) {
                        copy(in, zos);
                    }
                    zos.closeEntry();
                }
            }
        }
    }

    static String getCleanObbName(File obb, String pkgName, long verCode) {
        String name = obb.getName();
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        String clean = name;
        if (lower.contains(".obb")) {
            int idxMain = lower.indexOf("main.");
            int idxPatch = lower.indexOf("patch.");
            if (idxMain != -1) {
                clean = name.substring(idxMain);
            } else if (idxPatch != -1) {
                clean = name.substring(idxPatch);
            } else {
                int lastUnder = name.lastIndexOf('_');
                if (lastUnder != -1 && lastUnder + 1 < name.length()) {
                    String cand = name.substring(lastUnder + 1);
                    if (cand.toLowerCase(java.util.Locale.ROOT).endsWith(".obb")) {
                        clean = cand;
                    }
                }
            }
        }
        String clow = clean.toLowerCase(java.util.Locale.ROOT);
        if (pkgName != null && !pkgName.isEmpty()) {
            if ("main.obb".equals(clow)) {
                return "main." + verCode + "." + pkgName + ".obb";
            }
            if ("patch.obb".equals(clow)) {
                return "patch." + verCode + "." + pkgName + ".obb";
            }
            if (!clow.contains(pkgName.toLowerCase(java.util.Locale.ROOT))) {
                if (clow.startsWith("patch.")) {
                    return "patch." + verCode + "." + pkgName + ".obb";
                }
                return "main." + verCode + "." + pkgName + ".obb";
            }
        }
        return clean;
    }

    /** Копирует OBB-кэш в /sdcard/Android/obb/<pkg>/ (если доступно хранилище). */
    static void installObbFiles(Context ctx, String pkg, List<File> obbs) {
        if (obbs == null || obbs.isEmpty() || pkg == null || pkg.isEmpty()) return;
        try {
            File targetDir = new File(Environment.getExternalStorageDirectory(), "Android/obb/" + pkg);
            if (!targetDir.exists()) targetDir.mkdirs();
            for (File obb : obbs) {
                String obbName = getCleanObbName(obb, pkg, 1);
                File dest = new File(targetDir, obbName);
                if (!dest.exists() || dest.length() != obb.length()) {
                    try (InputStream in = new FileInputStream(obb);
                         FileOutputStream out = new FileOutputStream(dest)) {
                        copy(in, out);
                    }
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("RuStoreDL", "Could not copy OBB to Android/obb/" + pkg, t);
        }
    }

    static String sanitizeFileName(String name) {
        if (name == null) return "";
        String s = name.replaceAll("[/\\\\?%*:|\"<>\u0000-\u001f\u007f]", "_").trim();
        s = s.replaceAll("^[. ]+|[. ]+$", "");
        return s;
    }

    void setDlStatus(final String s) {
        ui.post(() -> {
            dlStatusTv.setText(s);
            dlStatusTv.setVisibility(View.VISIBLE);
        });
    }

    void setStatus(final String s) {
        ui.post(() -> statusTv.setText(s));
    }

    /** Reads minSdk directly from the extracted base APK, independent of catalog metadata. */
    static int apkMinSdk(Context ctx, List<File> apks) {
        if (apks == null || apks.isEmpty()) return 0;
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager()
                    .getPackageArchiveInfo(apks.get(0).getAbsolutePath(), 0);
            if (pi != null && pi.applicationInfo != null) return pi.applicationInfo.minSdkVersion;
        } catch (Exception ignore) {}
        return 0;
    }

    static void install(Context ctx, List<File> apks) throws Exception {
        install(ctx, apks, null, null);
    }

    /** Установка через системный PackageInstaller (поддерживает split-APK, APKS и XAPK).
     *  pkg/ver едут в колбэк InstallReceiver — для автоочистки после установки. */
    static void install(Context ctx, List<File> apks, String pkg, String ver) throws Exception {
        if (apks != null && apks.size() == 1) {
            File single = apks.get(0);
            String name = single.getName().toLowerCase(java.util.Locale.ROOT);
            if (name.endsWith(".apks") || name.endsWith(".xapk") || (name.endsWith(".zip") && !name.endsWith(".apk"))) {
                List<File> obbs = new ArrayList<>();
                List<File> extracted = extractFiles(ctx, single, obbs);
                if (!extracted.isEmpty()) {
                    if (!obbs.isEmpty()) installObbFiles(ctx, pkg, obbs);
                    install(ctx, extracted, pkg, ver);
                    return;
                }
            }
        }
        android.util.Log.d("RuStoreOTA", "install pkg=" + pkg + " ver=" + ver + " files=" + apks.size() + " ctx=" + ctx.getPackageName());
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        // Важно для Android 10+/HyperOS — явно указываем чей пакет ставим
        try {
            String target = pkg != null ? pkg : ctx.getPackageName();
            sp.setAppPackageName(target);
            android.util.Log.d("RuStoreOTA", "setAppPackageName=" + target);
        } catch (Throwable ignore) {}
        // на Android 12+ можно явно потребовать действие пользователя (дефолт и так required)
        try {
            if (Build.VERSION.SDK_INT >= 31) sp.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        } catch (Throwable ignore) {}
        int id = pi.createSession(sp);
        android.util.Log.d("RuStoreOTA", "session created id=" + id);
        PackageInstaller.Session s = pi.openSession(id);
        try {
            for (File f : apks) {
                android.util.Log.d("RuStoreOTA", "write " + f.getName() + " len=" + f.length());
                OutputStream o = s.openWrite(f.getName(), 0, f.length());
                InputStream in = new FileInputStream(f);
                copy(in, o);
                in.close();
                s.fsync(o);
                o.close();
            }
            Intent cb = new Intent(ctx, InstallReceiver.class).setAction("ru.rustoredl.STATUS");
            if (pkg != null) cb.putExtra("pkg", pkg).putExtra("ver", ver == null ? "" : ver);
            // Для самообновления шлём pkg текущего приложения, чтобы InstallReceiver мог логировать
            else cb.putExtra("pkg", ctx.getPackageName()).putExtra("ver", ver == null ? "" : ver);
            cb.putExtra("_ts", System.currentTimeMillis());
            // FLAG_MUTABLE обязателен с Android 12: система дописывает статус в intent
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            // У каждой install-сессии свой callback: пакетные обновления могут
            // коммититься параллельно, и общий requestCode перезаписывал бы extras.
            PendingIntent pending = PendingIntent.getBroadcast(ctx, id, cb, flags);
            android.util.Log.d("RuStoreOTA", "commit session " + id + " -> InstallReceiver");
            s.commit(pending.getIntentSender());
            android.util.Log.d("RuStoreOTA", "commit OK");
        } finally {
            s.close();
        }
    }

    static List<File> extractApks(Context ctx, File zip) throws Exception {
        return extractFiles(ctx, zip, null);
    }

    static List<File> extractFiles(Context ctx, File zip, List<File> outObbs) throws Exception {
        File dir = new File(ctx.getCacheDir(), "install");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("Не удалось создать временную папку для APK");
        // Не чистим общий каталог: история и параллельные обновления могут ссылаться на его файлы.
        String prefix = "download_" + System.currentTimeMillis() + "_" + System.nanoTime();
        List<File> out = new ArrayList<>();
        ZipFile z;
        try {
            z = new ZipFile(zip);
        } catch (java.io.IOException invalidArchive) {
            throw new Exception("Файл загрузки RuStore не является корректным APK или ZIP-архивом", invalidArchive);
        }
        boolean standaloneApk;
        try {
            // APK сам является ZIP-файлом. RuStore может вернуть непосредственно APK,
            // а не ZIP-контейнер со вложенными .apk (например, для одиночной сборки).
            standaloneApk = z.getEntry("AndroidManifest.xml") != null;
            int n = 0;
            java.util.Enumeration<? extends ZipEntry> en = z.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String lower = e.getName().toLowerCase(java.util.Locale.ROOT);
                if (lower.endsWith(".apk")) {
                    File temp = new File(dir, prefix + "_tmp_" + (++n) + ".apk");
                    try (InputStream in = z.getInputStream(e); FileOutputStream fo = new FileOutputStream(temp)) {
                        copy(in, fo);
                    }
                    String splitName = apkSplitName(temp);
                    if (splitName == null || splitName.isEmpty()) splitName = out.isEmpty() ? "base" : ("split" + n);
                    File finalFile = new File(dir, prefix + "_" + splitName + ".apk");
                    if (finalFile.exists()) {
                        finalFile = new File(dir, prefix + "_" + splitName + "_" + n + ".apk");
                    }
                    if (!temp.renameTo(finalFile)) {
                        finalFile = temp;
                    }
                    out.add(finalFile);
                } else if (lower.endsWith(".obb") && outObbs != null) {
                    String cleanName = new File(e.getName()).getName();
                    File obbFile = new File(dir, prefix + "_" + cleanName);
                    try (InputStream in = z.getInputStream(e); FileOutputStream fo = new FileOutputStream(obbFile)) {
                        copy(in, fo);
                    }
                    outObbs.add(obbFile);
                }
            }
        } finally {
            z.close();
        }
        if (out.isEmpty() && standaloneApk) {
            // Скопировать в .apk с уникальным именем: история и PackageInstaller
            // работают с этим файлом уже после удаления временного контейнера.
            File temp = new File(dir, prefix + "_tmp.apk");
            try (InputStream in = new FileInputStream(zip); FileOutputStream fo = new FileOutputStream(temp)) {
                copy(in, fo);
            }
            String splitName = apkSplitName(temp);
            if (splitName == null || splitName.isEmpty()) splitName = "base";
            File finalFile = new File(dir, prefix + "_" + splitName + ".apk");
            if (!temp.renameTo(finalFile)) {
                finalFile = temp;
            }
            out.add(finalFile);
        }
        return out;
    }

    /**
     * Определяет назначение APK (base для основного файла либо имя сплита,
     * например config.arm64_v8a, config.xxhdpi, config.ru и т.д.).
     */
    static String apkSplitName(File apk) {
        if (apk == null || !apk.isFile()) return "base";
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            if (entry != null) {
                try (InputStream is = zip.getInputStream(entry)) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    copy(is, bo);
                    String split = parseAxmlSplitName(bo.toByteArray());
                    if (split != null && !split.trim().isEmpty()) {
                        return sanitizeFileName(split.trim());
                    }
                }
            }
        } catch (Exception ignore) {}
        // Fallback: анализ имени файла
        String name = apk.getName().toLowerCase(java.util.Locale.ROOT);
        if (name.contains("config.")) {
            int start = name.indexOf("config.");
            int end = name.indexOf(".apk", start);
            return sanitizeFileName(end != -1 ? name.substring(start, end) : name.substring(start));
        }
        if (name.contains("split")) {
            int start = name.indexOf("split");
            int end = name.indexOf(".apk", start);
            return sanitizeFileName(end != -1 ? name.substring(start, end) : name.substring(start));
        }
        return "base";
    }

    private static String parseAxmlSplitName(byte[] data) {
        if (data == null || data.length < 8) return null;
        int magic = getLe16(data, 0);
        if (magic != 0x0003) return null; // RES_XML_TYPE = 0x0003

        int pos = 8;
        String[] strings = null;

        while (pos + 8 <= data.length) {
            int chunkType = getLe16(data, pos);
            int chunkSize = getLe32(data, pos + 4);
            if (chunkSize < 8 || pos + chunkSize > data.length) break;

            if (chunkType == 0x0001) { // RES_STRING_POOL_TYPE
                if (pos + 28 <= data.length) {
                    int stringCount = getLe32(data, pos + 8);
                    int flags = getLe32(data, pos + 16);
                    boolean isUtf8 = (flags & (1 << 8)) != 0;
                    int stringsStart = pos + getLe32(data, pos + 20);
                    int offsetsPos = pos + 28;

                    if (stringCount > 0 && stringCount < 100000 && offsetsPos + stringCount * 4 <= data.length) {
                        strings = new String[stringCount];
                        for (int i = 0; i < stringCount; i++) {
                            int strOff = getLe32(data, offsetsPos + i * 4);
                            int sPos = stringsStart + strOff;
                            if (sPos >= 0 && sPos < data.length) {
                                if (isUtf8) {
                                    int l1 = data[sPos] & 0xFF;
                                    sPos += (l1 >= 0x80) ? 2 : 1;
                                    if (sPos < data.length) {
                                        int l2 = data[sPos] & 0xFF;
                                        if ((l2 & 0x80) != 0 && sPos + 1 < data.length) {
                                            l2 = ((l2 & 0x7F) << 8) | (data[sPos + 1] & 0xFF);
                                            sPos += 2;
                                        } else {
                                            sPos += 1;
                                        }
                                        if (sPos + l2 <= data.length) {
                                            strings[i] = new String(data, sPos, l2, java.nio.charset.StandardCharsets.UTF_8);
                                        }
                                    }
                                } else {
                                    if (sPos + 2 <= data.length) {
                                        int u16len = getLe16(data, sPos);
                                        sPos += (u16len >= 0x8000) ? 4 : 2;
                                        int byteLen = u16len * 2;
                                        if (sPos + byteLen <= data.length) {
                                            strings[i] = new String(data, sPos, byteLen, java.nio.charset.StandardCharsets.UTF_16LE);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (chunkType == 0x0102) { // RES_XML_START_ELEMENT_TYPE (<manifest>)
                if (strings != null && pos + 30 <= data.length) {
                    int attrStart = getLe16(data, pos + 24);
                    int attrSize = getLe16(data, pos + 26);
                    int attrCount = getLe16(data, pos + 28);
                    int attrsBase = pos + 16 + attrStart;

                    if (attrSize >= 20 && attrsBase + attrCount * attrSize <= data.length) {
                        for (int a = 0; a < attrCount; a++) {
                            int cur = attrsBase + a * attrSize;
                            int nameIdx = getLe32(data, cur + 4);
                            int rawValIdx = getLe32(data, cur + 8);
                            if (nameIdx >= 0 && nameIdx < strings.length && "split".equals(strings[nameIdx])) {
                                if (rawValIdx >= 0 && rawValIdx < strings.length && strings[rawValIdx] != null) {
                                    return strings[rawValIdx];
                                }
                            }
                        }
                    }
                }
                return null;
            }
            pos += chunkSize;
        }
        return null;
    }

    private static int getLe16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int getLe32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    /** Резервный одноканальный путь (сервер без Range или мелкий файл). */
    static void downloadSingle(String url, File part, DlUi ui) throws Exception {
        byte[] buf = new byte[65536];
        long lastUi = 0;
        int fails = 0;
        while (true) {
            awaitResume();
            long resumeFrom = part.exists() ? part.length() : 0;
            // установка соединения с ретраями: DNS/сеть могут моргнуть
            // (Unable to resolve host) — это не повод валить загрузку
            HttpURLConnection c;
            int code;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                SecurityUtil.applyTo(c);
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                if (resumeFrom > 0) c.setRequestProperty("Range", "bytes=" + resumeFrom + "-");
                code = c.getResponseCode();
            } catch (Exception e) {
                if (++fails > 4) throw e;
                ui.status("Сеть пропала, переподключаюсь…");
                try { Thread.sleep(1500L * fails); } catch (InterruptedException ie) {}
                continue;
            }
            fails = 0;
            if (code >= 400) throw new Exception(
                    code == 403 || code == 404 ? "ссылка устарела — нажми «Скачать» заново" : "HTTP " + code + " при скачивании");
            boolean partial = code == 206;
            long total = c.getContentLength();
            if (total > 0) dlTotal = partial ? total + resumeFrom : total;
            if (!partial && resumeFrom > 0) { // сервер не умеет Range — начнём файл заново
                resumeFrom = 0;
                dlDone.set(0);
                dlTotal = total > 0 ? total : -1;
            }
            if (dlDone.get() < resumeFrom) dlDone.set(resumeFrom);
            InputStream in = c.getInputStream();
            FileOutputStream fo = new FileOutputStream(part, partial);
            boolean stopped = false;
            try {
                int r;
                while ((r = in.read(buf)) > 0) {
                    if (dlCancelled) throw new Cancelled();
                    if (dlPaused) { stopped = true; break; }
                    fo.write(buf, 0, r);
                    dlDone.addAndGet(r);
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 300) { lastUi = now; updateDlProgress(ui); }
                }
            } finally {
                fo.close();
                in.close();
                c.disconnect();
            }
            if (stopped) continue;
            updateDlProgress(ui);
            return;
        }
    }

    void download(String url, File to) throws Exception {
        // простой вариант без управления (не используется основным потоком загрузки)
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        SecurityUtil.applyTo(c); // TLS-pinning
        c.setConnectTimeout(20000);
        c.setReadTimeout(120000);
        int code = c.getResponseCode();
        if (code >= 400) throw new Exception("HTTP " + code + " при скачивании");
        InputStream in = c.getInputStream();
        FileOutputStream fo = new FileOutputStream(to);
        copy(in, fo);
        fo.close();
        in.close();
    }

    // ---------------------------------------------------------- утилиты

    static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
    }

    InputStream openStream(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        return c.getInputStream();
    }

    String parsePkg(String q) {
        Matcher m = P_LINK.matcher(q);
        if (m.find()) return m.group(1);
        String t = q.trim();
        if (P_PKG.matcher(t).matches()) return t;
        return null;
    }

    // ---------------------------------------------------------- API RuStore

    /**
     * Запрос к API. Автоподбор кода версии: RuStore отвечает
     * 417 (версия клиента слишком старая) или 419 (слишком новая),
     * 400 (заголовка нет/не число). При таком ответе один раз запускается
     * подбор нового значения, оно сохраняется и запрос повторяется.
     */
    JSONObject api(String method, String url, JSONObject body) throws Exception {
        return RuStoreApi.request(this, method, url, body, s -> setStatus(s));
    }

    static String human(long n) {
        if (n <= 0) return "0 МБ";
        return String.format("%.1f МБ", n / 1048576.0);
    }
}
