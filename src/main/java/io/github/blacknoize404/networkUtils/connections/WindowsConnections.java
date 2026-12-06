package io.github.blacknoize404.networkUtils.connections;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Windows: las tablas TCP y UDP con su pid ({@code *_TABLE_OWNER_PID_ALL}) de {@code iphlpapi}, sin elevación.
 * El nombre de cada proceso y sus servicios salen de {@code tasklist /svc}, que solo se vuelve a ejecutar
 * cuando aparece un pid nuevo; la ruta del ejecutable (para el icono), de {@code QueryFullProcessImageNameW}.
 */
final class WindowsConnections implements ConnectionTable {

    private static final int AF_INET = 2;
    private static final int AF_INET6 = 23;
    private static final int TCP_TABLE_OWNER_PID_ALL = 5;
    private static final int UDP_TABLE_OWNER_PID = 1;
    private static final int ERROR_INSUFFICIENT_BUFFER = 122;
    private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;

    /** MIB_TCPROW_OWNER_PID: state@0, localAddr@4, localPort@8, remoteAddr@12, remotePort@16, pid@20. */
    private static final int TCP4 = 24;
    /** MIB_TCP6ROW_OWNER_PID: localAddr@0, scope@16, localPort@20, remoteAddr@24, scope@40, remotePort@44, state@48, pid@52. */
    private static final int TCP6 = 56;
    /** MIB_UDPROW_OWNER_PID: localAddr@0, localPort@4, pid@8. */
    private static final int UDP4 = 12;
    /** MIB_UDP6ROW_OWNER_PID: localAddr@0, scope@16, localPort@20, pid@24. */
    private static final int UDP6 = 28;

    private final MethodHandle tcpTable;
    private final MethodHandle udpTable;
    private final MethodHandle openProcess;
    private final MethodHandle queryName;
    private final MethodHandle closeHandle;

    private Map<Long, ConnectionParsers.TaskInfo> tasks = Map.of();
    private final Map<Long, String> paths = new HashMap<>();

