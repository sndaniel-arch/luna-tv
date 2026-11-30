package com.lunatv.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Button;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Checks GitHub Releases for a newer build, downloads the APK, and hands it
 * to the system installer. Runs automatically once a day and on demand from
 * the settings dialog.
 */
class UpdateChecker {

    private static final String TAG = "LunaTV";

    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/sndaniel-arch/luna-tv/releases/latest";
    private static final String PREF_LAST_CHECK = "last_update_check";
    private static final long CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final int TIMEOUT_MS = 15000;
    // (R96) Tope del tamaño del APK que se descarga: el APK real pesa
    // ~9 MB, así que 64 MB es 7x de margen y un APK legítimo futuro no
    // lo roza. Sin este tope, la descarga era la única lectura de red
    // de la app sin límite (el JSON ya lo tenía con R68-1, 1 MB; la
    // medición con R37, 2 MB): con Content-Length ausente (chunked) el
    // pre-chequeo de disco de abajo se saltaba entero y el bucle
    // escribía sin freno hasta llenar el disco y fallar al escribir;
    // y con un Content-Length gigante el pre-chequeo tampoco servía —
    // need = expectedSize * 2 + 5 MB desborda a negativo con un
    // expectedSize mayor de ~4,6 EB (long) y la comparación pasaba.
    // El tope se aplica en DOS sitios: antes de leer nada (si el
    // Content-Length ya lo supera) y dentro del bucle (si el tamaño
    // real supera el declarado o no se declaró). El fallo es visible:
    // IOException con "update too large" → toast + log, .part borrado
    // en el finally y registro limpio, como cualquier fallo.
    private static final long MAX_APK_BYTES = 64L * 1024 * 1024;

    private final Activity activity;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean checkInProgress = new AtomicBoolean(false);
    // Dice si hay un juego a pantalla completa (MainActivity: customView
    // != null). Si el chequeo termina en mitad de una partida, el aviso
    // NO se muestra encima del juego: se guarda y se enseña al salir
    // (onFullscreenExited). Un modal sobre el juego robaría el foco del
    // mando y una descarga de ~9 MB competiría con el stream por el
    // ancho de banda (R5).
    private final BooleanSupplier fullscreenSupplier;
    // Dice si hay un diálogo de la app abierto (ajustes, zoom, modo,
    // diagnóstico). Si el chequeo termina con un diálogo abierto, el
    // aviso NO se muestra encima de él (se apilarían dos diálogos):
    // se guarda y se enseña al cerrarse el diálogo (R7, mismo patrón
    // que el aplazamiento durante el juego de R5).
    private final BooleanSupplier dialogShowingSupplier;
    // Dice si el overlay de error de carga está visible (la página falló
    // y está el Reintentar). Si el chequeo termina con el error visible,
    // el aviso NO sale encima del overlay: se guarda y se enseña cuando
    // la carga vuelve a ir bien (onPageFinished, R15 — mismo patrón que
    // el aplazamiento ante un diálogo de R7). Sin esto, el aviso salía
    // encima del overlay (el arreglo R8-3 del informe nunca existió:
    // ver §78).
    private final BooleanSupplier errorVisibleSupplier;
    // Aviso de actualización aplazado por estar en mitad de una partida.
    private String pendingTag;
    private String pendingApkUrl;
    private String pendingApkDigest;
    // Tag del aviso que se está mostrando (lo pone showPrompt): lo lee
    // startUpdate para guardar el registro de descarga (R82). No va
    // como parámetro porque startUpdate lo invocan los harnesses con
    // (String, String) y cambiar su firma los rompería (H52); el
    // botón positivo del aviso es su único llamador en la app, así
    // que el campo siempre lleva el tag del aviso que se aceptó.
    private String currentPromptTag;
    // Update que el usuario ya aceptó pero al que le falta el permiso
    // "Instalar apps desconocidas": se le mandó a Ajustes y, al volver,
    // onResume reanuda la descarga si ya lo concedió (R8). Antes había
    // que pulsar "Check for updates" a mano (pendiente de UX de la
    // ronda 4).
    // Guardado en preferencias (R11), no solo en memoria: si la
    // Activity se destruye mientras el usuario está en Ajustes del
    // sistema (una tele con poca RAM puede matarla en segundo plano),
    // el update aceptado se perdía en silencio aunque el toast
    // prometiera que seguiría al volver. Con caducidad de 24 h: un
    // update aceptado hace semanas no debe descargarse solo al abrir
    // la app mucho después.
    // (R128-1) Segundo uso del mismo trío: un aceptado con una
    // descarga ya en curso (startUpdate lo aplaza en memoria) también
    // se guarda aquí, por el mismo motivo — si el proceso muere antes
    // de que termine la descarga en curso, el aplazado en memoria se
    // pierde y el próximo onResume lo descarga solo. El trío es, en
    // general, "un update aceptado que espera a poder descargarse".
    private static final String PREF_PENDING_INSTALL_URL = "pending_install_url";
    private static final String PREF_PENDING_INSTALL_DIGEST = "pending_install_digest";
    private static final String PREF_PENDING_INSTALL_TIME = "pending_install_time";
    // (R103-1) El tag del aviso aceptado, guardado con el trío: sin él,
    // resumeInstallIfPermitted no podía saber si la versión aceptada ya
    // estaba instalada (ver abajo). Un trío viejo, sin esta clave, se
    // comporta como antes (tag null → isInstalledAtLeast false).
    private static final String PREF_PENDING_INSTALL_TAG = "pending_install_tag";
    // (R82) La descarga aceptada por el camino directo (permiso ya
    // concedido, sin trío): si el proceso muere a mitad de la descarga
    // o con el instalador aplazado, no queda NADA que la reanude — el
    // trío pending_install_* solo existe en el camino sin permiso
    // (R11/R12). Este registro cubre ese hueco: se guarda al aceptar
    // (startUpdate), pasa a "listo" al finalizar el rename y se
    // consume al lanzar el instalador; si la descarga falla o se
    // cancela, se borra. Con caducidad de 24 h como el trío.
    private static final String PREF_DL_TAG = "download_tag";
    private static final String PREF_DL_URL = "download_url";
    private static final String PREF_DL_DIGEST = "download_digest";
    private static final String PREF_DL_TIME = "download_time";
    private static final String PREF_DL_SIZE = "download_size";
    private static final String PREF_DL_READY = "download_ready";
    // (R55) Mensaje centinela de cancelación de la descarga: el hilo de
    // descarga lo tira cuando la Activity se va (detach) y el catch lo
    // compara para no avisar de un fallo que fue a propósito. Era el
    // mismo literal en dos sitios (el throw y la comparación): si uno
    // cambiaba y el otro no, la cancelación se registraba en logcat y
    // en toast como "download failed".
    private static final String DOWNLOAD_CANCELLED = "cancelled";
    // Static on purpose (R4): each Activity builds its own UpdateChecker,
    // so an instance flag let two downloads (old activity's thread still
    // running + new activity's) share the final filename and cross their
    // renames/installs. One download at a time, app-wide.
    private static final AtomicBoolean downloadInProgress = new AtomicBoolean(false);
    // Set when the activity is going away: the download thread aborts
    // instead of holding a dead Activity until the APK finishes (R2).
    private volatile boolean detached = false;
    // The update prompt, if showing: MainActivity dismisses it when the
    // settings dialog opens so dialogs don't stack (R2).
    private AlertDialog promptDialog;
    // Dice si la Activity está en primer plano (MainActivity:
    // activityResumed, true en onResume y false en onPause). Si una
    // descarga termina con la app en segundo plano, el instalador NO se
    // puede lanzar desde ahí: Android 10+ bloquea el arranque de
    // actividades desde segundo plano (BAL) en silencio — sin excepción,
    // solo "Background activity launch blocked!" en logcat — y el
    // usuario volvería a una app silenciosa con el APK ya descargado
    // (R50). El intent queda guardado en pendingInstallIntent y
    // onResume lo lanza al volver a primer plano (launchPendingInstall).
    // Nullable como errorVisibleSupplier: sin él, el post lanza el
    // instalador como siempre (comportamiento anterior a R50).
    private final BooleanSupplier resumedSupplier;
    // Qué hacer cuando el aviso se cierra (MainActivity: refocusWebView).
    // Sin él, si el overlay de error apareció DEBAJO del aviso (una
    // navegación de la página que falla mientras el aviso está abierto),
    // al cerrarse el aviso el foco no tenía a dónde volver: la
    // restauración del framework apunta al WebView, que está GONE con
    // el overlay arriba, y el D-pad quedaba muerto hasta reabrir y
    // cerrar Ajustes (R71-0b, que la R71 dejó anotado sin arreglo).
    // Nullable como resumedSupplier: sin él, el cierre se comporta
    // como siempre (los harnesses antiguos y el ctor de 6 args).
    private final Runnable onPromptDismissed;
    // Instalador aplazado por terminar la descarga en segundo plano
    // (R50) o con un vídeo a pantalla completa (R74): vive solo en
    // memoria; si la Activity muere antes de volver, se pierde con
    // ella y el APK queda en cache/updates/ para el próximo chequeo
    // manual (misma recuperación que antes de R50).
    private Intent pendingInstallIntent;

    UpdateChecker(Activity activity, SharedPreferences prefs,
                  BooleanSupplier fullscreenSupplier,
                  BooleanSupplier dialogShowingSupplier) {
        this(activity, prefs, fullscreenSupplier, dialogShowingSupplier, null);
    }

    UpdateChecker(Activity activity, SharedPreferences prefs,
                  BooleanSupplier fullscreenSupplier,
                  BooleanSupplier dialogShowingSupplier,
                  BooleanSupplier errorVisibleSupplier) {
        this(activity, prefs, fullscreenSupplier, dialogShowingSupplier,
                errorVisibleSupplier, null);
    }

    UpdateChecker(Activity activity, SharedPreferences prefs,
                  BooleanSupplier fullscreenSupplier,
                  BooleanSupplier dialogShowingSupplier,
                  BooleanSupplier errorVisibleSupplier,
                  BooleanSupplier resumedSupplier) {
        this(activity, prefs, fullscreenSupplier, dialogShowingSupplier,
                errorVisibleSupplier, resumedSupplier, null);
    }

