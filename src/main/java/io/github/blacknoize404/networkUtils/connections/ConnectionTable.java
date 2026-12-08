package io.github.blacknoize404.networkUtils.connections;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Las conexiones y puertos abiertos del sistema con su proceso, como {@code netstat -ano}.
 * <ul>
 *     <li>Windows: las tablas de {@code iphlpapi} ({@code GetExtendedTcpTable}/{@code GetExtendedUdpTable})
 *     por FFM, y {@code tasklist /svc} para el nombre de los servicios.</li>
 *     <li>Linux: {@code /proc/net/{tcp,tcp6,udp,udp6}} y los descriptores de {@code /proc/PID/fd}; sin
 *     privilegios los sockets de otros usuarios quedan sin proceso y marcados con {@link Connection#otherUser()}.
 *     Si {@code /proc/net} no se puede leer, {@code ss -tunapH}.</li>
 *     <li>macOS: {@code lsof -nP -iTCP -iUDP} (con la ruta del ejecutable por {@link ProcessHandle}); sin
 *     {@code lsof}, {@code netstat -an}, que no dice los procesos.</li>
 * </ul>
 * Cada llamada a {@link #snapshot()} lee el estado actual; es lenta (decenas de ms) y debe ir fuera del hilo de la UI.
 */
public interface ConnectionTable {

    /** Las conexiones de este momento, ordenadas por aplicación, protocolo y dirección local. */
    List<Connection> snapshot() throws IOException;

    /** Orden por defecto, el de la ventana de NetWorx: aplicación, protocolo, dirección local. */
    Comparator<Connection> DEFAULT_ORDER = Comparator
            .comparing((Connection c) -> c.application().toLowerCase(Locale.ROOT))
            .thenComparing(Connection::protocol)
            .thenComparing(Connection::localHost)
            .thenComparingInt(Connection::localPort);

    /** La fuente del sistema operativo actual. */
    static ConnectionTable create() {

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return new WindowsConnections();
        }
        if (os.contains("mac")) {
            if (hasLsof()) {
                return () -> LinuxConnections.withExecutables(
                        ConnectionParsers.parseLsof(run("lsof", "-nP", "-iTCP", "-iUDP", "-FpcPnT")));
            }
            return () -> sorted(ConnectionParsers.parseMacNetstat(run("netstat", "-an")));
        }
        return new LinuxConnections();

    }

    private static boolean hasLsof() {

        for (String dir : new String[]{"/usr/sbin", "/usr/bin", "/sbin", "/bin"}) {
            if (java.nio.file.Files.isExecutable(java.nio.file.Path.of(dir, "lsof"))) {
                return true;
            }
        }
        return false;

    }

    private static List<Connection> sorted(List<Connection> connections) {
        return connections.stream().sorted(DEFAULT_ORDER).toList();
    }

    /** Ejecuta un comando y devuelve su salida; los errores de la herramienta se tratan como «sin datos». */
    static String run(String... command) throws IOException {

        Process process = new ProcessBuilder(command).redirectErrorStream(false)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            byte[] bytes = process.getInputStream().readAllBytes();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
            return new String(bytes, consoleCharset());
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }

    }

    private static Charset consoleCharset() {

        String encoding = System.getProperty("native.encoding");
        try {
            return encoding != null ? Charset.forName(encoding) : Charset.defaultCharset();
        } catch (RuntimeException e) {
            return Charset.defaultCharset();
        }

    }

}
