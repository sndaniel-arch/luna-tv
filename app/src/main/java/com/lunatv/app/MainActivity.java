package com.lunatv.app;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.media.MediaDrm;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.webkit.Profile;
import androidx.webkit.UserAgentMetadata;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {

    private static final String LUNA_URL = "https://luna.amazon.com";
    private static final String TAG = "LunaTV";

    static final String PREFS_NAME = "luna_tv";
    private static final String PREF_UA_MODE = "ua_mode";
    private static final String PREF_UI_ZOOM = "ui_zoom";

    // Zoom de interfaz (solo la página WebView: menús y catálogo de Luna).
    // El vídeo del juego es una SurfaceView nativa a pantalla completa y
    // NO lo toca este ajuste (ver onShowCustomView). 50% = interfaz más
    // pequeña, 150% = más grande; 100% = sin cambio.
    private static final int UI_ZOOM_MIN = 50;
    private static final int UI_ZOOM_MAX = 150;
    private static final int UI_ZOOM_DEFAULT = 100;
    private static final int UI_ZOOM_STEP = 10;
    // (R56) Los pasos se derivan de MIN/MAX: antes el array repetía los
    // literales 50..150 y si MIN o MAX cambiaba, el diálogo seguía
    // ofreciendo un paso que el clamp de getUiZoom() luego anulaba
    // (misma familia que R55-1/R55-2). El contenido es idéntico.
    private static final int[] UI_ZOOM_STEPS;
    static {
        int count = (UI_ZOOM_MAX - UI_ZOOM_MIN) / UI_ZOOM_STEP + 1;
        UI_ZOOM_STEPS = new int[count];
        for (int i = 0; i < count; i++) {
            UI_ZOOM_STEPS[i] = UI_ZOOM_MIN + i * UI_ZOOM_STEP;
        }
    }

    // Índices de UA_STRINGS (ver applyDisplayMode / applyUserAgentMetadata).
    private static final int MODE_MOBILE = 3;
    private static final int MODE_WINDOWS = 4;

    // Ancho objetivo del layout en píxeles CSS (1920). Restored in round 2:
    // round 1 removed this declaration while keeping both uses
    // (applyDisplayMode), so the file did NOT compile at all — javac
    // "cannot find symbol DESKTOP_VIEWPORT_WIDTH" at both call sites.
    private static final int DESKTOP_VIEWPORT_WIDTH = 1920;

    // Display modes: different sites serve different layouts per user-agent.
    // Desktop Chrome is the default; TV UAs get Luna's living-room layouts,
    // Mobile is a fallback for TVs that choke on the desktop layout.
    // Windows Chrome is an EXPERIMENT (see applyUserAgentMetadata): Luna
    // warns "browser not fully compatible" with the Linux UA; the Windows
    // UA + matching Client Hints may remove the warning, but it could also
    // break what works today, so it is opt-in and never the default.
    private static final String[] UA_MODE_NAMES = {
            "Desktop Chrome (default)",
            "Samsung TV (Tizen)",
            "LG TV (webOS)",
            "Mobile Chrome",
            "Windows Chrome (experimental)",
    };
    // Chrome 158.0.8127.88 = Stable de escritorio actual (23 nov 2026).
    // La versión del UA de Windows y la de los Client Hints deben coincidir.
    private static final String CHROME_WINDOWS_VERSION = "158.0.8127.88";
    // (R55) La versión mayor, en constante: era el literal "158" en dos
    // .setMajorVersion() de applyUserAgentMetadata, separado de la
    // versión completa de arriba — al subir de versión, la mayor se
    // quedaba vieja y los Client Hints decían major 158 con full 159.x.
    // (R101-1) Derivada de la versión completa, no otro literal: con
    // "158" escrito a mano, la próxima subida volvía a dejar la mayor
    // vieja (misma deriva que arregló la R55, una capa más arriba).
    private static final String CHROME_WINDOWS_MAJOR =
            CHROME_WINDOWS_VERSION.substring(0, CHROME_WINDOWS_VERSION.indexOf('.'));
    private static final String[] UA_STRINGS = {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 7.0) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) 94.0.4606.31/7.0 TV Safari/537.36",
            "Mozilla/5.0 (Web0S; Linux/SmartTV) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/108.0.5359.211 Safari/537.36 WebAppManager",
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/" + CHROME_WINDOWS_VERSION
                    + " Safari/537.36",
    };
    // Ancho objetivo del layout en píxeles CSS, no físicos. La fórmula
    // original (widthPx * 100 / 1920) usaba píxeles físicos y en un panel
    // 4K con densidad 2.0 ponía 200% y dejaba la página en 960 CSS px
    // (UI gigante; PR #1 del repo). La fórmula correcta divide primero
    // por la densidad: cssWidth = widthPx / density. Con densidad 1.0 da
    // lo mismo que antes; con 2.0 da la mitad. El spoof de fullscreen
    // (FULLSCREEN_SPOOF_JS) se quitó del todo: mentía a Luna sobre el
    // fullscreen e impedía el fullscreen real.

    private WebView webView;
    private FrameLayout rootLayout;
    private LinearLayout errorOverlay;
    // Loading state: a spinner + "Cargando Luna…" (see setLoadingVisible).
    // The old code only toggled the TextView; the spinner proves the app
    // is alive while loading instead of looking frozen (N7, ronda 2).
    private View loadingIndicator;
    private TextView errorMessageText;
    private View retryButton;
    private View customView;
    private View customViewContainer;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private SharedPreferences prefs;
    private UpdateChecker updateChecker;
    private AlertDialog activeDialog;
    // Guarda de la ronda 9: una sola medición de red a la vez EN TODA
    // LA APP, no solo por diálogo. Los flags `measuring`/`cancelled`
    // del diálogo son locales a cada instancia: si el usuario cierra el
    // diagnóstico a mitad de una medición y reabre y pulsa Medir, la
    // medición vieja (su hilo sigue hasta ~15 s) y la nueva corrían a
    // la vez y la segunda salía con la velocidad falseada por la
    // primera. Estático a propósito (misma familia que el
    // downloadInProgress de UpdateChecker, R4): se libera siempre en
    // el runnable de finalización, incluso con el diálogo ya cerrado.
    private static final AtomicBoolean diagnosticsMeasuring = new AtomicBoolean(false);
    // Set when the display mode changes: the old history was rendered under a
    // different UA, so drop it once the reloaded page finishes.
    private boolean clearHistoryOnLoad;
    // Renderer recovery (onRenderProcessGone): reintentos limitados y
    // aplazamiento si la app está en segundo plano. El contador se
    // resetea con una carga completa (onPageFinished) y al Reintentar
    // tras agotar los reintentos (recreateDeadWebView).
    // (R101-2) Tope de reintentos, en constante: era el literal 3 en la
    // guarda de onRenderProcessGone y en el texto del log ("(3 retries
    // max)") — al cambiar el tope, el log mentía (misma familia que la
    // R55 con la major de Chrome). El log lo construye con la constante,
    // así que no puede derivar.
    private static final int RENDERER_MAX_RETRIES = 3;
    private int rendererRecoveryAttempts = 0;
    private boolean rendererRecoveryPending = false;
    private boolean rendererDead = false;
    private boolean activityResumed = false;
    // Set by onReceivedError/onReceivedHttpError (main frame) and cleared
    // in onPageStarted. Chromium calls onPageFinished AFTER onReceivedError
    // for backwards compatibility, so without this flag onPageFinished
    // would hide the retry overlay right after an error (R2).
    private boolean pageLoadFailed = false;
    // (R102-1) True solo cuando el fallo de la carga en curso fue SSL:
    // un error de certificado (fecha de la TV mal puesta, certificado
    // caducado, portal cautivo) no se distingue de un fallo de red con
    // el mensaje genérico, pero su remedio es distinto (revisar fecha
    // y hora, no la red) — Reintentar lo fallaría igual una y otra vez
    // sin decir por qué. Se pone solo en onReceivedSslError (marco
    // principal) y se limpia en onPageStarted y en recreateWebView,
    // como pageLoadFailed; la muerte del renderer también lo limpia
    // (su causa ya no es SSL). showErrorOverlay lo lee para el texto.
    private boolean sslLoadFailed = false;
    // URL of the main-frame navigation currently in flight, set in
    // onPageStarted (R40): onReceivedSslError has no isForMainFrame(),
    // so the pending URL is how a main-frame SSL failure is told apart
    // from a sub-resource one.
    private String pendingNavigationUrl;
    // Last initial scale applied by applyDisplayMode(): used by
    // onConfigurationChanged to reload only if the scale really changed.
    private int lastAppliedInitialScale = -1;
    // Set when the resolution/density changed while a game video was
    // fullscreen: the display scale couldn't be re-applied then (the
    // page is hidden), so hideCustomView() re-applies it when the video
    // exits (R3).
    private boolean displayModeDirty = false;
    // Metadata real de Client Hints del WebView, capturada al arrancar:
    // al salir del modo Windows se restaura, porque no hay API para
    // "quitar" el override (ver applyUserAgentMetadata).
    private UserAgentMetadata defaultMetadata;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        rootLayout = findViewById(R.id.root);
        errorOverlay = findViewById(R.id.error_overlay);
        loadingIndicator = findViewById(R.id.loading_indicator);
        errorMessageText = findViewById(R.id.error_message);
        webView = findViewById(R.id.webview);

        retryButton = findViewById(R.id.retry_button);
        retryButton.setOnClickListener(v -> {
            errorOverlay.setVisibility(View.GONE);
            setLoadingVisible(true);
            webView.setVisibility(View.VISIBLE);
            // The WebView lost focus while the overlay was up: without
            // this, the D-pad may not reach Luna's menu after retrying (R3).
            webView.requestFocus();
            if (rendererDead) {
                recreateDeadWebView();
            } else {
                webView.reload();
            }
        });

        setupImmersiveMode();
        setupWebView();
        setupCookies();

        updateChecker = new UpdateChecker(this, prefs,
                () -> customView != null,
                () -> activeDialog != null && activeDialog.isShowing(),
                () -> pageLoadFailed,
                () -> activityResumed,
                // (R77) Al cerrarse el aviso, devolver el foco a donde
                // toca (R71-0b): Reintentar si el overlay apareció
                // debajo del aviso, WebView si no. Sin esto el D-pad
                // quedaba muerto en ese estado.
                this::refocusWebView);
        updateChecker.checkDaily();

        webView.loadUrl(LUNA_URL);
        // Widevine abre el plugin DRM por binder (puede tardar cientos de
        // ms): fuera del hilo principal para no retrasar la primera
        // pintura; el aviso, si hace falta, vuelve al hilo UI (R5).
        // El arranque del hilo va protegido (R11): si no se pudiera ni
        // crear el hilo (OutOfMemoryError en una tele con poca RAM), la
        // app crashearía al arrancar; sin hilo no hay diagnóstico
        // Widevine y la app sigue igual. Este era el único
        // new Thread(...).start() sin proteger (los otros tres lo
        // están desde la ronda 10).
        try {
            new Thread(this::checkWidevine).start();
        } catch (OutOfMemoryError e) {
            Log.w(TAG, "Widevine check thread failed to start: " + e);
        }
    }

    // ── WebView Setup ──────────────────────────────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // (R70) Sin setDatabaseEnabled: era la API de Web SQL, sin
        // efecto una vez que Chromium la quitó (Chrome 119, nov 2023)
        // — en cualquier WebView actual la llamada ya no hace nada.
        // (R71: el comentario original decía "obsoleta desde API 19";
        // el método se marcó obsoleto en API 35 — en API 19 lo que se
        // marcó obsoleto fue setDatabasePath. La conclusión no cambia.)
        // Luna guarda estado con DOM storage (localStorage/IndexedDB,
        // la línea de arriba), no con Web SQL, así que quitarla no
        // cambia ningún comportamiento.
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        // Sin acceso a archivos ni a contenido local, y sin geolocalización
        // (R35): el WebView solo carga https://luna.amazon.com (las tres
        // loadUrl del código apuntan ahí; no hay loadData ni URLs file://
        // o content:// en el fuente) y Luna no necesita saber dónde está
        // la tele — el prompt de geolocalización ya se denegaba por
        // defecto (R4 §20) y la app ni siquiera declara permiso de
        // ubicación. Se cierran explícitamente aunque el acceso a
        // archivos ya venga cerrado por defecto desde API 30 (en
        // API 28–29, nuestro minSdk, es true): (R71) lo que se deniega
        // por defecto es el PROMPT, no el ajuste — setGeolocationEnabled
        // es true por defecto en todas las versiones (referencia
        // oficial de WebSettings) y lo que lo deja sin efecto es que
        // la app no implementa onGeolocationPermissionsShowPrompt ni
        // declara permiso de ubicación; la R70 escribió "false por
        // defecto" confundiendo el ajuste con el prompt. El cierre
        // explícito sigue siendo correcto como defensa en profundidad.
        // Solo el acceso a contenido es true por defecto en todas las
        // versiones. Sin efecto en el flujo normal: si una página
        // intentara abrir un file://, shouldOverrideUrlLoading lo
        // traga antes de que llegue al cargador (R73: solo http/https
        // se cargan dentro), así que ni siquiera llega al overlay de
        // error — y aunque llegara, el acceso cerrado lo dejaría en
        // ERR_ACCESS_DENIED en vez de exponer archivos locales.
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setGeolocationEnabled(false);
        // Sin pre-raster fuera de pantalla: en teles con poca RAM el
        // raster extra presiona al renderer y acelera las muertes del
        // proceso (pantalla negra). Luna es vídeo y el menú se desplaza
        // poco, así que el coste de no pre-rasterizar es mínimo.
        settings.setOffscreenPreRaster(false);

        // Guardar los Client Hints reales antes de cualquier override, para
        // poder restaurarlos al salir del modo Windows.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            defaultMetadata = WebSettingsCompat.getUserAgentMetadata(settings);
        }

        applyDisplayMode();

        // Remove X-Requested-With header (WebView detection vector)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(
                    settings, Collections.emptySet());
        }

        // Disable safe browsing URL checks (adds latency to every navigation)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(settings, false);
        }

        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        webView.setWebViewClient(new LunaWebViewClient());
        webView.setWebChromeClient(new LunaWebChromeClient());
        webView.requestFocus();
        warmUpLunaConnection();
    }

    // Calentamiento de la conexión a Luna (R5): preconnect + QUIC hints
    // (doc oficial "Speculative loading in WebView"). Se hace aquí, con el
    // WebView ya creado y ANTES de loadUrl, para que el primer request
    // encuentre el DNS resuelto y el handshake (TCP/TLS o QUIC) ya hecho.
    // Efecto honesto: recorta 1–3 RTT (~50–240 ms desde México) del
    // tiempo hasta que aparece el catálogo. NO baja la latencia del juego:
    // el stream es otra conexión larga que abre el JS de Luna después.
    // Todo va con detección de feature: en un WebView viejo del sistema
    // no se hace nada y la carga sigue igual que antes. Las dos APIs son
    // experimentales (@RequiresOptIn de Kotlin, que javac no aplica a
    // código Java; lint no corre en el build de Actions).
    private void warmUpLunaConnection() {
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                return;
            }
            Profile profile = WebViewCompat.getProfile(webView);
            if (profile == null) return;
            // Primero el hint QUIC (sin tráfico: solo registra que el
            // origen soporta HTTP/3) y luego el preconnect, para que el
            // handshake ya negocie QUIC desde el principio (ver doc).
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ADD_QUIC_HINTS_V1)) {
                profile.preferQuicFor(Collections.singleton(LUNA_URL));
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PRECONNECT)) {
                profile.preconnect(LUNA_URL);
            }
        } catch (Throwable e) {
            // El calentamiento nunca debe romper el arranque.
            // (R19) Throwable, no Exception: con Exception, un Error
            // dentro del preconnect (p. ej. un WebView roto que tira
            // LinkageError) se escapaba de este método y crasheaba el
            // arranque, contra lo que promete el comentario de arriba.
            // Solo se ensancha el catch DE ESTE MÉTODO: el motivo del
            // no-arreglo del §56.3 (no envolver onCreate entero en
            // catch (Throwable), que taparía errores reales de
            // inicialización) sigue intacto. Si el calentamiento falla,
            // la carga sigue igual que antes, sin preconnect.
            // (R46) + e, no e.getMessage(): un Error sin mensaje
            // (OOM, LinkageError) dejaba el log en "failed: null"
            // (misma familia que R7-2/R37).
            Log.w(TAG, "Connection warm-up failed: " + e);
        }
    }

    private int getUaMode() {
        int mode = prefs.getInt(PREF_UA_MODE, 0);
        return (mode >= 0 && mode < UA_STRINGS.length) ? mode : 0;
    }

    // Aplica el modo de pantalla guardado: user-agent (+ Client Hints en
    // modo Windows) y escala base. La escala base apunta a un layout de
    // 1920 CSS px: cssWidth = widthPx / density, escala = 100 * cssWidth
    // / 1920. Con densidad 1.0 es la fórmula original; con densidad 2.0
    // es la mitad (la fórmula vieja con píxeles físicos doblaba el zoom).
    // En Android TV ≤11 la UI se dibuja a 1080p aunque la tele sea 4K, así
    // que widthPixels suele ser 1920 y la escala 100; si el estiramiento
    // persiste con escala 100, el culpable es viewport/CSS o el spoof (ya
    // quitado), no el zoom. El zoom de interfaz del usuario es un factor
    // extra sobre esta escala base (ver getUiZoom): solo afecta a la
    // página WebView (menús/catálogo); el vídeo del juego es una
    // SurfaceView nativa a pantalla completa y NO hereda este zoom.
    private void applyDisplayMode() {
        int mode = getUaMode();
        WebSettings settings = webView.getSettings();
        settings.setUserAgentString(UA_STRINGS[mode]);
        applyUserAgentMetadata(mode);
        settings.setUseWideViewPort(true);
        int userZoom = getUiZoom();
        int screenWidthPx = getResources().getDisplayMetrics().widthPixels;
        int initialScale;
        if (mode == MODE_MOBILE || screenWidthPx < DESKTOP_VIEWPORT_WIDTH) {
            settings.setLoadWithOverviewMode(true);
            // Sin escala base que multiplicar: el zoom del usuario es la
            // escala inicial (100 = comportamiento por defecto, sin cambio).
            initialScale = (userZoom == UI_ZOOM_DEFAULT ? 0 : userZoom);
        } else {
            settings.setLoadWithOverviewMode(false);
            float density = getResources().getDisplayMetrics().density;
            int cssWidthPx = Math.round(screenWidthPx / density);
            int baseScale = Math.round(100f * cssWidthPx / DESKTOP_VIEWPORT_WIDTH);
            initialScale = Math.round(baseScale * userZoom / 100f);
        }
        webView.setInitialScale(initialScale);
        lastAppliedInitialScale = initialScale;
    }

    private int getUiZoom() {
        int zoom = prefs.getInt(PREF_UI_ZOOM, UI_ZOOM_DEFAULT);
        if (zoom < UI_ZOOM_MIN) return UI_ZOOM_MIN;
        if (zoom > UI_ZOOM_MAX) return UI_ZOOM_MAX;
        return zoom;
    }

    // Client Hints (navigator.userAgentData) coherentes con el UA string.
    // Solo el modo Windows lleva override: el UA dice "Windows NT 10.0" y
    // sin esto userAgentData seguiría diciendo Android (la doc de
    // setUserAgentMetadata: sin metadata, con un UA que no contiene el UA
    // del sistema solo se generan los hints de baja entropía). En los demás
    // modos se restaura la metadata real capturada al arrancar: dejar el
    // override de Windows puesto con un UA Linux sería incoherente al
    // revés. Sin el feature (WebView viejo) no se hace nada: el modo
    // Windows queda como UA string solo, y el aviso de Luna puede persistir.
    private void applyUserAgentMetadata(int mode) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            return;
        }
        WebSettings settings = webView.getSettings();
        if (mode == MODE_WINDOWS) {
            UserAgentMetadata.BrandVersion chrome =
                    new UserAgentMetadata.BrandVersion.Builder()
                            .setBrand("Google Chrome")
                            .setMajorVersion(CHROME_WINDOWS_MAJOR)
                            .setFullVersion(CHROME_WINDOWS_VERSION)
                            .build();
            UserAgentMetadata.BrandVersion chromium =
                    new UserAgentMetadata.BrandVersion.Builder()
                            .setBrand("Chromium")
                            .setMajorVersion(CHROME_WINDOWS_MAJOR)
                            .setFullVersion(CHROME_WINDOWS_VERSION)
                            .build();
            UserAgentMetadata.BrandVersion notABrand =
                    new UserAgentMetadata.BrandVersion.Builder()
                            .setBrand("Not-A.Brand")
                            .setMajorVersion("99") // GREASE de Chrome (marca ficticia, versión fija 99).
                            .setFullVersion("99.0.0.0")
                            .build();
            UserAgentMetadata metadata = new UserAgentMetadata.Builder()
                    .setBrandVersionList(Arrays.asList(chrome, chromium, notABrand))
                    .setFullVersion(CHROME_WINDOWS_VERSION)
                    .setPlatform("Windows")
                    .setPlatformVersion("10.0.0")
                    .setArchitecture("x86")
                    // (Cierre-2) La API real de webkit 1.18.0 NO tiene
                    // BITNESS_64 (ni BITNESS_32): solo BITNESS_DEFAULT
                    // (= 0, hint vacío). setBitness(int) toma el número
                    // tal cual — se convierte en la cadena del hint
                    // sec-ch-ua-bitness — así que 64 va literal (el
                    // ejemplo del javadoc de la librería nombra
                    // BITNESS_64, pero esa constante no existe en la
                    // clase compilada; verificado contra el AAR real
                    // 1.18.0). El stub local inventaba las constantes.
                    .setBitness(64)
                    .setMobile(false)
                    .setModel("")
                    .build();
            WebSettingsCompat.setUserAgentMetadata(settings, metadata);
        } else if (defaultMetadata != null) {
            WebSettingsCompat.setUserAgentMetadata(settings, defaultMetadata);
        }
    }

    @SuppressWarnings("deprecation")
    private void setupCookies() {
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);
    }

    // Loading indicator (spinner + text): one helper so the two never
    // get out of sync. Replaces the old direct loadingText toggles.
    private void setLoadingVisible(boolean visible) {
        if (loadingIndicator != null) {
            loadingIndicator.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
    }

    // True if the TV has an active network with a usable transport.
    // Needs ACCESS_NETWORK_STATE (normal permission, no prompt).
    private boolean isOnline() {
        ConnectivityManager cm =
                (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return true; // can't tell: show the generic error
        Network network = cm.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        return caps != null
                && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
    }

    // Show the retry overlay, distinguishing "no internet at all" from
    // "Luna itself failed" (N3, ronda 2): before, both showed the same
    // message because the app couldn't tell them apart.
    private void showErrorOverlay() {
        // A failed load can arrive while a game video is fullscreen: the
        // video container sits on top of the overlay, so without this the
        // user would see a frozen/black video and never reach Retry (R3).
        // The WebView is alive here (renderer death goes through
        // dropCustomView in onRenderProcessGone), so the proper exit path
        // with its callback notification is safe.
        if (customView != null) {
            hideCustomView();
        }
        setLoadingVisible(false);
        if (webView != null) {
            webView.setVisibility(View.GONE);
        }
        if (errorMessageText != null) {
            // (R102-1) El fallo SSL tiene su propio texto: con el
            // genérico, un error de certificado se leía igual que un
            // fallo de red y su remedio (fecha/hora) quedaba invisible.
            // El flag solo lo pone onReceivedSslError (marco principal),
            // así que un fallo de red o HTTP sigue con su texto de
            // siempre; sin red no hay handshake TLS, así que el texto
            // SSL no puede tapar al de sin conexión en la práctica.
            errorMessageText.setText(sslLoadFailed
                    ? R.string.error_ssl
                    : (isOnline()
                            ? R.string.error_message
                            : R.string.error_no_connection));
        }
        errorOverlay.setVisibility(View.VISIBLE);
        // The Retry button must actually have focus, or the TV remote
        // can't reach it (R3).
        if (retryButton != null) {
            retryButton.requestFocus();
        }
    }

    // Widevine (DRM) diagnostic (N11, ronda 2): if this TV has no
    // Widevine, Luna's video stays black and nothing in the app can fix
    // it — but at least the user gets told why instead of a silent black
    // screen. Only warns when Widevine is missing; silent otherwise.
    // R4: isCryptoSchemeSupported only says "some Widevine exists" — an
    // L3-only TV plays Luna in SD at best, so the security level is
    // logged too (a "low quality / black video" report then has a cause).
    // Corre en un hilo de fondo (ver onCreate): MediaDrm abre el plugin
    // DRM por binder y puede tardar cientos de ms; en el hilo principal
    // retrasaba la primera pintura. Los logs son seguros en cualquier
    // hilo; el Toast vuelve al hilo UI.
    private void checkWidevine() {
        java.util.UUID widevineUuid = java.util.UUID.fromString(
                "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed");
        // (R16) R11-2 protegió solo el ARRANQUE del hilo contra
        // OutOfMemoryError; el cuerpo seguía con catch (Exception), así
        // que un Error dentro de las llamadas DRM (OOM al abrir el
        // plugin, librería nativa ausente) mataba este hilo en silencio:
        // sin log, sin toast, sin diagnóstico. Ambos bloques ahora
        // atrapan Throwable, como el hilo de medición de red (R10-2).
        boolean supported = false;
        boolean checkFailed = false;
        try {
            supported = MediaDrm.isCryptoSchemeSupported(widevineUuid);
        } catch (Throwable e) {
            checkFailed = true;
            Log.w(TAG, "Widevine check failed: " + e);
        }
        if (!supported) {
            // Un chequeo roto no es lo mismo que "no hay Widevine":
            // antes los dos casos daban el mismo aviso ("not
            // available") y el usuario creía que su tele no tenía DRM
            // cuando lo que falló fue la comprobación (R16).
            if (checkFailed) {
                Log.w(TAG, "Widevine check failed: could not tell whether this TV has Widevine");
            } else {
                Log.w(TAG, "Widevine DRM not available on this TV");
            }
            final boolean failed = checkFailed;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    try {
                        Toast.makeText(MainActivity.this,
                                failed
                                        ? "Couldn't check Widevine DRM: Luna video may stay black."
                                        : "Widevine DRM is not available on this TV: Luna video may stay black.",
                                Toast.LENGTH_LONG).show();
                    } catch (Throwable e) {
                        // (R49) Este toast ES el reporte de un fallo ya
                        // atrapado (checkWidevine atrapa Throwable): si
                        // el propio Toast tira — p. ej. OutOfMemoryError
                        // al inflar su layout con el heap al límite,
                        // justo después del fallo DRM — el error
                        // escaparía del hilo UI y crashearía la app por
                        // avisar de un fallo. Se registra y se sigue.
                        Log.w(TAG, "Widevine toast failed: " + e);
                    }
                }
            });
            return;
        }
        try (MediaDrm drm = new MediaDrm(widevineUuid)) {
            String level = drm.getPropertyString("securityLevel");
            Log.i(TAG, "Widevine security level: " + level);
            if ("L3".equals(level)) {
                Log.w(TAG, "Widevine L3 only: Luna video may be limited to SD quality");
            }
        } catch (Throwable e) {
            Log.w(TAG, "Widevine security level check failed: " + e);
        }
    }

    // ── Settings ───────────────────────────────────────────────────────

    private void showSettingsDialog() {
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        // The update prompt is a separate dialog outside dismissActiveDialog:
        // don't let it stack on top of the settings (R2).
        if (updateChecker != null) {
            updateChecker.dismissPrompt();
        }
        String[] items = {
                "Display mode: " + UA_MODE_NAMES[getUaMode()],
                "Zoom de interfaz: " + getUiZoom() + "%",
                "Check for updates",
                "Diagnóstico de red",
        };
        activeDialog = new AlertDialog.Builder(this)
                .setTitle("Luna TV " + BuildConfig.VERSION_NAME)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        showDisplayModeDialog();
                    } else if (which == 1) {
                        showZoomDialog();
                    } else if (which == 2) {
                        updateChecker.checkNow();
                    } else if (which == 3) {
                        showNetworkDiagnosticsDialog();
                    }
                })
                .setOnDismissListener(dialog -> refocusWebView())
                .show();
    }

    // Zoom de interfaz (solo menús/catálogo, nunca el vídeo del juego).
    // Lista de un toque con el mando: pasos de 10 entre 50% y 150%.
    // Al elegir se guarda, se reaplica la escala y se recarga la página
    // (la sesión de Amazon sobrevive: las cookies persisten; no hace
    // falta reabrir la app).
    private void showZoomDialog() {
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        int currentZoom = getUiZoom();
        int checked = 0;
        String[] labels = new String[UI_ZOOM_STEPS.length];
        for (int i = 0; i < UI_ZOOM_STEPS.length; i++) {
            labels[i] = UI_ZOOM_STEPS[i] + "%";
            if (UI_ZOOM_STEPS[i] == currentZoom) checked = i;
        }
        activeDialog = new AlertDialog.Builder(this)
                .setTitle("Zoom de interfaz")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    int zoom = UI_ZOOM_STEPS[which];
                    if (zoom != currentZoom) {
                        // commit() síncrono, no apply() (R13): con
                        // apply() la escritura quedaba en cola y, si el
                        // proceso moría antes de escribirse en disco,
                        // el zoom elegido se perdía en silencio al
                        // reabrir (misma familia que R12-1). Es 1 clave
                        // en un archivo pequeño: sin riesgo de bloquear
                        // la UI. El zoom se aplica en memoria igual.
                        prefs.edit().putInt(PREF_UI_ZOOM, zoom).commit();
                        if (rendererDead) {
                            // reload() on a dead WebView does nothing:
                            // recreate it, which loads Luna fresh with the
                            // new zoom (R3).
                            recreateDeadWebView();
                        } else {
                            applyDisplayMode();
                            setLoadingVisible(true);
                            webView.reload();
                        }
                        // (R52) Protegido (misma familia que R49): un OOM
                        // al inflar el toast escaparía del onClick del
                        // diálogo y crashearía la app por confirmar el zoom.
                        try {
                            Toast.makeText(this, "Zoom " + zoom + "% aplicado",
                                    Toast.LENGTH_SHORT).show();
                        } catch (Throwable e) {
                            Log.w(TAG, "Zoom toast failed: " + e);
                        }
                    }
                })
                .setOnDismissListener(dialog -> refocusWebView())
                .show();
    }

    private void dismissActiveDialog() {
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        activeDialog = null;
    }

    private void showDisplayModeDialog() {
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();
        int current = getUaMode();
        activeDialog = new AlertDialog.Builder(this)
                .setTitle("Display mode")
                .setSingleChoiceItems(UA_MODE_NAMES, current, (dialog, which) -> {
                    dialog.dismiss();
                    if (which != current) {
                        // commit() síncrono, no apply() (R13): como el
                        // zoom de arriba, el modo elegido no debe
                        // perderse si el proceso muere antes de que la
                        // escritura en cola llegue a disco.
                        prefs.edit().putInt(PREF_UA_MODE, which).commit();
                        clearHistoryOnLoad = true;
                        if (rendererDead) {
                            // loadUrl() on a dead WebView does nothing:
                            // recreate it, which loads Luna fresh under
                            // the new mode (R3).
                            recreateDeadWebView();
                        } else {
                            applyDisplayMode();
                            webView.loadUrl(LUNA_URL);
                        }
                    }
                })
                .setOnDismissListener(dialog -> refocusWebView())
                .show();
    }

    // Diagnóstico de red (ronda 6): mide la conexión a Luna con números
    // reales (transporte, DNS en uso, región del borde web, ping TCP,
    // jitter, velocidad de bajada) para decidir con datos si Luna te
    // conecta cerca (Virginia/Ohio) o lejos (Oregón/Europa) y para
    // comparar antes/después de cambiar el DNS o de probar un VPN.
    // Solo mide y muestra: no cambia cómo se conecta Luna, no toca el
    // WebView ni el juego, y no se puede abrir con un juego a pantalla
    // completa (MENU y Back largo están bloqueados entonces), así que la
    // medición nunca compite con el stream por ancho de banda. Tampoco
    // necesita el WebView: funciona incluso con el renderer muerto o
    // con la página sin cargar.
    // La medición corre en un hilo de fondo (NetworkDiagnostics.measure)
    // con el contexto de la aplicación, no la Activity, para no
    // retenerla si se cierra el diálogo a mitad. Los flags son locales
    // a cada diálogo: cerrar descarta los resultados pendientes sin
    // tocar nada más.
    private void showNetworkDiagnosticsDialog() {
        if (isFinishing() || isDestroyed()) return;
        dismissActiveDialog();

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean measuring = new AtomicBoolean(false);

        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * density);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad, pad, pad);
        // Fondo negro explícito (R14): el tema de la app es AppCompat
        // claro y los AlertDialog salen con fondo claro; el texto de
        // resultados es blanco (ver resultText abajo) y sin esto quedaba
        // blanco sobre claro, ilegible en la TV. Los demás diálogos usan
        // los colores del tema y no tienen este problema.
        layout.setBackgroundColor(android.graphics.Color.BLACK);

        final TextView resultText = new TextView(this);
        resultText.setTextSize(18);
        resultText.setTextColor(android.graphics.Color.WHITE);
        resultText.setText("Pulsa Medir para comprobar la conexión a Luna.\n"
                + "Tarda unos segundos; no cierra el juego ni toca nada.");
        ScrollView scroll = new ScrollView(this);
        // El área de resultados no debe salirse de la pantalla en teles
        // 720p: 420dp o el 45% de la altura, lo que sea menor.
        int scrollHeight = Math.min(Math.round(420 * density),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.45));
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, scrollHeight));
        scroll.addView(resultText);
        layout.addView(scroll);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        final Button measureButton = new Button(this);
        measureButton.setText("Medir");
        measureButton.setFocusable(true);
        final Button closeButton = new Button(this);
        closeButton.setText("Cerrar");
        closeButton.setFocusable(true);
        closeButton.setOnClickListener(v -> {
            if (activeDialog != null) {
                activeDialog.dismiss();
            }
        });
        buttons.addView(measureButton);
        buttons.addView(closeButton);
        layout.addView(buttons);

        measureButton.setOnClickListener(v -> {
            if (!measuring.compareAndSet(false, true)) return;
            // R9: si una medición anterior sigue corriendo (el diálogo
            // se cerró a mitad), no se lanza otra encima: falsearía la
            // velocidad de la nueva. Se avisa y se espera a que termine.
            if (!diagnosticsMeasuring.compareAndSet(false, true)) {
                measuring.set(false);
                // (R52) Protegido (misma familia que R49): un OOM al
                // inflar el toast escaparía del onClick de Medir y
                // crashearía la app por avisar de que ya hay una medición.
                try {
                    Toast.makeText(MainActivity.this,
                            "Ya hay una medición en curso…",
                            Toast.LENGTH_SHORT).show();
                } catch (Throwable e) {
                    Log.w(TAG, "Measurement toast failed: " + e);
                }
                return;
            }
            try {
                // (R53) Estas dos llamadas viven DENTRO del try, no
                // fuera: antes estaban entre la toma de las guardas
                // (:843/:847) y el try, y un OutOfMemoryError en
                // setText/setEnabled dejaba las dos guardas puestas
                // para siempre y Medir bloqueado hasta reiniciar la
                // app — la misma familia que R24/R25 (la lambda ya
                // estaba dentro por eso mismo). El catch de abajo ya
                // libera las dos guardas y restaura el botón.
                measureButton.setEnabled(false);
                resultText.setText("Midiendo…\nPuede tardar unos segundos.");
                // (R25) La lambda se crea DENTRO del try, no fuera:
                // igual que en check() y download() (R24): un
                // OutOfMemoryError al crearla dejaba las dos guardas
                // puestas para siempre y Medir quedaba bloqueado con
                // el texto "Midiendo…" hasta reiniciar la app. El
                // cuerpo conserva su indentación original para no
                // re-sangrarlo entero: solo la apertura y el cierre
                // viven dentro del try.
                Runnable measureTask = () -> {
                String text;
                try {
                    text = NetworkDiagnostics.measure(
                            getApplicationContext(), cancelled::get);
                } catch (Throwable e) {
                    // measure() no debería tirar (cada paso se protege),
                    // pero si lo hiciera — incluso con un Error, que no
                    // es una Exception — el botón no debe quedarse
                    // muerto para siempre: se muestra el fallo y la
                    // guarda se libera igual en el finally de abajo.
                    Log.w(TAG, "Network diagnostics failed: " + e);
                    text = "Medición fallida (error inesperado). Prueba de nuevo.";
                } finally {
                    // La guarda estática se libera SIEMPRE al terminar
                    // la medición, incluso con el diálogo ya cerrado,
                    // la Activity destruida o un Error: si solo se
                    // liberara en el runnable de la UI y el hilo
                    // muriera antes de postearlo, Medir quedaría
                    // bloqueado para todos los diálogos siguientes
                    // hasta reiniciar la app (R10).
                    diagnosticsMeasuring.set(false);
                }
                final String result = text;
                runOnUiThread(() -> {
                    measuring.set(false);
                    if (cancelled.get() || isFinishing() || isDestroyed()) {
                        return;
                    }
                    resultText.setText(result);
                    measureButton.setEnabled(true);
                });
                };
                // (R24) La construcción va dentro del try, no fuera:
                // R10 protegió solo el start(), pero si new Thread()
                // tira OutOfMemoryError las dos guardas (la estática
                // diagnosticsMeasuring y la local measuring) quedaban
                // puestas para siempre y Medir diría "Ya hay una
                // medición en curso…" hasta reiniciar la app. Misma
                // familia que R23-1.
                new Thread(measureTask).start();
            } catch (OutOfMemoryError e) {
                // No se pudo ni crear ni arrancar el hilo: liberar las
                // guardas o Medir quedaría bloqueado hasta reiniciar
                // la app (R10).
                diagnosticsMeasuring.set(false);
                measuring.set(false);
                measureButton.setEnabled(true);
                resultText.setText("Medición fallida (error inesperado). Prueba de nuevo.");
                Log.w(TAG, "Network diagnostics thread failed to start: " + e);
            }
        });

        activeDialog = new AlertDialog.Builder(this)
                .setTitle("Diagnóstico de red")
                .setView(layout)
                .setOnDismissListener(dialog -> {
                    cancelled.set(true);
                    refocusWebView();
                })
                .show();
        // El foco va al botón Medir al abrir (R3: sin foco explícito el
        // mando no llega). Con post() por si la ventana aún no lo tiene.
        // Lambda, no referencia a método (R67): `measureButton::
        // requestFocus` compila a View.requestFocus() y la sombra Button
        // del harness no hereda de View — el mismo patrón que el
        // borrador de R66-1, que tiró NoSuchMethodError en H66. En la TV
        // real las dos formas funcionan igual; con la lambda el diálogo
        // también se puede abrir en un harness (la sombra Button ya
        // trae post() para este camino desde R66).
        measureButton.post(() -> measureButton.requestFocus());
    }

    private void refocusWebView() {
        if (!isFinishing() && !isDestroyed()) {
            if (errorOverlay != null
                    && errorOverlay.getVisibility() == View.VISIBLE) {
                // (R71) Con el overlay arriba el WebView está GONE y
                // pedirle el foco no hace nada: el foco va a Reintentar,
                // la única vista enfocable. La R47 (§292.4) solo miró el
                // caso en que el overlay YA estaba arriba al abrirse el
                // diálogo (el foco previo era Reintentar y la
                // restauración del framework lo devolvía); si el fallo
                // de carga llega MIENTRAS el diálogo está abierto, el
                // foco previo era el WebView (visible entonces) y al
                // cerrarse el diálogo el D-pad quedaba muerto — nada
                // pedía el foco en Reintentar. Sin cambio en el caso
                // normal: con el overlay escondido el foco va al WebView
                // como siempre.
                if (retryButton != null) {
                    retryButton.requestFocus();
                }
            } else if (webView != null) {
                webView.requestFocus();
            }
        }
        // Si había un aviso de actualización esperando a que se cerrara
        // un diálogo (R7), es el momento de mostrarlo: con post() para
        // que si el diálogo que se cerró era para abrir otro (zoom/modo/
        // diagnóstico), el nuevo ya esté asignado a activeDialog y el
        // aviso se vuelva a aplazar en vez de apilarse encima. El post
        // corre en la siguiente vuelta del hilo UI, después de que el
        // diálogo nuevo ya exista; sin el post, el aviso saldría en
        // mitad de la creación del diálogo nuevo.
        new Handler(Looper.getMainLooper()).post(() -> {
            if (isFinishing() || isDestroyed() || updateChecker == null) return;
            if (activeDialog != null && activeDialog.isShowing()) return;
            // Defensa (R8): si en esta vuelta del hilo UI ya hubiera un
            // vídeo a pantalla completa, el aviso no sale encima del
            // juego; queda guardado y onFullscreenExited lo muestra al
            // salir. Hoy es inalcanzable (los diálogos no se abren con
            // vídeo y el vídeo no arranca solo), pero la guarda deja el
            // mecanismo completo.
            if (customView != null) return;
            updateChecker.showPendingPrompt();
        });
    }

    // ── Immersive Mode ─────────────────────────────────────────────────

    private void setupImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Window window = getWindow();
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            setupImmersiveMode();
        }
    }

    // The activity declares configChanges for orientation/screenSize/
    // density/etc., so a TV resolution switch doesn't recreate it (which
    // would kill the game session). Re-apply immersive mode; if a game
    // video is fullscreen, re-center its 16:9 rect once the new layout
    // is measured; otherwise re-apply the display scale and reload only
    // if the correct scale actually changed (R2).
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        setupImmersiveMode();
        if (webView == null) return;
        if (customView != null) {
            rootLayout.post(this::layoutCustomView);
            // (R78) The post above runs on the next main-loop turn, which
            // is usually BEFORE the layout pass for the new size (the
            // traversal is scheduled on the next vsync), so
            // layoutCustomView can read the OLD rootLayout size and the
            // video stays in the old 16:9 rect until fullscreen is
            // re-entered. Re-center again on the next layout pass, which
            // is guaranteed to have the new size. One-shot: removes itself
            // on first fire; layoutCustomView is idempotent and a no-op if
            // the video is already gone by then.
            rootLayout.getViewTreeObserver().addOnGlobalLayoutListener(
                    new ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override
                        public void onGlobalLayout() {
                            rootLayout.getViewTreeObserver()
                                    .removeOnGlobalLayoutListener(this);
                            layoutCustomView();
                        }
                    });
            // The display scale can't be re-applied while a video is
            // fullscreen (the page is hidden behind it): remember it and
            // re-apply when the video exits (hideCustomView). Without this,
            // the menu kept the pre-change scale after a TV resolution
            // switch mid-game (R3).
            displayModeDirty = true;
        } else {
            reapplyDisplayModeIfScaleChanged();
        }
    }

    // Re-apply the display scale and reload only if the correct scale
    // actually changed (a reload kills the current page, so it must not
    // happen on every configuration change).
    private void reapplyDisplayModeIfScaleChanged() {
        if (webView == null) return;
        int before = lastAppliedInitialScale;
        applyDisplayMode();
        // reload() on a dead WebView is a silent no-op (R3): with the
        // renderer dead, just record the new scale — the Retry path
        // re-applies it when the WebView is recreated (R4).
        if (lastAppliedInitialScale != before && !rendererDead) {
            webView.reload();
        }
    }

    // ── Keys: Back (Xbox B) and Menu ───────────────────────────────────
    //
    // Short Back press: exit fullscreen → go back → exit app.
    // Long Back press (outside fullscreen video): settings dialog.
    // Menu key (TV remote): settings dialog.

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU && customView == null) {
            // (R90) Ignorar las repeticiones al mantener MENU pulsado:
            // cada repetición volvía a llamar a showSettingsDialog(),
            // que descarta el diálogo abierto y crea otro (parpadeo, y
            // un refocusWebView con su post() por repetición). Una
            // pulsación = un diálogo; mantenerlo no hace nada más.
            if (event.getRepeatCount() > 0) {
                return true;
            }
            showSettingsDialog();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            event.startTracking();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyLongPress(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && customView == null) {
            showSettingsDialog();
            return true;
        }
        return super.onKeyLongPress(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK
                && event.isTracking() && !event.isCanceled()) {
            if (customView != null) {
                hideCustomView();
                return true;
            }
            // (R38) Con el renderer muerto no hay página a la que volver:
            // canGoBack()/goBack() es un no-op silencioso sobre un
            // WebView muerto (no revive con reload()/loadUrl(), R2/R3;
            // el síntoma real era E5: Reintentar con reload() no
            // revivía nada) y Back no hacía nada visible con el overlay
            // arriba — el usuario solo podía salir con Reintentar. Con
            // el renderer muerto, Back sale de la app, que es lo que
            // hace sin historial. NO se cambia el significado de Back
            // (no dispara el reintento, §95.5) ni se toca el escape
            // normal de goBack() con el WebView vivo: la guarda solo
            // cubre el estado rendererDead, que es justo overlay
            // arriba + WebView muerto.
            if (rendererDead) {
                finish();
                return true;
            }
            if (webView.canGoBack()) {
                webView.goBack();
                return true;
            }
            finish();
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // ── HTML5 Fullscreen ───────────────────────────────────────────────

    private void hideCustomView() {
        if (customView == null) return;
        WebChromeClient.CustomViewCallback callback = customViewCallback;
        dropCustomView();
        if (webView != null) {
            webView.setVisibility(View.VISIBLE);
            // The WebView lost focus when it went GONE for fullscreen:
            // without this, the D-pad stops reaching Luna's menu after
            // exiting a game until the user opens and closes a dialog (R3).
            webView.requestFocus();
        }
        if (callback != null) {
            callback.onCustomViewHidden();
        }
        setupImmersiveMode();
        // A resolution/density change while a video was fullscreen
        // couldn't re-apply the display scale (see
        // onConfigurationChanged): do it now that the page is visible
        // again (R3).
        if (displayModeDirty) {
            displayModeDirty = false;
            reapplyDisplayModeIfScaleChanged();
        }
        // Si había un aviso de actualización esperando a que terminara el
        // juego, es el momento de mostrarlo (R5).
        if (updateChecker != null) {
            updateChecker.onFullscreenExited();
        }
    }

    // (Re)center the fullscreen video in the largest 16:9 rect that fits
    // the screen, with black bars. Called when the video starts and after
    // a configuration change (e.g. the TV switching resolution) while a
    // game video is fullscreen (R2).
    private void layoutCustomView() {
        if (customView == null || customViewContainer == null) return;
        int width = rootLayout.getWidth();
        int height = rootLayout.getHeight();
        if (width <= 0 || height <= 0) {
            width = getResources().getDisplayMetrics().widthPixels;
            height = getResources().getDisplayMetrics().heightPixels;
        }
        int videoWidth = width;
        int videoHeight = width * 9 / 16;
        if (videoHeight > height) {
            videoHeight = height;
            videoWidth = height * 16 / 9;
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                videoWidth, videoHeight);
        lp.gravity = android.view.Gravity.CENTER;
        customView.setLayoutParams(lp);
    }

    // Remove the fullscreen video view without notifying its callback:
    // used when the renderer is dead and the callback belongs to it.
    private void dropCustomView() {
        if (customViewContainer != null) {
            rootLayout.removeView(customViewContainer);
            customViewContainer = null;
        } else if (customView != null) {
            rootLayout.removeView(customView);
        }
        customView = null;
        customViewCallback = null;
    }

    // ── Renderer recovery ──────────────────────────────────────────────
    //
    // If the WebView renderer process dies (crash or killed for memory),
    // the dead WebView instance is useless and must NOT be reused: remove
    // it, destroy it and build a fresh one, then reload Luna. Returning
    // true from onRenderProcessGone() keeps the app alive (returning false
    // would kill it). See developer.android.com "Handle WebView termination".

    private WebView createWebView() {
        WebView wv = new WebView(this);
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        wv.setBackgroundColor(android.graphics.Color.BLACK);
        wv.setFocusable(true);
        wv.setFocusableInTouchMode(true);
        return wv;
    }

    // The dead WebView doesn't revive with reload()/loadUrl() (both are
    // silent no-ops on it): reset the retry counter and recreate it.
    // Used by the Retry button and by the settings dialogs, which can
    // also be opened while the error overlay is up (R3).
    private void recreateDeadWebView() {
        rendererDead = false;
        rendererRecoveryAttempts = 0;
        recreateWebView();
    }

    private void recreateWebView() {
        if (isFinishing() || isDestroyed()) return;
        // (R84) Si había un vídeo a pantalla completa, sale con el
        // WebView muerto: se recuerda antes de soltarlo, porque la
        // salida del vídeo es un punto de flush del update (R84-1).
        boolean hadCustomView = customView != null;
        // Drop any fullscreen video view held by the dead renderer.
        dropCustomView();
        rendererDead = false;
        // (R84) pageLoadFailed describe la carga MUERTA, no la nueva:
        // el overlay se esconde aquí mismo (abajo), así que dejar el
        // flag en true sería el mismo estado a medias de R18 (flag y
        // overlay desincronizados) hasta que onPageStarted lo limpiara
        // al empezar la carga nueva — y mientras tanto onResume y el
        // aviso leerían "error visible" con el overlay ya escondido.
        // Se limpia ahora; si la carga nueva falla, onPageStarted lo
        // deja en false y onReceivedError lo vuelve a poner en true,
        // como siempre (R84-2). pendingNavigationUrl NO se toca: H43
        // T4e fija que sigue rancio hasta el próximo onPageStarted y
        // solo lo lee onReceivedSslError, que no puede dispararse
        // antes de ese onPageStarted (R84-0b).
        pageLoadFailed = false;
        sslLoadFailed = false; // (R102-1) Como pageLoadFailed: el
        // WebView nuevo empieza limpio y su fallo, si lo hay, pone su
        // propio texto.
        // The fresh WebView gets the current display scale in
        // setupWebView, so a pending re-apply from a config change is no
        // longer needed (R3).
        displayModeDirty = false;
        WebView dead = webView;
        if (dead != null) {
            rootLayout.removeView(dead);
            dead.destroy();
        }
        webView = createWebView();
        rootLayout.addView(webView, 0);
        setupWebView();
        setupCookies();
        errorOverlay.setVisibility(View.GONE);
        setLoadingVisible(true);
        webView.loadUrl(LUNA_URL);
        // (R84) El vídeo salió con el renderer muerto, no por
        // hideCustomView: dropCustomView no avisa a nadie, así que un
        // instalador que quedó aplazado por el vídeo (R74) se quedaba
        // esperando hasta el próximo onResume aunque el vídeo ya no
        // existiera y la página nueva estuviera cargando (R84-1).
        // Se lanza aquí, que el vídeo ya no está (el supplier de
        // fullscreen lee customView, ya nulo) y la Activity está en
        // primer plano. Solo el instalador, no el aviso: el aviso
        // pendiente lo muestra onPageFinished al completar la carga,
        // como siempre — lanzarlo aquí lo enseñaría encima de la
        // página cargando y consumiría el pendiente antes de tiempo.
        // Sin vídeo no hay salida que notificar y sin pendiente no
        // hace nada (launchPendingInstall reconstruye desde disco y
        // vuelve con null si no hay nada).
        if (hadCustomView && updateChecker != null) {
            updateChecker.launchPendingInstall();
        }
    }

    // ── Lifecycle ──────────────────────────────────────────────────────

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (webView != null) {
            webView.onResume();
            // (R76) Reanuda los temporizadores JS pausados en onPause
            // (pareja documentada de pauseTimers; sin esto el JS de
            // Luna quedaría parado al volver a primer plano).
            webView.resumeTimers();
        }
        setupImmersiveMode();
        if (rendererRecoveryPending && webView != null) {
            rendererRecoveryPending = false;
            recreateWebView();
        }
        // Si una descarga terminó con la app en segundo plano, el
        // instalador quedó aplazado (R50): lanzarlo ahora, que la app
        // vuelve a estar en primer plano y sí puede arrancar
        // actividades. Va antes de resumeInstallIfPermitted: el trabajo
        // ya terminado (APK descargado) primero; el aceptado pendiente
        // de descargar, después.
        if (updateChecker != null) {
            updateChecker.launchPendingInstall();
        }
        // Si el usuario volvió de Ajustes tras conceder "Instalar apps
        // desconocidas", la descarga del update que ya aceptó arranca
        // sola (R8); si no lo concedió, no pasa nada.
        if (updateChecker != null) {
            updateChecker.resumeInstallIfPermitted();
        }
        // (R82) Si el proceso murió a mitad de una descarga aceptada
        // por el camino directo (permiso ya concedido, sin trío),
        // reanudarla. Va después del trío: si ese ya arrancó una
        // descarga, este ve la guarda tomada y no hace nada (el
        // registro queda para el próximo onResume).
        if (updateChecker != null) {
            updateChecker.resumeAcceptedDownload();
        }
        // (R75) Si el chequeo terminó con la app en segundo plano, el
        // aviso quedó aplazado en vez de mostrarse sobre una Activity
        // parada (R75): enseñarlo ahora, que la app vuelve a primer
        // plano. Va el último: si una descarga terminó en segundo plano,
        // el instalador ya se lanzó arriba y el aviso queda detrás de
        // esa Activity (se ve al volver del instalador); las guardas de
        // showPendingPrompt (vídeo, diálogo, overlay, aviso ya visible)
        // siguen aplicando, así que con un juego abierto o un diálogo
        // abierto no sale nada.
        if (updateChecker != null) {
            updateChecker.showPendingPrompt();
        }
        // (R114-1) El chequeo diario también al volver a primer plano:
        // hasta ahora checkDaily() solo corría en onCreate, así que con
        // el proceso vivo más de 24 h (TV encendida con Luna en segundo
        // plano días seguidos, vuelta con onResume sin onCreate) no había
        // ningún chequeo hasta que el proceso muriera — "1 vez/día" era
        // en realidad "1 vez por proceso". Va el último, tras vaciar el
        // aviso aplazado: si toca comprobar, el hilo arranca en segundo
        // plano y sus guardas (isCheckDue, checkInProgress, y las de
        // promptInstall ante vídeo/diálogo/overlay/descarga) hacen el
        // resto. La doble llamada del arranque (onCreate + onResume) es
        // un no-op: el segundo checkDaily ve la guarda tomada y vuelve
        // en silencio (check manual=false, sin toast). No cubre el caso
        // de la app en primer plano días seguidos sin pasar por onResume
        // (R114-0a): eso pediría un temporizador que la app no tiene.
        if (updateChecker != null) {
            updateChecker.checkDaily();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        activityResumed = false;
        if (webView != null) {
            webView.onPause();
            // (R76) onPause() solo pausa animaciones y geolocalización:
            // la doc oficial dice que NO pausa JavaScript ("Note that
            // this call does not pause JavaScript. To pause JavaScript
            // globally, use pauseTimers"). Sin esto, los temporizadores
            // JS de Luna seguían corriendo con la app en segundo plano
            // (pulsar Home a mitad de partida): sondeo, latido de la
            // sesión y gasto de datos/batería, y el flush de cookies de
            // abajo no cubría las cookies que el JS pusiera después.
            // pauseTimers() se llama sobre la instancia pero su efecto
            // es global (pausa los temporizadores de TODOS los
            // WebViews); aquí solo hay uno. resumeTimers() en onResume
            // lo deshace.
            webView.pauseTimers();
            CookieManager.getInstance().flush();
        }
    }

    @Override
    protected void onDestroy() {
        // (R89) Flush de cookies también al destruir: onPause ya lo
        // hace (:1404), pero entre onPause y la muerte del proceso
        // pueden llegar cookies — respuestas en vuelo mientras la app
        // espera en segundo plano (la sesión de Luna las renueva por
        // Set-Cookie sin pasar por los temporizadores JS, ya pausados)
        // — y quedarse solo en memoria. Si el sistema mata el proceso
        // sin otro flush, se pierden y el próximo arranque entra con
        // la cookie vieja (el login suele sobrevivir, pero la
        // renovación se pierde). El flush es idempotente y barato; va
        // aquí, con el WebView aún vivo, y con try/catch para que un
        // fallo no impida destruir el WebView ni llegar a
        // super.onDestroy() (misma familia defensiva que los toasts
        // de R49/R52).
        try {
            CookieManager.getInstance().flush();
        } catch (Throwable t) {
            Log.w(TAG, "Cookie flush on destroy failed: " + t);
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            activeDialog.dismiss();
        }
        if (updateChecker != null) {
            // El aviso de actualización es un diálogo aparte de
            // activeDialog: si la Activity se destruye con él abierto
            // (salir de Recientes, muerte en segundo plano), Android
            // registra "Activity has leaked window". Se descarta aquí
            // como el resto de diálogos (R8).
            updateChecker.dismissPrompt();
            updateChecker.detach();
        }
        if (webView != null) {
            // Detach before destroying: destroying an attached WebView
            // can keep its parent (and the activity) alive (N6, ronda 2).
            ViewParent parent = webView.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    // ── WebViewClient ──────────────────────────────────────────────────

    // (R73, movido a MainActivity en el cierre-2) Decisión pura sobre el
    // esquema, sin tocar Android: "web" se carga dentro del WebView;
    // "dial"/"mail" se lanzan fuera; "swallow" no se carga ni se lanza.
    // El esquema llega ya en minúsculas desde Chromium (la URL se
    // canoniza), pero se compara sin distinguir mayúsculas por si acaso;
    // null (una URL sin esquema, que no debería llegar aquí) se traga.
    // Vivía dentro de LunaWebViewClient como método static, pero el
    // proyecto compila con Java 11 y ahí un método static dentro de
    // una clase interna no estática es ilegal (el javac local con
    // JDK 21 lo dejaba pasar y por eso 137 rondas no lo cazaron);
    // como static de MainActivity sigue siendo testeable por reflexión.
    private static String routeScheme(String scheme) {
        if ("http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme)) {
            return "web";
        }
        if ("tel".equalsIgnoreCase(scheme)) return "dial";
        if ("mailto".equalsIgnoreCase(scheme)) return "mail";
        return "swallow";
    }

    private class LunaWebViewClient extends WebViewClient {

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            // (R73) El WebView solo sabe cargar http/https. Antes este
            // método devolvía false para TODO, así que un enlace tel:,
            // mailto:, intent://, market://, file:// o content://
            // llegaba al cargador y moría con ERR_UNKNOWN_URL_SCHEME
            // (-302; file:// con el acceso cerrado, ERR_ACCESS_DENIED):
            // onReceivedError lo trataba como si Luna no hubiera cargado
            // y salía el overlay de error con Reintentar, por un enlace
            // que nunca fue una carga de Luna. La decisión vive en
            // routeScheme() (estática de MainActivity y testeable por
            // reflexión): http/https se cargan dentro (incluido el login
            // tel:/mailto: se lanzan con un intent guardado; el resto
            // se traga con un log. Nunca se lanza un intent:// sin
            // validar: una página podría pedir que se abra cualquier
            // componente de otra app.
            Uri uri = request.getUrl();
            String scheme = uri == null ? null : uri.getScheme();
            switch (routeScheme(scheme)) {
                case "web":
                    return false;
                case "dial":
                    return launchExternal(Intent.ACTION_DIAL, uri);
                case "mail":
                    return launchExternal(Intent.ACTION_SENDTO, uri);
                default: // "swallow"
                    Log.w(TAG, "Blocked non-web URL scheme: " + scheme);
                    return true;
            }
        }

        // (R73) Lanza un intent externo guardado: si la TV no tiene
        // ninguna app que lo resuelva (una TV no tiene marcador ni
        // correo), se avisa con un toast en vez de crashear con
        // ActivityNotFoundException. Devuelve true siempre: la
        // navegación ya la toma la app, no el WebView. El toast va
        // protegido como los demás de la app (R49/R52): un OOM al
        // inflarlo no debe crashear la app por avisar.
        private boolean launchExternal(String action, Uri uri) {
            try {
                startActivity(new Intent(action, uri));
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "No app to handle " + action + " link");
                toastExternalLinkUnavailable();
            } catch (SecurityException e) {
                // (R122-3) startActivity también puede tirar
                // SecurityException (documentado): la app que resuelve
                // el intent exige un permiso que esta app no tiene. Es
                // el mismo fallo visible que no tener app — un enlace
                // que no se puede abrir — y tampoco debe tumbar la app
                // por pulsar un enlace de una página.
                Log.w(TAG, "Not allowed to open " + action + " link: " + e);
                toastExternalLinkUnavailable();
            }
            return true;
        }

        // (R122-3) El aviso de "no se puede abrir" compartido por los
        // dos fallos de launchExternal: el toast va protegido como los
        // demás de la app (R49/R52) — un OOM al inflarlo no debe
        // crashear la app por avisar.
        private void toastExternalLinkUnavailable() {
            try {
                Toast.makeText(MainActivity.this,
                        "No hay ninguna app en esta TV para abrir este enlace",
                        Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Log.w(TAG, "External-link toast failed: " + t);
            }
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            // A new navigation starts clean. (Chromium calls onPageStarted
            // before onReceivedError for a failed load, so clearing here
            // can't hide an error that hasn't happened yet.)
            pageLoadFailed = false;
            sslLoadFailed = false; // (R102-1) La carga nueva empieza
            // limpia: si esta falla por SSL, onReceivedSslError lo
            // vuelve a poner; si falla por red, el texto es el genérico.
            pendingNavigationUrl = url;
            // (R40) Every navigation shows the spinner until it finishes
            // or fails: before, only Retry, zoom change and recreate did,
            // so Back (goBack), mode change (loadUrl) and config-change
            // reloads loaded with no feedback at all. onPageFinished and
            // the error paths hide it again; a hung load keeps it up
            // (§195.1, same gap as before — the spinner at least says
            // the app is working on it). The spinner sits under the
            // fullscreen video container, so a navigation behind a video
            // never shows it over the game.
            setLoadingVisible(true);
            // (R18) La navegación nueva también esconde el overlay de
            // error: el flag y el overlay son el mismo estado visible y
            // sin esto quedaban desincronizados — el flag se limpiaba al
            // empezar la navegación pero el overlay seguía arriba, y un
            // chequeo que terminara durante la recarga mostraba el aviso
            // ENCIMA del overlay (misma familia que R15-2/R17-1). Pasa
            // con cualquier navegación que no sea Reintentar (que ya lo
            // esconde): Back con historial, cambiar el zoom (reload),
            // cambiar el modo (loadUrl) o un cambio de resolución con
            // escala nueva (reload). Si la recarga falla, onReceivedError
            // vuelve a marcar el flag y a mostrar el overlay, como
            // siempre; si va bien, onPageFinished ya lo esconde.
            if (errorOverlay != null
                    && errorOverlay.getVisibility() == View.VISIBLE) {
                errorOverlay.setVisibility(View.GONE);
                view.setVisibility(View.VISIBLE);
                view.requestFocus();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (pageLoadFailed) {
                // Chromium calls onPageFinished AFTER onReceivedError for
                // backwards compatibility: the load failed, so the retry
                // overlay must stay up (R2). Without this check
                // onPageFinished hid the overlay right after the error.
                return;
            }
            // (R80) La carga completó: la URL pendiente ya no es la
            // navegación en curso — si quedara, un error SSL posterior
            // de un sub-recurso con esa misma URL se confundiría con
            // un fallo del marco principal (onReceivedSslError compara
            // contra ella). Solo se limpia aquí, tras el early-return
            // de arriba: un error SSL del marco principal llega ANTES
            // de onPageFinished, así que en el camino de fallo la URL
            // sigue puesta y el error se detecta como siempre.
            pendingNavigationUrl = null;
            // Una carga completa resetea el contador de muertes del renderer.
            rendererRecoveryAttempts = 0;
            // Solo AHORA se limpia el historial del modo anterior (R23):
            // este bloque estaba antes del early-return de arriba y se
            // consumía también cuando la carga FALLABA — el usuario
            // perdía el botón Atrás hacia la página que sí funcionaba
            // bajo el modo anterior, sin haber cargado nada nuevo. Si la
            // carga falla, el flag queda puesto y el historial se limpia
            // en la siguiente carga que sí complete.
            if (clearHistoryOnLoad) {
                clearHistoryOnLoad = false;
                view.clearHistory();
            }
            errorOverlay.setVisibility(View.GONE);
            setLoadingVisible(false);
            // Don't pull the WebView back on top while a game video is
            // fullscreen: it sits behind the (opaque) video container and
            // only burns GPU rasterizing a hidden page (R4). When the
            // video exits, hideCustomView() makes the WebView visible.
            if (customView == null) {
                webView.setVisibility(View.VISIBLE);
            }
            // Si había un aviso de actualización esperando a que la carga
            // volviera a ir bien (error visible, R15), es el momento de
            // mostrarlo: la página ya cargó y el overlay está escondido.
            // (R16) Si hay un diálogo abierto o un vídeo a pantalla
            // completa, showPendingPrompt() lo deja guardado y se muestra
            // al despejarse: este camino ya no puede apilar el aviso
            // encima de ninguno de los dos.
            if (updateChecker != null) {
                updateChecker.showPendingPrompt();
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request,
                                    WebResourceError error) {
            if (request.isForMainFrame()) {
                pageLoadFailed = true;
                showErrorOverlay();
            }
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                        WebResourceResponse errorResponse) {
            // onReceivedError NO se dispara con errores HTTP (403/500): sin
            // esto, un error de Luna se veía como su propia página de error
            // (o en blanco) sin el overlay de Reintentar.
            if (request.isForMainFrame()) {
                pageLoadFailed = true;
                showErrorOverlay();
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler,
                                       android.net.http.SslError error) {
            // (R40) Cancel alone is NOT enough: Chromium fails the load
            // with ERR_ABORTED, which AwContentsClient.didFailLoad
            // swallows, so onReceivedError never fires and onPageFinished
            // then runs as if the load had succeeded — on the first load
            // that leaves a black page with no overlay and no Retry (the
            // §194.1 claim that onReceivedError shows the overlay was
            // wrong: cancel goes through CERTIFICATE_REQUEST_RESULT_TYPE_
            // CANCEL -> CancelRequest(ERR_ABORTED), not through the cert
            // error). If the failing URL is the navigation in flight
            // (main frame), mark the failure and show the overlay like
            // any other load error; a sub-resource SSL error (different
            // URL) leaves the page alone, as before.
            if (pendingNavigationUrl != null
                    && pendingNavigationUrl.equals(error.getUrl())) {
                pageLoadFailed = true;
                sslLoadFailed = true; // (R102-1) El texto del overlay
                // dice que fue SSL (fecha/hora), no un fallo de red.
                showErrorOverlay();
            }
            handler.cancel();
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // Renderer muerto (crash o matado por memoria). No reutilizar el
            // WebView: se recrea. Límite de 3 reintentos por sesión de
            // carga: si el renderer muere en bucle, mejor mostrar el
            // overlay de error que reiniciar sin parar. Si la app está en
            // segundo plano, se aplaza a onResume. La sesión de juego se
            // pierde (las cookies persisten, así que el login sobrevive).
            // (R28) El log contaba la muerte actual como si fuera un
            // reintento: en la cuarta muerte decía "recovery attempt
            // 4/3" cuando no hay cuarto reintento (se muestra el
            // overlay). Ahora registra la muerte (#N) y el tope, que
            // es verdad en los dos caminos.
            Log.w(TAG, "Renderer gone (crash=" + detail.didCrash()
                    + "), renderer death #" + (rendererRecoveryAttempts + 1)
                    + " (" + RENDERER_MAX_RETRIES + " retries max)");
            if (rendererRecoveryAttempts >= RENDERER_MAX_RETRIES) {
                rendererDead = true;
                // The dead fullscreen video sits on top of the error
                // overlay: drop it or the user sees a black video
                // instead of the Retry button (R2).
                dropCustomView();
                // (R17) Marcar el fallo de carga ANTES de mostrar el
                // overlay: las guardas del aviso leen pageLoadFailed
                // (errorVisibleSupplier) y sin esto el overlay de
                // Reintentar era invisible para ellas — un chequeo que
                // terminara con el overlay arriba mostraba el aviso
                // ENCIMA del overlay (misma familia que R15-2, que lo
                // arregló para errores de carga, donde onReceivedError
                // sí marca el flag antes de mostrar el overlay).
                // onPageStarted lo limpia al Reintentar, como siempre.
                // (R102-1) La causa ya no es SSL: si el overlay seguía
                // arriba por un fallo SSL y ahora muere el renderer, el
                // texto vuelve al genérico en vez de quedarse rancio.
                sslLoadFailed = false;
                pageLoadFailed = true;
                showErrorOverlay();
                return true;
            }
            if (!activityResumed) {
                rendererRecoveryPending = true;
                return true;
            }
            rendererRecoveryAttempts++;
            recreateWebView();
            return true;
        }
    }

    // ── WebChromeClient ────────────────────────────────────────────────

    private class LunaWebChromeClient extends WebChromeClient {

        @Override
        public boolean onConsoleMessage(ConsoleMessage message) {
            // Diagnostic only (N2, ronda 2): Luna's JS errors were
            // invisible before. Returns false so the default handling
            // (nothing visible) is unchanged; the messages just land in
            // logcat for debugging.
            // (R69) La URL de origen se registra SIN su query ni su
            // fragmento: sourceId es una URL controlada por la página
            // y un parámetro de consulta podría llevar un token de
            // sesión — el log no debe guardarlo. El host, la ruta y
            // la línea bastan para depurar, y es lo que la nota R46
            // de F22 ya prometía ("sin URLs con parámetros"). El
            // cuerpo del mensaje se registra tal cual: es la carga
            // diagnóstica y recortarlo no protegería nada de forma
            // fiable (un token podría ir al principio), así que no
            // se toca (R69-0a).
            String text = stripUrlQueryAndFragment(message.sourceId()) + ":"
                    + message.lineNumber() + " " + message.message();
            switch (message.messageLevel()) {
                case ERROR:
                    Log.e(TAG, "JS: " + text);
                    break;
                case WARNING:
                    Log.w(TAG, "JS: " + text);
                    break;
                default:
                    Log.d(TAG, "JS: " + text);
                    break;
            }
            return false;
        }

        // Quita la query ('?...') y el fragmento ('#...') de una URL,
        // lo primero que aparezca: en una URL el fragmento puede ir
        // antes que la query ("x#frag?y") y cortar solo en '?' dejaría
        // el fragmento. null se devuelve tal cual (la concatenación
        // de onConsoleMessage lo convierte en "null", como antes).
        private String stripUrlQueryAndFragment(String url) {
            if (url == null) return null;
            int cut = -1;
            int q = url.indexOf('?');
            int f = url.indexOf('#');
            if (q >= 0 && f >= 0) cut = Math.min(q, f);
            else if (q >= 0) cut = q;
            else cut = f;
            return cut >= 0 ? url.substring(0, cut) : url;
        }

        // JavaScript dialogs (R4): Luna doesn't use alert()/confirm() in
        // its normal flow, but if any page does, the default handling
        // would show a system dialog the TV remote can't dismiss well —
        // or swallow the call silently. Auto-answer and log instead, so
        // the page never blocks waiting for a dialog nobody can close.
        @Override
        public boolean onJsAlert(WebView view, String url, String message,
                                 JsResult result) {
            Log.w(TAG, "JS alert: " + message);
            result.confirm();
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message,
                                   JsResult result) {
            Log.w(TAG, "JS confirm: " + message);
            result.confirm();
            return true;
        }

        @Override
        public boolean onJsPrompt(WebView view, String url, String message,
                                  String defaultValue, JsPromptResult result) {
            Log.w(TAG, "JS prompt: " + message);
            result.cancel();
            return true;
        }

        // JavaScript beforeunload (R33): the fourth JS dialog, missing
        // from R4 — if any page registers beforeunload, the default
        // handling shows a system dialog the TV remote can't dismiss
        // well and suspends JavaScript until it is dismissed, leaving
        // the page frozen on a dialog nobody can close. Same pattern as
        // alert/confirm above: auto-answer and log, so the page never
        // blocks. confirm() means "leave the page": Back is an explicit
        // exit, and the app never asks "are you sure?" on Back anywhere
        // else. No evidence Luna registers beforeunload today (its JS
        // comes from the server); this closes the hole if it ever does,
        // or if any page the WebView loads does.
        @Override
        public boolean onJsBeforeUnload(WebView view, String url, String message,
                                        JsResult result) {
            Log.w(TAG, "JS beforeunload: " + message);
            result.confirm();
            return true;
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            runOnUiThread(() -> {
                // (R44) If the activity is going away, the WebView is
                // about to be destroyed: don't touch the request at all.
                // grant()/deny() on a dead WebView's request is
                // undefined, and the page is dying anyway — there is
                // nothing left to protect or to allow. The post can
                // outlive the activity when the request arrives after
                // finish() was issued but before onDestroy() runs.
                // Returning without deciding is safe: Chromium discards
                // a pending permission request with its WebView.
                if (isFinishing() || isDestroyed()) {
                    Log.w(TAG, "Permission request dropped: activity going away");
                    return;
                }
                // Allowlist: Luna's player only needs PROTECTED_MEDIA_ID
                // (Widevine DRM). Camera / microphone / MIDI are never
                // needed by Luna, and granting them to any page loaded in
                // this WebView would be a privacy hole (N1, ronda 2; links
                // open inside the WebView, see shouldOverrideUrlLoading).
                // Denials are logged so a future Luna feature that needs
                // another resource shows up in logcat instead of silently
                // breaking.
                // (R122-2) La decisión va protegida: la request pertenece
                // al WebView que la pidió y entre su llegada y este post
                // en el hilo UI el WebView puede haberse recreado
                // (recreateWebView corre en el mismo hilo, así que el
                // post puede ejecutarse después de la recreación) — y
                // grant()/deny() sobre la request de un WebView muerto
                // es indefinido (la misma razón por la que R44 no toca
                // la request con la Activity muriendo). Si tira, el
                // permiso queda sin decidir (Chromium lo descarta con
                // su WebView) y la app sigue viva; sin esta guarda la
                // excepción escapaba del Runnable y tumbaba el hilo UI.
                try {
                    List<String> allowed = new ArrayList<>();
                    for (String resource : request.getResources()) {
                        if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(resource)) {
                            allowed.add(resource);
                        } else {
                            Log.w(TAG, "Denied WebView permission: " + resource);
                        }
                    }
                    if (allowed.isEmpty()) {
                        request.deny();
                    } else {
                        request.grant(allowed.toArray(new String[0]));
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "WebView permission decision failed: " + t);
                }
            });
        }

        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (customView != null) {
                callback.onCustomViewHidden();
                return;
            }
            customView = view;
            customViewCallback = callback;
            webView.setVisibility(View.GONE);
            // Letterbox 16:9 (see layoutCustomView): center the video in
            // the largest 16:9 rect that fits, with black bars, instead of
            // stretching it to fill the whole window.
            FrameLayout container = new FrameLayout(MainActivity.this);
            container.setBackgroundColor(android.graphics.Color.BLACK);
            container.setLayoutParams(new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            container.addView(view, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            customViewContainer = container;
            rootLayout.addView(container);
            layoutCustomView();
            setupImmersiveMode();
        }

        @Override
        public void onHideCustomView() {
            hideCustomView();
        }
    }
}