    UpdateChecker(Activity activity, SharedPreferences prefs,
                  BooleanSupplier fullscreenSupplier,
                  BooleanSupplier dialogShowingSupplier,
                  BooleanSupplier errorVisibleSupplier,
                  BooleanSupplier resumedSupplier,
                  Runnable onPromptDismissed) {
        this.activity = activity;
        this.prefs = prefs;
        this.fullscreenSupplier = fullscreenSupplier;
        this.dialogShowingSupplier = dialogShowingSupplier;
        this.errorVisibleSupplier = errorVisibleSupplier;
        this.resumedSupplier = resumedSupplier;
        this.onPromptDismissed = onPromptDismissed;
    }

    /** Silent check, at most once per day. */
    void checkDaily() {
        long last = prefs.getLong(PREF_LAST_CHECK, 0);
        if (!isCheckDue(last, System.currentTimeMillis())) return;
        check(false);
    }

    /**
     * ¿Toca comprobar? (R31, pura, probada con Harness31.) El intervalo
     * es una ventana deslizante de 24 h sobre milisegundos de época, no
     * un día de calendario: un cambio de zona horaria no tiene ningún
     * efecto (la época es UTC) y no hay frontera de medianoche que
     * romper. Lo que SÍ podía romperlo era el reloj hacia atrás: si la
     * hora del sistema retrocede después de registrarse un chequeo (el
     * usuario la cambia a mano, o NTP corrige un reloj adelantado), el
     * `last` guardado quedaba en el futuro y `now - last` salía
     * negativo — menor que el intervalo — así que el chequeo diario
     * quedaba silenciado hasta que el reloj volviera a pasar
     * `last + 24 h` (con un reloj muy adelantado al registrarse,
     * meses o años sin avisos de update; el chequeo manual seguía
     * funcionando). Un `last` en el futuro solo puede significar que
     * el reloj retrocedió, así que cuenta como vencido: comprobar
     * ahora. Sin este caso, el comportamiento es idéntico al de
     * antes (`now - last >= 24 h`).
     */
    static boolean isCheckDue(long lastCheckMs, long nowMs) {
        return lastCheckMs > nowMs || nowMs - lastCheckMs >= CHECK_INTERVAL_MS;
    }

    /**
     * ¿Caducó el update aceptado? (R31, pura, probada con Harness31.)
     * Simétrica a {@link #isCheckDue}: un `acceptedAt` en el futuro
     * solo puede significar que el reloj retrocedió, y la dirección
     * segura es caducar (no descargar solo un update aceptado hace
     * mucho, que puede estar superado por una release más nueva; el
     * usuario lo vuelve a pedir con un toque en "Check for updates").
     * Coste del otro lado: si el reloj retrocede dentro de las 24 h
     * de aceptar, ese update aceptado no se reanuda al volver de
     * Ajustes y hay que volver a pulsar Check una vez. Sin reloj
     * hacia atrás, el comportamiento es idéntico al de antes
     * (`now - acceptedAt > 24 h`).
     */
    static boolean isAcceptanceExpired(long acceptedAtMs, long nowMs) {
        return acceptedAtMs > nowMs || nowMs - acceptedAtMs > CHECK_INTERVAL_MS;
    }

    /** User-initiated check; always reports the outcome. */
    void checkNow() {
        check(true);
    }

    private void check(boolean manual) {
        if (!checkInProgress.compareAndSet(false, true)) {
            // (R3, texto actualizado en R22: el toast "Checking…" ya no
            // se dispara antes de llegar aquí, ver checkNow) No dejar al
            // usuario esperando un resultado que nunca llegará: avisar de
            // que ya hay un chequeo en curso.
            if (manual) {
                toastOnMain("Update check already in progress…");
            }
            return;
        }
        // (R22) El "Checking…" solo se muestra cuando el chequeo arranca
        // de verdad: antes checkNow() lo mostraba siempre y, con un chequeo
        // ya en curso, salían dos toasts seguidos ("Checking for
        // updates…" y "Update check already in progress…"). El chequeo
        // diario (manual=false) nunca muestra toasts, como antes.
        try {
            // (R26) El toast también vive dentro del try, no fuera:
            // Toast.makeText infla el layout del aviso (varias vistas)
            // y un OutOfMemoryError ahí dejaba checkInProgress puesta
            // para siempre — todos los chequeos futuros dirían "already
            // in progress" hasta reiniciar la app. Misma familia que
            // R24-1 (new Thread fuera del try) y R25-1 (lambda fuera
            // del try): una guarda adquirida antes de una operación
            // que asigna fuera de su camino de liberación. El catch
            // (OutOfMemoryError) de abajo ya libera la guarda y avisa
            // con honestidad; un BadTokenException no se cubre porque
            // con minSdk 28 el toast ya no necesita token de ventana.
            if (manual) {
                toast("Checking for updates…", Toast.LENGTH_SHORT);
            }
            // (R25) La lambda se crea DENTRO del try, no fuera: R24
            // metió la construcción del hilo dentro del try, pero la
            // propia lambda se creaba antes — un OutOfMemoryError al
            // crearla (una tele con poca RAM y el heap al límite)
            // dejaba la guarda puesta para siempre, igual que el
            // hueco R24-1. El cuerpo conserva su indentación original
            // para no re-sangrarlo entero: solo la apertura y el
            // cierre viven dentro del try.
            Runnable checkTask = () -> {
            try {
                JSONObject release = fetchJsonWithRetry();
                String tag = release.optString("tag_name", "");
                // Compare full versions (major.minor.patch): the old code
                // only compared the number after the last dot, so a tag
                // like "v1.1.0" parsed as 0 and looked older than any
                // installed build (R2). Installed version is 1.0.N
                // (see build.gradle versionName "1.0.${buildNumber}").
                int[] latest = parseVersion(tag);
                int[] installed = {1, 0, BuildConfig.BUILD_NUMBER};
                ApkAsset asset = findApkAsset(release);
                String apkUrl = asset != null ? asset.url : null;
                String apkDigest = asset != null ? asset.digest : null;

                if (latest != null && compareVersions(latest, installed) > 0
                        && apkUrl != null) {
                    // Timestamp is recorded in promptInstall, once the prompt
                    // is actually shown — not here, so a prompt dropped because
                    // the activity is finishing doesn't burn the daily budget.
                    mainHandler.post(() -> promptInstall(tag, apkUrl, apkDigest));
                } else {
                    recordCheckTime();
                    if (manual) {
                        if (latest != null && compareVersions(latest, installed) > 0) {
                            // Newer release exists but CI hasn't attached the
                            // APK (yet) — don't claim the user is up to date.
                            toastOnMain("Update " + tag
                                    + " found, but no APK is attached yet. Try again later.");
                        } else if (latest == null) {
                            toastOnMain("Update check failed: unexpected version format ("
                                    + tag + ").");
                        } else {
                            toastOnMain("You're up to date ("
                                    + BuildConfig.VERSION_NAME + ").");
                        }
                    }
                }
            } catch (Throwable e) {
                // Deliberately not recording the check time: a network hiccup
                // shouldn't silence the daily check for another 24 hours.
                // (R19) Throwable, no Exception: un Error (p. ej. OOM al
                // parsear la respuesta en una tele con poca RAM) mataba
                // este hilo en silencio — sin toast ni log — y el chequeo
                // manual se quedaba en "Checking for updates…" sin
                // resultado. Misma familia que R16-3 (Widevine) y R10-2
                // (medición): los hilos de fondo atrapan Throwable para
                // que el fallo se vea. La guarda se liberaba igual en el
                // finally; lo que faltaba era el aviso.
                // (R46) El fallo también queda en logcat: el chequeo
                // automático no muestra toast (a propósito) y sin este
                // log un chequeo que falla días seguidos era invisible.
                Log.w(TAG, "Update check failed: " + errorText(e));
                if (manual) {
                    toastOnMain("Update check failed: " + errorText(e));
                }
            } finally {
                checkInProgress.set(false);
            }
            };
            // (R24) La construcción va dentro del try, no fuera: R10
            // protegió solo el start(), pero si new Thread() tira
            // OutOfMemoryError la guarda checkInProgress quedaba puesta
            // para siempre y todos los chequeos futuros dirían "already
            // in progress" hasta reiniciar la app. Misma familia que
            // R23-1: una guarda adquirida antes de una operación que
            // puede fallar fuera de su camino de liberación.
            new Thread(checkTask).start();
        } catch (OutOfMemoryError e) {
            // No se pudo ni crear ni arrancar el hilo: liberar la guarda
            // o todos los chequeos futuros dirían "already in progress"
            // hasta reiniciar la app (R10, misma familia que R10-2).
            checkInProgress.set(false);
            // (R46) También en logcat: sin toast en el chequeo
            // automático, este OOM era invisible.
            Log.w(TAG, "Update check thread failed to start: " + e);
            if (manual) {
                toastOnMain("Update check failed: out of memory");
            }
        }
    }

    private void recordCheckTime() {
        // commit() síncrono, no apply() (R24): con apply() la escritura
        // quedaba en cola y, si el proceso moría justo después de
        // mostrarse el aviso (o de comprobar que no hay update), la
        // fecha se perdía y el próximo arranque volvía a comprobar y a
        // mostrar el mismo aviso. Misma familia que R12-1 (update
        // aceptado) y R13-2 (zoom/modo): era el último apply() sobre
        // una escritura con significado; el consumo de
        // resumeInstallIfPermitted sigue con apply() a propósito
        // (auto-reparador, §65). Es 1 clave en un archivo pequeño:
        // sin riesgo de bloquear la UI.
        prefs.edit().putLong(PREF_LAST_CHECK, System.currentTimeMillis()).commit();
    }

