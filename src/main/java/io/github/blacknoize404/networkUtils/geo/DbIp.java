package io.github.blacknoize404.networkUtils.geo;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;
import java.util.zip.GZIPInputStream;

/**
 * Las bases libres «Lite» de DB-IP (<a href="https://db-ip.com">db-ip.com</a>, licencia CC BY 4.0: quien
 * las muestre debe citarlas con {@link #ATTRIBUTION}). Se publican una vez al mes como CSV comprimidos:
 * <ul>
 *     <li>{@link Product#COUNTRY}: {@code inicio,fin,país}, unos 5 MB.</li>
 *     <li>{@link Product#CITY}: {@code inicio,fin,continente,país,región,ciudad,latitud,longitud}, unos 130 MB.</li>
 *     <li>{@link Product#ASN}: {@code inicio,fin,número,organización}, unos 10 MB.</li>
 * </ul>
 * {@link #download} baja la edición más reciente y anota cuál es en un archivo vecino ({@code .edition}),
 * para que {@link #isDue} sepa cuándo toca la del mes siguiente.
 */
public final class DbIp {

    /** La atribución que la licencia pide mostrar junto a los datos. */
    public static final String ATTRIBUTION = "IP Geolocation by DB-IP";
    public static final String ATTRIBUTION_URL = "https://db-ip.com";

    /** Las bases que se pueden bajar. */
    public enum Product {
        COUNTRY("country-lite"),
        CITY("city-lite"),
        ASN("asn-lite");

        private final String slug;

        Product(String slug) {
            this.slug = slug;
        }

        /** El nombre de archivo con el que se guarda: {@code dbip-city-lite.csv.gz}. */
        public String fileName() {
            return "dbip-" + slug + ".csv.gz";
        }

        /** La dirección de la edición de un mes. */
        public URI uri(YearMonth month) {
            return URI.create(String.format(Locale.ROOT, "https://download.db-ip.com/free/dbip-%s-%d-%02d.csv.gz",
                    slug, month.getYear(), month.getMonthValue()));
        }
    }

    private DbIp() {
    }

    /**
     * Las ediciones que se intentan bajar, de la más nueva a la más vieja: la del mes actual y la del anterior
     * (la del mes aparece en sus primeros días), sin las que no sean más nuevas que {@code newerThan}.
     */
    static List<YearMonth> candidates(YearMonth now, @Nullable YearMonth newerThan) {

        List<YearMonth> months = new ArrayList<>(2);
        for (YearMonth month = now; months.size() < 2 && !month.isBefore(now.minusMonths(1)); month = month.minusMonths(1)) {
            if (newerThan == null || month.isAfter(newerThan)) {
                months.add(month);
            }
        }
        return months;

    }

    /**
     * Baja la edición más reciente de {@code product} a {@code target}, pasando por un archivo temporal para no
     * dejar uno a medias, y anota la edición.
     *
     * @param newerThan solo se baja una edición posterior a esta (null: cualquiera)
     * @param progress  recibe los bytes bajados hasta el momento (puede ser null)
     * @return la edición bajada, o null si no hay ninguna más nueva que {@code newerThan}
     */
    public static @Nullable YearMonth download(Product product, Path target, @Nullable YearMonth newerThan,
                                               @Nullable LongConsumer progress) throws IOException, InterruptedException {

        // HttpURLConnection y no HttpClient: este abre un pipe de loopback que algunos entornos bloquean
        IOException last = null;
        boolean anyMissing = false;
        for (YearMonth month : candidates(YearMonth.now(), newerThan)) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            URI uri = product.uri(month);
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(60_000);
            connection.setInstanceFollowRedirects(true);
            int status = connection.getResponseCode();
            if (status != 200) {
                connection.disconnect();
                anyMissing |= status == 404;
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
            } catch (IOException | InterruptedException e) {
                Files.deleteIfExists(partial);
                throw e;
            } finally {
                connection.disconnect();
            }
            // Que de verdad sea un gzip legible antes de reemplazar la base anterior
            try (InputStream check = new GZIPInputStream(Files.newInputStream(partial))) {
                check.read();
            } catch (IOException e) {
                Files.deleteIfExists(partial);
                throw e;
            }
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(editionFile(target), month.toString(), StandardCharsets.US_ASCII);
            return month;
        }
        // Al actualizar, que la edición nueva aún no esté publicada no es un error
        if (newerThan != null && (last == null || anyMissing)) {
            return null;
        }
        throw last != null ? last : new IOException("No hay ediciones que bajar");

    }

    /**
     * La edición de una base bajada: la anotada por {@link #download} o, si no la hay (bases de versiones
     * anteriores), el mes de la fecha del archivo. Null si el archivo no existe.
     */
    public static @Nullable YearMonth edition(Path target) {

        try {
            Path edition = editionFile(target);
            if (Files.isRegularFile(edition)) {
                return YearMonth.parse(Files.readString(edition, StandardCharsets.US_ASCII).trim());
            }
        } catch (IOException | DateTimeParseException e) {
            // Se usa la fecha del archivo
        }
        try {
            Instant modified = Files.getLastModifiedTime(target).toInstant();
            return YearMonth.from(modified.atZone(ZoneId.systemDefault()));
        } catch (IOException e) {
            return null;
        }

    }

    /** Si una base bajada tiene una edición anterior al mes {@code now} (las que no se bajaron no tocan). */
    public static boolean isDue(Path target, YearMonth now) {

        if (!Files.isRegularFile(target)) {
            return false;
        }
        YearMonth edition = edition(target);
        return edition == null || edition.isBefore(now);

    }

    /** Dónde va el {@link IpRangeIndex} de una base bajada: {@code dbip-city-lite.csv.gz} → {@code dbip-city-lite.idx}. */
    public static Path indexFile(Path target) {

        String name = target.getFileName().toString();
        for (String suffix : new String[]{".csv.gz", ".gz", ".csv"}) {
            if (name.endsWith(suffix)) {
                name = name.substring(0, name.length() - suffix.length());
                break;
            }
        }
        return target.resolveSibling(name + ".idx");

    }

    private static Path editionFile(Path target) {
        return target.resolveSibling(target.getFileName() + ".edition");
    }

    /**
     * Separa una línea CSV por comas respetando las comillas ({@code "Washington, D.C."}) y las comillas
     * dobladas dentro de un campo.
     */
    static List<String> csvFields(String line) {

        List<String> fields = new ArrayList<>(8);
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                }
            } else if (c == ',' && !quoted) {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(c);
            }
        }
        fields.add(field.toString());
        return fields;

    }

}
