package io.github.blacknoize404.networkUtils.connections;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcNetParsersTest {

    private static final String TCP = """
              sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 3500007F:0035 00000000:0000 0A 00000000:00000000 00:00000000 00000000   101        0 20235 1 0000000000000000 100 0 0 10 0
               1: 0501A8C0:D2F0 22B2FA8E:01BB 01 00000000:00000000 02:000005DC 00000000  1000        0 99881 2 0000000000000000 20 4 30 10 -1
               2: 0501A8C0:D2F2 22B2FA8E:01BB 06 00000000:00000000 03:00000F4B 00000000     0        0 0 3 0000000000000000
            """;

    private static final String TCP6 = """
              sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
               0: 00000000000000000000000001000000:0277 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 18000 1 0000000000000000 100 0 0 10 0
               1: 0000000000000000FFFF00000100007F:0050 0000000000000000FFFF00000100007F:A000 01 00000000:00000000 00:00000000 00000000  1000        0 18001 1 0000000000000000 100 0 0 10 0
            """;

    @Test
    void readsIpv4TcpTable() {

        List<ConnectionParsers.ProcSocket> sockets = ConnectionParsers.parseProcNet(TCP, Connection.TCP);

        assertEquals(3, sockets.size());
        ConnectionParsers.ProcSocket dns = sockets.get(0);
        assertEquals("127.0.0.53", dns.localHost());
        assertEquals(53, dns.localPort());
        assertEquals("LISTENING", dns.state());
        assertEquals(101, dns.uid());
        assertEquals(20235, dns.inode());
        ConnectionParsers.ProcSocket https = sockets.get(1);
        assertEquals("192.168.1.5", https.localHost());
        assertEquals(54000, https.localPort());
        assertEquals("142.250.178.34", https.remoteHost());
        assertEquals(443, https.remotePort());
        assertEquals("ESTABLISHED", https.state());
        assertEquals("TIME_WAIT", sockets.get(2).state());

    }

    @Test
    void readsIpv6TcpTableAndUdp() {

        List<ConnectionParsers.ProcSocket> sockets = ConnectionParsers.parseProcNet(TCP6, Connection.TCP);

        assertEquals("::1", sockets.get(0).localHost());
        assertEquals(631, sockets.get(0).localPort());
        assertEquals("::ffff:127.0.0.1", sockets.get(1).localHost());
        assertEquals(40960, sockets.get(1).remotePort());

        List<ConnectionParsers.ProcSocket> udp = ConnectionParsers.parseProcNet(
                "  0: 00000000:14E9 00000000:0000 07 00000000:00000000 00:00000000 00000000  1000 0 555 2 0", Connection.UDP);
        assertEquals(1, udp.size());
        assertEquals(5353, udp.getFirst().localPort());
        assertEquals("*", udp.getFirst().remoteHost());
        assertEquals("", udp.getFirst().state());

    }

    @Test
    void joinsSocketsWithTheirProcessesOrMarksOtherUsers() {

        List<ConnectionParsers.ProcSocket> sockets = ConnectionParsers.parseProcNet(TCP, Connection.TCP);
        Map<Long, ConnectionParsers.ProcessInfo> owners = Map.of(99881L,
                new ConnectionParsers.ProcessInfo(4242, "firefox", "/usr/lib/firefox/firefox"));

        List<Connection> connections = ConnectionParsers.joinProcSockets(sockets, owners, 1000);

        Connection dns = connections.get(0);
        assertTrue(dns.otherUser(), "uid 101 ≠ 1000 y sin proceso visible");
        assertEquals(-1, dns.pid());
        Connection firefox = connections.get(1);
        assertEquals("firefox", firefox.application());
        assertEquals(4242, firefox.pid());
        assertEquals("/usr/lib/firefox/firefox", firefox.executable());
        assertFalse(firefox.otherUser());
        assertFalse(connections.get(2).otherUser(), "TIME_WAIT no tiene inodo: no es de nadie");

    }

    @Test
    void smallProcHelpers() {

        assertEquals(12345, ConnectionParsers.socketInode("socket:[12345]"));
        assertEquals(-1, ConnectionParsers.socketInode("pipe:[12345]"));
        assertEquals(-1, ConnectionParsers.socketInode("/dev/null"));
        assertEquals(1000, ConnectionParsers.parseStatusUid("Name:\tjava\nUid:\t1000\t1000\t1000\t1000\nGid:\t1000\n"));
        assertEquals(-1, ConnectionParsers.parseStatusUid("Name:\tjava\n"));
        assertArrayEquals(new String[]{"10.0.0.1", "8080"}, ConnectionParsers.hexEndpoint("0100000A:1F90"));
        assertNull(ConnectionParsers.hexEndpoint("XYZ"));
        assertEquals("CLOSE_WAIT", ConnectionParsers.procTcpState(8));

    }

    @Test
    void readsMacNetstatWithoutProcesses() {

        String output = """
                Active Internet connections (including servers)
                Proto Recv-Q Send-Q  Local Address          Foreign Address        (state)
                tcp4       0      0  192.168.1.5.52341      17.57.146.20.5223      ESTABLISHED
                tcp46      0      0  *.80                   *.*                    LISTEN
                udp6       0      0  fe80::1%lo0.123        *.*
                udp4       0      0  *.5353                 *.*
                """;

        List<Connection> connections = ConnectionParsers.parseMacNetstat(output);

        assertEquals(4, connections.size());
        Connection push = connections.get(0);
        assertEquals("192.168.1.5", push.localHost());
        assertEquals(52341, push.localPort());
        assertEquals("17.57.146.20", push.remoteHost());
        assertEquals(5223, push.remotePort());
        assertEquals("ESTABLISHED", push.state());
        Connection web = connections.get(1);
        assertEquals("::", web.localHost());
        assertEquals(80, web.localPort());
        assertEquals("LISTENING", web.state());
        assertEquals("fe80::1", connections.get(2).localHost());
        assertEquals(Connection.UDP, connections.get(3).protocol());
        assertEquals("0.0.0.0", connections.get(3).localHost());
        assertEquals(-1, connections.get(3).pid());

    }

}
