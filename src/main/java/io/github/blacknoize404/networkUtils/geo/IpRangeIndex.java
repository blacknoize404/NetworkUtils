package io.github.blacknoize404.networkUtils.geo;

import org.jetbrains.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;

/**
 * Un índice binario compacto de rangos de direcciones IP con una etiqueta de texto cada uno, para las bases
 * grandes de DB-IP (la de ciudades tiene millones de rangos: cargarla como objetos ocuparía cientos de MB).
 * <p>
 * El CSV se lee una sola vez y se convierte en un archivo con los rangos ordenados en registros de tamaño
 * fijo y las etiquetas sin repetir; después ese archivo se proyecta en memoria ({@link FileChannel#map}) y
 * cada búsqueda es binaria sobre él, sin ocupar el montón de Java. Los rangos contiguos con la misma
 * etiqueta se funden. El índice guarda el tamaño y la fecha del CSV del que salió y se reconstruye solo
 * cuando este cambia.
 * <p>
 * Formato (big endian): cabecera de 40 bytes ({@code PMGEIDX1}, tamaño y fecha del origen, número de rangos
 * IPv4, IPv6 y de etiquetas, reservado), rangos IPv4 ({@code inicio, fin, etiqueta} en int), rangos IPv6
 * ({@code inicio alto, inicio bajo, fin alto, fin bajo} en long y la etiqueta en int), los desplazamientos
 * de las etiquetas (int, uno más que etiquetas) y el texto UTF-8 de las etiquetas.
 * <p>
 * Una instancia admite búsquedas desde cualquier hilo hasta que se cierra; cerrarla mientras otro hilo
 * busca no es seguro. En Windows el índice proyectado no se puede reemplazar: hay que cerrarlo antes de
 * reconstruirlo.
 */
public final class IpRangeIndex implements AutoCloseable {

    private static final long MAGIC = 0x504D474549445831L; // "PMGEIDX1"
    private static final int HEADER = 40;
    private static final int V4_RECORD = 12;
    private static final int V6_RECORD = 36;
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

    private final Arena arena;
    private final MemorySegment data;
    private final int v4Count, v6Count, labelCount;
    private final long v4Base, v6Base, offsetsBase, textBase;

    private IpRangeIndex(Arena arena, MemorySegment data) throws IOException {

        this.arena = arena;
        this.data = data;
        if (data.byteSize() < HEADER || data.get(LONG, 0) != MAGIC) {
            throw new IOException("No es un índice de rangos IP");
        }
        v4Count = data.get(INT, 24);
        v6Count = data.get(INT, 28);
        labelCount = data.get(INT, 32);
        v4Base = HEADER;
        v6Base = v4Base + (long) v4Count * V4_RECORD;
        offsetsBase = v6Base + (long) v6Count * V6_RECORD;
        textBase = offsetsBase + (labelCount + 1L) * 4;
        if (v4Count < 0 || v6Count < 0 || labelCount < 0 || textBase > data.byteSize()
                || textBase + data.get(INT, offsetsBase + labelCount * 4L) > data.byteSize()) {
            throw new IOException("Índice de rangos IP dañado");
        }

    }

    /**
     * Abre el índice de {@code source} (un CSV de DB-IP, comprimido o no), construyéndolo antes en
     * {@code index} si no existe o salió de otra versión del CSV.
     *
     * @param label la etiqueta de cada fila a partir de sus campos (el primero y el segundo son el rango);
     *              null para saltarse la fila
     */
    public static IpRangeIndex open(Path source, Path index, Function<List<String>, @Nullable String> label) throws IOException {

        if (!isCurrent(source, index)) {
            build(source, index, label);
        }
        return map(index);

    }

    /** Si {@code index} existe y salió de esta versión de {@code source}. */
    public static boolean isCurrent(Path source, Path index) {

        if (!Files.isRegularFile(index) || !Files.isRegularFile(source)) {
            return false;
        }
        try (InputStream in = Files.newInputStream(index)) {
            byte[] header = in.readNBytes(24);
            if (header.length < 24) {
                return false;
            }
            var buffer = java.nio.ByteBuffer.wrap(header);
            return buffer.getLong(0) == MAGIC && buffer.getLong(8) == Files.size(source)
                    && buffer.getLong(16) == Files.getLastModifiedTime(source).toMillis();
        } catch (IOException e) {
            return false;
        }

    }

