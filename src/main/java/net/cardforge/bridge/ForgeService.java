package net.cardforge.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.card.CardRules;
import forge.card.ColorSet;
import forge.deck.CardPool;
import forge.deck.Deck;
import forge.deck.DeckFormat;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameLogEntry;
import forge.game.GameOutcome;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.Match;
import forge.game.player.RegisteredPlayer;
import forge.item.PaperCard;
import forge.player.GamePlayerUtil;
import forge.view.TimeLimitedCodeBlock;

import net.cardforge.bridge.session.GameSession;
import net.cardforge.bridge.session.SessionManager;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Operações da engine, expostas como métodos JSON-RPC.
 *
 * <p>Toda a lógica de regras (conferência de deck, resolução de stack, IA) vem da
 * engine; aqui só há tradução entre JSON e as classes do Forge.
 */
public final class ForgeService {

    private static final Gson GSON = new Gson();

    private ForgeService() {
    }

    // ------------------------------------------------------------------ dispatch
    public static JsonObject dispatch(final String method, final JsonObject params) {
        switch (method) {
            case "health":
                return health();
            case "card.lookup":
                return cardLookup(params);
            case "deck.conformance":
                return deckConformance(params);
            case "match.simulate":
                return matchSimulate(params);
            case "session.create":
                return sessionCreate(params);
            case "session.state":
                return sessionState(params);
            case "session.answer":
                return sessionAnswer(params);
            case "session.advance":
                return sessionAdvance(params);
            case "session.close":
                return sessionClose(params);
            default:
                throw new IllegalArgumentException("método desconhecido: " + method);
        }
    }

    // -------------------------------------------------------------------- health
    private static JsonObject health() {
        final JsonObject out = new JsonObject();
        final long start = System.currentTimeMillis();
        // NAO inicializa a engine aqui. Num bridge recem-subido o
        // FModel.initialize leva segundos, e o health check do cliente
        // (timeout curto) estourava -- o cliente achava que o bridge tinha
        // morrido e subia OUTRO bridge, que sobrescrevia o state file e
        // fazia as partidas em curso sumirem. O health so responde que o
        // processo esta vivo.
        final boolean init = ForgeContext.isInitialized();
        final int cards = init ? ForgeContext.cardCount() : 0;

        out.addProperty("ok", true);
        out.addProperty("cards", cards);
        out.addProperty("initialized", init);
        out.addProperty("boot_ms", ForgeContext.bootMillis());
        out.addProperty("health_call_ms", System.currentTimeMillis() - start);
        out.addProperty("java_version", System.getProperty("java.version"));
        out.addProperty("user_dir", System.getProperty("user.dir"));
        out.addProperty("cwd", System.getProperty("user.dir"));
        return out;
    }

    // ---------------------------------------------------------------- card lookup
    private static JsonObject cardLookup(final JsonObject params) {
        final String name = str(params, "name");
        final JsonObject out = new JsonObject();
        out.addProperty("query", name);

        final PaperCard paper = ForgeContext.db().getCard(name);
        if (paper == null) {
            out.addProperty("found", false);
            out.addProperty("implemented", false);
            return out;
        }

        final CardRules rules = paper.getRules();
        out.addProperty("found", true);
        out.addProperty("implemented", true);
        final String types = rules.getType() == null ? "" : rules.getType().toString();
        out.addProperty("name", rules.getName());
        out.addProperty("types", types);
        out.addProperty("mana_cost", String.valueOf(rules.getManaCost()));
        out.addProperty("oracle_text", rules.getOracleText());
        out.addProperty("power", rules.getPower());
        out.addProperty("toughness", rules.getToughness());
        out.addProperty("color_identity", colorString(rules.getColorIdentity()));
        out.addProperty("set_code", paper.getEdition() == null ? "" : paper.getEdition());
        out.addProperty("rarity", paper.getRarity() == null ? "" : paper.getRarity().toString());
        out.addProperty("is_legendary", types.contains("Legendary"));
        out.addProperty("is_land", types.contains("Land"));
        return out;
    }

    // ------------------------------------------------------------ deck conformance
    private static JsonObject deckConformance(final JsonObject params) {
        final String name = optStr(params, "name", "Deck");
        final String commander = optStr(params, "commander", "");
        final String formatName = optStr(params, "format", "Commander");

        final JsonObject out = new JsonObject();
        out.addProperty("deck", name);
        out.addProperty("format", formatName);

        final Deck deck = buildDeck(name, commander, params.getAsJsonObject("cards"));
        if (deck == null) {
            out.addProperty("legal", false);
            out.addProperty("error", "não foi possível montar o deck (cartas ausentes na engine?)");
            return out;
        }

        final DeckFormat format = resolveFormat(formatName);
        final JsonArray problems = new JsonArray();

        final String sizeProblem = format.getDeckConformanceProblem(deck);
        if (sizeProblem != null) {
            problems.add(problem("size", sizeProblem));
        }
        final String cmdProblem = format.getCommanderConformanceProblem(deck);
        if (cmdProblem != null) {
            problems.add(problem("commander", cmdProblem));
        }

        out.addProperty("legal", problems.size() == 0);
        out.add("problems", problems);
        out.addProperty("main_cards", deck.getMain().countAll());
        out.addProperty("commanders", deck.getCommanders().size());
        return out;
    }

