package io.github.blacknoize404.networkUtils.connections;

import org.jetbrains.annotations.Nullable;

/**
 * Una conexión o un puerto abierto del sistema, como los lista {@code netstat}.
 *
 * @param protocol    {@code TCP} o {@code UDP}
 * @param localHost   la dirección local, sin corchetes ({@code 0.0.0.0}, {@code ::}, {@code *})
 * @param localPort   el puerto local
 * @param remoteHost  la dirección remota ({@code *} cuando no hay, como en UDP)
 * @param remotePort  el puerto remoto ({@code -1} cuando no hay)
 * @param state       el estado TCP con los nombres de Windows ({@code LISTENING}, {@code ESTABLISHED}…);
 *                    vacío en UDP
 * @param pid         el proceso dueño, o {@code -1} si el sistema no lo dice
 * @param application el nombre que se muestra: el servicio para los procesos que alojan servicios
 *                    ({@code Dnscache}), si no el ejecutable ({@code chrome.exe})
 * @param executable  la ruta completa del ejecutable, si se pudo leer (para el icono)
 * @param otherUser   el socket es de un proceso de otro usuario que no se puede consultar sin privilegios
 *                    (Linux): no hay ni proceso ni aplicación, pero se sabe por qué
 */
public record Connection(String protocol,
                         String localHost, int localPort,
                         String remoteHost, int remotePort,
                         String state,
                         long pid,
                         String application,
                         @Nullable String executable,
                         boolean otherUser) {

    public static final String TCP = "TCP";
    public static final String UDP = "UDP";

    /** Una conexión de un proceso conocido o sin proceso (no de otro usuario). */
    public Connection(String protocol, String localHost, int localPort, String remoteHost, int remotePort,
                      String state, long pid, String application, @Nullable String executable) {
        this(protocol, localHost, localPort, remoteHost, remotePort, state, pid, application, executable, false);
    }

    /** La misma conexión con la ruta del ejecutable. */
    public Connection withExecutable(@Nullable String path) {
        return new Connection(protocol, localHost, localPort, remoteHost, remotePort, state, pid, application, path, otherUser);
    }

    /** La dirección local lista para mostrar: {@code 0.0.0.0:135}, {@code [::]:135}. */
    public String local() {
        return endpoint(localHost, localPort);
    }

    /** La dirección remota lista para mostrar; {@code *:*} cuando no hay. */
    public String remote() {
        return endpoint(remoteHost, remotePort);
    }

    /** Si la dirección remota es una IP concreta (ni comodín ni sin especificar). */
    public boolean hasRemoteAddress() {
        return !remoteHost.isEmpty() && !"*".equals(remoteHost)
                && !"0.0.0.0".equals(remoteHost) && !"::".equals(remoteHost);
    }

    /** Une host y puerto: IPv6 entre corchetes, {@code *} para lo que falta. */
    public static String endpoint(String host, int port) {

        String h = host == null || host.isEmpty() ? "*" : host;
        if (h.indexOf(':') >= 0) {
            h = "[" + h + "]";
        }
        return h + ":" + (port < 0 ? "*" : String.valueOf(port));

    }

}