    /** Proyecta un índice ya construido. */
    public static IpRangeIndex map(Path index) throws IOException {

        Arena arena = Arena.ofShared();
        try (FileChannel channel = FileChannel.open(index, StandardOpenOption.READ)) {
            MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
            return new IpRangeIndex(arena, segment);
        } catch (IOException | RuntimeException e) {
            arena.close();
            throw e;
        }

    }

    /** Construye el índice de {@code source} en {@code index} (pasando por un temporal). */
    public static void build(Path source, Path index, Function<List<String>, @Nullable String> label) throws IOException {

        try (InputStream raw = new BufferedInputStream(Files.newInputStream(source), 64 * 1024)) {
            InputStream in = source.getFileName().toString().endsWith(".gz") ? new GZIPInputStream(raw, 64 * 1024) : raw;
            build(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 64 * 1024), index, label,
                    Files.size(source), Files.getLastModifiedTime(source).toMillis());
        }

    }

    /**
     * Construye el índice a partir de las líneas de un CSV. Los rangos deben venir ordenados (los de DB-IP lo
     * están); los que no, o las líneas que no se entienden, se saltan.
     */
    public static void build(BufferedReader csv, Path index, Function<List<String>, @Nullable String> label,
                             long sourceSize, long sourceModified) throws IOException {

        Path parent = index.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path v4File = Files.createTempFile(parent, "v4-", ".tmp");
        Path v6File = Files.createTempFile(parent, "v6-", ".tmp");
        Path partial = index.resolveSibling(index.getFileName() + ".part");
        try {
            Map<String, Integer> ids = new HashMap<>();
            List<String> labels = new ArrayList<>();
            int v4Count = 0, v6Count = 0;
            try (DataOutputStream v4 = data(v4File); DataOutputStream v6 = data(v6File)) {
                // El rango pendiente de cada familia, que se alarga mientras la etiqueta se repita y sea contiguo
                long p4Start = 0, p4End = -1;
                int p4Label = -1;
                long p6StartHi = 0, p6StartLo = 0, p6EndHi = 0, p6EndLo = 0;
                int p6Label = -1;
                String line;
                while ((line = csv.readLine()) != null) {
                    List<String> fields = DbIp.csvFields(line);
                    if (fields.size() < 3) continue;
                    byte[] start = IpCountryDatabase.parseAddress(fields.get(0).trim());
                    byte[] end = IpCountryDatabase.parseAddress(fields.get(1).trim());
                    if (start == null || end == null || start.length != end.length) continue;
                    String text = label.apply(fields);
                    if (text == null) continue;
                    Integer id = ids.get(text);
                    if (id == null) {
                        id = labels.size();
                        ids.put(text, id);
                        labels.add(text);
                    }
                    if (start.length == 4) {
                        long s = v4(start), e = v4(end);
                        if (s <= p4End || e < s) continue;
                        if (p4Label == id && s == p4End + 1) {
                            p4End = e;
                            continue;
                        }
                        if (p4Label >= 0) {
                            v4.writeInt((int) p4Start);
                            v4.writeInt((int) p4End);
                            v4.writeInt(p4Label);
                            v4Count++;
                        }
                        p4Start = s;
                        p4End = e;
                        p4Label = id;
                    } else {
                        long sHi = high(start), sLo = low(start), eHi = high(end), eLo = low(end);
                        if (p6Label >= 0 && compare(sHi, sLo, p6EndHi, p6EndLo) <= 0) continue;
                        if (compare(eHi, eLo, sHi, sLo) < 0) continue;
                        boolean contiguous = p6EndLo == -1L ? sLo == 0 && sHi == p6EndHi + 1 : sHi == p6EndHi && sLo == p6EndLo + 1;
                        if (p6Label == id && contiguous) {
                            p6EndHi = eHi;
                            p6EndLo = eLo;
                            continue;
                        }
                        if (p6Label >= 0) {
                            writeV6(v6, p6StartHi, p6StartLo, p6EndHi, p6EndLo, p6Label);
                            v6Count++;
                        }
                        p6StartHi = sHi;
                        p6StartLo = sLo;
                        p6EndHi = eHi;
                        p6EndLo = eLo;
                        p6Label = id;
                    }
                }
                if (p4Label >= 0) {
                    v4.writeInt((int) p4Start);
                    v4.writeInt((int) p4End);
                    v4.writeInt(p4Label);
                    v4Count++;
                }
                if (p6Label >= 0) {
                    writeV6(v6, p6StartHi, p6StartLo, p6EndHi, p6EndLo, p6Label);
                    v6Count++;
                }
            }
            try (DataOutputStream out = data(partial)) {
                out.writeLong(MAGIC);
                out.writeLong(sourceSize);
                out.writeLong(sourceModified);
                out.writeInt(v4Count);
                out.writeInt(v6Count);
                out.writeInt(labels.size());
                out.writeInt(0);
                Files.copy(v4File, out);
                Files.copy(v6File, out);
                byte[][] texts = new byte[labels.size()][];
                int offset = 0;
                for (int i = 0; i < texts.length; i++) {
                    texts[i] = labels.get(i).getBytes(StandardCharsets.UTF_8);
                    out.writeInt(offset);
                    offset += texts[i].length;
                }
                out.writeInt(offset);
                for (byte[] text : texts) {
                    out.write(text);
                }
            }
            Files.move(partial, index, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(v4File);
            Files.deleteIfExists(v6File);
            Files.deleteIfExists(partial);
        }

    }

    private static DataOutputStream data(Path file) throws IOException {
        OutputStream out = Files.newOutputStream(file);
        return new DataOutputStream(new BufferedOutputStream(out, 64 * 1024));
    }

    private static void writeV6(DataOutputStream out, long sHi, long sLo, long eHi, long eLo, int label) throws IOException {
        out.writeLong(sHi);
        out.writeLong(sLo);
        out.writeLong(eHi);
        out.writeLong(eLo);
        out.writeInt(label);
    }

    /** Cuántos rangos hay (tras fundir los contiguos). */
    public int size() {
        return v4Count + v6Count;
    }

    /** Cuántas etiquetas distintas hay. */
    public int labels() {
        return labelCount;
    }

    /**
     * La etiqueta del rango que contiene {@code address} (IPv4, IPv6 o IPv4 mapeada en IPv6), o null si no
     * está en ninguno o no es una dirección.
     */
    public @Nullable String lookup(String address) {

        byte[] bytes = IpCountryDatabase.parseAddress(address);
        if (bytes == null) return null;
        if (bytes.length == 16 && isMapped(bytes)) {
            bytes = Arrays.copyOfRange(bytes, 12, 16);
        }
        int label;
        if (bytes.length == 4) {
            long ip = v4(bytes);
            int left = 0, right = v4Count - 1, found = -1;
            while (left <= right) {
                int mid = (left + right) >>> 1;
                long start = Integer.toUnsignedLong(data.get(INT, v4Base + (long) mid * V4_RECORD));
                if (start <= ip) {
                    found = mid;
                    left = mid + 1;
                } else {
                    right = mid - 1;
                }
            }
            if (found < 0) return null;
            long at = v4Base + (long) found * V4_RECORD;
            if (ip > Integer.toUnsignedLong(data.get(INT, at + 4))) return null;
            label = data.get(INT, at + 8);
        } else {
            long hi = high(bytes), lo = low(bytes);
            int left = 0, right = v6Count - 1, found = -1;
            while (left <= right) {
                int mid = (left + right) >>> 1;
                long at = v6Base + (long) mid * V6_RECORD;
                if (compare(data.get(LONG, at), data.get(LONG, at + 8), hi, lo) <= 0) {
                    found = mid;
                    left = mid + 1;
                } else {
                    right = mid - 1;
                }
            }
            if (found < 0) return null;
            long at = v6Base + (long) found * V6_RECORD;
            if (compare(hi, lo, data.get(LONG, at + 16), data.get(LONG, at + 24)) > 0) return null;
            label = data.get(INT, at + 32);
        }
        return label(label);

    }

    private @Nullable String label(int id) {

        if (id < 0 || id >= labelCount) return null;
        int from = data.get(INT, offsetsBase + id * 4L);
        int to = data.get(INT, offsetsBase + (id + 1) * 4L);
        byte[] bytes = data.asSlice(textBase + from, to - from).toArray(ValueLayout.JAVA_BYTE);
        return new String(bytes, StandardCharsets.UTF_8);

    }

    /** Libera la proyección; después no se puede buscar. */
    @Override
    public void close() {
        arena.close();
    }

    static int compare(long hiA, long loA, long hiB, long loB) {
        int c = Long.compareUnsigned(hiA, hiB);
        return c != 0 ? c : Long.compareUnsigned(loA, loB);
    }

    static boolean isMapped(byte[] b) {
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    static long v4(byte[] b) {
        return ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
    }

    static long high(byte[] b) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[i] & 0xFFL);
        return v;
    }

    static long low(byte[] b) {
        long v = 0;
        for (int i = 8; i < 16; i++) v = (v << 8) | (b[i] & 0xFFL);
        return v;
    }

}