    WindowsConnections() {

        SymbolLookup iphlpapi = SymbolLookup.libraryLookup("iphlpapi", Arena.global());
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
        FunctionDescriptor table = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        tcpTable = handle(iphlpapi, "GetExtendedTcpTable", table);
        udpTable = handle(iphlpapi, "GetExtendedUdpTable", table);
        openProcess = handle(kernel32, "OpenProcess", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
        queryName = handle(kernel32, "QueryFullProcessImageNameW",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
        closeHandle = handle(kernel32, "CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS));

    }

    private static MethodHandle handle(SymbolLookup library, String symbol, FunctionDescriptor descriptor) {
        return Linker.nativeLinker().downcallHandle(library.find(symbol).orElseThrow(), descriptor);
    }

    /** Una fila leída de las tablas, antes de ponerle nombre al proceso. */
    private record Row(String protocol, String localHost, int localPort, String remoteHost, int remotePort,
                       String state, long pid) {
    }

    @Override
    public synchronized List<Connection> snapshot() throws IOException {

        List<Row> rows = new ArrayList<>();
        try (Arena arena = Arena.ofConfined()) {
            for (MemorySegment r : rows(arena, tcpTable, AF_INET, TCP_TABLE_OWNER_PID_ALL, TCP4)) {
                rows.add(new Row(Connection.TCP,
                        ConnectionParsers.address(bytes(r, 4, 4)), ConnectionParsers.port(r.get(JAVA_INT, 8)),
                        ConnectionParsers.address(bytes(r, 12, 4)), ConnectionParsers.port(r.get(JAVA_INT, 16)),
                        ConnectionParsers.tcpState(r.get(JAVA_INT, 0)), Integer.toUnsignedLong(r.get(JAVA_INT, 20))));
            }
            for (MemorySegment r : rows(arena, tcpTable, AF_INET6, TCP_TABLE_OWNER_PID_ALL, TCP6)) {
                rows.add(new Row(Connection.TCP,
                        ConnectionParsers.address(bytes(r, 0, 16)), ConnectionParsers.port(r.get(JAVA_INT, 20)),
                        ConnectionParsers.address(bytes(r, 24, 16)), ConnectionParsers.port(r.get(JAVA_INT, 44)),
                        ConnectionParsers.tcpState(r.get(JAVA_INT, 48)), Integer.toUnsignedLong(r.get(JAVA_INT, 52))));
            }
            for (MemorySegment r : rows(arena, udpTable, AF_INET, UDP_TABLE_OWNER_PID, UDP4)) {
                rows.add(new Row(Connection.UDP,
                        ConnectionParsers.address(bytes(r, 0, 4)), ConnectionParsers.port(r.get(JAVA_INT, 4)),
                        "*", -1, "", Integer.toUnsignedLong(r.get(JAVA_INT, 8))));
            }
            for (MemorySegment r : rows(arena, udpTable, AF_INET6, UDP_TABLE_OWNER_PID, UDP6)) {
                rows.add(new Row(Connection.UDP,
                        ConnectionParsers.address(bytes(r, 0, 16)), ConnectionParsers.port(r.get(JAVA_INT, 20)),
                        "*", -1, "", Integer.toUnsignedLong(r.get(JAVA_INT, 24))));
            }
        }

        Set<Long> pids = new HashSet<>();
        rows.forEach(row -> pids.add(row.pid()));
        if (!tasks.keySet().containsAll(pids)) {
            // Un proceso nuevo: se vuelve a preguntar a tasklist (lento: solo cuando hace falta)
            try {
                tasks = ConnectionParsers.parseTasklistSvc(ConnectionTable.run("tasklist", "/svc", "/fo", "csv", "/nh"));
            } catch (IOException e) {
                // Sin tasklist los procesos quedan como «PID n»
            }
            paths.keySet().retainAll(pids);
        }

        List<Connection> connections = new ArrayList<>(rows.size());
        for (Row row : rows) {
            connections.add(new Connection(row.protocol(), row.localHost(), row.localPort(),
                    row.remoteHost(), row.remotePort(), row.state(), row.pid(),
                    ConnectionParsers.applicationName(tasks.get(row.pid()), row.pid()),
                    paths.computeIfAbsent(row.pid(), this::imagePath)));
        }
        connections.sort(DEFAULT_ORDER);
        return connections;

    }

    private static byte[] bytes(MemorySegment row, long offset, int length) {
        return row.asSlice(offset, length).toArray(JAVA_BYTE);
    }

    /** La ruta del ejecutable, o null para los procesos protegidos y el sistema (computeIfAbsent no la guarda). */
    private String imagePath(long pid) {

        if (pid <= 4) {
            return null;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment process = (MemorySegment) openProcess.invokeExact(PROCESS_QUERY_LIMITED_INFORMATION, 0, (int) pid);
            if (process.equals(MemorySegment.NULL)) {
                return null;
            }
            try {
                MemorySegment buffer = arena.allocate(JAVA_SHORT, 1024);
                MemorySegment size = arena.allocate(JAVA_INT);
                size.set(JAVA_INT, 0, 1024);
                if ((int) queryName.invokeExact(process, 0, buffer, size) == 0) {
                    return null;
                }
                return buffer.getString(0, StandardCharsets.UTF_16LE);
            } finally {
                int _ = (int) closeHandle.invokeExact(process);
            }
        } catch (Throwable e) {
            return null;
        }

    }

    /** Las filas de una tabla; vacía si no se puede leer. La tabla cambia entre llamadas: se reintenta. */
    private static List<MemorySegment> rows(Arena arena, MethodHandle function, int family, int tableClass, int rowSize) {

        try {
            MemorySegment size = arena.allocate(JAVA_INT);
            for (int attempt = 0; attempt < 4; attempt++) {
                int rc = (int) function.invokeExact(MemorySegment.NULL, size, 0, family, tableClass, 0);
                if (rc != ERROR_INSUFFICIENT_BUFFER) {
                    return List.of();
                }
                // Margen para las filas que aparezcan entre las dos llamadas
                size.set(JAVA_INT, 0, size.get(JAVA_INT, 0) + 16 * rowSize);
                MemorySegment table = arena.allocate(size.get(JAVA_INT, 0), 8);
                rc = (int) function.invokeExact(table, size, 0, family, tableClass, 0);
                if (rc == ERROR_INSUFFICIENT_BUFFER) {
                    continue;
                }
                if (rc != 0) {
                    return List.of();
                }
                int count = table.get(JAVA_INT, 0);
                List<MemorySegment> rows = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    rows.add(table.asSlice(4 + (long) i * rowSize, rowSize));
                }
                return rows;
            }
            return List.of();
        } catch (Throwable e) {
            return List.of();
        }

    }

}
