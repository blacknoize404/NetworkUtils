package io.github.blacknoize404.networkUtils.connections;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionParsersTest {

    @Test
    void tasklistGivesImagesAndServices() {

        String csv = "\"System Idle Process\",\"0\",\"N/D\"\r\n"
                + "\"svchost.exe\",\"1244\",\"Dnscache\"\r\n"
                + "\"svchost.exe\",\"980\",\"RpcEptMapper,RpcSs\"\r\n"
                + "\"chrome.exe\",\"5120\",\"N/A\"\r\n";

        Map<Long, ConnectionParsers.TaskInfo> tasks = ConnectionParsers.parseTasklistSvc(csv);

        assertEquals(4, tasks.size());
        assertEquals(List.of("RpcEptMapper", "RpcSs"), tasks.get(980L).services());
        assertTrue(tasks.get(5120L).services().isEmpty());
        assertEquals("Dnscache", ConnectionParsers.applicationName(tasks.get(1244L), 1244));
        assertEquals("RpcEptMapper, RpcSs", ConnectionParsers.applicationName(tasks.get(980L), 980));
        assertEquals("chrome.exe", ConnectionParsers.applicationName(tasks.get(5120L), 5120));
        assertEquals("System", ConnectionParsers.applicationName(null, 4));
        assertEquals("PID 77", ConnectionParsers.applicationName(null, 77));

    }

    @Test
    void windowsTableFieldsAreDecoded() {

        // Puerto 135 (0x0087) en orden de red dentro del DWORD: bytes 00 87 → leído en little-endian 0x8700
        assertEquals(135, ConnectionParsers.port(0x8700));
        assertEquals(49667, ConnectionParsers.port(0x03C2));
        assertEquals("LISTENING", ConnectionParsers.tcpState(2));
        assertEquals("ESTABLISHED", ConnectionParsers.tcpState(5));
        assertEquals("TIME_WAIT", ConnectionParsers.tcpState(11));

        assertEquals("192.168.1.107", ConnectionParsers.address(new byte[]{(byte) 192, (byte) 168, 1, 107}));
        assertEquals("::", ConnectionParsers.address(new byte[16]));
        byte[] loopback = new byte[16];
        loopback[15] = 1;
        assertEquals("::1", ConnectionParsers.address(loopback));
        byte[] global = {0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1};
        assertEquals("2001:db8::1:0:0:1", ConnectionParsers.address(global));
        byte[] mapped = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 10, 0, 0, 1};
        assertEquals("::ffff:10.0.0.1", ConnectionParsers.address(mapped));
        byte[] oneZero = {0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 1, 0, 1, 0, 1, 0, 1, 0, 1};
        assertEquals("2001:db8:0:1:1:1:1:1", ConnectionParsers.address(oneZero));

    }

    @Test
    void endpointsFormatLikeNetstat() {

        assertEquals("0.0.0.0:5040", Connection.endpoint("0.0.0.0", 5040));
        assertEquals("[::]:135", Connection.endpoint("::", 135));
        assertEquals("*:*", Connection.endpoint("*", -1));

        Connection udp = new Connection(Connection.UDP, "::", 54434, "*", -1, "", 1, "Dnscache", null);
        assertEquals("[::]:54434", udp.local());
        assertEquals("*:*", udp.remote());

    }

    @Test
    void ssLinesAreParsed() {

        String output = """
                tcp   LISTEN 0      4096   127.0.0.53%lo:53        0.0.0.0:*     users:(("systemd-resolve",pid=612,fd=14))
                tcp   ESTAB  0      0      192.168.1.20:51234      140.82.112.4:443 users:(("firefox",pid=2001,fd=88))
                udp   UNCONN 0      0      [::]:5353               [::]:*
                tcp   LISTEN 0      128    [::]:22                 [::]:*
                """;

        List<Connection> connections = ConnectionParsers.parseSs(output);

        assertEquals(4, connections.size());
        Connection dns = connections.getFirst();
        assertEquals("127.0.0.53:53", dns.local());
        assertEquals("LISTENING", dns.state());
        assertEquals("systemd-resolve", dns.application());
        assertEquals(612, dns.pid());

        Connection web = connections.get(1);
        assertEquals("140.82.112.4:443", web.remote());
        assertEquals("ESTABLISHED", web.state());

        Connection mdns = connections.get(2);
        assertEquals(Connection.UDP, mdns.protocol());
        assertEquals("[::]:5353", mdns.local());
        assertEquals("*:*", mdns.remote());
        assertEquals("", mdns.state());
        assertEquals(-1, mdns.pid());

        assertEquals("[::]:22", connections.get(3).local());

    }

    @Test
    void lsofFieldsAreParsed() {

        String output = """
                p312
                cmDNSResponder
                f7
                PUDP
                n*:5353
                f9
                PTCP
                n127.0.0.1:631
                TST=LISTEN
                p4410
                cSafari
                f30
                PTCP
                n10.0.0.2:50000->17.253.1.2:443
                TST=ESTABLISHED
                f31
                PTCP
                n[::1]:8080
                TST=LISTEN
                """;

        List<Connection> connections = ConnectionParsers.parseLsof(output);

        assertEquals(4, connections.size());
        assertEquals("mDNSResponder", connections.getFirst().application());
        assertEquals("*:5353", connections.getFirst().local());
        assertEquals("*:*", connections.getFirst().remote());

        Connection cups = connections.get(1);
        assertEquals("LISTENING", cups.state());
        assertEquals("0.0.0.0:0", cups.remote());

        Connection safari = connections.get(2);
        assertEquals(4410, safari.pid());
        assertEquals("10.0.0.2:50000", safari.local());
        assertEquals("17.253.1.2:443", safari.remote());
        assertEquals("ESTABLISHED", safari.state());
        assertTrue(safari.hasRemoteAddress());

        assertEquals("[::1]:8080", connections.get(3).local());
        assertEquals("[::]:0", connections.get(3).remote());

    }

}