    // -------------------------------------------------------------- match simulate
    private static JsonObject matchSimulate(final JsonObject params) {
        final JsonArray decksParam = params.getAsJsonArray("decks");
        final int games = params.has("games") ? params.get("games").getAsInt() : 1;
        final String formatName = optStr(params, "format", "Commander");
        final int clock = params.has("clock_s") ? params.get("clock_s").getAsInt() : 120;
        final JsonArray aiParam = params.getAsJsonArray("ai_profiles");

        final JsonObject out = new JsonObject();
        final JsonArray results = new JsonArray();
        final JsonObject scores = new JsonObject();

        if (decksParam == null || decksParam.size() < 2) {
            out.addProperty("ok", false);
            out.addProperty("error", "simulação precisa de pelo menos 2 decks");
            return out;
        }

        final List<String> playerNames = new ArrayList<>();
        final List<RegisteredPlayer> players = new ArrayList<>();
        final List<Deck> built = new ArrayList<>();
        final JsonArray missing = new JsonArray();

        for (int i = 0; i < decksParam.size(); i++) {
            final JsonObject d = decksParam.get(i).getAsJsonObject();
            final String deckName = optStr(d, "name", "Deck" + (i + 1));
            final String commander = optStr(d, "commander", "");
            final Deck deck = buildDeck(deckName, commander, d.getAsJsonObject("cards"));
            if (deck == null) {
                missing.add(deckName);
                continue;
            }
            built.add(deck);
            final String playerName = "Ai(" + (i + 1) + ")-" + deckName;
            playerNames.add(playerName);

            final RegisteredPlayer rp = RegisteredPlayer.forCommander(deck);
            String profile = "";
            if (aiParam != null && i < aiParam.size() && !aiParam.get(i).isJsonNull()) {
                profile = aiParam.get(i).getAsString();
            }
            rp.setPlayer(GamePlayerUtil.createAiPlayer(playerName, i, profile));
            players.add(rp);
        }

        if (players.size() < 2) {
            out.addProperty("ok", false);
            out.addProperty("error", "menos de 2 decks válidos");
            out.add("missing_decks", missing);
            return out;
        }

        final GameRules rules = new GameRules(resolveGameType(formatName));
        rules.setAppliedVariants(EnumSet.of(resolveGameType(formatName)));
        rules.setSimTimeout(clock);

        final Match match = new Match(rules, players, "MCP");
        final long start = System.currentTimeMillis();

        for (int g = 0; g < games; g++) {
            final Game game = match.createGame();
            game.setNoGUIUser();
            boolean timedOut = false;
            try {
                TimeLimitedCodeBlock.runWithTimeout(
                        () -> match.startGame(game), clock, TimeUnit.SECONDS);
            } catch (final Exception e) {
                timedOut = true;
            }

            final JsonObject gj = new JsonObject();
            gj.addProperty("game", g + 1);
            gj.addProperty("timed_out", timedOut);

            final GameOutcome outcome = game.getOutcome();
            if (outcome == null) {
                gj.addProperty("winner", (String) null);
                gj.addProperty("result", "unknown");
            } else if (outcome.isDraw()) {
                gj.addProperty("winner", (String) null);
                gj.addProperty("result", "draw");
                gj.addProperty("turns", outcome.getLastTurnNumber());
                scores.addProperty("draw", scores.has("draw") ? scores.get("draw").getAsInt() + 1 : 1);
            } else {
                final String winner = outcome.getWinningLobbyPlayer() == null
                        ? null : outcome.getWinningLobbyPlayer().getName();
                gj.addProperty("winner", winner);
                gj.addProperty("result", "win");
                gj.addProperty("turns", outcome.getLastTurnNumber());
                if (winner != null) {
                    scores.addProperty(winner, scores.has(winner) ? scores.get(winner).getAsInt() + 1 : 1);
                }
            }

            final List<GameLogEntry> log = game.getGameLog().getLogEntries(null);
            gj.addProperty("log_lines", log.size());
            if (!log.isEmpty()) {
                final JsonArray tail = new JsonArray();
                for (int i = Math.max(0, log.size() - 3); i < log.size(); i++) {
                    tail.add(log.get(i).toString());
                }
                gj.add("log_tail", tail);
            }
            results.add(gj);

            if (timedOut) {
                game.setGameOver(GameEndReason.Draw);
            }

            // Cada partida carrega o estado completo do jogo (tabuleiro, cemiterio,
            // libs). Sem liberar, o heap cresce a cada rodada e o JVM mata a si
            // mesmo com "arquivo de paginacao muito pequeno" em maquinas com RAM
            // apertada. O GC explicito aqui mantem o bridge vivo em ligas longas.
            System.gc();
        }

        out.addProperty("ok", true);
        out.addProperty("games", games);
        out.addProperty("elapsed_ms", System.currentTimeMillis() - start);
        out.add("players", GSON.toJsonTree(playerNames));
        out.add("results", results);
        out.add("scores", scores);
        if (missing.size() > 0) {
            out.add("missing_decks", missing);
        }
        return out;
    }

