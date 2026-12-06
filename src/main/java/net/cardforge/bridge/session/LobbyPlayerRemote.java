package net.cardforge.bridge.session;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.player.IGameEntitiesFactory;
import forge.game.player.Player;
import forge.game.player.PlayerController;

import net.cardforge.bridge.agent.AgentConfig;
import net.cardforge.bridge.agent.LlmClient;

/**
 * Lobby player da cadeira controlada pelo cliente.
 *
 * <p>Segue o mesmo contrato do {@code LobbyPlayerAi} do Forge: cria o
 * {@link Player} em campo e liga o controller.
 *
 * <p>Ha dois modos:
 * <ul>
 *   <li><b>cliente MCP</b> (padrao): o controller e um {@link RemoteController},
 *       que pergunta ao cliente da sessao MCP.</li>
 *   <li><b>agente de IA</b> (quando {@code CARDFORGE_AGENT_URL} esta definido):
 *       o controller e um {@code AgentController}, que pergunta ao servico de
 *       agentes (agent-table) por HTTP. E o mesmo codigo que roda no NeoForge,
 *       o que faz do bridge o harness de teste do caminho Java.</li>
 * </ul>
 */
public final class LobbyPlayerRemote extends LobbyPlayer implements IGameEntitiesFactory {

    private final GameSession session;
    private final int seat;
    /** Cliente HTTP do servico de agentes; null = modo cliente MCP. */
    private final LlmClient agentClient;
    private final String deckName;

    public LobbyPlayerRemote(final String name, final GameSession session, final int seat) {
        this(name, session, seat, null, null);
    }

    public LobbyPlayerRemote(final String name, final GameSession session, final int seat,
            final LlmClient agentClient, final String deckName) {
        super(name);
        this.session = session;
        this.seat = seat;
        this.agentClient = agentClient;
        this.deckName = deckName;
    }

    @Override
    public Player createIngamePlayer(final Game game, final int id) {
        final Player p = new Player(getName(), game, id);
        p.setFirstController(makeController(game, p));
        return p;
    }

    @Override
    public PlayerController createMindSlaveController(final Player master, final Player slave) {
        return makeController(slave.getGame(), slave);
    }

    private PlayerController makeController(final Game game, final Player p) {
        if (agentClient != null) {
            System.err.println("[bridge] cadeira " + seat + ": controller AGENTE (" + deckName + ")");
            return new net.cardforge.bridge.agent.LlmController(game, p, this, agentClient, seat, deckName);
        }
        System.err.println("[bridge] cadeira " + seat + ": controller cliente MCP");
        return new RemoteController(game, p, this, session, seat);
    }

    @Override
    public void hear(final LobbyPlayer player, final String message) {
        // cadeira remota: nao ha audio
    }

    /** O modo agente esta ligado? */
    public static boolean agentMode() {
        return AgentConfig.load().isEnabled();
    }
}
