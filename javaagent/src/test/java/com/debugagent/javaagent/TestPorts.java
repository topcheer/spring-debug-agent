package com.debugagent.javaagent;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/**
 * Picks TCP ports for the socket tests.
 *
 * <p>Binding the wildcard address on port {@code 0} is not enough on a busy machine: the JDK binds
 * the dual-stack {@code [::]} wildcard with {@code SO_REUSEADDR}, which succeeds even when another
 * process already listens on {@code 0.0.0.0:P} - and connections to {@code 127.0.0.1:P} are then
 * served by that other process (observed as stray {@code 404}/{@code 426} answers). A port is only
 * used here when it can be bound exclusively on the IPv4 wildcard and both loopback addresses.
 */
final class TestPorts {

    private TestPorts() {
    }

    static int freePort() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            int port;
            try (ServerSocket probe = new ServerSocket(0)) {
                port = probe.getLocalPort();
            }
            if (bindsExclusively("0.0.0.0", port)
                    && bindsExclusively("127.0.0.1", port)
                    && bindsExclusively("::1", port)) {
                return port;
            }
        }
        throw new IOException("no TCP port free on the wildcard and loopback addresses");
    }

    private static boolean bindsExclusively(String host, int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(host, port), 1);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
