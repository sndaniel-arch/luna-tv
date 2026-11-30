package com.lunatv.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Diagnóstico de red (ronda 6): mide la conexión a Luna con números
 * reales para decidir con datos (¿servidor cerca o lejos? ¿DNS bien
 * asignado?). Solo mide y muestra:
 *
 * - No cambia cómo se conecta Luna: no toca el WebView, ni el juego,
 *   ni los ajustes del sistema (DNS, Wi-Fi, VPN).
 * - No pide permisos nuevos: usa INTERNET y ACCESS_NETWORK_STATE, que
 *   la app ya tiene (ver AndroidManifest).
 * - Corre entero en el hilo que llama (nunca el hilo UI) y se puede
 *   cancelar: el llamador pasa un BooleanSupplier; los pasos comprueban
 *   si deben parar entre ellos (transporte y DNS no se interrumpen).
 *
 * Qué mide (todo contra luna.amazon.com, el mismo host que carga la app):
 *  1. Transporte (Wi-Fi / Ethernet / VPN) y DNS en uso.
 *  2. Tiempo de resolución DNS + IPs resueltas.
 *  3. Región del borde web de Luna, por el nombre inverso (PTR) de la
 *     IP: los bordes CloudFront llevan el código IATA en el nombre
 *     (p. ej. "...iad12.r.cloudfront.net" = Virginia). Si no hay PTR,
 *     dice "no determinable"; si el código no está en la tabla, dice
 *     el borde con su código (no "no determinable", R28).
 *  4. Ping como RTT de conexión TCP al puerto 443 (5 muestras): ICMP
 *     no se puede usar sin root y suele estar bloqueado; el connect
 *     TCP es el sustituto estándar. Min/media/máx + jitter (diferencia
 *     media entre muestras consecutivas).
 *  5. Velocidad de bajada aproximada descargando la portada de Luna
 *     (tope 2 MB; 8 s de timeout por conexión y por lectura, no un
 *     tope total — R28; la ronda 12 ya corrigió lo mismo en el
 *     informe §30.2, pero este javadoc seguía diciendo "8 s" a secas):
 *     es hacia los servidores WEB de Luna. La cifra lleva "aprox."
 *     siempre que la descarga termine por EOF por debajo del tope
 *     (R37): la portada pesa ~27 KB y el tiempo lo dominan el
 *     handshake y el TTFB, no la transferencia.
 *
 * Qué NO mide (y el texto que devuelve lo dice así, en vez de
 * inventarlo):
 *  - La región del servidor del STREAM del juego: esa conexión la abre
 *    el JS de Luna por dentro y la app no la ve.
 *  - La latencia dentro del juego: solo Luna la conoce (su ABR).
 * La velocidad que mide es hacia la página web, no hacia el stream.
 */
final class NetworkDiagnostics {

    private static final String TAG = "LunaTV";
    private static final String LUNA_HOST = "luna.amazon.com";
    private static final String LUNA_URL = "https://luna.amazon.com/";
    private static final int RTT_SAMPLES = 5;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int SAMPLE_PAUSE_MS = 100;
    private static final int SPEED_TIMEOUT_MS = 8000;
    private static final long SPEED_MAX_BYTES = 2L * 1024 * 1024;
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    // Códigos IATA de borde CloudFront -> región. Solo identifica el
    // borde WEB (el que sirve luna.amazon.com). Los de EEUU son los que
    // importan para el usuario (no hay servidores de Luna en México);
    // el resto está para que un borde europeo no salga como "desconocido"
    // sin más, sino con su región real.
    private static final String[][] EDGE_REGIONS = {
            {"IAD", "Virginia, EEUU (us-east-1)"},
            {"CMH", "Ohio, EEUU (us-east-2)"},
            {"PDX", "Oregón, EEUU (us-west-2)"},
            {"DFW", "Dallas, EEUU"},
            {"SEA", "Seattle, EEUU"},
            {"LAX", "Los Ángeles, EEUU"},
            {"MIA", "Miami, EEUU"},
            {"ATL", "Atlanta, EEUU"},
            {"ORD", "Chicago, EEUU"},
            {"DEN", "Denver, EEUU"},
            {"PHX", "Phoenix, EEUU"},
            {"SFO", "San Francisco, EEUU"},
            {"JFK", "Nueva York, EEUU"},
            {"EWR", "Nueva York, EEUU"},
            {"BOS", "Boston, EEUU"},
            {"YUL", "Montreal, Canadá"},
            {"YYZ", "Toronto, Canadá"},
            {"LHR", "Londres, Reino Unido"},
            {"FRA", "Fráncfort, Alemania"},
            {"DUB", "Dublín, Irlanda"},
            {"CDG", "París, Francia"},
            {"AMS", "Ámsterdam, Países Bajos"},
            {"MAD", "Madrid, España"},
            {"GRU", "São Paulo, Brasil"},
            // (R121-3, corregido R122-1) CloudFront sí tiene un borde
            // WEB en México: Querétaro. El borde web no es el servidor
            // del juego — de Luna no hay en México, como dice el
            // comentario de arriba — pero es el que este diagnóstico
            // etiqueta, y desde México es el borde más probable. Sin
            // la fila QRO un PTR "...qro12.r.cloudfront.net" salía como
            // "borde CloudFront QRO (región no en la tabla)" en vez de
            // decir dónde está. Verificado (R122): la lista viva de
            // bordes CloudFront a 2026-11-29 solo trae México →
            // Querétaro (QRO50-P2/QRO51-P6/QRO53-P1) y la página de
            // infraestructura global de AWS lista Querétaro como la
            // única ubicación de borde en México. La fila MEX es
            // PREVENTIVA, no verificada: MEX es el IATA de Ciudad de
            // México y los códigos CloudFront son IATA, así que SI AWS
            // abriera un borde allí se llamaría MEX — pero hoy no hay
            // ningún POP MEX publicado, así que esa fila aún no ha
            // etiquetado nada real.
            {"QRO", "Querétaro, México"},
            {"MEX", "Ciudad de México, México"},
    };
    private static final Pattern CLOUDFRONT_EDGE =
            Pattern.compile("\\.([A-Za-z]{3})[0-9]+\\.r\\.cloudfront\\.net",
                    Pattern.CASE_INSENSITIVE);

