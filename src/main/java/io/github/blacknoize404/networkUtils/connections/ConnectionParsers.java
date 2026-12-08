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

    // ------------------------------------------------------------------ macOS: netstat (sin lsof)

    /**
     * {@code netstat -an} de macOS, cuando no hay {@code lsof}: sin procesos. Las direcciones llevan el puerto
     * tras el último punto: {@code tcp4 0 0 192.168.1.5.52341 17.57.146.20.5223 ESTABLISHED},
     * {@code tcp46 0 0 *.80 *.* LISTEN}, {@code udp6 0 0 fe80::1%lo0.123 *.*}.
     */
    public static List<Connection> parseMacNetstat(String output) {

        List<Connection> connections = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String[] cols = line.trim().split("\\s+");
            if (cols.length < 5) {
                continue;
            }
            String proto = cols[0].toLowerCase(Locale.ROOT);
            boolean tcp = proto.startsWith("tcp");
            if (!tcp && !proto.startsWith("udp")) {
                continue;
            }
            boolean v6 = proto.endsWith("6");
            String[] local = splitDotted(cols[3], v6);
            String[] remote = splitDotted(cols[4], v6);
            if (tcp) {
                boolean listening = cols.length > 5 && cols[5].equalsIgnoreCase("LISTEN");
                connections.add(new Connection(Connection.TCP, local[0], parsePort(local[1]),
                        listening ? wildcardFor(local[0]) : remote[0], listening ? 0 : parsePort(remote[1]),
                        cols.length > 5 ? macState(cols[5]) : "", -1, "", null));
            } else {
                connections.add(new Connection(Connection.UDP, local[0], parsePort(local[1]), "*", -1, "", -1, "", null));
            }
        }
        return connections;

    }

    /** {@code 10.0.0.2.443} → {@code [10.0.0.2, 443]}; {@code *.*} → {@code [*, *]}; el comodín sigue la familia. */
    private static String[] splitDotted(String endpoint, boolean v6) {

        int dot = endpoint.lastIndexOf('.');
        String host = dot >= 0 ? endpoint.substring(0, dot) : endpoint;
        String port = dot >= 0 ? endpoint.substring(dot + 1) : "*";
        int scope = host.indexOf('%');
        if (scope >= 0) {
            host = host.substring(0, scope);
        }
        if (host.equals("*")) {
            host = v6 ? "::" : "0.0.0.0";
        }
        return new String[]{host, port};

    }

    private static String macState(String state) {

        return switch (state.toUpperCase(Locale.ROOT)) {
            case "LISTEN" -> "LISTENING";
            case "SYN_RCVD" -> "SYN_RECEIVED";
            default -> state.toUpperCase(Locale.ROOT);
        };

    }

    // ------------------------------------------------------------------ Linux: /proc/net

    /** Un socket de {@code /proc/net/tcp} y familia, antes de saber de qué proceso es. */
    public record ProcSocket(String protocol, String localHost, int localPort, String remoteHost, int remotePort,
                             String state, long uid, long inode) {
    }

    /**
     * {@code /proc/net/tcp}, {@code tcp6}, {@code udp} o {@code udp6}: una cabecera y una línea por socket,
     * {@code 0: 0100007F:0277 00000000:0000 0A 00000000:00000000 00:00000000 00000000 0 0 23456 1 ...}.
     * Las direcciones van en hexadecimal con cada palabra de 32 bits en el orden del procesador (little endian
     * en x86 y ARM); el estado es el código TCP del núcleo.
     */
    public static List<ProcSocket> parseProcNet(String content, String protocol) {

        List<ProcSocket> sockets = new ArrayList<>();
        boolean udp = Connection.UDP.equals(protocol);
        for (String line : content.split("\\R")) {
            String[] cols = line.trim().split("\\s+");
            if (cols.length < 10 || !cols[0].endsWith(":")) {
                continue;
            }
            String[] local = hexEndpoint(cols[1]);
            String[] remote = hexEndpoint(cols[2]);
            if (local == null || remote == null) {
                continue;
            }
            int state;
            try {
                state = Integer.parseInt(cols[3], 16);
            } catch (NumberFormatException e) {
                continue;
            }
            long uid = parseLong(cols[7]);
            long inode = parseLong(cols[9]);
            if (udp) {
                sockets.add(new ProcSocket(protocol, local[0], Integer.parseInt(local[1]), "*", -1, "", uid, inode));
            } else {
                sockets.add(new ProcSocket(protocol, local[0], Integer.parseInt(local[1]),
                        remote[0], Integer.parseInt(remote[1]), procTcpState(state), uid, inode));
            }
        }
        return sockets;

    }

    /** {@code 0100007F:0050} → {@code [127.0.0.1, 80]}; null si no se entiende. */
    static String @org.jetbrains.annotations.Nullable [] hexEndpoint(String text) {

        int colon = text.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String hex = text.substring(0, colon);
        if (hex.length() != 8 && hex.length() != 32) {
            return null;
        }
        try {
            byte[] bytes = new byte[hex.length() / 2];
            // Cada palabra de 32 bits está escrita en el orden del procesador: se dan la vuelta sus 4 bytes
            for (int word = 0; word < bytes.length / 4; word++) {
                for (int i = 0; i < 4; i++) {
                    int at = word * 8 + (3 - i) * 2;
                    bytes[word * 4 + i] = (byte) Integer.parseInt(hex.substring(at, at + 2), 16);
                }
            }
            int port = Integer.parseInt(text.substring(colon + 1), 16);
            return new String[]{address(bytes), String.valueOf(port)};
        } catch (NumberFormatException | StringIndexOutOfBoundsException e) {
            return null;
        }

    }

    /** El estado TCP del núcleo de Linux ({@code include/net/tcp_states.h}) con los nombres de Windows. */
    public static String procTcpState(int state) {

        return switch (state) {
            case 0x01 -> "ESTABLISHED";
            case 0x02 -> "SYN_SENT";
            case 0x03 -> "SYN_RECEIVED";
            case 0x04 -> "FIN_WAIT_1";
            case 0x05 -> "FIN_WAIT_2";
            case 0x06 -> "TIME_WAIT";
            case 0x07 -> "CLOSED";
            case 0x08 -> "CLOSE_WAIT";
            case 0x09 -> "LAST_ACK";
            case 0x0A -> "LISTENING";
            case 0x0B -> "CLOSING";
            default -> "UNKNOWN";
        };

    }

    /** El inodo del destino de un descriptor de {@code /proc/PID/fd}: {@code socket:[12345]} → 12345; -1 si no es un socket. */
    public static long socketInode(String linkTarget) {

        if (linkTarget == null || !linkTarget.startsWith("socket:[") || !linkTarget.endsWith("]")) {
            return -1;
        }
        return parseLong(linkTarget.substring(8, linkTarget.length() - 1));

    }

    /** El uid real de la línea {@code Uid:} de {@code /proc/self/status}; -1 si no está. */
    public static long parseStatusUid(String status) {

        for (String line : status.split("\\R")) {
            if (line.startsWith("Uid:")) {
                String[] cols = line.substring(4).trim().split("\\s+");
                return cols.length > 0 ? parseLong(cols[0]) : -1;
            }
        }
        return -1;

    }

    /**
     * Une los sockets con sus procesos: el de {@code owners} (inodo → proceso) si se conoce; si no, y el socket
     * es de otro usuario, se marca como tal; si no, queda sin proceso (los de TIME_WAIT no tienen inodo).
     */
    public static List<Connection> joinProcSockets(List<ProcSocket> sockets, Map<Long, ProcessInfo> owners, long myUid) {

        List<Connection> connections = new ArrayList<>(sockets.size());
        for (ProcSocket s : sockets) {
            ProcessInfo owner = s.inode() > 0 ? owners.get(s.inode()) : null;
            boolean other = owner == null && s.inode() > 0 && myUid >= 0 && s.uid() != myUid;
            connections.add(new Connection(s.protocol(), s.localHost(), s.localPort(), s.remoteHost(), s.remotePort(),
                    s.state(), owner == null ? -1 : owner.pid(), owner == null ? "" : owner.name(),
                    owner == null ? null : owner.executable(), other));
        }
        return connections;

    }

    /** Un proceso de {@code /proc}: su número, su nombre ({@code comm}) y su ejecutable si se puede leer. */
    public record ProcessInfo(long pid, String name, @org.jetbrains.annotations.Nullable String executable) {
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
