package io.github.blacknoize404.networkUtils.connections;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lectura de lo que imprimen las herramientas del sistema ({@code tasklist /svc}, {@code ss}, {@code lsof})
 * y de las direcciones binarias de las tablas de Windows. Todo es puro y sin estado, para poder probarlo.
 */
public final class ConnectionParsers {

    private ConnectionParsers() {
    }

    // ------------------------------------------------------------------ Windows

    /** Lo que {@code tasklist} sabe de un proceso: el ejecutable y los servicios que aloja. */
    public record TaskInfo(String image, List<String> services) {
    }

    /**
     * {@code tasklist /svc /fo csv /nh}: {@code "svchost.exe","1234","Dnscache,LanmanWorkstation"}.
     * Los procesos sin servicios traen {@code N/A} (o su traducción, {@code N/D}), que se descarta.
     */
    public static Map<Long, TaskInfo> parseTasklistSvc(String csv) {

        Map<Long, TaskInfo> tasks = new HashMap<>();
        for (String line : csv.split("\\R")) {
            List<String> fields = csvFields(line);
            if (fields.size() < 3) {
                continue;
            }
            long pid;
            try {
                pid = Long.parseLong(fields.get(1).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            List<String> services = new ArrayList<>();
            String raw = fields.get(2).trim();
            if (!raw.contains("/")) {
                for (String service : raw.split(",")) {
                    if (!service.isBlank()) {
                        services.add(service.trim());
                    }
                }
            }
            tasks.put(pid, new TaskInfo(fields.get(0).trim(), List.copyOf(services)));
        }
        return tasks;

    }

    private static List<String> csvFields(String line) {

        List<String> fields = new ArrayList<>();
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
        if (!line.isBlank()) {
            fields.add(field.toString());
        }
        return fields;

    }

    /** El nombre que se muestra: los servicios si es un anfitrión de servicios, si no el ejecutable. */
    public static String applicationName(TaskInfo task, long pid) {

        if (task == null) {
            return pid == 0 ? "System Idle Process" : pid == 4 ? "System" : "PID " + pid;
        }
        if (!task.services().isEmpty() && task.image().toLowerCase(Locale.ROOT).startsWith("svchost")) {
            return String.join(", ", task.services());
        }
        return task.image();

    }

    /** El nombre de un {@code dwState} de MIB_TCPROW, el mismo que imprime {@code netstat} en inglés. */
    public static String tcpState(int state) {

        return switch (state) {
            case 1 -> "CLOSED";
            case 2 -> "LISTENING";
            case 3 -> "SYN_SENT";
            case 4 -> "SYN_RECEIVED";
            case 5 -> "ESTABLISHED";
            case 6 -> "FIN_WAIT_1";
            case 7 -> "FIN_WAIT_2";
            case 8 -> "CLOSE_WAIT";
            case 9 -> "CLOSING";
            case 10 -> "LAST_ACK";
            case 11 -> "TIME_WAIT";
            case 12 -> "DELETE_TCB";
            default -> "UNKNOWN";
        };

    }

    /** Un puerto de las tablas de Windows: los dos bytes bajos del DWORD, en orden de red. */
    public static int port(int raw) {
        return ((raw & 0xFF) << 8) | ((raw >> 8) & 0xFF);
    }

    /** Una dirección en bytes (4 u 16, orden de red) como texto; IPv6 comprimida según RFC 5952. */
    public static String address(byte[] bytes) {

        if (bytes.length == 4) {
            return (bytes[0] & 0xFF) + "." + (bytes[1] & 0xFF) + "." + (bytes[2] & 0xFF) + "." + (bytes[3] & 0xFF);
        }
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = ((bytes[2 * i] & 0xFF) << 8) | (bytes[2 * i + 1] & 0xFF);
        }
        // La racha de ceros más larga (de al menos dos grupos) se abrevia con «::»
        int bestStart = -1, bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (groups[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && groups[j] == 0) j++;
            if (j - i > bestLen) {
                bestStart = i;
                bestLen = j - i;
            }
            i = j;
        }
        if (bestLen < 2) {
            bestStart = -1;
        }
        // IPv4 mapeada (::ffff:a.b.c.d)
        if (bestStart == 0 && bestLen == 5 && groups[5] == 0xFFFF) {
            return "::ffff:" + (bytes[12] & 0xFF) + "." + (bytes[13] & 0xFF) + "." + (bytes[14] & 0xFF) + "." + (bytes[15] & 0xFF);
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                text.append("::");
                i += bestLen - 1;
                continue;
            }
            if (!text.isEmpty() && text.charAt(text.length() - 1) != ':') {
                text.append(':');
            }
            text.append(Integer.toHexString(groups[i]));
        }
        return text.toString();

    }

    // ------------------------------------------------------------------ Linux: ss

    private static final Pattern SS_USER = Pattern.compile("\\(\"([^\"]*)\",pid=(\\d+)");

