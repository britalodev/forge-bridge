package net.cardforge.bridge.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import forge.game.Game;
import forge.game.GameLogEntry;
import forge.game.GameOutcome;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Uma partida interativa.
 *
 * <p>O jogo roda numa thread própria (como no modo {@code sim} do Forge), mas a
 * cadeira do cliente não é a IA: quando o motor precisa de uma decisão, o
 * {@link RemoteController} publica uma "pergunta" aqui e bloqueia até o cliente
 * responder.
 *
 * <p>O protocolo é de pergunta/resposta por id:
 * <pre>
 *   cliente -&gt; session.state      : devolve a pergunta pendente (com id)
 *   cliente -&gt; session.answer     : responde por id
 * </pre>
 * Se o cliente não responder dentro do timeout, a pergunta expira e a IA assume
 * a decisão (o jogo nunca trava por causa do cliente).
 */
public final class GameSession {

    /** Pergunta publicada, à espera de resposta. */
    public static final class Question {
        public final long id;
        public final int seat;
        public final String kind;
        public final String title;
        public final String prompt;
        public final JsonArray options;
        public final JsonObject extra;
        public final int min;
        public final int max;

        Question(final long id, final int seat, final String kind, final String title,
                final String prompt, final JsonArray options, final JsonObject extra,
                final int min, final int max) {
            this.id = id;
            this.seat = seat;
            this.kind = kind;
            this.title = title;
            this.prompt = prompt;
            this.options = options;
            this.extra = extra;
            this.min = min;
            this.max = max;
        }

        public JsonObject toJson() {
            final JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("seat", seat);
            o.addProperty("kind", kind);
            o.addProperty("title", title);
            o.addProperty("prompt", prompt);
            o.addProperty("min", min);
            o.addProperty("max", max);
            o.add("options", options);
            if (extra != null && extra.entrySet().size() > 0) {
                o.add("context", extra);
            }
            return o;
        }
    }

    private final String id;
    private Game game;
    private final List<Integer> interactiveSeats;
    private final String interactiveName;
    private final long answerTimeoutMs;
    /** Nomes das cadeiras, na ordem em que foram criadas (índice = assento). */
    private final List<String> seatNames = new ArrayList<>();

    private final AtomicLong seq = new AtomicLong();
    private final ConcurrentHashMap<Long, Question> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, JsonObject> answers = new ConcurrentHashMap<>();
    private final Object lock = new Object();

    private volatile String status = "running";
    private volatile JsonObject outcome = new JsonObject();
    private volatile Thread thread;

    public GameSession(final String id, final Game game, final List<Integer> interactiveSeats,
            final String interactiveName, final long answerTimeoutMs) {
        this.id = id;
        this.game = game;
        this.interactiveSeats = new ArrayList<>(interactiveSeats);
        this.interactiveName = interactiveName;
        this.answerTimeoutMs = answerTimeoutMs;
    }

    /** O jogo so existe depois do {@code Match.createGame()}. */
    public void setGame(final Game game) {
        this.game = game;
    }

    /** Registra o nome de uma cadeira (ordem de assento). */
    public void addSeatName(final String name) {
        seatNames.add(name);
    }

    public String id() {
        return id;
    }

    public String status() {
        return status;
    }

    public JsonObject outcome() {
        return outcome;
    }

    /** Registra a thread que roda o jogo (para encerrar). */
    public void setThread(final Thread t) {
        this.thread = t;
    }

