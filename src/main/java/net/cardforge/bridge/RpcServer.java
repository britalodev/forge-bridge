package net.cardforge.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.Executors;

/**
 * Servidor JSON-RPC em localhost.
 *
 * <p>Só escuta em 127.0.0.1 e exige um token Bearer, gerado na largada e gravado num
 * arquivo de estado que o cliente Python lê para descobrir porta e token.
 */
public final class RpcServer {

    private static final Gson GSON = new Gson();

    private final String token;
    private final HttpServer server;

    public RpcServer(final Path stateFile) throws IOException {
        this.token = newToken();
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 2 threads nao bastavam: durante uma partida o orquestrador
        // martela session.state/session.answer e o health check ficava na
        // fila, dando timeout e fazendo o cliente achar que o bridge tinha
        // morrido (ele subia outro bridge e sobrescrevia o state file --
        // as sessoes em curso sumiam). Pool de tamanho variable: cria
        // threads sob demanda e o health nunca fica inaniado.
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.createContext("/rpc", this::handle);
        this.server.createContext("/health", this::handleHealth);

        final JsonObject state = new JsonObject();
        state.addProperty("port", server.getAddress().getPort());
        state.addProperty("token", token);
        state.addProperty("pid", ProcessHandle.current().pid());
        state.addProperty("started_at", System.currentTimeMillis());
        Files.createDirectories(stateFile.toAbsolutePath().getParent());
        Files.writeString(stateFile, GSON.toJson(state), StandardCharsets.UTF_8);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        server.stop(0);
    }

    private static String newToken() {
        final byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private void handleHealth(final HttpExchange ex) throws IOException {
        final JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("port", port());
        respond(ex, 200, out);
    }

    private void handle(final HttpExchange ex) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
                respond(ex, 405, error("use POST"));
                return;
            }
            final String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.equals("Bearer " + token)) {
                respond(ex, 401, error("token inválido"));
                return;
            }

            final String body;
            try (InputStream in = ex.getRequestBody()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }

            final JsonObject request = ForgeService.parseObject(body);
            final String method = request.has("method") ? request.get("method").getAsString() : "";
            final JsonObject params = request.has("params") && request.get("params").isJsonObject()
                    ? request.getAsJsonObject("params") : new JsonObject();

            final JsonObject result = ForgeService.dispatch(method, params);
            final JsonObject envelope = new JsonObject();
            envelope.add("result", result);
            respond(ex, 200, envelope);
        } catch (final Exception e) {
            final JsonObject err = error(e.getClass().getSimpleName() + ": " + e.getMessage());
            respond(ex, 500, err);
        }
    }

    private static JsonObject error(final String message) {
        final JsonObject o = new JsonObject();
        o.addProperty("error", message);
        return o;
    }

    private static void respond(final HttpExchange ex, final int code, final JsonObject payload)
            throws IOException {
        final byte[] data = GSON.toJson(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(data);
        }
    }
}
