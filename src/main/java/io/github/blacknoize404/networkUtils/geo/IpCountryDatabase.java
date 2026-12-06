package io.github.blacknoize404.networkUtils.geo;

import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.LongConsumer;
import java.util.zip.GZIPInputStream;

/**
 * El país de una dirección IP, con la base libre «IP to Country Lite» de DB-IP
 * (<a href="https://db-ip.com">db-ip.com</a>, licencia CC BY 4.0: quien la muestre debe citarla).
 * <p>
 * El archivo es un CSV comprimido ({@code inicio,fin,país}) de unos 5 MB que se publica cada mes;
 * {@link #download} lo baja y {@link #load} lo lee en memoria (rangos ordenados y búsqueda binaria,
 * unos 20 MB para IPv4 e IPv6).
 */
public final class IpCountryDatabase {

    /** La atribución que la licencia pide mostrar junto a los datos. */
    public static final String ATTRIBUTION = "IP Geolocation by DB-IP";
    public static final String ATTRIBUTION_URL = "https://db-ip.com";

    private static final String URL_PATTERN = "https://download.db-ip.com/free/dbip-country-lite-%d-%02d.csv.gz";

    // IPv4: rangos como enteros sin signo en long
    private final long[] v4Start;
    private final long[] v4End;
    private final String[] v4Country;
    // IPv6: cada dirección como dos long (alto y bajo) comparados sin signo
    private final long[] v6StartHi, v6StartLo, v6EndHi, v6EndLo;
    private final String[] v6Country;

    private IpCountryDatabase(long[] v4Start, long[] v4End, String[] v4Country,
                              long[] v6StartHi, long[] v6StartLo, long[] v6EndHi, long[] v6EndLo, String[] v6Country) {
        this.v4Start = v4Start;
        this.v4End = v4End;
        this.v4Country = v4Country;
        this.v6StartHi = v6StartHi;
        this.v6StartLo = v6StartLo;
        this.v6EndHi = v6EndHi;
        this.v6EndLo = v6EndLo;
        this.v6Country = v6Country;
    }

    /** Cuántos rangos hay cargados. */
    public int size() {
        return v4Start.length + v6StartHi.length;
    }

