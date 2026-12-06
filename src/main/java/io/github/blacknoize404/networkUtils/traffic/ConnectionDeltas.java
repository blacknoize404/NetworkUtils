package io.github.blacknoize404.networkUtils.traffic;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Convierte contadores acumulados por conexión (lo que dan EStats, {@code ss} y {@code nettop}) en los bytes de
 * cada intervalo. La primera lectura solo fija la referencia; después, una conexión conocida aporta la
 * diferencia, una nueva todo lo que lleva y una cuyo contador baja (identidad reutilizada) se toma desde cero.
 */
final class ConnectionDeltas {

    /** Una conexión con sus contadores acumulados; {@code key} la identifica entre lecturas. */
    record Row(String key, String process, String remoteAddress, String protocol, long received, long sent) {
    }

    /**
     * Más de 1 TiB en un intervalo no es tráfico real: sin administrador, EStats devuelve a veces valores sin
     * sentido en filas cuyos contadores no se pudieron activar. Esas lecturas se descartan.
     */
    static final long IMPLAUSIBLE = 1L << 40;

    private Map<String, long[]> previous;

    /** Los bytes de cada conexión desde la llamada anterior; vacío en la primera. */
    synchronized List<ConnectionTrafficSource.ConnectionBytes> update(List<Row> rows) {

        Map<String, long[]> now = new HashMap<>();
        List<ConnectionTrafficSource.ConnectionBytes> moved = new ArrayList<>();
        for (Row row : rows) {
            long received = Math.max(0, row.received());
            long sent = Math.max(0, row.sent());
            if (now.putIfAbsent(row.key(), new long[]{received, sent}) != null) {
                continue; // Una clave repetida en la misma lectura se cuenta una vez.
            }
            if (previous == null) {
                continue;
            }
            long[] before = previous.get(row.key());
            long dReceived = before == null || received < before[0] ? received : received - before[0];
            long dSent = before == null || sent < before[1] ? sent : sent - before[1];
            if (dReceived > IMPLAUSIBLE || dSent > IMPLAUSIBLE) {
                continue; // Basura de una fila sin contadores activos: no se cuenta.
            }
            if (dReceived > 0 || dSent > 0) {
                moved.add(new ConnectionTrafficSource.ConnectionBytes(
                        row.process() == null ? "" : row.process(), row.remoteAddress(), row.protocol(), dReceived, dSent));
            }
        }
        previous = now;
        return moved;

    }

}
