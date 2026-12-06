// ESPELHO de forge-gui-neo/src/main/java/forge/neo/agent/AgentConfig.java
// Gerado por scripts\sync-agent-to-bridge.ps1 -- NAO editar aqui:
// editar no modulo do NeoForge e rodar o script de novo.
package net.cardforge.bridge.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Configuracion de la mesa de agentes.
 *
 * <p>Todo se lee de <i>system properties</i> (o variables de entorno), para no
 * tocar el panel de ajustes del juego y dejar el parche pequeno:
 *
 * <pre>
 *   -Dneo.agent.url=http://127.0.0.1:8787/decide   (si no esta, la mesa es normal)
 *   -Dneo.agent.seats=0,1,2,3                       (quien es agente; por defecto, las de IA)
 *   -Dneo.agent.timeout=120                          (segundos por decision)
 * </pre>
 *
 * <p>Si {@code neo.agent.url} no esta, el gancho no hace nada: la partida se
 * juega exactamente como antes.
 */
public final class AgentConfig {

    public static final String PROP_URL = "neo.agent.url";
    public static final String PROP_SEATS = "neo.agent.seats";
    public static final String PROP_TIMEOUT = "neo.agent.timeout";

    private final boolean enabled;
    private final String url;
    private final List<Integer> seats;
    private final int timeoutSeconds;

    private AgentConfig(final boolean enabled, final String url, final List<Integer> seats, final int timeoutSeconds) {
        this.enabled = enabled;
        this.url = url;
        this.seats = seats;
        this.timeoutSeconds = timeoutSeconds;
    }

    /** Lee la configuracion del sistema. */
    public static AgentConfig load() {
        final String url = first(PROP_URL, "NEO_AGENT_URL", "CARDFORGE_AGENT_URL");
        final boolean enabled = url != null && !url.trim().isEmpty();
        final String seatsRaw = first(PROP_SEATS, "NEO_AGENT_SEATS", "CARDFORGE_AGENT_SEATS");
        final String timeoutRaw = first(PROP_TIMEOUT, "NEO_AGENT_TIMEOUT", "CARDFORGE_AGENT_TIMEOUT");
        final int timeout = Integer.parseInt(timeoutRaw == null ? "120" : timeoutRaw);
        return new AgentConfig(enabled, url == null ? null : url.trim(), parseSeats(seatsRaw), timeout);
    }

    /** Primer valor no nulo entre property de sistema e variables de entorno. */
    private static String first(final String property, final String... envVars) {
        final String p = System.getProperty(property);
        if (p != null && !p.trim().isEmpty()) {
            return p.trim();
        }
        for (final String v : envVars) {
            final String value = System.getenv(v);
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return null;
    }

    private static List<Integer> parseSeats(final String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null; // null = todas las que correspondan
        }
        final List<Integer> out = new ArrayList<>();
        for (final String parte : raw.split(",")) {
            final String p = parte.trim();
            if (p.isEmpty()) {
                continue;
            }
            try {
                out.add(Integer.parseInt(p));
            } catch (final NumberFormatException e) {
                System.out.println("[agentes] cadeira invalida en neo.agent.seats: " + p);
            }
        }
        return out.isEmpty() ? null : out;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** URL completa do POST /decide. */
    public String decideUrl() {
        if (url == null) {
            return null;
        }
        String u = url;
        if (!u.endsWith("/decide")) {
            u = u.endsWith("/") ? u + "decide" : u + "/decide";
        }
        return u;
    }

    /** Cadeiras que devem ser agentes; null = todas. */
    public List<Integer> seats() {
        return seats;
    }

    public boolean isAgentSeat(final int seat) {
        return seats == null || seats.contains(seat);
    }

    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "AgentConfig[enabled=%s, url=%s, seats=%s, timeout=%ds]",
                enabled, url, seats, timeoutSeconds);
    }
}