    private void promptInstall(String tag, String apkUrl, String apkDigest) {
        // The daily check can finish while the activity is going away
        // (e.g. user backed out immediately after launch).
        if (activity.isFinishing() || activity.isDestroyed()) return;
        // En mitad de una partida no se muestra el aviso: se guarda y se
        // enseña al salir del juego (onFullscreenExited). La fecha del
        // chequeo NO se registra aquí: si el usuario nunca sale del
        // juego, el próximo arranque vuelve a comprobar (R5).
        // Tampoco se muestra encima de un diálogo abierto (ajustes, zoom,
        // modo, diagnóstico): se guarda y se enseña al cerrarse el
        // diálogo (R7). Sin esto, el aviso se apilaba sobre el diálogo.
        // Tampoco se muestra encima del overlay de error (R15): se guarda
        // y se enseña cuando la carga vuelve a ir bien (onPageFinished).
        // Tampoco se muestra encima de SÍ MISMO (R51): el aviso ya visible
        // no está en dialogShowingSupplier (ese solo mira activeDialog, los
        // diálogos de Ajustes), así que sin esta guarda un segundo chequeo
        // que terminara con el aviso abierto llamaba a showPrompt(), que lo
        // descartaba por promptDialog visible, y la oferta nueva se perdía
        // sin quedar guardada ni registrar fecha.
        // Tampoco se muestra con la app en segundo plano (R75): el chequeo
        // puede terminar justo después de que el usuario pulse Home (o
        // mientras está en Ajustes del sistema concediendo "Instalar apps
        // desconocidas") y la Activity parada no está ni finishing ni
        // destroyed, así que sin esta guarda el aviso se mostraba sobre
        // una ventana parada y recordCheckTime() quemaba el presupuesto
        // diario — si el proceso moría antes de que el usuario volviera,
        // el aviso no se veía nunca y no volvía hasta el día siguiente
        // (el mismo principio que el comentario de check() (:330-332):
        // un aviso que se pierde no debe quemar la fecha). Se guarda y
        // se enseña al volver a primer plano (onResume lo vacía).
        // Sin resumedSupplier (harnesses antiguos, ctor de 5 args), se
        // muestra como siempre (mismo patrón nullable que R50).
        // (R79) Tampoco con una descarga ya en curso: aceptar el aviso
        // llamaría a download(), cuyo compareAndSet fallaría
        // ("Download already in progress…") y la oferta nueva se
        // perdería — el pendiente ya se consumió al mostrarse el aviso
        // y recordCheckTime() quemó el día (mismo principio que R5/R75:
        // una oferta que no se puede atender no debe quemar la fecha).
        // Se guarda y se enseña al terminar la descarga (el finally
        // del hilo la vacía, R79) o en el siguiente flush natural
        // (onResume, onPageFinished, cierre de diálogo, salida del
        // vídeo), que también la aplaza mientras la descarga siga.
        if ((fullscreenSupplier != null && fullscreenSupplier.getAsBoolean())
                || (dialogShowingSupplier != null
                && dialogShowingSupplier.getAsBoolean())
                || (errorVisibleSupplier != null
                && errorVisibleSupplier.getAsBoolean())
                || (resumedSupplier != null && !resumedSupplier.getAsBoolean())
                || downloadInProgress.get()
                || (promptDialog != null && promptDialog.isShowing())) {
            pendingTag = tag;
            pendingApkUrl = apkUrl;
            pendingApkDigest = apkDigest;
            return;
        }
        // (R81) La oferta que se muestra ahora es la última conocida: si
        // había una pendiente guardada de un chequeo anterior, queda
        // obsoleta — sin limpiarla, al cerrarse este aviso el flush del
        // OnDismissListener (post a showPendingPrompt) la mostraría
        // justo después: la misma oferta dos veces seguidas, o una más
        // vieja que la que se acaba de ver (un chequeo manual entre
        // medias encontró la última; la pendiente es de un chequeo
        // anterior). Limpiarla aquí no pierde nada: la oferta visible
        // ES la vigente, y si llega otra más nueva mientras está
        // visible, promptInstall la vuelve a guardar (R51).
        pendingTag = null;
        pendingApkUrl = null;
        pendingApkDigest = null;
        showPrompt(tag, apkUrl, apkDigest);
    }

    /** El vídeo a pantalla completa terminó: si había un aviso de
     * actualización esperando, se muestra ahora (llamado desde
     * MainActivity.hideCustomView). (R74) Igual con el instalador: si
     * una descarga terminó con el vídeo a pantalla completa, el
     * instalador quedó aplazado en pendingInstallIntent y se lanza
     * ahora, que el juego terminó. No encima del overlay de error:
     * si el vídeo salió porque la carga falló (showErrorOverlay llama
     * a hideCustomView), el instalador esperaría al siguiente onResume
     * — como el aviso, que con el error visible también se aplaza
     * (R15), no sea que tape el botón Reintentar. */
    void onFullscreenExited() {
        showPendingPrompt();
        if (errorVisibleSupplier == null || !errorVisibleSupplier.getAsBoolean()) {
            launchPendingInstall();
        }
    }

    /** Muestra el aviso guardado, si lo hay (lo limpia antes de
     * mostrarlo, para que un segundo aviso no lo pise). Lo llaman
     * onFullscreenExited, onResume y onPageFinished (MainActivity),
     * el flush al cerrarse un diálogo, el flush del OnDismissListener
     * al cerrarse el aviso y el finally del hilo de descarga (R79).
     * Si algo sigue bloqueando (vídeo, diálogo u overlay visible),
     * NO lo muestra y NO lo limpia: el pendiente queda guardado
     * para cuando se despeje (R7, R15, R16). */
    void showPendingPrompt() {
        if (pendingTag == null) return;
        // (R16) Las tres guardas viven AQUÍ, en el único punto por el
        // que pasan los tres caminos: onPageFinished llama a este
        // método directamente y nunca pasa por promptInstall, así que
        // las guardas de vídeo (R5) y diálogo (R7) de allí no lo
        // cubrían — un diálogo abierto durante una recarga (p. ej.
        // Ajustes durante la carga inicial o tras cambiar el zoom) se
        // encontraba el aviso encima. Con el error visible ya se
        // aplazaba aquí desde R15; ahora se aplaza igual con vídeo o
        // diálogo, y se muestra al despejarse (cierre del diálogo ->
        // flush de refocusWebView; salida del vídeo ->
        // onFullscreenExited; carga buena -> onPageFinished).
        // (R75) Ni con la app en segundo plano: mismo aplazamiento que
        // en promptInstall — si la Activity está parada, el aviso se
        // muestra sobre una ventana que el usuario no ve y la fecha
        // quedaría registrada sin haberse visto; queda guardado para
        // onResume, que lo vacía al volver a primer plano.
        // (R79) Ni con una descarga en curso: sin esto, un flush
        // natural a mitad de la descarga (onResume, onPageFinished,
        // cierre de diálogo, salida del vídeo) mostraría el pendiente
        // guardado por promptInstall y aceptar llevaría al mismo
        // "already in progress" con la oferta perdida (R79-1). El
        // finally del hilo de descarga lo vacía al terminar.
        if ((fullscreenSupplier != null && fullscreenSupplier.getAsBoolean())
                || (dialogShowingSupplier != null && dialogShowingSupplier.getAsBoolean())
                || (errorVisibleSupplier != null && errorVisibleSupplier.getAsBoolean())
                || (resumedSupplier != null && !resumedSupplier.getAsBoolean())
                || downloadInProgress.get()) return;
        // (R51) Si el propio aviso ya está visible, NO consumir el
        // pendiente: showPrompt() lo descartaría por promptDialog visible
        // y la oferta guardada se perdería. Queda guardado para cuando el
        // aviso se cierre (el flush del OnDismissListener lo muestra).
        if (promptDialog != null && promptDialog.isShowing()) return;
        String tag = pendingTag;
        String url = pendingApkUrl;
        String digest = pendingApkDigest;
        pendingTag = null;
        pendingApkUrl = null;
        pendingApkDigest = null;
        showPrompt(tag, url, digest);
    }

    private void showPrompt(String tag, String apkUrl, String apkDigest) {
        // (R82) El tag del aviso que se acepta: startUpdate lo guarda
        // en el registro de descarga. Se pone antes de las guardas:
        // si el aviso no se muestra, el botón no existe y nadie lo lee.
        currentPromptTag = tag;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        // Nunca dos avisos a la vez: si ya hay uno abierto, no se crea
        // otro encima (defensa; el flujo normal ya lo evita cerrando el
        // aviso al abrir Ajustes).
        if (promptDialog != null && promptDialog.isShowing()) return;
        promptDialog = new AlertDialog.Builder(activity)
                .setTitle("Update available")
                .setMessage("Luna TV " + tag + " is available.\n\nInstalled: "
                        + BuildConfig.VERSION_NAME + "\n\nDownload and install now?")
                .setPositiveButton("Update", (d, w) -> startUpdate(apkUrl, apkDigest))
                .setNegativeButton("Later", (d, w) -> {
                    // (R128-1) Si este aviso era la re-muestra de un
                    // aceptado que se guardó como trío al aceptarse con
                    // una descarga en curso, el "Later" lo cancela: sin
                    // esto, el próximo onResume lo descargaría igual
                    // aunque el usuario acaba de decir que no. Solo si
                    // es la misma URL: un trío de otra oferta no se toca.
                    if (apkUrl != null
                            && apkUrl.equals(prefs.getString(
                                    PREF_PENDING_INSTALL_URL, null))) {
                        prefs.edit()
                                .remove(PREF_PENDING_INSTALL_URL)
                                .remove(PREF_PENDING_INSTALL_DIGEST)
                                .remove(PREF_PENDING_INSTALL_TIME)
                                .remove(PREF_PENDING_INSTALL_TAG)
                                .apply();
                    }
                })
                .setOnDismissListener(d -> {
                    promptDialog = null;
                    // (R77) Al cerrarse el aviso, devolver el foco a
                    // donde toca (R71-0b): si el overlay de error
                    // apareció debajo del aviso, refocusWebView pide el
                    // foco en Reintentar; si no, en el WebView. Va
                    // ANTES del post de abajo: si hay un pendiente más
                    // nuevo, el post muestra otro aviso después y su
                    // propio foco (R66, "Update") gana; si el refoco
                    // fuera después del post, robaría el foco al aviso
                    // nuevo. Sin callback (harnesses antiguos), nada
                    // cambia: el cierre se comporta como siempre.
                    if (onPromptDismissed != null) {
                        onPromptDismissed.run();
                    }
                    // (R51) Al cerrarse el aviso, un pendiente más nuevo que
                    // se guardó mientras estaba visible (promptInstall lo
                    // aplaza, no lo pierde) se muestra ahora. Con post(),
                    // como el flush de refocusWebView (R7): si el cierre era
                    // para abrir otro diálogo (Ajustes descarta el aviso
                    // antes de asignar activeDialog), el nuevo ya está
                    // asignado cuando corre el flush y el pendiente se vuelve
                    // a aplazar en vez de apilarse encima. Sin pendiente no
                    // hace nada.
                    mainHandler.post(() -> showPendingPrompt());
                })
                .show();
        // (R66) El foco inicial va a "Update", no a "Later": el layout
        // de botones de AppCompat (abc_alert_dialog_button_bar_material)
        // pone los botones en el orden button3 (neutral), button2
        // (negative), button1 (positive), y el foco por defecto del
        // framework cae en el primer botón enfocable en ese orden —
        // "Later" — así que pulsar OK sin moverse descartaba el update
        // (y la fecha ya estaba registrada, así que el aviso no volvía
        // hasta el chequeo del día siguiente o uno manual). Con post(),
        // como el foco de Medir (R3): la ventana aún no lo tiene al
        // mostrarse el aviso y un requestFocus() directo podría no
        // cuajar; el post corre en la siguiente vuelta del hilo UI,
        // antes de que pueda llegar ninguna pulsación. Es el remedio
        // estándar para este comportamiento conocido de AlertDialog.
        Button updateButton = promptDialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (updateButton != null) {
            // Lambda, no referencia a método: `updateButton::
            // requestFocus` compila a View.requestFocus() y la sombra
            // Button del harness no hereda de View (ver §426).
            updateButton.post(() -> updateButton.requestFocus());
        }
        // (R22) La fecha se registra solo cuando el aviso se mostró de
        // verdad: antes estaba antes del .show() y si este tiraba (p. ej.
        // BadTokenException con la Activity muriendo entre la guarda de
        // arriba y el show), la fecha quedaba registrada sin aviso y se
        // quemaba el presupuesto diario — contra lo que promete el
        // comentario de check() (:330-332). Moverla aquí no cambia el
        // camino feliz: .show() no tira en la práctica y la fecha se
        // escribe igual.
        recordCheckTime();
    }