    // ------------------------------------------------------------------- sessao
    /**
     * Cria uma partida interativa: uma cadeira e controlada pelo cliente
     * (o resto e IA do Forge). O jogo roda em thread propria no bridge.
     */
    private static JsonObject sessionCreate(final JsonObject params) {
        final JsonArray decksParam = params.getAsJsonArray("decks");
        final JsonObject out = new JsonObject();

        if (decksParam == null || decksParam.size() < 2) {
            out.addProperty("ok", false);
            out.addProperty("error", "sessão precisa de pelo menos 2 decks");
            return out;
        }

        final List<Deck> built = new ArrayList<>();
        final JsonArray missing = new JsonArray();
        for (int i = 0; i < decksParam.size(); i++) {
            final JsonObject d = decksParam.get(i).getAsJsonObject();
            final String deckName = optStr(d, "name", "Deck" + (i + 1));
            final Deck deck = buildDeck(deckName, optStr(d, "commander", ""), d.getAsJsonObject("cards"));
            if (deck == null) {
                missing.add(deckName);
                continue;
            }
            built.add(deck);
        }
        if (built.size() < 2) {
            out.addProperty("ok", false);
            out.addProperty("error", "menos de 2 decks válidos");
            out.add("missing_decks", missing);
            return out;
        }

        final List<Integer> interactiveSeats = new ArrayList<>();
        final JsonArray interactiveParam = params.getAsJsonArray("interactive_seats");
        if (interactiveParam != null && interactiveParam.size() > 0) {
            for (int i = 0; i < interactiveParam.size(); i++) {
                if (!interactiveParam.get(i).isJsonNull()) {
                    interactiveSeats.add(interactiveParam.get(i).getAsInt());
                }
            }
        } else if (params.has("interactive_seat") && !params.get("interactive_seat").isJsonNull()) {
            interactiveSeats.add(params.get("interactive_seat").getAsInt());
        }
        if (interactiveSeats.isEmpty()) {
            interactiveSeats.add(0);
        }
        for (final Integer seat : interactiveSeats) {
            if (seat < 0 || seat >= built.size()) {
                out.addProperty("ok", false);
                out.addProperty("error", "interactive_seat fora de faixa");
                return out;
            }
        }

        final List<String> profiles = new ArrayList<>();
        final JsonArray aiParam = params.getAsJsonArray("ai_profiles");
        for (int i = 0; i < built.size(); i++) {
            profiles.add(aiParam != null && i < aiParam.size() && !aiParam.get(i).isJsonNull()
                    ? aiParam.get(i).getAsString() : "Default");
        }

        final int clock = params.has("clock_s") ? params.get("clock_s").getAsInt() : 120;
        final int answerTimeout = params.has("answer_timeout_s")
                ? params.get("answer_timeout_s").getAsInt() : 60;

        final GameSession session = SessionManager.create(built, profiles, interactiveSeats,
                resolveGameType(optStr(params, "format", "Commander")), clock, answerTimeout * 1000L);

        out.addProperty("ok", true);
        out.addProperty("session_id", session.id());
        final JsonArray seatsArr = new JsonArray();
        for (final Integer s : interactiveSeats) {
            seatsArr.add(s);
        }
        out.add("interactive_seats", seatsArr);
        out.addProperty("interactive_seat", interactiveSeats.get(0));
        out.addProperty("interactive_name",
                SessionManager.seatName(interactiveSeats.get(0), built.get(interactiveSeats.get(0)).getName()));
        out.addProperty("answer_timeout_s", answerTimeout);
        out.add("state", session.state());
        return out;
    }

