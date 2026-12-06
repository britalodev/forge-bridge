package net.cardforge.bridge.session;

import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.player.GamePlayerUtil;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registro de partidas interativas.
 *
 * <p>Uma partida interativa e um {@code Match} do Forge rodando numa thread
 * propria. Uma das cadeiras usa {@link LobbyPlayerRemote} (controlada pelo
 * cliente); as demais usam a IA do Forge.
 */
public final class SessionManager {

    private static final ConcurrentHashMap<String, GameSession> SESSIONS = new ConcurrentHashMap<>();
    private static final AtomicLong SEQ = new AtomicLong();

    private SessionManager() {
    }

    /** Cria a partida e comeca a rodar. */
    public static GameSession create(final List<Deck> decks, final List<String> aiProfiles,
            final List<Integer> interactiveSeats, final GameType gameType, final int clockS,
            final long answerTimeoutMs) {
        final String id = "sess-" + SEQ.incrementAndGet();
        final int firstInteractive = interactiveSeats.isEmpty() ? 0 : interactiveSeats.get(0);
        final String interactiveName = seatName(firstInteractive, decks.get(firstInteractive).getName());
        final GameSession session = new GameSession(id, null, interactiveSeats, interactiveName, answerTimeoutMs);

        final GameRules rules = new GameRules(gameType);
        rules.setAppliedVariants(EnumSet.of(gameType));
        rules.setSimTimeout(clockS);

        final List<RegisteredPlayer> players = new ArrayList<>();
        // Modo agente: as cadeiras interativas sao operadas por um modelo de
        // linguagem (o mesmo codigo que roda no NeoForge) em vez do cliente MCP.
        final net.cardforge.bridge.agent.AgentConfig agentCfg =
                net.cardforge.bridge.agent.AgentConfig.load();
        final net.cardforge.bridge.agent.LlmClient agentClient =
                agentCfg.isEnabled() ? new net.cardforge.bridge.agent.LlmClient(
                        agentCfg.decideUrl(), agentCfg.timeoutSeconds()) : null;
        if (agentClient != null) {
            System.err.println("[bridge] modo agente ativo: " + agentCfg.decideUrl()
                    + " (timeout " + agentCfg.timeoutSeconds() + "s)");
        } else {
            System.err.println("[bridge] modo cliente MCP (sem CARDFORGE_AGENT_URL)");
        }
        for (int i = 0; i < decks.size(); i++) {
            final RegisteredPlayer rp = RegisteredPlayer.forCommander(decks.get(i));
            final String name = seatName(i, decks.get(i).getName());
            session.addSeatName(name);
            if (interactiveSeats.contains(i)) {
                // cadeira remota: as decisoes vao para o cliente (ou para o agente)
                rp.setPlayer(new LobbyPlayerRemote(name, session, i, agentClient, decks.get(i).getName()));
            } else {
                String profile = "Default";
                if (aiProfiles != null && i < aiProfiles.size() && aiProfiles.get(i) != null
                        && !aiProfiles.get(i).isEmpty()) {
                    profile = aiProfiles.get(i);
                }
                rp.setPlayer(GamePlayerUtil.createAiPlayer(name, i, profile));
            }
            players.add(rp);
        }

        final Match match = new Match(rules, players, "MCP-Session");
        final Game game = match.createGame();
        game.setNoGUIUser();
        session.setGame(game);

        final Thread t = new Thread(() -> {
            try {
                match.startGame(game);
            } catch (final RuntimeException e) {
                // a partida caiu: o estado final ainda e publicado abaixo.
                // O stack trace vai para o bridge.log -- sem ele nao ha como
                // saber POR QUE a partida morreu (resultado 'unknown').
                System.err.println("[forge-session] a partida caiu:");
                e.printStackTrace();
            } finally {
                session.finish(game.getOutcome());
            }
        }, "forge-session-" + id);
        t.setDaemon(true);
        session.setThread(t);
        t.start();

        SESSIONS.put(id, session);
        return session;
    }

    /** Nome do jogador na cadeira {@code index} (mesmo padrao do modo sim). */
    public static String seatName(final int index, final String deckName) {
        return "Ai(" + (index + 1) + ")-" + deckName;
    }

    public static GameSession get(final String id) {
        return id == null ? null : SESSIONS.get(id);
    }

    public static void close(final String id) {
        final GameSession s = SESSIONS.remove(id);
        if (s != null) {
            s.close();
        }
    }

    public static void closeAll() {
        for (final String id : SESSIONS.keySet()) {
            close(id);
        }
    }

    public static int count() {
        return SESSIONS.size();
    }
}
