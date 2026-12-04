package net.cardforge.bridge.session;

import forge.LobbyPlayer;
import forge.game.Game;
import forge.game.player.IGameEntitiesFactory;
import forge.game.player.Player;
import forge.game.player.PlayerController;

/**
 * Lobby player da cadeira controlada pelo cliente.
 *
 * <p>Segue o mesmo contrato do {@code LobbyPlayerAi} do Forge: cria o
 * {@link Player} em campo e liga o controller. A diferenca e que o controller e
 * um {@link RemoteController} (que pergunta ao cliente) em vez do
 * {@code PlayerControllerAi}.
 */
public final class LobbyPlayerRemote extends LobbyPlayer implements IGameEntitiesFactory {

    private final GameSession session;
    private final int seat;

    public LobbyPlayerRemote(final String name, final GameSession session, final int seat) {
        super(name);
        this.session = session;
        this.seat = seat;
    }

    @Override
    public Player createIngamePlayer(final Game game, final int id) {
        final Player p = new Player(getName(), game, id);
        p.setFirstController(new RemoteController(game, p, this, session, seat));
        return p;
    }

    @Override
    public PlayerController createMindSlaveController(final Player master, final Player slave) {
        return new RemoteController(slave.getGame(), slave, this, session, seat);
    }

    @Override
    public void hear(final LobbyPlayer player, final String message) {
        // cadeira remota: nao ha audio
    }
}
