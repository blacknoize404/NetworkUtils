/**
 * Detectores de red: el tiempo de respuesta de un host remoto por distintos protocolos,
 * la velocidad de descarga y subida del sistema, las conexiones abiertas por proceso
 * y el país de una dirección IP.
 */
module NetworkUtils {
    requires javafx.base;
    requires org.jetbrains.annotations;
    exports io.github.blacknoize404.networkUtils.latency.methods;
    exports io.github.blacknoize404.networkUtils.latency.responses;
    exports io.github.blacknoize404.networkUtils.latency;
    exports io.github.blacknoize404.networkUtils.traffic;
    exports io.github.blacknoize404.networkUtils.diagnosis;
    exports io.github.blacknoize404.networkUtils.connections;
    exports io.github.blacknoize404.networkUtils.geo;
}
