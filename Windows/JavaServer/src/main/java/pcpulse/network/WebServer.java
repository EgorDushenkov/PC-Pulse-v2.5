package pcpulse.network;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.websocket.WsContext;
import org.eclipse.jetty.websocket.api.BatchMode;
import pcpulse.auth.AuthManager;
import pcpulse.gui.TrayAndGUI;
import pcpulse.system.InputController;
import pcpulse.system.SystemMonitor;
import pcpulse.voice.VoiceRouter;
import pcpulse.worker.WorkerManager;
import java.util.prefs.Preferences;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class WebServer {
    private static final ObjectMapper mapper = new ObjectMapper();
    private final WorkerManager worker;
    private final AuthManager auth;
    private final SystemMonitor monitor;
    private final InputController input;
    private final VoiceRouter voiceRouter;
    private final Set<WsContext> clients = ConcurrentHashMap.newKeySet();
    private Javalin app;

    public WebServer(WorkerManager worker, AuthManager auth, SystemMonitor monitor) {
        this.worker = worker;
        this.auth = auth;
        this.monitor = monitor;
        this.input = new InputController();
        this.voiceRouter = new VoiceRouter(worker, input);
        this.worker.setWorkerPongListener(this::broadcast);
    }

    public int start(int port) {
        int actualPort = port;
        boolean started = false;
        for (int i = 0; i < 10; i++) {
            try {
                app = Javalin.create(cfg -> {
                    cfg.bundledPlugins.enableCors(cors -> cors.addRule(it -> it.anyHost()));
                    // Low-latency WebSocket tuning (Jetty 11 ServerConnector sets TCP_NODELAY=true by default)
                    cfg.jetty.modifyWebSocketServletFactory(wsFactory -> {
                        wsFactory.setIdleTimeout(java.time.Duration.ofSeconds(60));
                        wsFactory.setAutoFragment(false);
                    });
                });
                app.start("0.0.0.0", actualPort);
                started = true;
                break;
            } catch (Exception e) {
                System.err.println("[Server] Не удалось стартовать на порту " + actualPort + ": " + e.getMessage());
                try { if (app != null) app.stop(); } catch (Exception ignored) {}
                actualPort++;
            }
        }
        if (!started) {
            System.err.println("[Server] Не удалось запустить сервер ни на одном порту от " + port + " до " + (port + 9));
            return -1;
        }

        setupRoutes();
        return actualPort;
    }

    private String extractToken(Context ctx) {
        String hdr = ctx.header("Authorization");
        if (hdr != null && hdr.startsWith("Bearer ")) return hdr.substring(7);
        return null;
    }

    private boolean requireAuth(Context ctx) {
        if (!auth.isAuthorized(extractToken(ctx))) {
            ctx.status(401).json(Collections.singletonMap("error", "Unauthorized"));
            return false;
        }
        return true;
    }

    private boolean requireLocal(Context ctx) {
        String ip = ctx.ip();
        if ("127.0.0.1".equals(ip) || "::1".equals(ip) || "0:0:0:0:0:0:0:1".equals(ip)) {
            return true;
        }
        ctx.status(403).json(Collections.singletonMap("error", "Forbidden"));
        return false;
    }

    private void setupRoutes() {
        app.post("/auth/pair", ctx -> {
            try {
                var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(ctx.body());
                String pin = node.has("pin") ? node.get("pin").asText() : "";

                String token = auth.pair(pin);
                if (token != null) {
                    ctx.json(Collections.singletonMap("token", token));
                } else {
                    ctx.status(401).json(Collections.singletonMap("error", "Invalid PIN"));
                }
            } catch (Exception e) {
                ctx.status(400).json(Collections.singletonMap("error", "Bad request"));
            }
        });

        app.get("/power/{action}", ctx -> {
            if (!requireAuth(ctx)) return;

            String action = ctx.pathParam("action");
            try {
                switch (action) {
                    case "sleep" -> Runtime.getRuntime().exec(new String[]{"cmd.exe", "/c", "rundll32.exe powrprof.dll,SetSuspendState 0,1,0"});
                    case "shutdown" -> Runtime.getRuntime().exec(new String[]{"cmd.exe", "/c", "shutdown /s /t 1"});
                    case "restart" -> Runtime.getRuntime().exec(new String[]{"cmd.exe", "/c", "shutdown /r /t 1"});
                }
                ctx.json(Collections.singletonMap("status", "ok"));
            } catch (Exception e) {
                ctx.status(500).result("Power command failed: " + e.getMessage());
            }
        });

        app.get("/screenshot", ctx -> {
            if (!requireAuth(ctx)) return;

            try {
                Robot robot = new Robot();
                BufferedImage img = robot.createScreenCapture(new Rectangle(Toolkit.getDefaultToolkit().getScreenSize()));
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                ImageIO.write(img, "jpg", buf);
                ctx.contentType("image/jpeg").result(buf.toByteArray());
            } catch (Exception e) {
                ctx.status(500).result("Screenshot failed: " + e.getMessage());
            }
        });

        app.get("/kill/{pid}", ctx -> {
            if (!requireAuth(ctx)) return;

            try {
                long pid = Long.parseLong(ctx.pathParam("pid"));
                ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
                ctx.json(Collections.singletonMap("status", "ok"));
            } catch (NumberFormatException e) {
                ctx.status(400).result("Invalid PID");
            } catch (Exception e) {
                ctx.status(500).result("Kill failed: " + e.getMessage());
            }
        });

        app.get("/icon", ctx -> {
            String path = ctx.queryParam("path");
            if (path == null || path.isEmpty()) {
                ctx.status(400).result("Path is required");
                return;
            }
            try {
                byte[] icon = worker.requestIcon(path).get(5, java.util.concurrent.TimeUnit.SECONDS);
                if (icon != null && icon.length > 0) {
                    ctx.contentType("image/png").result(icon);
                } else {
                    ctx.status(404).result("Icon not found");
                }
            } catch (java.util.concurrent.TimeoutException e) {
                ctx.status(504).result("Worker не ответил за 5 сек");
            } catch (Exception e) {
                ctx.status(500).result("Icon extraction failed");
            }
        });

        app.get("/fs/list", ctx -> {
            if (!requireAuth(ctx)) return;
            String path = ctx.queryParam("path");
            List<Map<String, Object>> result = new ArrayList<>();
            try {
                if (path == null || path.trim().isEmpty()) {
                    File[] roots = File.listRoots();
                    if (roots != null) {
                        for (File f : roots) {
                            Map<String, Object> item = new HashMap<>();
                            item.put("name", f.getAbsolutePath());
                            item.put("path", f.getAbsolutePath());
                            item.put("isDir", true);
                            item.put("size", f.getTotalSpace());
                            item.put("date", f.lastModified());
                            result.add(item);
                        }
                    }
                } else {
                    File dir = new File(path);
                    if (dir.exists() && dir.isDirectory()) {
                        File[] files = dir.listFiles();
                        if (files != null) {
                            for (File f : files) {
                                Map<String, Object> item = new HashMap<>();
                                item.put("name", f.getName());
                                item.put("path", f.getAbsolutePath());
                                item.put("isDir", f.isDirectory());
                                item.put("size", f.length());
                                item.put("date", f.lastModified());
                                result.add(item);
                            }
                            result.sort((a, b) -> {
                                boolean dirA = (Boolean) a.get("isDir");
                                boolean dirB = (Boolean) b.get("isDir");
                                if (dirA && !dirB) return -1;
                                if (!dirA && dirB) return 1;
                                return ((String) a.get("name")).compareToIgnoreCase((String) b.get("name"));
                            });
                        }
                    } else {
                        ctx.status(404).result("Directory not found");
                        return;
                    }
                }
                ctx.json(result);
            } catch (Exception e) {
                ctx.status(500).result(e.getMessage());
            }
        });

        app.post("/fs/copy", ctx -> {
            if (!requireAuth(ctx)) return;
            try {
                var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(ctx.body());
                String dest = node.has("destination") ? node.get("destination").asText() : "";
                List<String> sources = new ArrayList<>();
                if (node.has("sources")) {
                    node.get("sources").forEach(s -> sources.add(s.asText()));
                }
                
                if (dest.isEmpty() || sources.isEmpty()) {
                    ctx.status(400).result("Bad Request");
                    return;
                }

                new Thread(() -> {
                    for (String srcStr : sources) {
                        try {
                            Path srcPath = Paths.get(srcStr);
                            Path destPath = Paths.get(dest, srcPath.getFileName().toString());
                            if (Files.isDirectory(srcPath)) {
                                Files.walkFileTree(srcPath, new SimpleFileVisitor<Path>() {
                                    @Override
                                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws java.io.IOException {
                                        Path targetDir = destPath.resolve(srcPath.relativize(dir));
                                        if (!Files.exists(targetDir)) Files.createDirectory(targetDir);
                                        return FileVisitResult.CONTINUE;
                                    }
                                    @Override
                                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws java.io.IOException {
                                        Files.copy(file, destPath.resolve(srcPath.relativize(file)), StandardCopyOption.REPLACE_EXISTING);
                                        return FileVisitResult.CONTINUE;
                                    }
                                });
                            } else {
                                Files.copy(srcPath, destPath, StandardCopyOption.REPLACE_EXISTING);
                            }
                        } catch (Exception e) {
                        }
                    }
                }).start();
                
                ctx.json(Collections.singletonMap("status", "started"));
            } catch (Exception e) {
                ctx.status(500).result(e.getMessage());
            }
        });

        app.get("/fs/download", ctx -> {
            if (!requireAuth(ctx)) return;
            String path = ctx.queryParam("path");
            try {
                if (path == null || path.trim().isEmpty()) {
                    ctx.status(400).result("Bad Request");
                    return;
                }
                File f = new File(path);
                if (f.exists() && !f.isDirectory()) {
                    ctx.header("Content-Disposition", "attachment; filename=\"" + f.getName() + "\"");
                    ctx.result(Files.newInputStream(f.toPath()));
                } else {
                    ctx.status(404).result("File not found");
                }
            } catch (Exception e) {
                ctx.status(500).result(e.getMessage());
            }
        });

        app.post("/fs/upload", ctx -> {
            if (!requireAuth(ctx)) return;
            String targetPath = ctx.queryParam("path");
            try {
                if (targetPath == null || targetPath.trim().isEmpty()) {
                    ctx.status(400).result("Bad Request");
                    return;
                }
                File targetDir = new File(targetPath);
                if (!targetDir.exists() || !targetDir.isDirectory()) {
                    ctx.status(400).result("Target path is not a directory");
                    return;
                }
                ctx.uploadedFiles("file").forEach(file -> {
                    try {
                        Files.copy(file.content(), new File(targetDir, file.filename()).toPath(), StandardCopyOption.REPLACE_EXISTING);
                    } catch (Exception e) {}
                });
                ctx.json(Collections.singletonMap("status", "ok"));
            } catch (Exception e) {
                ctx.status(500).result(e.getMessage());
            }
        });

        // ws авторизация через query-параметр, потому что браузерный WS API не даёт ставить заголовки

        app.get("/show_ui", ctx -> {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", 49991);
                 java.io.OutputStream os = s.getOutputStream()) {
                os.write("SHOW_UI\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignored) {}
            ctx.result("OK");
        });

        app.get("/", ctx -> {
            File f = new File("gui.html");
            if (f.exists()) {
                ctx.contentType("text/html; charset=utf-8").result(Files.readString(f.toPath()));
            } else {
                ctx.result("PC Pulse Server Active");
            }
        });

        app.get("/gui.html", ctx -> {
            File f = new File("gui.html");
            if (f.exists()) {
                ctx.contentType("text/html; charset=utf-8").result(Files.readString(f.toPath()));
            } else {
                ctx.status(404).result("gui.html not found");
            }
        });

        app.get("/local/status", ctx -> {
            if (!requireLocal(ctx)) return;
            Map<String, Object> res = new HashMap<>();
            res.put("ip", monitor.getLocalIp());
            res.put("pin", auth.getPin());
            res.put("autostart", Preferences.userNodeForPackage(TrayAndGUI.class).getBoolean("autostart_enabled", false));
            ctx.json(res);
        });

        app.post("/local/pin/refresh", ctx -> {
            if (!requireLocal(ctx)) return;
            auth.regeneratePin();
            ctx.json(Collections.singletonMap("pin", auth.getPin()));
        });

        app.post("/local/revoke", ctx -> {
            if (!requireLocal(ctx)) return;
            auth.revokeAll();
            disconnectUnauthorized();
            Map<String, String> res = new HashMap<>();
            res.put("status", "ok");
            res.put("pin", auth.getPin());
            ctx.json(res);
        });

        app.post("/local/autostart", ctx -> {
            if (!requireLocal(ctx)) return;
            try {
                var node = mapper.readTree(ctx.body());
                boolean enabled = node.has("enabled") && node.get("enabled").asBoolean();
                Preferences.userNodeForPackage(TrayAndGUI.class).putBoolean("autostart_enabled", enabled);
                pcpulse.ServerApp.updateAutostartRegistry(enabled);
                ctx.json(Collections.singletonMap("status", "ok"));
            } catch (Exception e) {
                ctx.status(400).result("Error");
            }
        });

        app.ws("/ws", ws -> {
            ws.onConnect(ctx -> {
                if (!auth.isAuthorized(ctx.queryParam("token"))) {
                    ctx.session.close(4001, "Unauthorized");
                    return;
                }
                try {
                    ctx.session.setIdleTimeout(java.time.Duration.ofSeconds(60));
                    // Disable WebSocket frame batching for instant cursor & input delivery
                    ctx.session.getRemote().setBatchMode(BatchMode.OFF);
                } catch (Exception ignored) {}
                clients.add(ctx);
            });
            ws.onClose(ctx -> clients.remove(ctx));
            ws.onError(ctx -> clients.remove(ctx));
            ws.onMessage(ctx -> handleWsMessage(ctx, ctx.message()));
        });
    }

    private void handleWsMessage(WsContext ctx, String rawMessage) {
        if (rawMessage == null || rawMessage.isEmpty()) return;
        // Ultra-fast zero-DOM path for high-frequency mouse_move events
        if (rawMessage.indexOf("\"mouse_move\"") >= 0) {
            int dx = extractFastInt(rawMessage, "\"dx\"");
            int dy = extractFastInt(rawMessage, "\"dy\"");
            if (dx != Integer.MIN_VALUE && dy != Integer.MIN_VALUE) {
                input.mouseMove(dx, dy);
                return;
            }
        }
        try {
            JsonNode node = mapper.readTree(rawMessage);
            if (!node.isObject() || !node.has("action")) {
                worker.sendCommand(rawMessage);
                return;
            }
            String action = node.get("action").asText("");
            switch (action) {
                case "ping" -> {
                    ObjectNode pong = mapper.createObjectNode();
                    pong.put("type", "pong");
                    pong.put("seq", node.path("seq").asLong(0L));
                    pong.put("t_client", node.path("t_client").asLong(0L));
                    pong.put("t_server_us", System.nanoTime() / 1000L);
                    if (ctx.session.isOpen()) {
                        ctx.send(pong.toString());
                    }
                }
                case "mouse_move" -> input.mouseMove(
                    node.path("dx").asInt(0),
                    node.path("dy").asInt(0)
                );
                case "mouse_click" -> input.mouseClick(
                    node.path("button").asText("left"),
                    node.path("double").asBoolean(false)
                );
                case "mouse_down" -> input.mouseDown(
                    node.path("button").asText("left")
                );
                case "mouse_up" -> input.mouseUp(
                    node.path("button").asText("left")
                );
                case "mouse_scroll" -> input.mouseScroll(
                    node.path("dx").asInt(0),
                    node.path("dy").asInt(0)
                );
                case "text_input" -> input.textInput(
                    node.path("text").asText("")
                );
                case "key_press" -> {
                    JsonNode keysNode = node.path("keys");
                    if (keysNode.isArray()) {
                        List<String> keys = new ArrayList<>();
                        keysNode.forEach(k -> keys.add(k.asText()));
                        input.pressKeys(keys);
                    }
                }
                case "voice_command" -> voiceRouter.handleCommand(node, replyJson -> {
                    try {
                        if (ctx.session.isOpen()) {
                            ctx.send(replyJson);
                        }
                    } catch (Exception ignored) {}
                });
                default -> worker.sendCommand(rawMessage);
            }
        } catch (Exception e) {
            worker.sendCommand(rawMessage);
        }
    }

    public void broadcast(String json) {
        List<WsContext> dead = new ArrayList<>();
        for (WsContext ctx : clients) {
            try {
                if (ctx.session.isOpen()) {
                    ctx.send(json);
                } else {
                    dead.add(ctx);
                }
            } catch (Exception e) {
                dead.add(ctx);
            }
        }
        if (!dead.isEmpty()) {
            clients.removeAll(dead);
        }
    }

    public void disconnectUnauthorized() {
        List<WsContext> dead = new ArrayList<>();
        for (WsContext ctx : clients) {
            try {
                if (!auth.isAuthorized(ctx.queryParam("token"))) {
                    ctx.session.close(4001, "Unauthorized");
                    dead.add(ctx);
                }
            } catch (Exception e) {
                dead.add(ctx);
            }
        }
        if (!dead.isEmpty()) {
            clients.removeAll(dead);
        }
    }

    private static int extractFastInt(String json, String key) {
        int idx = json.indexOf(key);
        if (idx < 0) return Integer.MIN_VALUE;
        int colon = json.indexOf(':', idx + key.length());
        if (colon < 0) return Integer.MIN_VALUE;
        int i = colon + 1;
        int len = json.length();
        while (i < len && json.charAt(i) <= ' ') i++;
        if (i >= len) return Integer.MIN_VALUE;
        boolean neg = false;
        if (json.charAt(i) == '-') {
            neg = true;
            i++;
        }
        int val = 0;
        boolean hasDigit = false;
        while (i < len) {
            char c = json.charAt(i);
            if (c >= '0' && c <= '9') {
                val = val * 10 + (c - '0');
                hasDigit = true;
                i++;
            } else {
                break;
            }
        }
        if (!hasDigit) return Integer.MIN_VALUE;
        return neg ? -val : val;
    }
}