    /**
     * Baja la base del mes (o la del mes anterior si la de este todavía no está) a {@code target},
     * pasando por un archivo temporal para no dejar uno a medias.
     *
     * @param progress recibe los bytes bajados hasta el momento (puede ser null)
     */
    public static void download(Path target, @Nullable LongConsumer progress) throws IOException, InterruptedException {

        // HttpURLConnection y no HttpClient: este abre un pipe de loopback que algunos entornos bloquean
        YearMonth month = YearMonth.now();
        IOException last = null;
        for (int i = 0; i < 2; i++, month = month.minusMonths(1)) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            URI uri = URI.create(String.format(Locale.ROOT, URL_PATTERN, month.getYear(), month.getMonthValue()));
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(60_000);
            connection.setInstanceFollowRedirects(true);
            int status = connection.getResponseCode();
            if (status != 200) {
                connection.disconnect();
                last = new IOException("HTTP " + status + " " + uri);
                continue;
            }
            Files.createDirectories(target.toAbsolutePath().getParent());
            Path partial = target.resolveSibling(target.getFileName() + ".part");
            try (InputStream in = connection.getInputStream(); var out = Files.newOutputStream(partial)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int n;
                while ((n = in.read(buffer)) > 0) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    out.write(buffer, 0, n);
                    total += n;
                    if (progress != null) progress.accept(total);
                }
            } finally {
                connection.disconnect();
            }
            // Que de verdad sea un gzip legible antes de reemplazar la base anterior
            try (InputStream check = new GZIPInputStream(Files.newInputStream(partial))) {
                check.read();
            }
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        throw last;

    }

    /** Lee una base bajada con {@link #download} ({@code .csv.gz}) o un CSV sin comprimir. */
    public static IpCountryDatabase load(Path file) throws IOException {

        try (InputStream raw = Files.newInputStream(file)) {
            InputStream in = file.getFileName().toString().endsWith(".gz") ? new GZIPInputStream(raw, 64 * 1024) : raw;
            return parse(new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII)));
        }

    }

    /** Lee el CSV {@code inicio,fin,país} (con o sin comillas). Las líneas que no se entienden se saltan. */
    public static IpCountryDatabase parse(BufferedReader reader) throws IOException {

        LongList s4 = new LongList(), e4 = new LongList();
        LongList s6h = new LongList(), s6l = new LongList(), e6h = new LongList(), e6l = new LongList();
        StringList c4 = new StringList(), c6 = new StringList();
        String line;
        while ((line = reader.readLine()) != null) {
            String[] fields = line.replace("\"", "").split(",");
            if (fields.length < 3) continue;
            byte[] start = parseAddress(fields[0].trim());
            byte[] end = parseAddress(fields[1].trim());
            if (start == null || end == null || start.length != end.length) continue;
            String country = fields[2].trim().toUpperCase(Locale.ROOT).intern();
            if (start.length == 4) {
                s4.add(v4(start));
                e4.add(v4(end));
                c4.add(country);
            } else {
                s6h.add(high(start));
                s6l.add(low(start));
                e6h.add(high(end));
                e6l.add(low(end));
                c6.add(country);
            }
        }
        // El archivo viene ordenado; aun así se comprueba para que la búsqueda binaria sea válida
        return new IpCountryDatabase(s4.toArray(), e4.toArray(), c4.toArray(),
                s6h.toArray(), s6l.toArray(), e6h.toArray(), e6l.toArray(), c6.toArray()).checkedSorted();

    }

    private IpCountryDatabase checkedSorted() {

        for (int i = 1; i < v4Start.length; i++) {
            if (v4Start[i] < v4Start[i - 1]) throw new IllegalArgumentException("La base IPv4 no está ordenada");
        }
        for (int i = 1; i < v6StartHi.length; i++) {
            if (compare(v6StartHi[i], v6StartLo[i], v6StartHi[i - 1], v6StartLo[i - 1]) < 0)
                throw new IllegalArgumentException("La base IPv6 no está ordenada");
        }
        return this;

    }

    /**
     * El código ISO 3166 de dos letras del país de {@code address} ({@code ES}, {@code US}…), o null
     * si no está en la base o no es una dirección (privadas y reservadas suelen venir como {@code ZZ}, que
     * también se devuelve como null).
     */
    public @Nullable String country(String address) {

        byte[] bytes = parseAddress(address);
        if (bytes == null) return null;
        // IPv4 mapeada en IPv6 (::ffff:a.b.c.d): se busca como IPv4
        if (bytes.length == 16 && isMapped(bytes)) {
            bytes = Arrays.copyOfRange(bytes, 12, 16);
        }
        String code;
        if (bytes.length == 4) {
            long ip = v4(bytes);
            int i = floor(v4Start, ip);
            code = i >= 0 && ip <= v4End[i] ? v4Country[i] : null;
        } else {
            long hi = high(bytes), lo = low(bytes);
            int left = 0, right = v6StartHi.length - 1, found = -1;
            while (left <= right) {
                int mid = (left + right) >>> 1;
                if (compare(v6StartHi[mid], v6StartLo[mid], hi, lo) <= 0) {
                    found = mid;
                    left = mid + 1;
                } else {
                    right = mid - 1;
                }
            }
            code = found >= 0 && compare(hi, lo, v6EndHi[found], v6EndLo[found]) <= 0 ? v6Country[found] : null;
        }
        return code == null || code.equals("ZZ") || code.length() != 2 ? null : code;

    }

    /** El nombre del país de un código ISO en el idioma indicado ({@code ES} → «España»). */
    public static String countryName(String code, Locale locale) {
        return Locale.of("", code).getDisplayCountry(locale);
    }

    private static int floor(long[] starts, long key) {

        int i = Arrays.binarySearch(starts, key);
        return i >= 0 ? i : -i - 2;

    }

    private static int compare(long hiA, long loA, long hiB, long loB) {
        int c = Long.compareUnsigned(hiA, hiB);
        return c != 0 ? c : Long.compareUnsigned(loA, loB);
    }

    private static boolean isMapped(byte[] b) {
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    private static long v4(byte[] b) {
        return ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
    }

    private static long high(byte[] b) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[i] & 0xFFL);
        return v;
    }

    private static long low(byte[] b) {
        long v = 0;
        for (int i = 8; i < 16; i++) v = (v << 8) | (b[i] & 0xFFL);
        return v;
    }

    /**
     * Una dirección literal IPv4 o IPv6 en bytes, sin tocar el DNS ({@code InetAddress.getByName} resolvería
     * nombres). Null si no es una dirección.
     */
    static byte @Nullable [] parseAddress(String text) {

        if (text == null || text.isEmpty()) return null;
        int scope = text.indexOf('%');
        if (scope >= 0) text = text.substring(0, scope);
        if (text.indexOf(':') < 0) {
            return parseV4(text);
        }
        // IPv6, quizá con una IPv4 al final (::ffff:1.2.3.4)
        byte[] tail = null;
        int lastColon = text.lastIndexOf(':');
        if (text.indexOf('.', lastColon) >= 0) {
            tail = parseV4(text.substring(lastColon + 1));
            if (tail == null) return null;
            text = text.substring(0, lastColon + 1) + "0:0";
        }
        String[] halves = text.split("::", -1);
        if (halves.length > 2) return null;
        String[] head = halves[0].isEmpty() ? new String[0] : halves[0].split(":");
        String[] rest = halves.length == 2 && !halves[1].isEmpty() ? halves[1].split(":") : new String[0];
        if (halves.length == 1 && head.length != 8) return null;
        if (head.length + rest.length > (halves.length == 2 ? 7 : 8)) return null;
        int[] groups = new int[8];
        try {
            for (int i = 0; i < head.length; i++) groups[i] = group(head[i]);
            for (int i = 0; i < rest.length; i++) groups[8 - rest.length + i] = group(rest[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        byte[] bytes = new byte[16];
        for (int i = 0; i < 8; i++) {
            bytes[2 * i] = (byte) (groups[i] >> 8);
            bytes[2 * i + 1] = (byte) groups[i];
        }
        if (tail != null) System.arraycopy(tail, 0, bytes, 12, 4);
        return bytes;

    }

    private static int group(String hex) {
        if (hex.isEmpty() || hex.length() > 4) throw new NumberFormatException(hex);
        return Integer.parseInt(hex, 16);
    }

    private static byte @Nullable [] parseV4(String text) {

        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return null;
            for (char c : parts[i].toCharArray()) if (c < '0' || c > '9') return null;
            int v = Integer.parseInt(parts[i]);
            if (v > 255) return null;
            bytes[i] = (byte) v;
        }
        return bytes;

    }

    private static final class LongList {
        private long[] data = new long[1024];
        private int size;

        void add(long v) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = v;
        }

        long[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    private static final class StringList {
        private String[] data = new String[1024];
        private int size;

        void add(String v) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = v;
        }

        String[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

}
