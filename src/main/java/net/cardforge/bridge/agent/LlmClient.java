// ESPELHO de forge-gui-neo/src/main/java/forge/neo/agent/LlmClient.java
// Gerado por scripts\sync-agent-to-bridge.ps1 -- NAO editar aqui:
// editar no modulo do NeoForge e rodar o script de novo.
package net.cardforge.bridge.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Cliente HTTP do servico de agentes (agent-table, em Python).
 *
 * <p>Una llamada HTTP por decision. La llamada BLOQUEA el hilo de la partida
 * (que es donde vive el motor), no el hilo de la interfaz: la ventana sigue
 * viva mientras el modelo piensa.
 */
public final class LlmClient {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final String endpoint;
    private final int timeoutSeconds;

    /** Motivo de la ultima decision (para mostrarlo en la mesa). */
    private volatile String lastReason = "";
    private volatile long lastLatencyMs = 0L;

    public LlmClient(final String endpoint, final int timeoutSeconds) {
        this.endpoint = endpoint;
        this.timeoutSeconds = timeoutSeconds;
    }

    String lastReason() {
        return lastReason;
    }

    long lastLatencyMs() {
        return lastLatencyMs;
    }

    /**
     * Envia la decision al servicio.
     *
     * @return la respuesta ({@code choice}, {@code value}, {@code reason}) o null si fallo
     */
    JsonObject decide(final JsonObject payload) {
        final long t0 = System.currentTimeMillis();
        try {
            final HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .build();
            final HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                System.out.println("[agentes] el servicio respondio HTTP " + resp.statusCode());
                return null;
            }
            final JsonObject out = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (out.has("ok") && out.get("ok").getAsBoolean() == false) {
                System.out.println("[agentes] el servicio respondio con error: " + out);
                return null;
            }
            if (out.has("reason") && !out.get("reason").isJsonNull()) {
                lastReason = out.get("reason").getAsString();
            }
            lastLatencyMs = System.currentTimeMillis() - t0;
            return out;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (final Exception e) {
            System.out.println("[agentes] fallo hablando con el servicio: " + e);
            return null;
        }
    }
}
