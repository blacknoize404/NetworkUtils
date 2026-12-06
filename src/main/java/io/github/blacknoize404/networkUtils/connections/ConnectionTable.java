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
 *     <li>Linux: {@code ss -tunapH} (sin privilegios no se ve el proceso de los sockets ajenos).</li>
 *     <li>macOS: {@code lsof -nP -iTCP -iUDP}.</li>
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
            return () -> sorted(ConnectionParsers.parseLsof(run("lsof", "-nP", "-iTCP", "-iUDP", "-FpcPnT")));
        }
        return () -> sorted(ConnectionParsers.parseSs(run("ss", "-tunapH")));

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
