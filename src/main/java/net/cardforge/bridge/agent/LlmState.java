// ESPELHO de forge-gui-neo/src/main/java/forge/neo/agent/LlmState.java
// Gerado por scripts\sync-agent-to-bridge.ps1 -- NAO editar aqui:
// editar no modulo do NeoForge e rodar o script de novo.
package net.cardforge.bridge.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.List;

/**
 * Serializa o estado da partida no formato que o agente em Python entende.
 *
 * <p>Mesmo formato do {@code GameSession.state()} do bridge headless, com duas
 * diferencas que importam:
 *
 * <ul>
 *   <li>a mao enviada e so a da PROPRIA cadeira (numa mesa real o adversario
 *       nao ve a sua mao);</li>
 *   <li>cada carta leva o texto de regra ({@code text}), para o modelo saber o
 *       que a carta FAZ em vez de so o nome e o P/T.</li>
 * </ul>
 */
final class LlmState {

    private LlmState() {
    }

    /** Descreve uma carta para o agente. */
    static JsonObject cardJson(final Card c) {
        final JsonObject o = new JsonObject();
        o.addProperty("id", c.getId());
        o.addProperty("name", c.getName());
        o.addProperty("type", c.getType() == null ? null : c.getType().toString());
        o.addProperty("pt", c.getBasePower() + "/" + c.getBaseToughness());
        o.addProperty("current_pt", c.getCurrentPower() + "/" + c.getCurrentToughness());
        o.addProperty("controller", c.getController() == null ? null : c.getController().getName());
        o.addProperty("zone", c.getZone() == null ? null : String.valueOf(c.getZone().getZoneType()));
        final String oracle = c.getOracleText();
        if (oracle != null && !oracle.trim().isEmpty()) {
            o.addProperty("text", oracle.trim());
        }
        return o;
    }

    static JsonArray cardsJson(final CardCollectionView view) {
        final JsonArray arr = new JsonArray();
        if (view == null) {
            return arr;
        }
        for (final Card c : view) {
            arr.add(cardJson(c));
        }
        return arr;
    }

    /** Opcao simples (texto). */
    static JsonObject option(final String label) {
        final JsonObject o = new JsonObject();
        o.addProperty("label", label);
        return o;
    }

    /** Opcao de carta: o rotulo mostra o P/T so quando a carta tem um. */
    static JsonObject option(final Card c) {
        final JsonObject o = cardJson(c);
        o.addProperty("label", label(c));
        return o;
    }

    /** Rotulo de uma carta. So criaturas tem P/T: mostrar "0/0" num terreno confunde o modelo. */
    static String label(final Card c) {
        final String nome = c.getName();
        if (!c.getType().isCreature()) {
            return nome;
        }
        return nome + " (" + c.getBasePower() + "/" + c.getBaseToughness() + ")";
    }

    /** Descricao de um spell para o agente. */
    static JsonObject spellJson(final SpellAbility sa) {
        final JsonObject o = new JsonObject();
        final Card host = sa.getHostCard();
        o.addProperty("card", host == null ? null : host.getName());
        o.addProperty("id", host == null ? null : host.getId());
        o.addProperty("type", host == null || host.getType() == null ? null : host.getType().toString());
        o.addProperty("ability", sa.toString());
        o.addProperty("mana_cost", sa.getPayCosts() == null ? null : sa.getPayCosts().toString());
        if (host != null) {
            final String oracle = host.getOracleText();
            if (oracle != null && !oracle.trim().isEmpty()) {
                o.addProperty("text", oracle.trim());
            }
        }
        return o;
    }

    /**
     * O estado da mesa como o agente da sua cadeira precisa ver.
     *
     * @param game a partida
     * @param self a cadeira do agente (a unica whose mao aparece)
     */
    static JsonObject board(final Game game, final Player self) {
        final JsonObject out = new JsonObject();
        try {
            out.addProperty("turn", game.getPhaseHandler().getTurn());
            out.addProperty("phase", String.valueOf(game.getPhaseHandler().getPhase()));
            final Player priority = game.getPhaseHandler().getPriorityPlayer();
            out.addProperty("priority_player", priority == null ? null : priority.getName());
        } catch (final RuntimeException e) {
            // o jogo ainda nao comecou
        }

        final JsonArray seats = new JsonArray();
        final List<Player> registered = game.getRegisteredPlayers();
        for (int i = 0; i < registered.size(); i++) {
            final Player p = registered.get(i);
            final JsonObject s = new JsonObject();
            s.addProperty("seat", i);
            s.addProperty("name", p.getName());
            s.addProperty("in_game", game.getPlayers().contains(p));
            s.addProperty("life", p.getLife());
            s.addProperty("hand_size", p.getZone(ZoneType.Hand).size());
            s.addProperty("library_count", p.getZone(ZoneType.Library).size());
            s.addProperty("graveyard_count", p.getZone(ZoneType.Graveyard).size());
            s.add("battlefield", cardsJson(p.getCardsIn(ZoneType.Battlefield)));
            if (self != null && p.equals(self)) {
                // so a propria mao: a mesa e a mesma para todos, mas a informacao nao
                s.add("hand", cardsJson(p.getCardsIn(ZoneType.Hand)));
            }
            seats.add(s);
        }
        out.add("seats", seats);

        try {
            final List<GameLogEntry> log = game.getGameLog().getLogEntries(null);
            final JsonArray tail = new JsonArray();
            for (int i = Math.max(0, log.size() - 12); i < log.size(); i++) {
                tail.add(log.get(i).toString());
            }
            out.add("log_tail", tail);
        } catch (final RuntimeException e) {
            out.add("log_tail", new JsonArray());
        }
        return out;
    }
}