    private NetworkDiagnostics() {
    }

    /**
     * Mide todo en el hilo que llama (nunca el hilo UI) y devuelve el
     * texto ya formateado para mostrar. Cada paso que falla se anota y
     * los demás siguen: un fallo de DNS no borra el tipo de conexión.
     * Si isCancelled se pone a true a mitad, devuelve lo medido hasta
     * ahí con "Medición cancelada." y el pie de honestidad.
     */
    static String measure(Context context, BooleanSupplier isCancelled) {
        StringBuilder out = new StringBuilder();
        out.append("Diagnóstico de red — luna.amazon.com\n\n");

        // Transporte y DNS en uso (todo con null-checks: sin red activa
        // getActiveNetwork/getLinkProperties devuelven null).
        appendTransport(context, out);

        // Una descarga de actualización en curso roba ancho de banda y
        // falsea la velocidad: avisar en vez de medir mal (R6).
        if (UpdateChecker.isDownloadInProgress()) {
            out.append("AVISO: hay una descarga de actualización en curso;\n"
                    + "la velocidad medida saldrá baja. Mide de nuevo\n"
                    + "cuando termine.\n\n");
        }

        // 1. DNS.
        InetAddress[] addrs = null;
        long dnsMs = -1;
        try {
            long t0 = System.nanoTime();
            addrs = InetAddress.getAllByName(LUNA_HOST);
            dnsMs = (System.nanoTime() - t0) / 1_000_000;
        } catch (UnknownHostException e) {
            out.append("DNS: FALLO — no se pudo resolver luna.amazon.com");
            if (e.getMessage() != null) {
                out.append(" (").append(e.getMessage()).append(")");
            }
            out.append("\nSin DNS no se puede medir nada más.\n");
            appendFooter(out);
            return out.toString();
        }
        List<String> ipTexts = new ArrayList<>();
        for (InetAddress a : addrs) {
            ipTexts.add(a.getHostAddress());
        }
        out.append("DNS: ").append(dnsMs).append(" ms — ")
                .append(join(ipTexts, ", ")).append("\n");
        if (cancelled(isCancelled)) {
            return finishCancelled(out);
        }

        // 2. Región del borde web (nombre inverso de la IP).
        String edge = findEdgeRegion(addrs, isCancelled);
        out.append("Servidor web: ").append(edge).append("\n");
        if (cancelled(isCancelled)) {
            return finishCancelled(out);
        }

        // 3. Ping (RTT TCP :443) + jitter.
        InetAddress target = pickTarget(addrs);
        List<Long> samples = new ArrayList<>();
        for (int i = 0; i < RTT_SAMPLES; i++) {
            if (cancelled(isCancelled)) {
                return finishCancelled(out);
            }
            long rtt = tcpConnectMs(target);
            if (rtt >= 0) {
                samples.add(rtt);
            }
            if (i + 1 < RTT_SAMPLES) {
                sleep(SAMPLE_PAUSE_MS);
            }
        }
        if (samples.isEmpty()) {
            out.append("Ping (TCP :443): sin respuesta — no se pudo conectar\n"
                    + "a ").append(target.getHostAddress()).append(":443\n");
            appendFooter(out);
            return out.toString();
        }
        long min = samples.get(0);
        long max = samples.get(0);
        long sum = 0;
        for (long s : samples) {
            if (s < min) min = s;
            if (s > max) max = s;
            sum += s;
        }
        double avg = sum / (double) samples.size();
        double jitter = 0;
        if (samples.size() > 1) {
            double diffSum = 0;
            for (int i = 1; i < samples.size(); i++) {
                diffSum += Math.abs(samples.get(i) - samples.get(i - 1));
            }
            jitter = diffSum / (samples.size() - 1);
        }
        out.append(String.format(Locale.US,
                "Ping (TCP :443): mín %d ms, media %.0f ms, máx %d ms "
                        + "(%d %s)\n",
                min, avg, max, samples.size(),
                // (R64) Singular con 1 muestra: el formato viejo decía
                // "(1 muestras)" — con 4 de 5 conexiones fallidas (red
                // muy inestable, justo cuando el usuario está leyendo
                // el diagnóstico) el texto salía mal en español.
                samples.size() == 1 ? "muestra" : "muestras"));
        if (samples.size() > 1) {
            out.append(String.format(Locale.US, "Jitter: %.0f ms\n", jitter));
        } else {
            // (R65) Con 1 sola muestra el jitter NO es 0: no hay pares
            // consecutivos y el 0 de arriba es el valor inicial, no una
            // medida — "Jitter: 0 ms" leía como una conexión
            // perfectamente estable justo cuando la red está tan mal que
            // solo respondió 1 de 5 (misma familia que R64-1, que
            // arregló la línea del ping para ese mismo caso). Se dice
            // que no se puede medir, como el resto del diagnóstico
            // ("no medible", "no determinable", "sin respuesta").
            out.append("Jitter: no medible (1 muestra)\n");
        }
        if (cancelled(isCancelled)) {
            return finishCancelled(out);
        }

        // 4. Velocidad de bajada aproximada (portada de Luna).
        appendSpeed(out, isCancelled);
        // (R121-1) La cancelación también se comprueba DESPUÉS de la
        // velocidad: appendSpeed ya escribe "Descarga: cancelada" y
        // vuelve, pero sin este chequeo measure() seguía con el pie y
        // devolvía el resultado como si la medición hubiera terminado
        // — el único camino que no pasaba por finishCancelled y no
        // llevaba "Medición cancelada.", contra lo que promete el
        // javadoc de measure(). Los otros tres pasos (DNS, borde, ping)
        // ya lo comprobaban después de correr.
        if (cancelled(isCancelled)) {
            return finishCancelled(out);
        }

        appendFooter(out);
        return out.toString();
    }

