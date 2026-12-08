package io.github.blacknoize404.networkUtils.connections;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Las conexiones de Linux leídas directamente de {@code /proc}, como hace {@code ss -p}: los sockets de
 * {@code /proc/net/{tcp,tcp6,udp,udp6}} y su proceso buscando el inodo entre los descriptores de
 * {@code /proc/PID/fd}. Sin privilegios solo se pueden leer los descriptores de los procesos propios; los
 * sockets de otro usuario quedan marcados con {@link Connection#otherUser()} (el uid de la tabla lo dice).
 * Si {@code /proc/net} no se puede leer se recurre a {@code ss}.
 */
final class LinuxConnections implements ConnectionTable {

    private static final Path PROC = Path.of("/proc");
    private static final String[][] TABLES = {
            {"net/tcp", Connection.TCP}, {"net/tcp6", Connection.TCP},
            {"net/udp", Connection.UDP}, {"net/udp6", Connection.UDP}};

    @Override
    public List<Connection> snapshot() throws IOException {

        List<ConnectionParsers.ProcSocket> sockets = new ArrayList<>();
        boolean any = false;
        for (String[] table : TABLES) {
            Path file = PROC.resolve(table[0]);
            if (!Files.isReadable(file)) {
                continue;
            }
            any = true;
            sockets.addAll(ConnectionParsers.parseProcNet(Files.readString(file, StandardCharsets.US_ASCII), table[1]));
        }
        if (!any) {
            return withExecutables(ConnectionParsers.parseSs(ConnectionTable.run("ss", "-tunapH")));
        }
        long myUid = -1;
        try {
            myUid = ConnectionParsers.parseStatusUid(Files.readString(PROC.resolve("self/status"), StandardCharsets.US_ASCII));
        } catch (IOException e) {
            // Sin uid propio no se distingue «de otro usuario» de «sin proceso»
        }
        List<Connection> connections = ConnectionParsers.joinProcSockets(sockets, owners(), myUid);
        connections.sort(DEFAULT_ORDER);
        return connections;

    }

    /** Inodo de socket → proceso, recorriendo los descriptores que se dejan leer. */
    private static Map<Long, ConnectionParsers.ProcessInfo> owners() {

        Map<Long, ConnectionParsers.ProcessInfo> owners = new HashMap<>();
        try (DirectoryStream<Path> processes = Files.newDirectoryStream(PROC, entry -> isNumber(entry.getFileName().toString()))) {
            for (Path process : processes) {
                ConnectionParsers.ProcessInfo info = null;
                try (DirectoryStream<Path> fds = Files.newDirectoryStream(process.resolve("fd"))) {
                    for (Path fd : fds) {
                        long inode;
                        try {
                            inode = ConnectionParsers.socketInode(Files.readSymbolicLink(fd).toString());
                        } catch (IOException | UnsupportedOperationException e) {
                            continue;
                        }
                        if (inode <= 0) {
                            continue;
                        }
                        if (info == null) {
                            info = processInfo(process);
                        }
                        owners.putIfAbsent(inode, info);
                    }
                } catch (IOException | SecurityException e) {
                    // Proceso de otro usuario o que ya terminó
                }
            }
        } catch (IOException e) {
            // Sin /proc legible: todos los sockets quedan sin proceso
        }
        return owners;

    }

    private static ConnectionParsers.ProcessInfo processInfo(Path process) {

        long pid = Long.parseLong(process.getFileName().toString());
        String name = "";
        try {
            name = Files.readString(process.resolve("comm"), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            // Sin nombre: se intenta con el ejecutable
        }
        String executable = null;
        try {
            executable = Files.readSymbolicLink(process.resolve("exe")).toString();
            if (executable.endsWith(" (deleted)")) {
                executable = executable.substring(0, executable.length() - 10);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            // Sin ruta: sin icono propio
        }
        if (name.isEmpty() && executable != null) {
            name = Path.of(executable).getFileName().toString();
        }
        return new ConnectionParsers.ProcessInfo(pid, name, executable);

    }

    private static boolean isNumber(String text) {

        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;

    }

    /** Completa la ruta del ejecutable de los procesos que la tienen visible ({@code ProcessHandle}). */
    static List<Connection> withExecutables(List<Connection> connections) {

        Map<Long, String> paths = new HashMap<>();
        List<Connection> result = new ArrayList<>(connections.size());
        for (Connection c : connections) {
            if (c.executable() == null && c.pid() > 0) {
                String path = paths.computeIfAbsent(c.pid(), pid -> ProcessHandle.of(pid)
                        .flatMap(h -> h.info().command()).orElse(""));
                result.add(path.isEmpty() ? c : c.withExecutable(path));
            } else {
                result.add(c);
            }
        }
        result.sort(DEFAULT_ORDER);
        return result;

    }

}