    private static JsonObject sessionState(final JsonObject params) {
        final GameSession session = SessionManager.get(optStr(params, "session_id", ""));
        final JsonObject out = new JsonObject();
        if (session == null) {
            out.addProperty("ok", false);
            out.addProperty("error", "sessão não encontrada");
            return out;
        }
        out.addProperty("ok", true);
        out.add("state", session.state());
        return out;
    }

    private static JsonObject sessionAnswer(final JsonObject params) {
        final GameSession session = SessionManager.get(optStr(params, "session_id", ""));
        final JsonObject out = new JsonObject();
        if (session == null) {
            out.addProperty("ok", false);
            out.addProperty("error", "sessão não encontrada");
            return out;
        }
        if (!params.has("question_id") || params.get("question_id").isJsonNull()) {
            out.addProperty("ok", false);
            out.addProperty("error", "question_id obrigatório");
            return out;
        }
        final JsonObject answer = new JsonObject();
        if (params.has("choice") && !params.get("choice").isJsonNull()) {
            answer.add("choice", params.get("choice"));
        }
        if (params.has("value") && !params.get("value").isJsonNull()) {
            answer.add("value", params.get("value"));
        }
        if (params.has("text") && !params.get("text").isJsonNull()) {
            answer.add("text", params.get("text"));
        }
        session.answer(params.get("question_id").getAsLong(), answer);
        out.addProperty("ok", true);
        return out;
    }

    private static JsonObject sessionAdvance(final JsonObject params) {
        final GameSession session = SessionManager.get(optStr(params, "session_id", ""));
        final JsonObject out = new JsonObject();
        if (session == null) {
            out.addProperty("ok", false);
            out.addProperty("error", "sessão não encontrada");
            return out;
        }
        final int waitS = params.has("wait_s") ? params.get("wait_s").getAsInt() : 30;
        final JsonObject question = session.awaitPending(waitS * 1000L);
        out.addProperty("ok", true);
        out.addProperty("has_question", question != null);
        out.add("state", session.state());
        return out;
    }

    private static JsonObject sessionClose(final JsonObject params) {
        final String id = optStr(params, "session_id", "");
        final JsonObject out = new JsonObject();
        SessionManager.close(id);
        out.addProperty("ok", true);
        out.addProperty("closed", id);
        return out;
    }

    // -------------------------------------------------------------------- helpers
    private static Deck buildDeck(final String name, final String commander, final JsonObject cards) {
        if (cards == null) {
            return null;
        }
        final Deck deck = new Deck(name);
        final CardPool main = deck.getOrCreate(DeckSection.Main);
        for (final Map.Entry<String, JsonElement> e : cards.entrySet()) {
            try {
                main.add(e.getKey(), "", e.getValue().getAsInt());
            } catch (final RuntimeException ex) {
                // carta não encontrada na engine: segue sem ela, o caller reporta
            }
        }
        if (commander != null && !commander.isEmpty()) {
            try {
                deck.getOrCreate(DeckSection.Commander).add(commander, "", 1);
            } catch (final RuntimeException ex) {
                return null;
            }
        }
        deck.setDeckFormat(DeckFormat.Commander);
        return deck;
    }

    private static DeckFormat resolveFormat(final String name) {
        for (final DeckFormat f : DeckFormat.values()) {
            if (f.name().equalsIgnoreCase(name)) {
                return f;
            }
        }
        return DeckFormat.Commander;
    }

    private static GameType resolveGameType(final String name) {
        for (final GameType t : GameType.values()) {
            if (t.name().equalsIgnoreCase(name)) {
                return t;
            }
        }
        return GameType.Commander;
    }

    private static JsonObject problem(final String code, final String message) {
        final JsonObject p = new JsonObject();
        p.addProperty("code", code);
        p.addProperty("message", message);
        return p;
    }

    private static String colorString(final ColorSet set) {
        if (set == null) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        final byte c = set.getColor();
        if ((c & ColorSet.W.getColor()) != 0) {
            sb.append('W');
        }
        if ((c & ColorSet.U.getColor()) != 0) {
            sb.append('U');
        }
        if ((c & ColorSet.B.getColor()) != 0) {
            sb.append('B');
        }
        if ((c & ColorSet.R.getColor()) != 0) {
            sb.append('R');
        }
        if ((c & ColorSet.G.getColor()) != 0) {
            sb.append('G');
        }
        return sb.toString();
    }

    private static String str(final JsonObject o, final String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static String optStr(final JsonObject o, final String key, final String fallback) {
        if (o != null && o.has(key) && !o.get(key).isJsonNull()) {
            return o.get(key).getAsString();
        }
        return fallback;
    }

    /** Parse helper usado pelo servidor HTTP. */
    public static JsonObject parseObject(final String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }

    /** Utilitário de debug: mapa ordenado. */
    public static Map<String, Object> emptyMap() {
        return new LinkedHashMap<>();
    }
}