    private static void appendTransport(Context context, StringBuilder out) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                out.append("Conexión: no se pudo comprobar\n");
                // (R109-1) La línea de DNS también va aquí: este retorno
                // temprano se la saltaba, como los otros dos de abajo —
                // el mismo hueco que R57 cerró para props sin DNS (una
                // línea que falta se lee como "no se mide", no como
                // "no se pudo determinar").
                out.append("DNS en uso: no disponible\n");
                return;
            }
            Network network = cm.getActiveNetwork();
            if (network == null) {
                out.append("Conexión: sin red activa\n");
                // (R109-1) Igual que arriba: sin red no hay DNS en uso
                // y la línea debe decirlo en vez de no aparecer.
                out.append("DNS en uso: no disponible\n");
                return;
            }
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null) {
                out.append("Conexión: activa (sin detalles)\n");
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                // (R28) La VPN va PRIMERO, no después de Wi-Fi/Ethernet:
                // Android mezcla las capacidades de la red subyacente en
                // las de la red VPN (applyUnderlyingCapabilities en AOSP),
                // así que una VPN sobre Wi-Fi trae TRANSPORT_VPN Y
                // TRANSPORT_WIFI a la vez — con el orden viejo salía
                // "Wi-Fi" y la VPN era invisible, justo lo que este
                // diagnóstico existe para comparar (con/sin VPN). La
                // premisa de la ronda 18 ("la red de una VPN trae solo
                // TRANSPORT_VPN") era falsa: si lo fuera, no existiría
                // NET_CAPABILITY_NOT_VPN para distinguirlas.
                out.append("Conexión: VPN\n");
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                out.append("Conexión: cable Ethernet\n");
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                out.append("Conexión: Wi-Fi\n");
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                out.append("Conexión: datos móviles\n");
            } else {
                out.append("Conexión: activa (transporte desconocido)\n");
            }
            LinkProperties props = cm.getLinkProperties(network);
            if (props != null && !props.getDnsServers().isEmpty()) {
                List<String> dns = new ArrayList<>();
                for (InetAddress d : props.getDnsServers()) {
                    dns.add(d.getHostAddress());
                }
                out.append("DNS en uso: ").append(join(dns, ", ")).append("\n");
            } else {
                // (R57) La rama que faltaba: sin este else, cuando no se
                // podía saber el DNS en uso (props null o lista vacía)
                // la línea simplemente no aparecía y el usuario no sabía
                // si el diagnóstico no la muestra o no pudo
                // determinarla — el único estado sin texto explícito de
                // todo el diagnóstico (misma familia que R8-4: los null
                // se dicen "no disponible", no se omiten).
                out.append("DNS en uso: no disponible\n");
            }
        } catch (Exception e) {
            // El diagnóstico nunca debe romper la app por un fallo al
            // leer el estado de red.
            // (R37) errorText, no e.getMessage() a secas: una
            // excepción sin mensaje dejaba el log en "failed: null"
            // (misma familia que R7-2, que lo arregló en los toasts,
            // y que el propio errorText de appendSpeed).
            Log.w(TAG, "Network diagnostics transport check failed: "
                    + errorText(e));
            out.append("Conexión: no se pudo comprobar\n");
            // (R109-1) La línea de DNS también va aquí: el catch se la
            // saltaba igual que los dos retornos de arriba.
            out.append("DNS en uso: no disponible\n");
        }
    }

    private static void appendSpeed(StringBuilder out,
                                    BooleanSupplier isCancelled) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            long t0 = System.nanoTime();
            conn = (HttpURLConnection) new URL(LUNA_URL).openConnection();
            conn.setConnectTimeout(SPEED_TIMEOUT_MS);
            conn.setReadTimeout(SPEED_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", DESKTOP_UA);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                out.append("Descarga: no medible (HTTP ").append(code)
                        .append(")\n");
                return;
            }
            in = conn.getInputStream();
            byte[] buf = new byte[8192];
            long bytes = 0;
            int n;
            while (bytes < SPEED_MAX_BYTES
                    && (n = in.read(buf)) != -1) {
                bytes += n;
                if (cancelled(isCancelled)) {
                    out.append("Descarga: cancelada\n");
                    return;
                }
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            if (elapsedMs <= 0) elapsedMs = 1;
            double mbps = bytes * 8.0 / elapsedMs / 1000.0;
            out.append(String.format(Locale.US,
                    "Descarga: %.1f Mbps (%d KB en %.1f s",
                    mbps, bytes / 1024, elapsedMs / 1000.0));
            // Una descarga muy corta no da para estimar bien: el número
            // es un suelo, no una medida precisa. La condición no es
            // solo el tiempo (R37): la portada pesa ~27 KB, muy por
            // debajo del tope de 2 MB, así que la descarga siempre
            // termina por EOF y el tiempo lo dominan el DNS, el
            // connect, el TLS y el TTFB, no la transferencia — con
            // handshake + TTFB >= 1 s la guarda vieja (solo tiempo)
            // no saltaba y la cifra salía sin "aprox." aunque fuera
            // puro handshake (medido en vivo con curl, mismo UA:
            // 26.967 bytes en 1,08 s y en 1,29 s -> 0,2 Mbps en ambos
            // casos). Mover t0 a después de los headers no lo
            // arregla: con 27 KB el tiempo de lectura es de pocos ms
            // y el redondeo a ms daría cifras absurdas al otro lado.
            // La condición es por bytes (la guarda de tiempo se conserva: elapsedMs < 1000 también
            // marca "aprox."): si no se llegó al tope, no hubo transferencia sostenida que medir.
            if (elapsedMs < 1000 || bytes < SPEED_MAX_BYTES) {
                out.append(", aprox.");
            }
            out.append(")\n");
        } catch (Exception e) {
            out.append("Descarga: no medible (").append(errorText(e))
                    .append(")\n");
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // Cerrar no puede fallar la medición.
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** Región del borde web por el nombre inverso (PTR) de la IP. */
    private static String findEdgeRegion(InetAddress[] addrs,
                                         BooleanSupplier isCancelled) {
        for (InetAddress addr : addrs) {
            // (R68) La cancelación también se comprueba ENTRE
            // direcciones, no solo antes y después del paso: cada
            // reverseHostname es una consulta inversa al resolver del
            // sistema y con varias IPs y un resolver lento el bucle
            // seguía midiendo tras cancelar. La consulta en curso no
            // se puede interrumpir (no hay API con timeout para el
            // resolver), pero las siguientes sí se saltan; el valor
            // que se devuelve al cancelar es el mismo "no
            // determinable" de no haber PTR, y measure() lo marca
            // como cancelado justo después.
            if (cancelled(isCancelled)) {
                return "no determinable (sin nombre inverso útil)";
            }
            String reverse = reverseHostname(addr);
            if (reverse == null) continue;
            Matcher m = CLOUDFRONT_EDGE.matcher(reverse);
            if (m.find()) {
                String code = m.group(1).toUpperCase(Locale.US);
                for (String[] row : EDGE_REGIONS) {
                    if (row[0].equals(code)) {
                        return row[1] + " (borde " + code.toLowerCase(Locale.US)
                                + ")";
                    }
                }
                return "borde CloudFront " + code + " (región no en la tabla)";
            }
            Log.d(TAG, "Network diagnostics reverse hostname: " + reverse);
        }
        return "no determinable (sin nombre inverso útil)";
    }

    /** Nombre inverso (PTR) de una IP; null si no hay o falla. Se hace
     * con getByAddress para forzar la consulta inversa: una dirección
     * creada por getAllByName ya lleva el nombre original y getHostName
     * lo devolvería sin consultar nada. */
    private static String reverseHostname(InetAddress addr) {
        try {
            InetAddress raw = InetAddress.getByAddress(addr.getAddress());
            String name = raw.getHostName();
            if (name == null || name.equals(raw.getHostAddress())) {
                return null;
            }
            return name;
        } catch (Exception e) {
            return null;
        }
    }

    /** Prefiere IPv4 (el camino habitual a Luna); si solo hay IPv6, esa. */
    private static InetAddress pickTarget(InetAddress[] addrs) {
        for (InetAddress a : addrs) {
            if (a instanceof Inet4Address) return a;
        }
        return addrs[0];
    }

    /** Un RTT de conexión TCP al puerto 443; -1 si no conecta. */
    private static long tcpConnectMs(InetAddress target) {
        // (R121-2) El Socket se crea DENTRO del try, no fuera: antes
        // `new Socket()` vivía fuera y si el constructor tiraba (sin
        // descriptores libres, p. ej.) la excepción escapaba de
        // measure() en vez de devolver -1 como promete este método —
        // el único constructor sin red de todo el paso del ping fuera
        // de un try. El finally ya cerraba siempre; ahora además
        // tolera el null si el constructor fue lo que falló.
        Socket socket = null;
        try {
            socket = new Socket();
            long t0 = System.nanoTime();
            socket.connect(new InetSocketAddress(target, 443),
                    CONNECT_TIMEOUT_MS);
            return (System.nanoTime() - t0) / 1_000_000;
        } catch (Exception e) {
            return -1;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Cerrar no puede fallar la medición.
                }
            }
        }
    }

    private static void appendFooter(StringBuilder out) {
        out.append("\nEsto mide la conexión a la PÁGINA de Luna, no al\n"
                + "servidor del juego (ese lo abre Luna por dentro y\n"
                + "la app no lo ve). Para comparar DNS: cambia el DNS\n"
                + "en Ajustes de red de la TV y vuelve a medir. Si el\n"
                + "servidor web sale lejos (Oregón, Europa), prueba el\n"
                + "DNS de tu compañía o 8.8.8.8. El ping del juego no\n"
                + "baja de ~50 ms desde México por la distancia.");
    }

    private static boolean cancelled(BooleanSupplier isCancelled) {
        return isCancelled != null && isCancelled.getAsBoolean();
    }

    private static String finishCancelled(StringBuilder out) {
        out.append("\nMedición cancelada.\n");
        // El pie de honestidad también va en el resultado cancelado
        // (R10): sin él, los números parciales se leen sin saber que
        // miden la página, no el servidor del juego.
        appendFooter(out);
        return out.toString();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String join(List<String> items, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    /** Mensaje de error sin "null": algunas excepciones no llevan
     * mensaje y el texto decía "no medible (null)" (misma familia
     * que R7-2, que lo arregló en los toasts). */
    private static String errorText(Exception e) {
        String msg = e.getMessage();
        return msg != null ? msg : e.getClass().getSimpleName();
    }
}
