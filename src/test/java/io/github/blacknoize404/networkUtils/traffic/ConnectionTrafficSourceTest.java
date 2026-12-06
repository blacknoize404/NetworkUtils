package io.github.blacknoize404.networkUtils.traffic;

import io.github.blacknoize404.networkUtils.traffic.ConnectionTrafficSource.ConnectionBytes;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionTrafficSourceTest {

    private static ConnectionDeltas.Row row(String key, long received, long sent) {
        return new ConnectionDeltas.Row(key, "app", "1.2.3.4", "TCP", received, sent);
    }

    @Test
    void theFirstReadOnlySetsTheReference() {

        ConnectionDeltas deltas = new ConnectionDeltas();

        assertTrue(deltas.update(List.of(row("a", 1000, 500))).isEmpty());
        assertEquals(List.of(new ConnectionBytes("app", "1.2.3.4", "TCP", 200, 0)),
                deltas.update(List.of(row("a", 1200, 500))));

    }

    @Test
    void newConnectionsCountWholeAndResetsStartOver() {

        ConnectionDeltas deltas = new ConnectionDeltas();
        deltas.update(List.of(row("a", 1000, 500)));

        List<ConnectionBytes> moved = deltas.update(List.of(row("a", 100, 50), row("b", 70, 30)));

        // «a» bajó: es otra conexión con la misma identidad y cuenta desde cero; «b» es nueva
        assertEquals(2, moved.size());
        assertEquals(100, moved.get(0).received());
        assertEquals(50, moved.get(0).sent());
        assertEquals(70, moved.get(1).received());

    }

    @Test
    void idleAndRepeatedConnectionsAreLeftOut() {

        ConnectionDeltas deltas = new ConnectionDeltas();
        deltas.update(List.of(row("a", 10, 10)));

        List<ConnectionBytes> moved = deltas.update(List.of(row("a", 10, 10), row("b", 5, 0), row("b", 5, 0),
                new ConnectionDeltas.Row("c", null, "5.6.7.8", "TCP", -3, 4)));

        assertEquals(2, moved.size());
        assertEquals(5, moved.get(0).received());
        assertEquals("", moved.get(1).process());
        assertEquals(0, moved.get(1).received());
        assertEquals(4, moved.get(1).sent());

    }

    @Test
    void implausibleCountersAreDiscarded() {

        // Sin administrador, EStats ha devuelto en una fila contadores como 7795275166093287540: no es tráfico
        ConnectionDeltas deltas = new ConnectionDeltas();
        deltas.update(List.of());

        List<ConnectionBytes> moved = deltas.update(List.of(row("a", 7_795_275_166_093_287_540L, 7_020_036_915_296_561_703L),
                row("b", 1000, 10)));

        assertEquals(1, moved.size());
        assertEquals(1000, moved.get(0).received());

    }

    @Test
    void ssRowsCarryThePeerAddressAndOwner() {

        // Salida real de «ss -tinpH» (iproute2 6.x): sin columna Netid, la información TCP en la línea sangrada
        List<String> capture = List.of(
                "ESTAB 0      0      192.168.1.23:50944 140.82.112.25:443 users:((\"firefox\",pid=2345,fd=97))",
                "\t cubic wscale:7,7 rto:224 rtt:22.36/3.12 ato:40 mss:1448 pmtu:1500 rcvmss:1448 advmss:1448 cwnd:10"
                        + " bytes_sent:2843 bytes_acked:2844 bytes_received:6612 segs_out:22 segs_in:21 data_segs_out:10"
                        + " data_segs_in:13 send 5.18Mbps lastsnd:5120 lastrcv:5096 lastack:5096 pacing_rate 10.4Mbps"
                        + " delivery_rate 1.27Mbps delivered:11 app_limited busy:220ms rcv_space:14480 minrtt:20.1",
                "ESTAB 0      0      [2a02:8109:aa::5]:41822 [2a00:1450:4001:82b::200e]:443 users:((\"chrome\",pid=900,fd=31))",
                "\t cubic wscale:8,7 rto:204 bytes_acked:120 bytes_received:3400 segs_out:9",
                "ESTAB 0      0      192.168.1.23:445 192.168.1.40:52100",
                "\t cubic bytes_sent:1000000 bytes_acked:1000000 bytes_received:2000",
                "ESTAB 0      0      [fe80::1%eth0]:22 [fe80::2%eth0]:51000 users:((\"sshd\",pid=77,fd=4))",
                "\t cubic bytes_sent:10 bytes_received:20",
                "ESTAB 0      0      [::ffff:192.168.1.23]:8080 [::ffff:10.0.0.9]:60000 users:((\"java\",pid=55,fd=9))",
                "\t cubic bytes_sent:30 bytes_received:40");

        List<ConnectionDeltas.Row> rows = LinuxSs.connectionRows(capture, pid -> "pid" + pid);

        assertEquals(5, rows.size());
        assertEquals("firefox", rows.get(0).process());
        assertEquals("140.82.112.25", rows.get(0).remoteAddress());
        assertEquals(2843, rows.get(0).sent());
        assertEquals(6612, rows.get(0).received());
        assertEquals("2a00:1450:4001:82b::200e", rows.get(1).remoteAddress());
        // Sin bytes_sent (núcleos antiguos) vale bytes_acked
        assertEquals(120, rows.get(1).sent());
        // Un socket de otro usuario: contadores sí, proceso no
        assertEquals("", rows.get(2).process());
        assertEquals("192.168.1.40", rows.get(2).remoteAddress());
        assertEquals("fe80::2", rows.get(3).remoteAddress());
        assertEquals("::ffff:10.0.0.9", rows.get(4).remoteAddress());
        assertEquals("192.168.1.23:50944>140.82.112.25:443", rows.get(0).key());

    }

    @Test
    void ssRowsWithAPidButNoNameAskForTheName() {

        List<ConnectionDeltas.Row> rows = LinuxSs.connectionRows(List.of(
                "ESTAB 0 0 10.0.0.2:5000 1.1.1.1:443 users:((\"\",pid=42,fd=3))",
                "\t bytes_sent:1 bytes_received:2"), pid -> "comm" + pid);

        assertEquals(1, rows.size());

    }

    @Test
    void nettopConnectionRowsFollowTheirProcess() {

        // «nettop -x -L 1 -J bytes_in,bytes_out»: cada proceso seguido de sus conexiones
        List<String> capture = List.of(
                ",bytes_in,bytes_out,",
                "launchd.1,0,0,",
                "tcp4 127.0.0.1:631<->*:*,0,0,",
                "Google Chrome H.1234,8000,1500,",
                "tcp4 192.168.1.20:52344<->142.250.184.14:443,5000,1000,",
                "tcp6 2a02:8109:aa::5.52345<->2a00:1450:4001:82b::200e.443,3000,500,",
                "udp4 192.168.1.20:5353<->224.0.0.251:5353,10,20,",
                "smbd.88,100,200,",
                "tcp4 192.168.1.20:445<->192.168.1.40:52100,100,200,",
                "tcp6 ::ffff:192.168.1.20.80<->::ffff:10.0.0.7.61000,1,2,",
                "tcp6 fe80::1%en0.22<->fe80::2%en0.50123,7,8,");

        List<ConnectionDeltas.Row> rows = MacOsNettop.parseConnections(capture);

        assertEquals(6, rows.size());
        assertEquals("Google Chrome H", rows.get(0).process());
        assertEquals("142.250.184.14", rows.get(0).remoteAddress());
        assertEquals(5000, rows.get(0).received());
        assertEquals(1000, rows.get(0).sent());
        assertEquals("2a00:1450:4001:82b::200e", rows.get(1).remoteAddress());
        assertEquals("UDP", rows.get(2).protocol());
        assertEquals("224.0.0.251", rows.get(2).remoteAddress());
        assertEquals("smbd", rows.get(3).process());
        assertEquals("::ffff:10.0.0.7", rows.get(4).remoteAddress());
        assertEquals("fe80::2", rows.get(5).remoteAddress());
        assertEquals("Google Chrome H.1234|tcp4 192.168.1.20:52344<->142.250.184.14:443", rows.get(0).key());

    }

    @Test
    void nettopWithATimeColumnIsReadToo() {

        List<ConnectionDeltas.Row> rows = MacOsNettop.parseConnections(List.of(
                "time,,bytes_in,bytes_out,",
                "08:32:56.187497,curl.4321,10,20,",
                "08:32:56.187234,tcp4 10.0.0.2:5000<->93.184.216.34:443,10,20,"));

        assertEquals(1, rows.size());
        assertEquals("curl", rows.get(0).process());
        assertEquals("93.184.216.34", rows.get(0).remoteAddress());

    }

    @Test
    void nettopProcessRowsSkipIpv6ConnectionRows() {

        // Una fila de conexión IPv6 acaba en «.443» y no debe tomarse por el proceso «…» con pid 443
        List<MacOsNettop.Row> rows = MacOsNettop.parse(List.of(
                "curl.1234,100,50,",
                "tcp6 2a02::5.52345<->2a00:1450::200e.443,100,50,"));

        assertEquals(1, rows.size());
        assertEquals("curl.1234", rows.get(0).key());

    }

    @Test
    void nettopEndpointsKeepOnlyTheAddress() {

        assertEquals("1.2.3.4", MacOsNettop.host("1.2.3.4:443"));
        assertEquals("2a00::1", MacOsNettop.host("2a00::1.443"));
        assertEquals("2a00::1", MacOsNettop.host("[2a00::1]:443"));
        assertEquals("2a00::1", MacOsNettop.host("2a00::1"));
        assertNull(MacOsNettop.host("*:*"));
        assertNull(MacOsNettop.host("*.*"));

    }

    @Test
    void probeAnswersOnEverySystem() {

        ConnectionTrafficSource.Availability availability = assertDoesNotThrow(ConnectionTrafficSource::probe);
        assertNotNull(availability);
        assertTrue(availability.isAvailable() != (availability.reason() != null));
        if (System.getProperty("os.name", "").toLowerCase().startsWith("windows") && !WindowsEStats.isElevated()) {
            assertEquals(ConnectionTrafficSource.Unavailable.NEEDS_ADMINISTRATOR, availability.reason());
        }

    }

}
