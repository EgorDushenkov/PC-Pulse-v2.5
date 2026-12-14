package pcpulse.network;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import pcpulse.system.SystemMonitor;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

public class DiscoveryService {
    public static final int DISCOVERY_PORT = 50010;
    public static final String DISCOVER_MAGIC = "PCPULSE_DISCOVER";
    public static final String VERSION = "2.5-superfinal";

    private static final ObjectMapper mapper = new ObjectMapper();

    private final SystemMonitor monitor;
    private final int httpPort;
    private volatile boolean running = false;
    private DatagramSocket socket;
    private Thread thread;

    public DiscoveryService(SystemMonitor monitor, int httpPort) {
        this.monitor = monitor;
        this.httpPort = httpPort;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::listenLoop, "UdpDiscoveryService");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void listenLoop() {
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.setBroadcast(true);
            socket.bind(new InetSocketAddress("0.0.0.0", DISCOVERY_PORT));
            System.out.println("[Discovery] UDP Auto-Discovery listening on 0.0.0.0:" + DISCOVERY_PORT);

            byte[] buf = new byte[1024];
            while (running) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    socket.receive(packet);
                    String msg = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8).trim();
                    if (DISCOVER_MAGIC.equals(msg)) {
                        byte[] respBytes = buildResponsePayload().getBytes(StandardCharsets.UTF_8);
                        DatagramPacket reply = new DatagramPacket(
                            respBytes,
                            respBytes.length,
                            packet.getAddress(),
                            packet.getPort()
                        );
                        socket.send(reply);
                    }
                } catch (Exception e) {
                    if (running) {
                        System.err.println("[Discovery] Packet handling error: " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("[Discovery] Failed to bind UDP port " + DISCOVERY_PORT + ": " + e.getMessage());
        } finally {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        }
    }

    private String buildResponsePayload() {
        ObjectNode node = mapper.createObjectNode();
        node.put("app", "PCPulse");
        String hostname = "PC";
        try {
            hostname = InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {}
        node.put("name", hostname);
        node.put("ip", monitor.getLocalIp());
        node.put("port", httpPort);
        node.put("version", VERSION);
        return node.toString();
    }
}
