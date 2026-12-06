package io.github.blacknoize404.networkUtils.traffic;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * macOS: {@code nettop -x} reports one CSV row per connection carrying the
 * process name, pid and cumulative bytes — the platform's own per-application
 * accounting, no root needed. Rows are summed per process on every read and the
 * positive delta folded into cumulative totals, which stay monotonic even when
 * a connection closes between reads (its last bytes are lost, the accepted
 * trade-off of this API).
 */
final class MacOsNettop implements ProcessTrafficSource {

    /** Last total seen per process key (name.pid). */
    private final Map<String, long[]> seen = new HashMap<>();
    /** Cumulative bytes per process name. */
    private final Map<String, long[]> totals = new HashMap<>();

    private MacOsNettop() {
    }

    /** An instance when {@code nettop} answers; it ships with every macOS. */
    static Optional<ProcessTrafficSource> create() {

        try {
            ProcessBuilder probe = new ProcessBuilder("nettop", "-x", "-L", "1");
            Process process = probe.start();
            process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0) {
                process.destroyForcibly();
                return Optional.empty();
            }
            return Optional.of(new MacOsNettop());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        }

    }

    /** Runs one {@code nettop} capture with the byte columns and returns its lines. */
    private static List<String> capture() throws IOException {

        Process process = new ProcessBuilder("nettop", "-x", "-L", "1", "-J", "bytes_in,bytes_out")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        try {
            if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return lines;

    }

    /** The per-connection source: the connection rows of each capture, under the process row they follow. */
    static Optional<ConnectionTrafficSource> connections() {

        if (create().isEmpty()) {
            return Optional.empty();
        }
        ConnectionDeltas deltas = new ConnectionDeltas();
        return Optional.of(new ConnectionTrafficSource() {
            @Override
            public List<ConnectionBytes> read() throws IOException {
                return deltas.update(parseConnections(capture()));
            }

            @Override
            public boolean measuresUdp() {
                return true;
            }
        });

    }

    @Override
    public synchronized List<ProcessCounters> read() throws IOException {

        List<String> lines = capture();

        Map<String, long[]> now = new HashMap<>();
        for (Row row : parse(lines)) {
            now.merge(row.key(), new long[]{row.received(), row.sent()}, (a, b) -> new long[]{a[0] + b[0], a[1] + b[1]});
        }
        now.forEach((key, cur) -> {
            String name = key.substring(0, key.lastIndexOf('.'));
            long[] before = seen.get(key);
            long dReceived = before == null || cur[0] < before[0] ? cur[0] : cur[0] - before[0];
            long dSent = before == null || cur[1] < before[1] ? cur[1] : cur[1] - before[1];
            if (dReceived > 0 || dSent > 0) {
                totals.merge(name, new long[]{dReceived, dSent}, (a, b) -> new long[]{a[0] + b[0], a[1] + b[1]});
            }
        });
        seen.clear();
        seen.putAll(now);

        List<ProcessCounters> counters = new ArrayList<>();
        totals.forEach((name, v) -> counters.add(new ProcessCounters(name, v[0], v[1])));
        return counters;

    }

    /** {@code tcp4 10.0.0.2:5000<->1.2.3.4:443}: a connection row, not a process. */
    private static boolean connection(String identifier) {

        return identifier.contains("<->") || identifier.startsWith("tcp4 ") || identifier.startsWith("tcp6 ")
                || identifier.startsWith("udp4 ") || identifier.startsWith("udp6 ");

    }

    private static final java.util.regex.Pattern TIME = java.util.regex.Pattern.compile("\\d{1,2}:\\d{2}:\\d{2}(\\.\\d+)?");

    /**
     * The connection rows of a {@code nettop -x -L 1 -J bytes_in,bytes_out} capture as cumulative rows. Each
     * process row ({@code name.pid,in,out}) is followed by its connections, whose identifier is
     * {@code tcp4 local<->remote} (or {@code tcp6}, {@code udp4}, {@code udp6}); IPv4 endpoints end in
     * {@code :port} and IPv6 ones in {@code .port}. A leading time column, if present, is skipped. Rows
     * without a concrete remote address ({@code *:*}) are left out; the key joins process and connection.
     */
    static List<ConnectionDeltas.Row> parseConnections(List<String> lines) {

        List<ConnectionDeltas.Row> rows = new ArrayList<>();
        String processKey = null;
        String processName = "";
        for (String line : lines) {
            String[] fields = line.split(",", -1);
            int first = fields.length > 0 && TIME.matcher(fields[0].trim()).matches() ? 1 : 0;
            if (fields.length < first + 3) {
                continue;
            }
            String identifier = fields[first].trim();
            if (!connection(identifier)) {
                int dot = identifier.lastIndexOf('.');
                if (dot > 0 && dot < identifier.length() - 1
                        && identifier.substring(dot + 1).chars().allMatch(Character::isDigit)) {
                    processKey = identifier;
                    processName = identifier.substring(0, dot);
                }
                continue;
            }
            long[] bytes = lastTwoNumbers(fields, first + 1);
            int arrow = identifier.indexOf("<->");
            if (bytes == null || arrow < 0) {
                continue;
            }
            String remote = host(identifier.substring(arrow + 3).trim());
            if (remote == null) {
                continue;
            }
            String protocol = identifier.startsWith("udp") ? "UDP" : "TCP";
            rows.add(new ConnectionDeltas.Row((processKey == null ? "" : processKey) + "|" + identifier,
                    processName, remote, protocol, bytes[0], bytes[1]));
        }
        return rows;

    }

    /** The address of a nettop endpoint: {@code 1.2.3.4:443}, {@code 2a00::1.443}, {@code [::1]:80}; null for {@code *}. */
    static String host(String endpoint) {

        String host;
        if (endpoint.startsWith("[")) {
            int close = endpoint.indexOf(']');
            host = close > 0 ? endpoint.substring(1, close) : endpoint;
        } else if (endpoint.indexOf(':') != endpoint.lastIndexOf(':')) {
            // IPv6: el puerto va tras el último punto, si quitándolo queda una dirección válida
            // (también para las IPv4 mapeadas: ::ffff:1.2.3.4.443)
            int dot = endpoint.lastIndexOf('.');
            String withoutPort = dot > endpoint.lastIndexOf(':') ? endpoint.substring(0, dot) : null;
            host = withoutPort != null && IpRange.literal(withoutPort).isPresent() ? withoutPort : endpoint;
        } else {
            int colon = endpoint.lastIndexOf(':');
            host = colon >= 0 ? endpoint.substring(0, colon) : endpoint;
        }
        int zone = host.indexOf('%');
        if (zone >= 0) {
            host = host.substring(0, zone);
        }
        return host.isEmpty() || host.startsWith("*") ? null : host;

    }

    /** The last two numeric fields from {@code from} on: {@code {first, second}} (bytes in, bytes out). */
    private static long[] lastTwoNumbers(String[] fields, int from) {

        long in = -1;
        long out = -1;
        for (int i = fields.length - 1; i >= from; i--) {
            try {
                long value = Long.parseLong(fields[i].trim());
                if (out < 0) {
                    out = value;
                } else {
                    in = value;
                    break;
                }
            } catch (NumberFormatException _) {
            }
        }
        return in >= 0 ? new long[]{in, out} : null;

    }

    /** One row of {@code nettop -x}: the key is {@code name.pid}. */
    record Row(String key, long received, long sent) {
    }

    /**
     * The CSV rows of a {@code nettop -x} capture: first field {@code name.pid},
     * the last two numeric fields {@code bytes_in},{@code bytes_out} (with
     * {@code -J bytes_in,bytes_out} they are the only ones). Lines that do not
     * match — headers, separators — are skipped.
     */
    static List<Row> parse(List<String> lines) {

        List<Row> rows = new ArrayList<>();
        for (String line : lines) {
            String[] fields = line.split(",", -1);
            if (fields.length < 3) {
                continue;
            }
            String key = fields[0].trim();
            if (connection(key)) {
                // «tcp6 …<->2a00:…:200e.443» acaba en «.443» y pasaría por un proceso con pid 443
                continue;
            }
            int dot = key.lastIndexOf('.');
            if (dot <= 0 || dot == key.length() - 1 || !key.substring(dot + 1).chars().allMatch(Character::isDigit)) {
                continue;
            }
            long in = -1;
            long out = -1;
            for (int i = fields.length - 1; i >= 1; i--) {
                try {
                    long value = Long.parseLong(fields[i].trim());
                    if (out < 0) {
                        out = value;
                    } else {
                        in = value;
                        break;
                    }
                } catch (NumberFormatException _) {
                }
            }
            if (in >= 0) {
                rows.add(new Row(key, in, out));
            }
        }
        return rows;

    }

}