    // ------------------------------------------------------------------ perguntas
    /**
     * Publica uma pergunta e bloqueia até a resposta do cliente.
     *
     * @return a resposta ({@code choice}, {@code value}, {@code text}) ou
     *         {@code null} se o cliente não respondeu a tempo.
     */
    public JsonObject ask(final int seat, final String kind, final String title, final String prompt,
            final JsonArray options, final JsonObject extra, final int min, final int max) {
        final long qid = seq.incrementAndGet();
        final Question q = new Question(qid, seat, kind, title, prompt, options, extra, min, max);
        pending.put(qid, q);
        try {
            synchronized (lock) {
                final long deadline = System.currentTimeMillis() + answerTimeoutMs;
                while (!answers.containsKey(qid)) {
                    final long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) {
                        break;
                    }
                    try {
                        lock.wait(wait);
                    } catch (final InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            pending.remove(qid);
        }
        final JsonObject answer = answers.remove(qid);
        if (answer == null) {
            return null;
        }
        answer.addProperty("question_id", qid);
        return answer;
    }

    /** Entrega a resposta do cliente. */
    public void answer(final long questionId, final JsonObject answer) {
        synchronized (lock) {
            answers.put(questionId, answer);
            lock.notifyAll();
        }
    }

    /** A pergunta que está esperando resposta (a mais antiga), ou null. */
    public JsonObject pendingQuestion() {
        Question best = null;
        for (final Question q : pending.values()) {
            if (best == null || q.id < best.id) {
                best = q;
            }
        }
        return best == null ? null : best.toJson();
    }

    /** Espera até haver uma pergunta pendente (ou o jogo acabar). */
    public JsonObject awaitPending(final long waitMs) {
        final long deadline = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < deadline) {
            final JsonObject q = pendingQuestion();
            if (q != null) {
                return q;
            }
            if (!"running".equals(status)) {
                return null;
            }
            try {
                Thread.sleep(50L);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return pendingQuestion();
    }

    // -------------------------------------------------------------------- estado
    /** Estado público da partida + a pergunta pendente. */
    public JsonObject state() {
        final JsonObject out = new JsonObject();
        out.addProperty("session_id", id);
        out.addProperty("status", status);
        out.addProperty("interactive_seat", interactiveSeats.isEmpty() ? -1 : interactiveSeats.get(0));
        final JsonArray seatsInteractive = new JsonArray();
        for (final Integer s : interactiveSeats) {
            seatsInteractive.add(s);
        }
        out.add("interactive_seats", seatsInteractive);
        out.addProperty("interactive_name", interactiveName);

        try {
            out.addProperty("turn", game.getPhaseHandler().getTurn());
            out.addProperty("phase", String.valueOf(game.getPhaseHandler().getPhase()));
            final Player priority = game.getPhaseHandler().getPriorityPlayer();
            out.addProperty("priority_player", priority == null ? null : priority.getName());
        } catch (final RuntimeException e) {
            // jogo ainda nao comecou: sem fase
        }

        final JsonArray seats = new JsonArray();
        // getPlayers() devolve so quem ainda esta em jogo: um jogador que
        // perdeu sai do estado e o resultado final ficaria sem os perdedores.
        // getRegisteredPlayers() traz a mesa completa.
        for (final Player p : game.getRegisteredPlayers()) {
            final JsonObject s = new JsonObject();
            final int idx = seatNames.indexOf(p.getName());
            s.addProperty("seat", idx);
            s.addProperty("name", p.getName());
            s.addProperty("interactive", interactiveSeats.contains(idx));
            s.addProperty("in_game", game.getPlayers().contains(p));
            s.addProperty("life", p.getLife());
            s.addProperty("hand_size", p.getZone(ZoneType.Hand).size());
            s.addProperty("library_count", p.getZone(ZoneType.Library).size());
            s.addProperty("graveyard_count", p.getZone(ZoneType.Graveyard).size());
            s.add("battlefield", cardsJson(p.getCardsIn(ZoneType.Battlefield)));
            if (interactiveSeats.contains(idx)) {
                // a mao de TODA cadeira interativa e visivel: numa mesa de
                // agentes cada um precisa da SUA mao, nao so a da cadeira 0.
                s.add("hand", cardsJson(p.getCardsIn(ZoneType.Hand)));
            }
            seats.add(s);
        }
        out.add("seats", seats);

        final JsonObject question = pendingQuestion();
        out.add("question", question);

        final JsonObject res = outcome;
        if (res != null && res.entrySet().size() > 0) {
            out.add("result", res);
        }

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

    /** Chamado quando a partida termina. */
    public void finish(final GameOutcome gameOutcome) {
        final JsonObject res = new JsonObject();
        if (gameOutcome == null) {
            res.addProperty("result", "unknown");
        } else if (gameOutcome.isDraw()) {
            res.addProperty("result", "draw");
            res.addProperty("turns", gameOutcome.getLastTurnNumber());
        } else {
            res.addProperty("result", "win");
            res.addProperty("winner", gameOutcome.getWinningLobbyPlayer() == null
                    ? null : gameOutcome.getWinningLobbyPlayer().getName());
            res.addProperty("turns", gameOutcome.getLastTurnNumber());
        }
        this.outcome = res;
        this.status = "finished";
    }

    /** Encerra a partida e libera a thread. */
    public void close() {
        this.status = "closed";
        final Thread t = this.thread;
        if (t != null) {
            t.interrupt();
        }
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    // -------------------------------------------------------------------- helpers
    /** Descreve uma carta para o cliente. */
    public static JsonObject cardJson(final Card c) {
        final JsonObject o = new JsonObject();
        o.addProperty("id", c.getId());
        o.addProperty("name", c.getName());
        o.addProperty("type", c.getType() == null ? null : c.getType().toString());
        o.addProperty("pt", c.getBasePower() + "/" + c.getBaseToughness());
        o.addProperty("current_pt", c.getCurrentPower() + "/" + c.getCurrentToughness());
        o.addProperty("controller", c.getController() == null ? null : c.getController().getName());
        o.addProperty("zone", c.getZone() == null ? null : String.valueOf(c.getZone().getZoneType()));
        // Texto de regra: sem ele o agente so ve nome e P/T, e joga as cegas.
        final String oracle = c.getOracleText();
        if (oracle != null && !oracle.trim().isEmpty()) {
            o.addProperty("text", oracle.trim());
        }
        return o;
    }

    public static JsonArray cardsJson(final CardCollectionView view) {
        final JsonArray arr = new JsonArray();
        if (view == null) {
            return arr;
        }
        for (final Card c : view) {
            arr.add(cardJson(c));
        }
        return arr;
    }

    /** Opção simples (texto). */
    public static JsonObject option(final String label) {
        final JsonObject o = new JsonObject();
        o.addProperty("label", label);
        return o;
    }

    /** Opção de carta. */
    public static JsonObject option(final Card c) {
        final JsonObject o = cardJson(c);
        o.addProperty("label", cardLabel(c));
        return o;
    }

    /** Opção de permanent no tabuleiro (com dono). */
    public static JsonObject option(final Card c, final String extraLabel) {
        final JsonObject o = cardJson(c);
        o.addProperty("label", extraLabel != null ? extraLabel : cardLabel(c));
        return o;
    }

    /**
     * Rótulo de uma carta.
     *
     * <p>Só criaturas têm P/T: mostrar "0/0" num terreno confunde o modelo, que
     * passa a achar que existe uma criatura 0/0 na mão.
     */
    public static String cardLabel(final Card c) {
        final String nome = c.getName();
        if (c.getType() == null || !c.getType().isCreature()) {
            return nome;
        }
        return nome + " (" + c.getBasePower() + "/" + c.getBaseToughness() + ")";
    }

    /** Índices escolhidos na resposta. */
    public static List<Integer> choice(final JsonObject answer) {
        final List<Integer> out = new ArrayList<>();
        if (answer == null || !answer.has("choice") || answer.get("choice").isJsonNull()) {
            return out;
        }
        try {
            for (final com.google.gson.JsonElement e : answer.getAsJsonArray("choice")) {
                out.add(e.getAsInt());
            }
        } catch (final RuntimeException ex) {
            return out;
        }
        return out;
    }

    /** Valor numérico da resposta. */
    public static Integer value(final JsonObject answer) {
        if (answer == null || !answer.has("value") || answer.get("value").isJsonNull()) {
            return null;
        }
        try {
            return answer.get("value").getAsInt();
        } catch (final RuntimeException ex) {
            return null;
        }
    }

    /** Texto da resposta. */
    public static String text(final JsonObject answer) {
        if (answer == null || !answer.has("text") || answer.get("text").isJsonNull()) {
            return null;
        }
        try {
            return answer.get("text").getAsString();
        } catch (final RuntimeException ex) {
            return null;
        }
    }

    /** Marcador de "nenhuma opcao" para clientes que preferem. */
    public static JsonPrimitive none() {
        return new JsonPrimitive("none");
    }

    /** Descricao de um spell para o cliente. */
    public static JsonObject spellJson(final forge.game.spellability.SpellAbility sa) {
        final JsonObject o = new JsonObject();
        final Card host = sa.getHostCard();
        o.addProperty("card", host == null ? null : host.getName());
        o.addProperty("id", host == null ? null : host.getId());
        o.addProperty("type", host == null || host.getType() == null ? null : host.getType().toString());
        o.addProperty("ability", sa.toString());
        o.addProperty("mana_cost", sa.getPayCosts() == null ? null : sa.getPayCosts().toString());
        return o;
    }
}
