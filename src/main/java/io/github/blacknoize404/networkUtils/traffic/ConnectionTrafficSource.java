package io.github.blacknoize404.networkUtils.traffic;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Bytes por conexión: qué movió cada conexión desde la lectura anterior, con su proceso y su dirección remota.
 * Es lo que permite separar el tráfico con la red local (o el de una aplicación concreta) de los contadores
 * del adaptador, que no distinguen destino.
 * <p>
 * Lo que mide cada sistema:
 * <ul>
 *     <li><b>Windows</b>: {@code GetPerTcpConnectionEStats} sobre las tablas TCP de {@code iphlpapi}. Activar
 *     los contadores ({@code SetPerTcpConnectionEStats}) exige administrador; sin él la fuente no existe
 *     ({@link Unavailable#NEEDS_ADMINISTRATOR}). Solo TCP (la variante UDP de EStats no tiene contadores de
 *     bytes) y solo bytes de datos, sin cabeceras.</li>
 *     <li><b>Linux</b>: {@code ss -tinpH}: {@code bytes_sent} (o {@code bytes_acked} si falta) y
 *     {@code bytes_received} por socket. Sin privilegios se ven los contadores de todos los sockets pero solo el
 *     proceso de los del usuario. Solo TCP: los sockets UDP no exponen contadores.</li>
 *     <li><b>macOS</b>: {@code nettop -x -L 1 -J bytes_in,bytes_out}, que lista cada conexión TCP y cada flujo
 *     UDP bajo su proceso, sin root. Los bytes de una conexión que se cierra entre dos lecturas se pierden.</li>
 * </ul>
 * En ningún sistema se cuentan las conexiones que nacen y mueren entre dos lecturas (salvo su parte vista).
 */
public interface ConnectionTrafficSource {

    /**
     * Los bytes que movió una conexión en el intervalo.
     *
     * @param process       el ejecutable dueño ({@code chrome.exe}, {@code firefox}); vacío si el sistema no lo dice
     * @param remoteAddress la dirección remota, literal y sin corchetes ni zona
     * @param protocol      {@code TCP} o {@code UDP}
     */
    record ConnectionBytes(String process, String remoteAddress, String protocol, long received, long sent) {
    }

    /** Por qué no hay fuente por conexión. */
    enum Unavailable {
        /** Windows sin derechos de administrador: no se pueden activar los contadores EStats. */
        NEEDS_ADMINISTRATOR,
        /** Falta la herramienta del sistema ({@code ss}, {@code nettop}) o no responde. */
        TOOL_MISSING,
        /** Sistema sin implementación. */
        UNSUPPORTED_SYSTEM
    }

    /** Una fuente, o el motivo por el que no la hay. */
    record Availability(@Nullable ConnectionTrafficSource source, @Nullable Unavailable reason) {

        public boolean isAvailable() {
            return source != null;
        }

    }

    /**
     * Los bytes de cada conexión desde la lectura anterior; las conexiones nuevas cuentan entero lo que
     * llevan. La primera lectura solo fija la referencia y devuelve una lista vacía (lo anterior no es de este
     * intervalo). Solo aparecen las conexiones que movieron algo.
     */
    List<ConnectionBytes> read() throws IOException;

    /** Si la fuente ve también el tráfico UDP (solo macOS). */
    default boolean measuresUdp() {
        return false;
    }

    /** La fuente de este sistema, o el motivo de que no la haya. Comprobarlo puede lanzar un proceso. */
    static Availability probe() {

        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.startsWith("windows")) {
            Optional<ConnectionTrafficSource> source = WindowsEStats.connections();
            return source.map(s -> new Availability(s, null))
                    .orElseGet(() -> new Availability(null, Unavailable.NEEDS_ADMINISTRATOR));
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return MacOsNettop.connections().map(s -> new Availability(s, null))
                    .orElseGet(() -> new Availability(null, Unavailable.TOOL_MISSING));
        }
        if (os.contains("linux")) {
            return LinuxSs.connections().map(s -> new Availability(s, null))
                    .orElseGet(() -> new Availability(null, Unavailable.TOOL_MISSING));
        }
        return new Availability(null, Unavailable.UNSUPPORTED_SYSTEM);

    }

}