    /** Dismiss the update prompt if it is showing (called when the
     * settings dialog opens, so the two dialogs never stack). */
    void dismissPrompt() {
        if (promptDialog != null && promptDialog.isShowing()) {
            promptDialog.dismiss();
        }
        promptDialog = null;
    }

    /** Al volver de Ajustes (MainActivity.onResume): si el usuario
     * concedió "Instalar apps desconocidas", arranca la descarga del
     * update que ya había aceptado. Si no lo concedió, se olvida y todo
     * queda como antes (hay que pulsar "Check for updates" a mano).
     * Se consume una sola vez. No puede arrancar sobre un juego: el
     * aviso solo se muestra sin vídeo a pantalla completa (R5/R7) y la
     * app está en pausa mientras el usuario está en Ajustes. El update
     * aceptado vive en preferencias (R11), así que sobrevive a que la
     * Activity muera en Ajustes; caduca a las 24 h. */
    void resumeInstallIfPermitted() {
        // (R113-2) Si ya hay una descarga en curso, NO consumir el trío
        // todavía: el aceptado que se está descargando tiene su propio
        // registro DL, y consumir el trío aquí guardaría OTRO registro
        // encima con saveAcceptedRecord (:734) — el finally/post de la
        // descarga en curso lo borraría al terminar (markDownloadReady
        // con URL distinta, o el clearDownloadRecord del post) y el
        // aceptado de este trío se perdería en silencio, sin aviso ni
        // registro (el aviso ya se cerró al pulsar "Update" y la fecha
        // ya se registró al mostrarse, así que no reaparecería hasta
        // el día siguiente o un chequeo manual). Espejo de
        // resumeAcceptedDownload, que ya retorna antes de consumir si
        // hay una descarga en curso (:1425): el trío queda intacto y
        // el próximo onResume lo reintenta cuando la descarga termine.
        if (downloadInProgress.get()) return;
        long acceptedAt = prefs.getLong(PREF_PENDING_INSTALL_TIME, 0);
        if (acceptedAt == 0) return;
        String url = prefs.getString(PREF_PENDING_INSTALL_URL, null);
        String digest = prefs.getString(PREF_PENDING_INSTALL_DIGEST, null);
        String tag = prefs.getString(PREF_PENDING_INSTALL_TAG, null);
        // Se consume una sola vez, ANTES de decidir nada: los valores
        // ya están en locales, pero el borrado va antes de comprobar
        // la caducidad o el permiso, así que un segundo onResume no
        // reintenta nada (igual que antes, pero ahora el consumo es
        // en preferencias, no en memoria).
        prefs.edit()
                .remove(PREF_PENDING_INSTALL_URL)
                .remove(PREF_PENDING_INSTALL_DIGEST)
                .remove(PREF_PENDING_INSTALL_TIME)
                .remove(PREF_PENDING_INSTALL_TAG)
                .apply();
        if (url == null || activity.isFinishing() || activity.isDestroyed()) return;
        // (R103-1) La versión aceptada ya está instalada: se instaló por
        // otro camino (sideload desde GitHub) mientras el trío esperaba
        // — sin este chequeo, onResume descargaba otra vez el APK de una
        // versión que ya está puesta (~9 MB) y abría el instalador para
        // reinstalar la misma versión. Sin tag (trío viejo), el chequeo
        // no puede probar nada y se procede como siempre.
        if (isInstalledAtLeast(tag)) {
            Log.w(TAG, "Accepted update already installed (" + tag + "), skipping re-download");
            return;
        }
        // (R31) Caducidad con isAcceptanceExpired: si el reloj retrocedió
        // y acceptedAt quedó en el futuro, caduca en vez de resucitar.
        // (R32) No en silencio: el aviso prometía que el update seguiría
        // al volver, y sin este toast el usuario no sabría por qué no
        // arranca nada ni qué tiene que hacer.
        if (isAcceptanceExpired(acceptedAt, System.currentTimeMillis())) {
            // (R52) El toast va protegido, como el del instalador (R49):
            // Toast.makeText infla su layout y un OOM ahí escaparía de
            // onResume() (que llama a este método) y crashearía la app
            // por avisar de que el aceptado caducó. Sin toast no se
            // pierde nada: el aceptado ya se consumió arriba.
            try {
                toast("The accepted update expired — press Check for updates to try again.",
                        Toast.LENGTH_LONG);
            } catch (Throwable t) {
                Log.w(TAG, "Update toast failed: " + t);
            }
            return;
        }
        // (R32) Tampoco en silencio si el permiso sigue sin concederse:
        // el toast de startUpdate prometía que el update seguiría al
        // volver ("the update will continue when you come back"); la
        // marca ya se consumió arriba, así que sin este toast el usuario
        // volvería sin descarga y sin saber que tiene que pulsar Check
        // de nuevo.
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            // (R52) Protegido como el de arriba (misma familia que R49).
            try {
                toast("Install permission not granted — press Check for updates to try again.",
                        Toast.LENGTH_LONG);
            } catch (Throwable t) {
                Log.w(TAG, "Update toast failed: " + t);
            }
            return;
        }
        // (R95) Guardar el aceptado como registro de descarga ANTES de
        // descargar, como hace startUpdate en el camino directo (R82):
        // el trío ya se consumió arriba, así que sin esto una muerte del
        // proceso a mitad de la descarga (o entre el rename y el
        // instalador) no dejaba NADA que lo reanudara — el mismo hueco
        // que R82-1 cerró en el directo y que R82-0f dejó anotado para
        // el trío ("la ventana rename→instalador del camino del TRÍO
        // sigue sin registro"). (R103-1) Con el tag del trío, no sin
        // tag (null): antes el registro quedaba sin tag y las guardas
        // de versión (isInstalledAtLeast en resumeAcceptedDownload y
        // en rebuildPendingInstall) no podían probar nada — si la
        // versión se instalaba por otro camino a mitad de la descarga,
        // el próximo arranque la re-descargaba igual. Con tag, esas
        // guardas ya funcionan en el camino del trío como en el
        // directo; sin tag (trío viejo), se procede como siempre.
        // Si el commit falla, la descarga sigue igual (best-effort,
        // como en startUpdate) y solo se pierde el seguro.
        saveAcceptedRecord(tag, url, digest);
        // (R128-1) Si esta misma oferta vivía también como aviso
        // aplazado en memoria (se aceptó con una descarga en curso y
        // el aviso se re-mostró al terminar ella), limpiarlo: sin
        // esto, al terminar ESTA descarga el finally la volvería a
        // mostrar y aceptar de nuevo re-descargaría el mismo APK. Solo
        // si es el mismo tag: un pendiente de otra oferta (un chequeo
        // posterior) no se toca.
        if (tag != null && tag.equals(pendingTag)) {
            pendingTag = null;
            pendingApkUrl = null;
            pendingApkDigest = null;
        }
        download(url, digest);
    }

    /** The activity is going away: abort a running download instead of
     * holding the dead Activity until the APK finishes. */
    void detach() {
        detached = true;
    }

    /** True mientras hay una descarga de actualización en curso. Solo
     * lectura: la usa el diagnóstico de red (ronda 6) para avisar de
     * que la velocidad medida saldrá baja mientras se descarga. */
    static boolean isDownloadInProgress() {
        return downloadInProgress.get();
    }

    private void startUpdate(String apkUrl, String apkDigest) {
        // Manifest permission alone isn't enough on API 26+: the user must
        // grant "Install unknown apps" to this app once, or the installer
        // rejects the APK after the download with a cryptic error.
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            // (R16) Guardar el update aceptado ANTES de abrir Ajustes:
            // algunas teles no tienen handler para esta pantalla y
            // startActivity tira — antes el guardado estaba después de
            // startActivity, así que en ese caso el update aceptado no
            // se guardaba nunca y el camino manual ("concede el permiso
            // a mano y vuelve") no reanudaba nada: el usuario tenía que
            // buscar updates de nuevo. Guardar antes es seguro: si el
            // usuario no concede el permiso, la marca se consume una
            // vez, sin hacer nada, al volver (y caduca a las 24 h).
            // Con commit() síncrono, no apply() (R12): apply() deja
            // la escritura en cola y, si el proceso muere antes de
            // que se escriba en disco (una tele con poca RAM puede
            // matarlo justo al irse a Ajustes), el update aceptado
            // se perdía en silencio aunque el toast prometiera que
            // seguiría al volver — el mismo hueco que R11-1 cerraba
            // para la muerte de la Activity. commit() solo vuelve
            // cuando el archivo ya está escrito; son 3 claves
            // pequeñas, sin riesgo de bloquear la UI. El consumo en
            // resumeInstallIfPermitted sigue con apply(): si el
            // proceso muere antes de que se escriba el borrado, el
            // próximo arranque vuelve a intentar la descarga (con
            // su guarda estática), no se pierde nada.
            // commit() devuelve false si la escritura falló (R13):
            // sin comprobarlo, el toast de abajo prometería que el
            // update seguirá al volver aunque no haya nada guardado.
            // (R103-1) Guardar también el tag del aviso aceptado: sin él,
            // resumeInstallIfPermitted no podía saber si esa versión ya
            // se instaló por otro camino mientras el trío esperaba, y
            // al volver descargaba el APK otra vez. currentPromptTag lo
            // pone showPrompt antes de que exista el botón (ver arriba);
            // si es null (harnesses que llaman a startUpdate directo),
            // no se guarda nada y el trío queda como antes.
            SharedPreferences.Editor trio = prefs.edit()
                    .putString(PREF_PENDING_INSTALL_URL, apkUrl)
                    .putString(PREF_PENDING_INSTALL_DIGEST, apkDigest)
                    .putLong(PREF_PENDING_INSTALL_TIME, System.currentTimeMillis());
            if (currentPromptTag != null) trio.putString(PREF_PENDING_INSTALL_TAG, currentPromptTag);
            else trio.remove(PREF_PENDING_INSTALL_TAG);
            boolean saved = trio.commit();
            if (!saved) {
                // (R52) Protegido como los de resumeInstallIfPermitted
                // (misma familia que R49): un OOM al inflar el toast
                // escaparía del botón del aviso y crashearía la app.
                try {
                    toast("Couldn't save the update — check storage and try again.",
                            Toast.LENGTH_LONG);
                } catch (Throwable t) {
                    Log.w(TAG, "Update toast failed: " + t);
                }
                return;
            }
            try {
                activity.startActivity(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
                // (R52) Protegido (misma familia que R49): el catch
                // (Exception) de abajo no atrapa un Error, así que un
                // OOM al inflar este toast escaparía del botón del aviso.
                try {
                    toast("Allow Luna TV to install apps — the update will continue when you come back.",
                            Toast.LENGTH_LONG);
                } catch (Throwable t) {
                    Log.w(TAG, "Update toast failed: " + t);
                }
            } catch (Exception e) {
                // Some TV builds have no handler for this settings screen.
                // The accepted update is already saved (R16), so granting
                // the permission by hand and coming back resumes it.
                // (R52) Protegido como el de arriba.
                try {
                    // (R55) La ruta va en español: son las etiquetas de
                    // Ajustes del sistema en la tele del usuario, y en
                    // inglés no coinciden con lo que ve en pantalla
                    // (Ajustes > Aplicaciones > Acceso especial de
                    // aplicaciones > Instalar aplicaciones desconocidas).
                    toast("Allow installs first: Ajustes > Aplicaciones"
                            + " > Acceso especial de aplicaciones > Instalar aplicaciones desconocidas > Luna TV",
                            Toast.LENGTH_LONG);
                } catch (Throwable t) {
                    Log.w(TAG, "Update toast failed: " + t);
                }
            }
            return;
        }
        // (R82) Guardar el aceptado ANTES de descargar: sin esto, si el
        // proceso muere a mitad de la descarga (o entre el rename y el
        // instalador), no queda nada que lo reanude — el trío solo
        // existe en el camino sin permiso. Best-effort: si el commit
        // falla, la descarga sigue igual (es la acción explícita del
        // usuario; solo se pierde el seguro de reanudación) y queda en
        // logcat.
        // (R113-3) Pero si ya hay OTRA descarga en curso, NO guardar
        // nada todavía: saveAcceptedRecord pisaría el registro DL de
        // la descarga en curso con esta URL, y al terminar esa
        // descarga su markDownloadReady (URL distinta) o el
        // clearDownloadRecord del post lo borraría — esta oferta
        // aceptada se perdería en silencio (el aviso ya se cerró al
        // pulsar "Update" y la fecha ya se registró al mostrarse).
        // Se aplaza como un aviso diferido (mismo campo que usa
        // promptInstall): el finally del hilo de descarga vacía el
        // pendiente con un post a showPendingPrompt (R79), así que la
        // oferta reaparece al terminar la descarga, detrás del
        // instalador si este se lanzó. Si ya hay una oferta más nueva
        // aplazada (pendingTag != null), se conserva esa: es de un
        // chequeo posterior y esta queda superada por ella. El toast
        // es el mismo que da download() cuando su compareAndSet falla.
        if (downloadInProgress.get()) {
            // (R128-1) Si la oferta que se acepta es la que YA se está
            // descargando (el aviso siguió abierto mientras onResume
            // arrancaba su descarga desde el trío), no volver a
            // guardarla: sin esto, al terminar la descarga el finally
            // la volvería a mostrar y aceptar de nuevo re-descargaría
            // el mismo APK. El registro DL lleva la URL de la descarga
            // en curso (saveAcceptedRecord antes de download()).
            String downloadingUrl = prefs.getString(PREF_DL_URL, null);
            if (downloadingUrl != null && downloadingUrl.equals(apkUrl)) {
                try {
                    toast("Download already in progress…", Toast.LENGTH_SHORT);
                } catch (Throwable t) {
                    Log.w(TAG, "Update toast failed: " + t);
                }
                return;
            }
            if (pendingTag == null) {
                pendingTag = currentPromptTag;
                pendingApkUrl = apkUrl;
                pendingApkDigest = apkDigest;
            }
            // (R128-1) Guardar el aceptado también como trío
            // (commit(), como el camino sin permiso de arriba): el
            // aplazado en memoria se pierde si el proceso muere antes
            // de que termine la descarga en curso — y esa muerte es
            // justo lo probable en una tele con poca RAM —, así que
            // sin esto la aceptación se perdía en silencio (el aviso
            // ya se cerró y la fecha ya se registró, así que no
            // reaparecía hasta el día siguiente o un chequeo manual).
            // Con el trío en disco, el próximo onResume lo descarga
            // solo (resumeInstallIfPermitted), sin volver a preguntar:
            // el usuario ya aceptó. Si el commit falla, queda solo el
            // aplazado en memoria (el comportamiento de antes) y el
            // fallo queda en logcat. Mismo contenido que el trío del
            // camino sin permiso (mismas claves, mismo commit()).
            SharedPreferences.Editor trio = prefs.edit()
                    .putString(PREF_PENDING_INSTALL_URL, apkUrl)
                    .putString(PREF_PENDING_INSTALL_DIGEST, apkDigest)
                    .putLong(PREF_PENDING_INSTALL_TIME, System.currentTimeMillis());
            if (currentPromptTag != null) trio.putString(PREF_PENDING_INSTALL_TAG, currentPromptTag);
            else trio.remove(PREF_PENDING_INSTALL_TAG);
            if (!trio.commit()) {
                Log.w(TAG, "Couldn't save the deferred update — it will only survive in memory");
            }
            try {
                toast("Download already in progress…", Toast.LENGTH_SHORT);
            } catch (Throwable t) {
                Log.w(TAG, "Update toast failed: " + t);
            }
            return;
        }
        // (R128-1) Si este aceptado vivía también como trío (se aceptó
        // antes con una descarga en curso y se re-mostró al terminar
        // ella), limpiarlo: sin esto, el próximo onResume lo consumiría
        // y descargaría el mismo APK otra vez. Solo si es la misma URL:
        // un trío de otra oferta no se toca.
        if (apkUrl.equals(prefs.getString(PREF_PENDING_INSTALL_URL, null))) {
            prefs.edit()
                    .remove(PREF_PENDING_INSTALL_URL)
                    .remove(PREF_PENDING_INSTALL_DIGEST)
                    .remove(PREF_PENDING_INSTALL_TIME)
                    .remove(PREF_PENDING_INSTALL_TAG)
                    .apply();
        }
        saveAcceptedRecord(currentPromptTag, apkUrl, apkDigest);
        download(apkUrl, apkDigest);
    }

    /**
     * Borra los temporales {@code *.apk.part} que quedaron en el
     * directorio de descargas (R30): solo los deja una descarga
     * muerta — el hilo que los escribía murió con el proceso o fue
     * cancelado sin pasar por el finally que borra el temporal
     * propio. El APK final y cualquier otro archivo se dejan
     * intactos. No tira si el directorio no existe o no se puede
     * listar: la limpieza nunca debe romper la descarga que viene.
     */
    static void deleteStaleParts(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().endsWith(".apk.part")) {
                f.delete();
            }
        }
    }

    private void download(String apkUrl, String expectedDigest) {
        if (!downloadInProgress.compareAndSet(false, true)) {
            // (R53) Protegido (misma familia que R49/R52): este toast
            // vive FUERA del try de abajo — la rama de early-return va
            // antes del try (en r52 el try era la :638) — y la R52 lo
            // dio por cubierto por el catch (OutOfMemoryError) de
            // download() sin estarlo:
            // un OOM al inflarlo escapaba de download() → startUpdate
            // o resumeInstallIfPermitted → onClick/onResume y
            // crasheaba la app por avisar de que ya hay una descarga.
            // Aquí la guarda NO está tomada (el compareAndSet falló),
            // así que no hay nada que liberar: solo queda en log.
            try {
                toast("Download already in progress…", Toast.LENGTH_SHORT);
            } catch (Throwable t) {
                Log.w(TAG, "Update toast failed: " + t);
            }
            return;
        }
        try {
            // (R26) El toast vive dentro del try, igual que en check():
            // Toast.makeText infla el layout del aviso y un OOM ahí
            // dejaba downloadInProgress puesta para siempre — todas las
            // descargas futuras dirían "already in progress" hasta
            // reiniciar la app. Misma familia que R25-1.
            toast("Downloading update…", Toast.LENGTH_LONG);
            // (R25) La lambda se crea DENTRO del try, no fuera: igual
            // que en check() (R24): un OutOfMemoryError al crearla
            // dejaba la guarda puesta para siempre, igual que el
            // hueco R24-1. El cuerpo conserva su indentación original
            // para no re-sangrarlo entero: solo la apertura y el
            // cierre viven dentro del try.
            Runnable downloadTask = () -> {
            // El temporal se declara fuera del try (R10): si la descarga
            // se cancela o falla, el delete del finally de abajo lo
            // borra. (Dentro de la lambda: fuera de ella no se podría
            // asignar, porque la lambda solo captura variables finales.)
            File part = null;
            // (R82) True cuando el rename ya dejó el APK verificado en
            // su nombre final: el finally solo borra el registro del
            // aceptado si NO se finalizó (fallo o cancelación); con
            // finalizado en true el registro ya está en "listo" y lo
            // consume el lanzamiento del instalador.
            boolean downloadFinalized = false;
            try {
                // getCacheDir() puede devolver null si el almacenamiento
                // interno no está disponible: sin este chequeo, new File
                // tira NullPointerException y el toast dice "failed: null"
                // (R5).
                File cacheDir = activity.getCacheDir();
                if (cacheDir == null) {
                    throw new IOException("cache directory unavailable");
                }
                File dir = new File(cacheDir, "updates");
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    throw new IOException("can't create download directory");
                }
                // (R30) Borrar los temporales huérfanos de descargas
                // anteriores: si el proceso murió a mitad de una descarga
                // (el sistema mata la app en segundo plano), onDestroy
                // no corre, el hilo muere con el proceso y el .part
                // quedaba en cache/updates/ para siempre — el finally
                // de abajo solo borra el temporal de ESTA descarga.
                // Cada descarga muerta dejaba hasta ~9 MB y los
                // huérfanos restaban espacio al pre-chequeo de disco
                // de abajo (:998-1005), que corre DESPUÉS de esta
                // limpieza y por tanto ya ve el espacio liberado. Es seguro borrarlos aquí: la guarda
                // downloadInProgress ya está tomada, así que ninguna
                // otra descarga de este proceso está escribiendo un
                // .part, y otro proceso de la app no puede existir a
                // la vez; todo .part presente es de una descarga
                // muerta. El APK final (luna-tv-update.apk) NO se
                // toca: es el residuo deliberado de R29 §166.3.
                deleteStaleParts(dir);
                File apk = new File(dir, "luna-tv-update.apk");
                // Unique temp name per download: the old fixed name let two
                // concurrent downloads (old activity's thread still running
                // + new activity's) write the same file and cross their
                // renames and checksums (R3).
                part = new File(dir, "luna-tv-update-" + System.nanoTime()
                        + ".apk.part");

                HttpURLConnection conn = open(apkUrl);
                conn.setRequestProperty("Accept", "application/octet-stream");
                // Disk-space pre-check (R4): the APK is ~9 MB and a
                // previous download's file may still be there, so require
                // twice the size + margin — otherwise the download dies
                // mid-way with a cryptic write error. Unknown size
                // (chunked) skips the check; the write loop still fails
                // visibly if the disk fills up.
                // (R96) Primero el tope absoluto: si el Content-Length
                // ya supera MAX_APK_BYTES, ni se empieza — y como
                // expectedSize <= MAX_APK_BYTES a partir de aquí, el
                // need de abajo ya no puede desbordar (2 * 64 MB + 5 MB).
                long expectedSize = conn.getContentLengthLong();
                if (expectedSize > MAX_APK_BYTES) {
                    conn.disconnect();
                    throw new IOException("update too large ("
                            + (expectedSize / (1024 * 1024)) + " MB)");
                }
                if (expectedSize > 0) {
                    long need = expectedSize * 2 + 5L * 1024 * 1024;
                    if (dir.getUsableSpace() < need) {
                        conn.disconnect();
                        throw new IOException("not enough storage space for the update"
                                + " (needs ~" + (need / (1024 * 1024)) + " MB free)");
                    }
                }
                try (InputStream in = getInputStreamChecked(conn);
                     OutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[65536];
                    int n;
                    // (R96) El tope también dentro del bucle: cubre el
                    // caso chunked (sin Content-Length, el pre-chequeo
                    // de arriba no corre) y un Content-Length mentiroso
                    // por debajo del real. Se cuenta ANTES de escribir:
                    // el .part nunca supera el tope más un búfer. El
                    // stream de HttpURLConnection no entrega más bytes
                    // que el Content-Length (R68), así que con tamaño
                    // declarado y dentro del tope este chequeo no salta.
                    long written = 0;
                    while ((n = in.read(buf)) != -1) {
                        if (detached) {
                            throw new IOException(DOWNLOAD_CANCELLED);
                        }
                        written += n;
                        if (written > MAX_APK_BYTES) {
                            throw new IOException("update too large (exceeds "
                                    + (MAX_APK_BYTES / (1024 * 1024)) + " MB)");
                        }
                        out.write(buf, 0, n);
                    }
                } finally {
                    conn.disconnect();
                }
                // (R68) El tamaño tiene que cuadrar con el Content-Length
                // cuando se conoce: si el servidor cierra antes (red
                // cortada a mitad), el bucle termina por EOF sin error y
                // la descarga "buena" sería un APK truncado — el checksum
                // lo caza solo si GitHub mandó digest, y si algún día no
                // lo manda el truncado llegaría al instalador. Con
                // chunked (sin Content-Length, expectedSize -1) no hay
                // nada que comparar y se salta, como el pre-chequeo de
                // espacio de arriba. El stream de HttpURLConnection no
                // entrega más bytes que el Content-Length, así que un
                // tamaño distinto solo puede ser truncado, nunca exceso.
                if (expectedSize > 0 && part.length() != expectedSize) {
                    throw new IOException("incomplete download (got "
                            + part.length() + " of " + expectedSize + " bytes)");
                }
                // (R119-2) Un cuerpo vacío no es un APK: con
                // Content-Length: 0 el chequeo de arriba no salta (0 no
                // es > 0) y sin digest el checksum se salta también
                // (N4), así que un 200 vacío llegaba al rename y al
                // instalador como "APK" de 0 bytes. Un APK válido nunca
                // pesa 0, así que esto solo puede saltar con basura.
                if (part.length() == 0) {
                    throw new IOException("empty download");
                }
                if (detached) {
                    part.delete();
                    return;
                }
                // Verify the temp file BEFORE renaming: verifying the final
                // name after the rename could check (or delete) another
                // download's file (R3).
                verifyChecksum(part, expectedDigest);
                if (!part.renameTo(apk) && !(apk.delete() && part.renameTo(apk))) {
                    throw new IOException("can't finalize downloaded file");
                }
                // (R82) El APK verificado ya está en su nombre final:
                // marcar el registro como listo (o borrarlo si era de
                // otra descarga, que este rename acaba de sustituir —
                // el archivo viejo ya no existe). Si el proceso muere
                // a partir de aquí, el próximo arranque relanza el
                // instalador desde este archivo en vez de re-descargar
                // (launchPendingInstall lo reconstruye).
                markDownloadReady(apkUrl, apk.length());
                downloadFinalized = true;
                if (detached) {
                    // Activity gone: don't hand an APK to an installer
                    // that can't run anymore.
                    return;
                }

                Intent intent = buildInstallIntent(apk);
                mainHandler.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    // (R50) Si la descarga terminó con la app en segundo
                    // plano, NO lanzar el instalador desde aquí: Android
                    // 10+ bloquea el arranque de actividades desde
                    // segundo plano (BAL) en silencio — sin excepción,
                    // solo "Background activity launch blocked!" en
                    // logcat — y el usuario volvería a una app
                    // silenciosa con el APK ya descargado. Se guarda el
                    // intent y onResume lo lanza al volver a primer
                    // plano (launchPendingInstall). Sin resumedSupplier
                    // (harnesses antiguos), se lanza como siempre.
                    if (resumedSupplier != null && !resumedSupplier.getAsBoolean()) {
                        pendingInstallIntent = intent;
                        Log.w(TAG, "Install deferred: download finished in background,"
                                + " installer will launch on resume");
                        return;
                    }
                    // (R74) Lo mismo con un vídeo a pantalla completa: el
                    // instalador es una Activity a pantalla completa y
                    // lanzarlo encima del juego interrumpiría la partida
                    // igual que el aviso la interrumpiría (R5) — peor,
                    // porque el aviso es un diálogo y esto tapa toda la
                    // pantalla. Se guarda el intent y onFullscreenExited
                    // lo lanza al salir del vídeo (launchPendingInstall).
                    if (fullscreenSupplier != null && fullscreenSupplier.getAsBoolean()) {
                        pendingInstallIntent = intent;
                        Log.w(TAG, "Install deferred: download finished during"
                                + " fullscreen video, installer will launch"
                                + " when the video exits");
                        return;
                    }
                    // (R82) El instalador se lanza ahora: consumir el
                    // registro (si no, el próximo onResume lo volvería
                    // a lanzar). Las ramas de aplazamiento de arriba NO
                    // lo consumen: el intent queda guardado en memoria
                    // Y el registro en disco, para que una muerte del
                    // proceso en ese hueco también se recupere.
                    // (R83) Y descartar un instalador aplazado de una
                    // oferta ANTERIOR si lo hay: apunta al mismo
                    // archivo (luna-tv-update.apk), que esta descarga
                    // acaba de sobrescribir con el APK nuevo — si se
                    // quedara guardado, el próximo onResume lanzaría
                    // el instalador una segunda vez para el mismo APK.
                    // Solo se descarta aquí, al lanzar de verdad: si
                    // esta descarga fallara, el aplazado seguiría
                    // válido y launchPendingInstall lo lanzaría al
                    // volver (la recuperación de la oferta anterior).
                    pendingInstallIntent = null;
                    clearDownloadRecord();
                    launchInstaller(intent);
                });
            } catch (Throwable e) {
                // Backing out mid-download aborts it on purpose: not an
                // error worth showing (R3).
                // (R19) Throwable, no Exception: un Error a mitad de la
                // descarga (p. ej. OOM escribiendo el APK en una tele
                // con poca RAM) mataba este hilo en silencio — sin toast
                // ni log — y el usuario se quedaba en "Downloading
                // update…" sin resultado. Misma familia que R16-3
                // (Widevine) y R10-2 (medición). La guarda se liberaba
                // igual en el finally y el .part se borraba; lo que
                // faltaba era el aviso.
                if (!DOWNLOAD_CANCELLED.equals(e.getMessage())) {
                    // (R46) El fallo también queda en logcat: el toast
                    // se va y el motivo (timeout, DNS, checksum) solo
                    // quedaba ahí; lo cancelado a propósito no se registra.
                    // (R93) El log lleva el detalle completo; el toast
                    // no: el mensaje de checksum trae los dos hashes en
                    // hex ("checksum mismatch (expected <64 hex>, got
                    // <64 hex>)", ~170 caracteres) y en la TV era una
                    // pared de hex ilegible que no decía qué hacer.
                    // downloadErrorText lo acorta solo para el toast.
                    Log.w(TAG, "Update download failed: " + errorText(e));
                    toastOnMain("Update download failed: " + downloadErrorText(e));
                }
            } finally {
                downloadInProgress.set(false);
                // El temporal no debe quedar en disco en ningún camino
                // de fallo (R10): el delete de `if (detached)` de
                // arriba solo se alcanza si el bucle termina normal;
                // una cancelación a mitad, un error de escritura o un
                // renombrado fallido tiran excepción y lo saltan, y
                // cada descarga cancelada dejaba hasta ~9 MB en caché.
                // Tras un renombrado con éxito el archivo ya no
                // existe y el delete es un no-op.
                if (part != null) part.delete();
                // (R82) La descarga NO finalizó (fallo, cancelación o
                // renombrado fallido): borrar el registro del aceptado
                // para que el próximo arranque no reintente una descarga
                // que ya falló a propósito o por error — el usuario
                // vuelve a comprobar a mano. Con finalizado en true no
                // se toca: el registro ya está en "listo" y lo consume
                // el lanzamiento del instalador.
                if (!downloadFinalized) clearDownloadRecordFor(apkUrl);
                // (R79) Al terminar la descarga (bien o mal), vaciar un
                // aviso guardado por haber una descarga en curso: sin
                // esto el pendiente quedaría esperando al siguiente
                // flush natural (onResume, onPageFinished) y la oferta
                // más nueva tardaría en verse. La guarda ya está libre
                // (arriba), así que showPendingPrompt la muestra si
                // sus guardas lo permiten; sin pendiente no hace nada.
                // En la TV el post corre en la siguiente vuelta del
                // hilo UI, DESPUÉS del post del instalador de arriba
                // (FIFO): el instalador va primero y el aviso queda
                // detrás de él, como en onResume (R75).
                mainHandler.post(this::showPendingPrompt);
            }
            };
            // (R24) La construcción va dentro del try, no fuera: igual
            // que en check() (R10 protegió solo el start()), si
            // new Thread() tira OutOfMemoryError la guarda
            // downloadInProgress quedaba puesta para siempre y todas
            // las descargas futuras dirían "already in progress" hasta
            // reiniciar la app. Misma familia que R23-1.
            new Thread(downloadTask).start();
        } catch (OutOfMemoryError e) {
            // No se pudo ni crear ni arrancar el hilo: liberar la guarda
            // o todas las descargas futuras dirían "already in progress"
            // hasta reiniciar la app (R10, misma familia que R10-2).
            // (R82) El registro del aceptado NO se borra aquí: la
            // descarga no llegó a arrancar y el próximo onResume la
            // reintenta (resumeAcceptedDownload).
            downloadInProgress.set(false);
            // (R46) También en logcat: el toast se va y el motivo solo
            // quedaba ahí.
            Log.w(TAG, "Update download thread failed to start: " + e);
            toastOnMain("Update download failed: out of memory");
        }
    }

    /** Lanza el instalador del sistema para el APK ya descargado y
     * verificado. Lo llaman el post de instalación de download() y
     * launchPendingInstall() (R50): el mismo camino en los dos casos.
     * El startActivity va detrás de la guarda de Activity muriendo (el
     * instalador no puede correr sin ella) y su toast de "sin
     * instalador" va protegido (R49): si el aviso tira, la descarga
     * buena no se convierte en "download failed". */
    private void launchInstaller(Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (Exception e) {
            // Rare TV builds have no package-installer UI at all.
            try {
                toast("No installer available on this device. Sideload the"
                        + " APK from GitHub Releases instead.", Toast.LENGTH_LONG);
            } catch (Throwable t) {
                // (R49) Si el aviso tira (p. ej. OOM al inflar el toast),
                // no convertir una descarga buena en un "download
                // failed": eso es lo que pasa en el harness, donde el
                // post corre síncrono; en la TV real el post es
                // asíncrono y el fallo sería un crash en el hilo UI.
                Log.w(TAG, "No installer toast failed: " + t);
            }
        }
    }

    /** Al volver a primer plano (MainActivity.onResume): si una descarga
     * terminó con la app en segundo plano y el instalador quedó
     * aplazado (R50), se lanza ahora, que la app sí puede arrancar
     * actividades. Se consume una sola vez: un segundo onResume no
     * re-lanza nada. Si la Activity se está muriendo, el aplazado se
     * descarta con ella (el APK queda en cache/updates/). */
    void launchPendingInstall() {
        if (pendingInstallIntent == null) {
            // (R82) Sin intent en memoria, el instalador puede seguir
            // aplazado en disco: una descarga que finalizó y cuyo
            // proceso murió antes de lanzar (o con el intent aplazado
            // en segundo plano/vídeo) dejó el APK verificado y el
            // registro en "listo". Reconstruirlo desde ahí; si no hay
            // nada válido, no pasa nada (sigue como antes).
            pendingInstallIntent = rebuildPendingInstall();
            if (pendingInstallIntent == null) return;
        }
        // (R74) Con un vídeo a pantalla completa no se lanza el
        // instalador encima del juego: se deja guardado y
        // onFullscreenExited lo lanza al salir del vídeo. SIN consumir:
        // si se consumiera aquí, el instalador se perdería y el APK
        // quedaría en cache/updates/ sin reintento en la app (R66-0a).
        // (El caso inverso — volver a primer plano con el vídeo ya
        // abierto, onResume con customView != null — pasa por aquí.)
        if (fullscreenSupplier != null && fullscreenSupplier.getAsBoolean()) return;
        Intent intent = pendingInstallIntent;
        pendingInstallIntent = null;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        // (R82) Consumir también el registro en disco, pero solo ahora
        // que el instalador va a lanzarse de verdad: si la Activity se
        // estaba muriendo, el intent en memoria se descarta como
        // siempre pero el registro queda para el próximo arranque, que
        // lo reconstruye.
        clearDownloadRecord();
        launchInstaller(intent);
    }

    /** Guarda el update aceptado que se va a descargar por el camino
     * directo (R82): el usuario ya concedió "Instalar apps
     * desconocidas" y la descarga arranca ahora. Con commit() síncrono
     * como el trío (R12): si el proceso muere a mitad de la descarga,
     * el registro ya está en disco y el próximo arranque lo reanuda
     * (resumeAcceptedDownload). Best-effort: si el commit falla, la
     * descarga sigue igual — solo se pierde el seguro de reanudación
     * — y queda en logcat. */
    private void saveAcceptedRecord(String tag, String apkUrl, String apkDigest) {
        SharedPreferences.Editor e = prefs.edit()
                .putString(PREF_DL_URL, apkUrl)
                .putString(PREF_DL_DIGEST, apkDigest)
                .putLong(PREF_DL_TIME, System.currentTimeMillis())
                .putBoolean(PREF_DL_READY, false)
                .remove(PREF_DL_SIZE);
        if (tag != null) e.putString(PREF_DL_TAG, tag);
        else e.remove(PREF_DL_TAG);
        if (!e.commit()) {
            Log.w(TAG, "Couldn't save the accepted download record");
        }
    }

    /** Marca el registro como listo para instalar (R82): la descarga
     * finalizó (rename con éxito) y el APK verificado ya está en su
     * nombre final. Sin registro no hace nada (camino del trío: ese
     * aceptado vive en pending_install_*, no aquí). Si el registro es
     * de otra URL, se borra: este rename acaba de sustituir su archivo
     * y ya no apunta a nada válido. Si el commit falla, el registro
     * queda en "aceptado" y el próximo arranque re-descargará en vez
     * de relanzar el instalador (desperdicio, no pérdida). */
    private void markDownloadReady(String apkUrl, long size) {
        String url = prefs.getString(PREF_DL_URL, null);
        if (url == null) return;
        if (!url.equals(apkUrl)) {
            clearDownloadRecord();
            return;
        }
        boolean saved = prefs.edit()
                .putBoolean(PREF_DL_READY, true)
                .putLong(PREF_DL_SIZE, size)
                .commit();
        if (!saved) {
            Log.w(TAG, "Couldn't mark the download record as ready");
        }
    }

    /** Borra el registro de descarga (R82): el instalador se lanzó (o
     * se va a lanzar) y no debe volver a intentarse. Con apply(),
     * como el consumo del trío (§65): si el proceso muere antes de
     * que se escriba el borrado, el próximo arranque reintenta el
     * instalador una vez (no se pierde nada). */
    private void clearDownloadRecord() {
        prefs.edit()
                .remove(PREF_DL_TAG)
                .remove(PREF_DL_URL)
                .remove(PREF_DL_DIGEST)
                .remove(PREF_DL_TIME)
                .remove(PREF_DL_SIZE)
                .remove(PREF_DL_READY)
                .apply();
    }

    /** Como clearDownloadRecord(), pero solo si el registro es de esta
     * URL (R82): el finally de una descarga que falla no debe borrar
     * el registro de otra más nueva. */
    private void clearDownloadRecordFor(String apkUrl) {
        String url = prefs.getString(PREF_DL_URL, null);
        if (url != null && url.equals(apkUrl)) clearDownloadRecord();
    }

    /** Construye el intent del instalador para un APK ya descargado
     * (R82): el mismo que el post de download() — antes vivía
     * duplicado ahí; ahora los dos caminos lo comparten. */
    private Intent buildInstallIntent(File apk) {
        Uri uri = FileProvider.getUriForFile(activity,
                activity.getPackageName() + ".fileprovider", apk);
        return new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    /** Reconstruye el instalador aplazado desde el disco (R82): el
     * registro en "listo" dice que hay un APK verificado esperando.
     * Se valida todo antes de lanzar: que el archivo exista, que su
     * tamaño sea el registrado, que el tag siga siendo más nuevo que
     * la versión instalada (si no, el usuario ya la instaló por otro
     * camino) y que el digest vuelva a cuadrar (sin digest, se salta
     * como en la descarga). Cualquier fallo borra el registro (y el
     * archivo si no es el verificado) y devuelve null: el próximo
     * chequeo re-descarga. No se reconstruye con una descarga en
     * curso: esa descarga va a sustituir el APK final y su propio
     * post se encarga del instalador. */
    private Intent rebuildPendingInstall() {
        if (!prefs.getBoolean(PREF_DL_READY, false)) return null;
        if (downloadInProgress.get()) return null;
        File cacheDir = activity.getCacheDir();
        if (cacheDir == null) return null;
        File apk = new File(new File(cacheDir, "updates"), "luna-tv-update.apk");
        if (!apk.isFile()) {
            clearDownloadRecord();
            return null;
        }
        long expectedSize = prefs.getLong(PREF_DL_SIZE, 0);
        if (expectedSize > 0 && apk.length() != expectedSize) {
            apk.delete();
            clearDownloadRecord();
            return null;
        }
        if (isInstalledAtLeast(prefs.getString(PREF_DL_TAG, null))) {
            apk.delete();
            clearDownloadRecord();
            return null;
        }
        try {
            verifyChecksum(apk, prefs.getString(PREF_DL_DIGEST, null));
        } catch (IOException e) {
            // verifyChecksum ya borró el archivo si el digest no
            // cuadra; sin digest (null) no tira nunca.
            Log.w(TAG, "Saved update APK failed verification: " + e);
            clearDownloadRecord();
            return null;
        }
        return buildInstallIntent(apk);
    }

    /** True si el tag dado ya está instalado (o es más viejo): la
     * oferta ya no es una actualización. Sin tag, o con un tag o una
     * versión instalada que no se puede parsear, devuelve false (no
     * se puede probar que sea viejo; se procede como siempre). */
    private static boolean isInstalledAtLeast(String tag) {
        if (tag == null) return false;
        int[] offered = parseVersion(tag);
        int[] installed = parseVersion(BuildConfig.VERSION_NAME);
        if (offered == null || installed == null) return false;
        return compareVersions(offered, installed) <= 0;
    }

    /** Al volver a primer plano (MainActivity.onResume): si el proceso
     * murió a mitad de una descarga aceptada por el camino directo,
     * reanudarla (R82). Espejo de resumeInstallIfPermitted (trío):
     * se consume primero, caduca a las 24 h y exige el permiso, con
     * los mismos toasts; la descarga re-guardada vuelve a dejar
     * registro, así que una segunda muerte también se recupera. */
    void resumeAcceptedDownload() {
        String url = prefs.getString(PREF_DL_URL, null);
        if (url == null) return;
        if (prefs.getBoolean(PREF_DL_READY, false)) return;
        if (downloadInProgress.get()) return;
        String tag = prefs.getString(PREF_DL_TAG, null);
        String digest = prefs.getString(PREF_DL_DIGEST, null);
        long acceptedAt = prefs.getLong(PREF_DL_TIME, 0);
        prefs.edit()
                .remove(PREF_DL_TAG)
                .remove(PREF_DL_URL)
                .remove(PREF_DL_DIGEST)
                .remove(PREF_DL_TIME)
                .remove(PREF_DL_SIZE)
                .remove(PREF_DL_READY)
                .apply();
        if (isInstalledAtLeast(tag)) return;
        if (isAcceptanceExpired(acceptedAt, System.currentTimeMillis())) {
            try {
                toast("The accepted update expired — press Check for updates to try again.",
                        Toast.LENGTH_LONG);
            } catch (Throwable t) {
                Log.w(TAG, "Update toast failed: " + t);
            }
            return;
        }
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            try {
                toast("Install permission not granted — press Check for updates to try again.",
                        Toast.LENGTH_LONG);
            } catch (Throwable t) {
                Log.w(TAG, "Update toast failed: " + t);
            }
            return;
        }
        saveAcceptedRecord(tag, url, digest);
        download(url, digest);
    }

    // ── Helpers ────────────────────────────────────────────────────────

    /** .apk asset of a release: download URL + GitHub-computed SHA-256
     * digest (asset "digest" field, "sha256:<hex>"; may be null if the
     * API ever omits it). */
    private static class ApkAsset {
        final String url;
        final String digest;

        ApkAsset(String url, String digest) {
            this.url = url;
            this.digest = digest;
        }
    }

    private static ApkAsset findApkAsset(JSONObject release) {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            if (name.endsWith(".apk")) {
                String url = asset.optString("browser_download_url", "");
                if (!url.isEmpty()) {
                    return new ApkAsset(url, asset.optString("digest", null));
                }
            }
        }
        return null;
    }

    /** Parse "v1.2.3" (or "1.2.3") into {major, minor, patch}; null if
     * it doesn't match. The old code only took the number after the last
     * dot, so "v1.1.0" parsed as 0 and looked older than any build. */
    private static int[] parseVersion(String tag) {
        String t = tag.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        String[] parts = t.split("\\.");
        if (parts.length != 3) return null;
        try {
            return new int[]{
                    Integer.parseInt(parts[0]),
                    Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]),
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Compare two {major, minor, patch} versions: <0, 0 or >0. */
    private static int compareVersions(int[] a, int[] b) {
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) return Integer.compare(a[i], b[i]);
        }
        return 0;
    }

    /**
     * Verify the downloaded APK against the SHA-256 digest GitHub reports
     * for the release asset (N4, ronda 2). The digest proves the download
     * matches what GitHub serves — a corrupted download or a captive
     * portal answering 200 with an HTML page is caught here instead of
     * being handed to the installer. It does NOT prove the release itself
     * is authentic (the digest comes from the same release as the file);
     * that would need a pinned hash, which is out of scope.
     * If GitHub ever omits the digest, the check is skipped with a log
     * warning rather than breaking updates.
     */
    private void verifyChecksum(File apk, String expectedDigest) throws IOException {
        if (expectedDigest == null || !expectedDigest.startsWith("sha256:")) {
            Log.w(TAG, "No digest for update APK, skipping checksum check");
            return;
        }
        String expected = expectedDigest.substring("sha256:".length())
                .toLowerCase(Locale.ROOT);
        String actual = sha256Hex(apk);
        if (!actual.equals(expected)) {
            apk.delete();
            throw new IOException("checksum mismatch (expected " + expected
                    + ", got " + actual + ")");
        }
    }

    /** SHA-256 of a file, lowercase hex. */
    private static String sha256Hex(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    digest.update(buf, 0, n);
                }
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : digest.digest()) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 not available", e);
        }
    }

    /**
     * Release fetch with one retry on network errors (R4): on flaky Wi-Fi
     * a single failed fetch no longer fails the whole check. Only
     * IOException is retried (timeouts, DNS, refused connections); a bad
     * response body (JSON error) is not a network problem and fails at
     * once. Runs on the check thread; the {@value #FETCH_RETRY_WAIT_MS} ms
     * wait never blocks the UI.
     */
    // (R101-3) Espera entre el intento y el reintento del fetch, en
    // constante: era el literal 2000 en Thread.sleep y el "2 s" del
    // javadoc de abajo — al cambiar uno, el otro mentía (misma familia
    // que la R55). El javadoc usa {@value} para no derivar.
    private static final int FETCH_RETRY_WAIT_MS = 2000;

    private static JSONObject fetchJsonWithRetry() throws Exception {
        IOException lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fetchJson(LATEST_RELEASE_API);
            } catch (IOException e) {
                // (R119-1) Un error HTTP 4xx (o 3xx sin Location, que
                // llega aquí por la misma vía) no se reintenta: es una
                // respuesta determinista del servidor y un segundo
                // intento daría lo mismo, solo 2 s y una petición más
                // tarde — y con un 403 por límite de peticiones, una
                // petición más contra el límite. El javadoc ya decía
                // que el reintento es para "timeouts, DNS, refused
                // connections"; el 4xx no es ninguno de los tres. Un
                // 5xx sí se reintenta (transitorio) como cualquier
                // error de red, y el JSON malformado sigue sin
                // reintentarse (JSONException, R108-0a).
                if (e instanceof HttpStatusException
                        && ((HttpStatusException) e).code < 500) {
                    throw e;
                }
                lastError = e;
                if (attempt == 0) {
                    try {
                        Thread.sleep(FETCH_RETRY_WAIT_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw lastError;
    }

    // Tope del cuerpo de la release (R68): fetchJson leía la respuesta
    // entera sin límite — un 200 con un cuerpo gigante (portal cautivo
    // con una página enorme, proxy que miente) crecía el StringBuilder
    // sin freno hasta OOM en una tele con poca RAM. La release real de
    // GitHub pesa decenas de KB; 1 MB es 20x de margen y el exceso
    // falla honesto como IOException (reintentable una vez, como
    // cualquier error de red: el reintento vuelve a fallar igual, con
    // 2 s y 1 MB de coste en el caso patológico). Se lee por búfer, no
    // por líneas: readLine() asignaría la línea entera aunque fuera de
    // 10 MB sin saltos de línea.
    private static final int MAX_RELEASE_JSON_CHARS = 1024 * 1024;

    private static JSONObject fetchJson(String url) throws Exception {
        HttpURLConnection conn = open(url);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getInputStreamChecked(conn), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = reader.read(buf)) != -1) {
                if (sb.length() + n > MAX_RELEASE_JSON_CHARS) {
                    throw new IOException("release response too large");
                }
                sb.append(buf, 0, n);
            }
            return new JSONObject(sb.toString());
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Error HTTP con su código (R119-1): un 4xx es una respuesta
     * determinista del servidor ("lo pediste mal") y reintentarlo no
     * puede curarlo; un 5xx es transitorio y sí se reintenta. Es una
     * IOException con el mismo mensaje ("HTTP 404") que antes, así que
     * los caminos que no reintentan (la descarga) no cambian nada.
     */
    private static final class HttpStatusException extends IOException {
        final int code;

        HttpStatusException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    /**
     * Reject non-200 responses. getInputStream() already throws for >= 400,
     * but e.g. a captive portal can answer 200 with an HTML page — the caller
     * of open() sets an Accept header, and anything that isn't a clean 200
     * would otherwise be parsed as JSON or installed as an APK.
     */
    private static InputStream getInputStreamChecked(HttpURLConnection conn)
            throws IOException {
        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            throw new HttpStatusException(code);
        }
        return conn.getInputStream();
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("User-Agent", "luna-tv/" + BuildConfig.VERSION_NAME);
        return conn;
    }

    /** Mensaje de error sin "null": algunas excepciones no llevan
     * mensaje y el toast decía "failed: null" (misma familia que R5-4).
     * (R19) Throwable, no Exception: los hilos de chequeo y descarga
     * atrapan Throwable y pasan el Error aquí. */
    private static String errorText(Throwable e) {
        String msg = e.getMessage();
        return msg != null ? msg : e.getClass().getSimpleName();
    }

    /** Texto corto del fallo de descarga SOLO para el toast (R93): el
     * mensaje completo va al log (ver el catch de download()). El único
     * mensaje que no cabe en un toast es el de checksum: verifyChecksum
     * mete los dos SHA-256 en hex y el toast salía con ~170 caracteres
     * ilegibles. Cualquier otro fallo pasa tal cual (timeout, DNS,
     * "not enough storage…", "incomplete download…") porque ya es
     * corto y dice qué pasó. El prefijo es el que escribe verifyChecksum
     * ("checksum mismatch (expected …"), así que un mensaje que empiece
     * por él solo puede venir de ahí. */
    private static String downloadErrorText(Throwable e) {
        String msg = errorText(e);
        if (msg.startsWith("checksum mismatch")) {
            return "checksum mismatch — file deleted, press Check for updates to try again.";
        }
        return msg;
    }

    private void toast(String msg, int duration) {
        Toast.makeText(activity, msg, duration).show();
    }

    private void toastOnMain(String msg) {
        mainHandler.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            try {
                toast(msg, Toast.LENGTH_LONG);
            } catch (Throwable e) {
                // (R49) Este toast ES el reporte de un fallo ya atrapado
                // (chequeo o descarga): si el propio Toast tira — p. ej.
                // OutOfMemoryError al inflar su layout con el heap al
                // límite, justo después del fallo que se reporta — el
                // error escaparía del hilo UI y crashearía la app por
                // avisar de un fallo. Se registra y se sigue sin toast.
                Log.w(TAG, "Update toast failed: " + e);
            }
        });
    }
}