    /**
     * {@code ss -tunapH}: {@code tcp LISTEN 0 4096 127.0.0.53%lo:53 0.0.0.0:* users:(("systemd-resolve",pid=612,fd=14))}.
     * Sin privilegios, {@code ss} no dice el proceso de los sockets ajenos: quedan sin aplicación.
     */
    public static List<Connection> parseSs(String output) {

        List<Connection> connections = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String[] cols = line.trim().split("\\s+");
            if (cols.length < 6) {
                continue;
            }
            String netid = cols[0].toLowerCase(Locale.ROOT);
            String protocol = netid.startsWith("tcp") ? Connection.TCP : netid.startsWith("udp") ? Connection.UDP : null;
            if (protocol == null) {
                continue;
            }
            String[] local = splitEndpoint(cols[4]);
            String[] remote = splitEndpoint(cols[5]);
            String application = "";
            long pid = -1;
            if (cols.length > 6) {
                Matcher user = SS_USER.matcher(line);
                if (user.find()) {
                    application = user.group(1);
                    pid = Long.parseLong(user.group(2));
                }
            }
            boolean udp = protocol.equals(Connection.UDP);
            connections.add(new Connection(protocol,
                    local[0], parsePort(local[1]),
                    udp ? "*" : remote[0], udp ? -1 : parsePort(remote[1]),
                    udp ? "" : ssState(cols[1]),
                    pid, application, null));
        }
        return connections;

    }

    private static String ssState(String state) {

        return switch (state.toUpperCase(Locale.ROOT)) {
            case "LISTEN" -> "LISTENING";
            case "ESTAB" -> "ESTABLISHED";
            case "SYN-SENT" -> "SYN_SENT";
            case "SYN-RECV" -> "SYN_RECEIVED";
            case "FIN-WAIT-1" -> "FIN_WAIT_1";
            case "FIN-WAIT-2" -> "FIN_WAIT_2";
            case "TIME-WAIT" -> "TIME_WAIT";
            case "CLOSE-WAIT" -> "CLOSE_WAIT";
            case "LAST-ACK" -> "LAST_ACK";
            case "UNCONN", "CLOSE" -> "CLOSED";
            default -> state.toUpperCase(Locale.ROOT).replace('-', '_');
        };

    }

    // ------------------------------------------------------------------ macOS: lsof

    /**
     * {@code lsof -nP -iTCP -iUDP -FpcPnT}: un campo por línea. {@code p} abre un proceso, {@code c} es su
     * nombre, {@code f} abre un descriptor, {@code P} el protocolo, {@code n} las direcciones
     * ({@code 10.0.0.2:5000->1.2.3.4:443}) y {@code TST=} el estado TCP.
     */
    public static List<Connection> parseLsof(String output) {

        List<Connection> connections = new ArrayList<>();
        long pid = -1;
        String command = "";
        String protocol = null;
        String name = null;
        String state = "";
        for (String line : output.split("\\R")) {
            if (line.isEmpty()) {
                continue;
            }
            char field = line.charAt(0);
            String value = line.substring(1);
            switch (field) {
                case 'p' -> {
                    addLsof(connections, protocol, name, state, pid, command);
                    protocol = null;
                    name = null;
                    state = "";
                    pid = parseLong(value);
                    command = "";
                }
                case 'c' -> command = value;
                case 'f' -> {
                    addLsof(connections, protocol, name, state, pid, command);
                    protocol = null;
                    name = null;
                    state = "";
                }
                case 'P' -> protocol = value.toUpperCase(Locale.ROOT);
                case 'n' -> name = value;
                case 'T' -> {
                    if (value.startsWith("ST=")) {
                        state = ssState(value.substring(3));
                    }
                }
                default -> {
                }
            }
        }
        addLsof(connections, protocol, name, state, pid, command);
        return connections;

    }

    private static void addLsof(List<Connection> into, String protocol, String name, String state, long pid, String command) {

        if (name == null || !(Connection.TCP.equals(protocol) || Connection.UDP.equals(protocol))) {
            return;
        }
        int arrow = name.indexOf("->");
        String[] local = splitEndpoint(arrow >= 0 ? name.substring(0, arrow) : name);
        String[] remote = arrow >= 0 ? splitEndpoint(name.substring(arrow + 2)) : new String[]{"*", "*"};
        boolean udp = Connection.UDP.equals(protocol);
        into.add(new Connection(protocol, local[0], parsePort(local[1]),
                arrow >= 0 ? remote[0] : (udp ? "*" : wildcardFor(local[0])),
                arrow >= 0 ? parsePort(remote[1]) : (udp ? -1 : 0),
                udp ? "" : state, pid, command, null));

    }

    /** El comodín de la misma familia, como el remoto de un puerto TCP a la escucha en Windows. */
    private static String wildcardFor(String host) {
        return host.indexOf(':') >= 0 ? "::" : "0.0.0.0";
    }

    // ------------------------------------------------------------------ comunes

    /** Separa {@code host:puerto}, {@code [v6]:puerto} y {@code *:*}; quita el {@code %interfaz}. */
    public static String[] splitEndpoint(String endpoint) {

        String host;
        String port;
        if (endpoint.startsWith("[")) {
            int close = endpoint.indexOf(']');
            host = endpoint.substring(1, Math.max(1, close));
            port = close >= 0 && close + 2 <= endpoint.length() ? endpoint.substring(close + 2) : "*";
        } else {
            int colon = endpoint.lastIndexOf(':');
            host = colon >= 0 ? endpoint.substring(0, colon) : endpoint;
            port = colon >= 0 ? endpoint.substring(colon + 1) : "*";
        }
        int scope = host.indexOf('%');
        if (scope >= 0) {
            host = host.substring(0, scope);
        }
        return new String[]{host.isEmpty() ? "*" : host, port};

    }

    private static int parsePort(String port) {

        try {
            return Integer.parseInt(port);
        } catch (NumberFormatException e) {
            return -1;
        }

    }

    private static long parseLong(String value) {

        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }

    }

}
