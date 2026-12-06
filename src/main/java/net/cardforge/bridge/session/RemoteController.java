package net.cardforge.bridge.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.LobbyPlayer;
import forge.ai.ComputerUtil;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilCost;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.phase.PhaseType;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.PlayerController.BinaryChoiceType;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Controller da cadeira controlada pelo cliente.
 *
 * <p>Estende o {@code PlayerControllerAi} do Forge: toda a mecânica (pagar mana,
 * resolver a stack, combate, triggers) continua sendo a da engine. O que muda e
 * o ponto de decisao â€” em vez do a heuristica da IA escolher, a pergunta vai
 * para o cliente.
 *
 * <p>Se o cliente nao responder a tempo, a decisao volta para a IA (o jogo
 * nunca trava por causa do cliente).
 */
public class RemoteController extends PlayerControllerAi {

    private final GameSession session;
    private final int seat;
    /**
     * Ids das cartas cujo cast foi rejeitado pela engine neste turno.
     *
     * <p>Usa o id da CARTA (estavel) e nao a identidade do {@code SpellAbility}:
     * a engine recria as instancias a cada enumeracao, e {@code equals} compara
     * o id de instancia, entao um {@code List<SpellAbility>} nunca casaria.
     */
    private final Set<Integer> falhas = new HashSet<>();
    /** Turno em que {@link #falhas} foi populado (para limpar na virada). */
    private int turnoDasFalhas = -1;

    public RemoteController(final Game game, final Player player, final LobbyPlayer lobby,
            final GameSession session, final int seat) {
        super(game, player, lobby);
        this.session = session;
        this.seat = seat;
    }

    // ------------------------------------------------------------------ helpers
    private JsonObject ask(final String kind, final String title, final String prompt,
            final JsonArray options, final JsonObject extra, final int min, final int max) {
        return session.ask(seat, kind, title, prompt, options, extra, min, max);
    }

    private static JsonObject ctx(final String key, final Object value) {
        final JsonObject o = new JsonObject();
        if (value != null) {
            o.addProperty(key, String.valueOf(value));
        }
        return o;
    }

    /** Descricao curta de uma carta. So criaturas tem P/T. */
    private static String label(final Card c) {
        return GameSession.cardLabel(c);
    }

    /**
     * O spell pode ser conjurado AGORA?
     *
     * <p>A engine pergunta tambem a cadeira que nao esta jogando (prioridade).
     * Oferecer uma criatura fora da fase principal faz o motor recusar a
     * conjuracao, dar rollback e perguntar de novo -- loop. Entao aqui valida o
     * timing: feitiços so na fase principal, instantes a qualquer momento.
     */
    /** O turno principal pertence a esta cadeira? */
    private boolean isMyMainPhase() {
        try {
            final PhaseType phase = getGame().getPhaseHandler().getPhase();
            if (phase != PhaseType.MAIN1 && phase != PhaseType.MAIN2) {
                return false;
            }
            final Player turn = getGame().getPhaseHandler().getPlayerTurn();
            return turn == null || turn.equals(player);
        } catch (final RuntimeException e) {
            return false;
        }
    }

    private boolean canPlayNow(final SpellAbility sa) {
        try {
            if (!sa.canPlay()) {
                return false;
            }
            final Card host = sa.getHostCard();
            if (host == null) {
                return false;
            }
            if (sa.isLandAbility()) {
                // terra so no turno principal do proprio jogador: oferecer fora
                // disso faz a engine recusar a jogada e perguntar de novo.
                return isMyMainPhase();
            }
            // so oferece o que o jogador consegue pagar: caso contrario o motor
            // recusa a conjuracao ("could not be put on the stack") e pergunta
            // de novo, em loop.
            if (!ComputerUtilCost.canPayCost(sa, player, false)) {
                return false;
            }
            if (isMyMainPhase()) {
                return true;
            }
            // fora do meu turno principal: so instantes (respostas).
            return host.isInstant();
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /**
     * Limpa o registro de falhas quando o turno vira.
     *
     * <p>Uma carta que falhou no turno passado pode ser tentada de novo: o
     * motivo da falha (mana insuficiente, timing) ja mudou.
     */
    private void limparFalhasSeVirouTurno() {
        try {
            final int turno = getGame().getPhaseHandler().getTurn();
            if (turno != turnoDasFalhas) {
                turnoDasFalhas = turno;
                falhas.clear();
            }
        } catch (final RuntimeException e) {
            // jogo ainda nao comecou: sem turno, sem limpeza
        }
    }

    /** A carta desta spell ja teve o cast rejeitado neste turno? */
    private boolean cartaJaFalhou(final SpellAbility sa) {
        if (sa == null) {
            return false;
        }
        final Card host = sa.getHostCard();
        return host != null && falhas.contains(host.getId());
    }

    /**
     * Spells jogaveis agora.
     *
     * <p>Usa a mesma enumeracao da IA ({@code ComputerUtilAbility}), que ja
     * respeita fase, timing (instante x feitiço) e cartas disponiveis. Offers
     * only what the engine would actually accept: offering a creature during
     * the upkeep makes the engine roll the cast back and ask again.
     *
     * <p>Inclui spells COM alvo: o alvo e escolhido pelo cliente em
     * {@link #escolherAlvos}, no mesmo ponto em que a IA escolheria.
     */
    private List<SpellAbility> playableSpells() {
        final List<SpellAbility> out = new ArrayList<>();
        limparFalhasSeVirouTurno();
        try {
            final CardCollection cards = ComputerUtilAbility.getAvailableCards(getGame(), player);
            for (final SpellAbility sa : ComputerUtilAbility.getSpellAbilities(cards, player)) {
                if (cartaJaFalhou(sa)) {
                    continue; // ja falhou neste turno: nao oferecer de novo
                }
                if (temAlvoLegal(sa)) {
                    continue; // spell com alvo, mas nenhum alvo valido agora
                }
                if (canPlayNow(sa)) {
                    out.add(sa);
                }
            }
            return out;
        } catch (final RuntimeException e) {
            // fallback: tudo que a mao pode oferecer
            for (final Card c : player.getCardsIn(ZoneType.Hand)) {
                for (final SpellAbility sa : c.getAllPossibleAbilities(player, true)) {
                    if (cartaJaFalhou(sa)) {
                        continue;
                    }
                    if (temAlvoLegal(sa)) {
                        continue;
                    }
                    if (canPlayNow(sa)) {
                        out.add(sa);
                    }
                }
            }
            return out;
        }
    }

    /**
     * O spell precisa de alvo e NAO ha alvo legal agora?
     *
     * <p>Sem este filtro, um spell como "Impeccable Timing" (exige criatura
     * atacando ou bloqueando) e oferecido durante a fase principal, onde nao
     * existe tal criatura. O cast e recusado, a carta volta para a lista e o
     * motor pergunta de novo -- laco infinito, com o agente travado.
     *
     * <p>{@code hasCandidates} e a mesma checagem que a IA faz
     * ({@code SpellAbilityAi.doTriggerNoCost}): a carta so e jogada se houver
     * alvo valido no tabuleiro.
     */
    private boolean temAlvoLegal(final SpellAbility sa) {
        try {
            if (!sa.usesTargeting()) {
                return false;
            }
            final TargetRestrictions tr = sa.getTargetRestrictions();
            if (tr == null) {
                return false;
            }
            return !tr.hasCandidates(sa);
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /** Quantos alvos o spell exige, no minimo. */
    private int minTargets(final SpellAbility sa) {
        try {
            final TargetRestrictions tr = sa.getTargetRestrictions();
            final Card host = sa.getHostCard();
            if (tr == null || host == null) {
                return 1;
            }
            return Math.max(1, tr.getMinTargets(host, sa));
        } catch (final RuntimeException e) {
            return 1;
        }
    }

    /** Quantos alvos o spell aceita, no maximo. */
    private int maxTargets(final SpellAbility sa) {
        try {
            final TargetRestrictions tr = sa.getTargetRestrictions();
            final Card host = sa.getHostCard();
            if (tr == null || host == null) {
                return 1;
            }
            return Math.max(1, tr.getMaxTargets(host, sa));
        } catch (final RuntimeException e) {
            return 1;
        }
    }

    /**
     * Pergunta ao cliente o alvo (ou os alvos) de um spell e registra na spell.
     *
     * <p>Espelha o que a IA faz em {@code SpellAbilityAi.doTriggerNoCost}:
     * {@code resetTargets()} e depois {@code getTargets().add(...)}. A engine
     * valida o alvo no {@code addToStack} ({@code hasLegalTargeting}), e um
     * spell com alvo e rejeitado ("couldn't add to stack, failed to target")
     * se os alvos nao estiverem registrados.
     *
     * @return true se o spell ficou com a quantidade de alvos exigida
     */
    private boolean escolherAlvos(final SpellAbility sa) {
        try {
            final List<GameObject> candidates = new ArrayList<>();
            for (final Player p : getGame().getPlayers()) {
                for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                    // canTarget(entity, false): sem o "fizzle check", que exige o
                    // jogo resolvido e devolve false durante a declaracao.
                    if (sa.canTarget(c, false)) {
                        candidates.add(c);
                    }
                }
                if (sa.canTarget(p, false)) {
                    candidates.add(p);
                }
            }
            if (candidates.isEmpty()) {
                return false;
            }
            final int min = minTargets(sa);
            final int max = maxTargets(sa);
            final JsonArray options = new JsonArray();
            for (final GameObject go : candidates) {
                final JsonObject o = new JsonObject();
                if (go instanceof Card) {
                    final Card c = (Card) go;
                    o.add("card", GameSession.cardJson(c));
                    o.addProperty("label", c.getType() == null || !c.getType().isCreature()
                            ? c.getName()
                            : c.getName() + " (" + c.getCurrentPower() + "/" + c.getCurrentToughness() + ")");
                    o.addProperty("owner", c.getController() == null ? null : c.getController().getName());
                } else {
                    o.addProperty("label", go.toString());
                    o.addProperty("owner", go.toString());
                }
                options.add(o);
            }
            final JsonObject extra = GameSession.spellJson(sa);
            final JsonObject answer = ask("target", "Escolha o alvo",
                    max > 1 ? ("Escolha " + min + " a " + max + " alvo(s).")
                            : "Para qual alvo?",
                    options, extra, min, max);
            if (answer == null) {
                return false;
            }
            final List<Integer> choice = GameSession.choice(answer);
            if (choice.isEmpty()) {
                return false;
            }
            // A IA comeca do zero tambem: resetTargets() troca o TargetChoices.
            sa.resetTargets();
            int escolhidos = 0;
            for (final Integer i : choice) {
                if (i >= 0 && i < candidates.size()) {
                    sa.getTargets().add(candidates.get(i));
                    escolhidos++;
                }
            }
            return escolhidos >= min;
        } catch (final RuntimeException e) {
            return false;
        }
    }

    // --------------------------------------------------------------- conjuracao
    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        final List<SpellAbility> candidates = playableSpells();
        if (candidates.isEmpty()) {
            // nada a conjurar agora: o mesmo contrato da IA (null = passar
            // prioridade). Lista vazia faria o motor perguntar de novo em loop.
            return null;
        }

        final JsonArray options = new JsonArray();
        for (final SpellAbility sa : candidates) {
            final JsonObject o = GameSession.spellJson(sa);
            o.addProperty("label", label(sa.getHostCard()));
            options.add(o);
        }
        final JsonObject extra = new JsonObject();
        // A mao vai no contexto: sem ela o agente nao sabe o que tem para
        // jogar (a lista de opcoes so traz o que a engine aceita agora).
        extra.add("hand", GameSession.cardsJson(player.getCardsIn(ZoneType.Hand)));
        extra.addProperty("hand_size", player.getZone(ZoneType.Hand).size());
        final JsonObject answer = ask("spell", "O que voce conjura?",
                "Escolha o spell (ou nao responda para passar prioridade).",
                options, extra, 0, 1);
        if (answer == null) {
            return super.chooseSpellAbilityToPlay();
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (choice.isEmpty()) {
            // null = "nada a conjurar agora" (mesmo contrato da IA: lista vazia
            // faria o motor perguntar de novo em loop).
            return null;
        }
        final int idx = choice.get(0);
        if (idx < 0 || idx >= candidates.size()) {
            return null;
        }
        final SpellAbility chosen = candidates.get(idx);
        // Spells COM alvo: a engine exige alvo legal no momento de addToStack
        // (MagicStack.hasLegalTargeting -> isTargetNumberValid). A IA escolhe o
        // alvo dentro de chooseSpellAbilityToPlay (SpellAbilityAi.doTriggerNoCost
        // -> resetTargets() + getTargets().add(...)), mas a nossa cadeira remota
        // sobrescreve esse metodo e nunca passa por ali -- entao o alvo precisa
        // ser escolhido aqui, no mesmo ponto em que a IA escolheria.
        if (chosen.usesTargeting() && !escolherAlvos(chosen)) {
            // sem alvo valido: nao conjura. O spell volta a ser oferecido no
            // proximo turno (o registro de falhas so marca casts RECUSADOS).
            return null;
        }
        return Collections.singletonList(chosen);
    }

    /**
     * Cast rejeitado pela engine (custo insuficiente, alvo ilegal, timing).
     *
     * <p>A engine da rollback e volta a perguntar. Se o agente oferecer de novo
     * o mesmo spell, o jogo fica preso em loop: por isso os casts que falharam
     * saem da lista de candidatos ate o proximo turno.
     *
     * <p>Nota: {@code playChosenSpellAbility} da IA sempre devolve {@code true}
     * (o retorno de {@code playWithRollback} e descartado dentro dela), entao
     * {@code playWithRollback} -- que devolve o resultado real do rollback -- e
     * o unico ponto onde a falha pode ser observada.
     */
    @Override
    public boolean playWithRollback(final SpellAbility sa,
            final java.util.function.Consumer<SpellAbility> deferredAction) {
        final boolean ok = super.playWithRollback(sa, deferredAction);
        if (!ok && sa != null && sa.getHostCard() != null) {
            // cast recusado: a carta sai da lista de candidatos (a engine
            // rollback e volta a perguntar; sem isso o agente fica em loop e
            // cada rollback tira um snapshot do estado -- memoria explode).
            falhas.add(sa.getHostCard().getId());
        }
        return ok;
    }

    @Override
    public List<SpellAbility> chooseSaToActivateFromOpeningHand(final List<SpellAbility> usableFromOpeningHand) {
        if (usableFromOpeningHand == null || usableFromOpeningHand.isEmpty()) {
            return Collections.emptyList();
        }
        final JsonArray options = new JsonArray();
        for (final SpellAbility sa : usableFromOpeningHand) {
            final JsonObject o = GameSession.spellJson(sa);
            o.addProperty("label", label(sa.getHostCard()));
            options.add(o);
        }
        final JsonObject answer = ask("activate_hand", "Ativa alguma capacidade na mao?",
                "Escolha a capacidade (ou nao responda para passar).",
                options, null, 0, 1);
        if (answer == null) {
            return super.chooseSaToActivateFromOpeningHand(usableFromOpeningHand);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (choice.isEmpty()) {
            return null;
        }
        final int idx = choice.get(0);
        if (idx < 0 || idx >= usableFromOpeningHand.size()) {
            return null;
        }
        return Collections.singletonList(usableFromOpeningHand.get(idx));
    }

    // --------------------------------------------------------------- alvo
    @Override
    public Pair<SpellAbilityStackInstance, GameObject> chooseTarget(final SpellAbility saSrc,
            final List<Pair<SpellAbilityStackInstance, GameObject>> allTargets) {
        if (allTargets == null || allTargets.isEmpty()) {
            return super.chooseTarget(saSrc, allTargets);
        }
        final JsonArray options = new JsonArray();
        for (final Pair<SpellAbilityStackInstance, GameObject> t : allTargets) {
            final JsonObject o = new JsonObject();
            final GameObject go = t.getRight();
            o.addProperty("label", go == null ? "?" : go.toString());
            if (go instanceof Card) {
                o.add("card", GameSession.cardJson((Card) go));
            }
            options.add(o);
        }
        final JsonObject extra = GameSession.spellJson(saSrc);
        final JsonObject answer = ask("target", "Escolha o alvo", "Para qual alvo?", options, extra, 1, 1);
        if (answer == null) {
            return super.chooseTarget(saSrc, allTargets);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (choice.isEmpty()) {
            return allTargets.get(0);
        }
        final int idx = choice.get(0);
        if (idx < 0 || idx >= allTargets.size()) {
            return allTargets.get(0);
        }
        return allTargets.get(idx);
    }

    // ------------------------------------------------------------- cartas
    @Override
    public CardCollectionView chooseCardsForEffect(final CardCollectionView sourceList, final SpellAbility sa,
            final String title, final int min, final int max, final boolean isOptional,
            final Map<String, Object> params) {
        if (sourceList == null || sourceList.isEmpty()) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        final List<Card> list = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card c : sourceList) {
            list.add(c);
            options.add(GameSession.option(c));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        extra.addProperty("title", title);
        final JsonObject answer = ask("cards", title == null ? "Escolha as cartas" : title,
                "Escolha " + min + " a " + max + " carta(s).", options, extra, min, max);
        if (answer == null) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        final CardCollection chosen = new CardCollection();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < list.size()) {
                chosen.add(list.get(i));
            }
        }
        return chosen;
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(final SpellAbility sa, final int min, final int max,
            final CardCollectionView validTargets, final String message) {
        if (validTargets == null || validTargets.isEmpty()) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        final List<Card> list = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card c : validTargets) {
            list.add(c);
            options.add(GameSession.option(c));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("sacrifice", "O que voce sacrifica?",
                message == null ? "Escolha " + min + " a " + max + " permanente(s)." : message,
                options, extra, min, max);
        if (answer == null) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        final CardCollection chosen = new CardCollection();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < list.size()) {
                chosen.add(list.get(i));
            }
        }
        return chosen;
    }

    @Override
    public CardCollectionView choosePermanentsToDestroy(final SpellAbility sa, final int min, final int max,
            final CardCollectionView validTargets, final String message) {
        if (validTargets == null || validTargets.isEmpty()) {
            return super.choosePermanentsToDestroy(sa, min, max, validTargets, message);
        }
        final List<Card> list = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card c : validTargets) {
            list.add(c);
            options.add(GameSession.option(c));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("destroy", "O que voce destroi?",
                message == null ? "Escolha " + min + " a " + max + " permanente(s)." : message,
                options, extra, min, max);
        if (answer == null) {
            return super.choosePermanentsToDestroy(sa, min, max, validTargets, message);
        }
        final CardCollection chosen = new CardCollection();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < list.size()) {
                chosen.add(list.get(i));
            }
        }
        return chosen;
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(final Player playerDiscard, final SpellAbility sa,
            final CardCollection validCards, final int min, final int max,
            final CardCollectionView visibleToChooser) {
        if (validCards == null || validCards.isEmpty()) {
            return super.chooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, visibleToChooser);
        }
        final List<Card> list = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card c : validCards) {
            list.add(c);
            options.add(GameSession.option(c));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("discard", "O que voce descarta?",
                "Escolha " + min + " a " + max + " carta(s).", options, extra, min, max);
        if (answer == null) {
            return super.chooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, visibleToChooser);
        }
        final CardCollection chosen = new CardCollection();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < list.size()) {
                chosen.add(list.get(i));
            }
        }
        return chosen;
    }

    // --------------------------------------------------------------- numeros
    @Override
    public int chooseNumber(final SpellAbility sa, final String title, final int min, final int max) {
        final JsonArray options = new JsonArray();
        for (int i = min; i <= max; i++) {
            options.add(GameSession.option(String.valueOf(i)));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("number", title == null ? "Escolha um numero" : title,
                "Escolha entre " + min + " e " + max + ".", options, extra, 1, 1);
        if (answer == null) {
            return super.chooseNumber(sa, title, min, max);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (!choice.isEmpty()) {
            final int idx = choice.get(0);
            if (idx >= 0 && idx < options.size()) {
                return min + idx;
            }
        }
        final Integer value = GameSession.value(answer);
        if (value != null && value >= min && value <= max) {
            return value;
        }
        return super.chooseNumber(sa, title, min, max);
    }

    @Override
    public int chooseNumber(final SpellAbility sa, final String title, final List<Integer> values,
            final Player relatedPlayer) {
        if (values == null || values.isEmpty()) {
            return super.chooseNumber(sa, title, values, relatedPlayer);
        }
        final JsonArray options = new JsonArray();
        for (final Integer v : values) {
            options.add(GameSession.option(String.valueOf(v)));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("number", title == null ? "Escolha um valor" : title,
                "Escolha um valor.", options, extra, 1, 1);
        if (answer == null) {
            return super.chooseNumber(sa, title, values, relatedPlayer);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (!choice.isEmpty()) {
            final int idx = choice.get(0);
            if (idx >= 0 && idx < values.size()) {
                return values.get(idx);
            }
        }
        return super.chooseNumber(sa, title, values, relatedPlayer);
    }

    // ------------------------------------------------------------- sim / nao
    @Override
    public boolean chooseBinary(final SpellAbility sa, final String question, final BinaryChoiceType kindOfChoice,
            final Boolean defaultChoice) {
        final JsonArray options = new JsonArray();
        options.add(GameSession.option("Sim"));
        options.add(GameSession.option("Nao"));
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("binary", question == null ? "Sim ou nao?" : question,
                "Responda sim ou nao.", options, extra, 1, 1);
        if (answer == null) {
            return super.chooseBinary(sa, question, kindOfChoice, defaultChoice);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (!choice.isEmpty()) {
            return choice.get(0) == 0;
        }
        final Boolean value = answer.has("value") && !answer.get("value").isJsonNull()
                ? answer.get("value").getAsBoolean() : null;
        if (value != null) {
            return value;
        }
        return super.chooseBinary(sa, question, kindOfChoice, defaultChoice);
    }

    @Override
    public boolean confirmAction(final SpellAbility sa, final PlayerActionConfirmMode mode, final String message,
            final List<String> options, final Card cardToShow, final Map<String, Object> params) {
        final JsonArray opts = new JsonArray();
        if (options != null && !options.isEmpty()) {
            for (final String o : options) {
                opts.add(GameSession.option(o));
            }
        } else {
            opts.add(GameSession.option("Sim"));
            opts.add(GameSession.option("Nao"));
        }
        final JsonObject extra = GameSession.spellJson(sa);
        extra.addProperty("message", message);
        final JsonObject answer = ask("confirm", message == null ? "Confirmar?" : message,
                "Escolha uma opcao.", opts, extra, 1, 1);
        if (answer == null) {
            return super.confirmAction(sa, mode, message, options, cardToShow, params);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (!choice.isEmpty()) {
            final int idx = choice.get(0);
            if (idx == 0 && (options == null || options.isEmpty())) {
                return true;
            }
            if (idx == 1 && (options == null || options.isEmpty())) {
                return false;
            }
            if (options != null && idx >= 0 && idx < options.size()) {
                return options.get(idx).equalsIgnoreCase("yes") || options.get(idx).equalsIgnoreCase("sim");
            }
        }
        final Boolean value = answer.has("value") && !answer.get("value").isJsonNull()
                ? answer.get("value").getAsBoolean() : null;
        if (value != null) {
            return value;
        }
        return super.confirmAction(sa, mode, message, options, cardToShow, params);
    }

    // -------------------------------------------------------------- modos
    @Override
    public List<AbilitySub> chooseModeForAbility(final SpellAbility sa, final List<AbilitySub> possible,
            final int min, final int num, final boolean allowRepeat) {
        if (possible == null || possible.isEmpty()) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        final JsonArray options = new JsonArray();
        for (final AbilitySub sub : possible) {
            final JsonObject o = new JsonObject();
            o.addProperty("label", sub.getClass().getSimpleName());
            options.add(o);
        }
        final JsonObject extra = GameSession.spellJson(sa);
        final JsonObject answer = ask("mode", "Escolha o modo", "Escolha " + min + " a " + num + " modo(s).",
                options, extra, min, num);
        if (answer == null) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        final List<AbilitySub> chosen = new ArrayList<>();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < possible.size()) {
                chosen.add(possible.get(i));
            }
        }
        return chosen;
    }

    // --------------------------------------------------------- scry / surveil
    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(final CardCollection topN) {
        if (topN == null || topN.isEmpty()) {
            return super.arrangeForScry(topN);
        }
        return _arrange(topN, "scry", "Scry: o que vai para o topo?", superArrangeScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(final CardCollection topN) {
        if (topN == null || topN.isEmpty()) {
            return super.arrangeForSurveil(topN);
        }
        return _arrange(topN, "surveil", "Surveil: o que vai para o topo?", superArrangeSurveil(topN));
    }

    private CardCollection superArrangeScry(final CardCollection topN) {
        return super.arrangeForScry(topN).getLeft();
    }

    private CardCollection superArrangeSurveil(final CardCollection topN) {
        return super.arrangeForSurveil(topN).getLeft();
    }

    private ImmutablePair<CardCollection, CardCollection> _arrange(final CardCollection topN, final String kind,
            final String title, final CardCollection fallback) {
        final List<Card> list = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card c : topN) {
            list.add(c);
            options.add(GameSession.option(c));
        }
        final JsonObject answer = ask(kind, title, "Escolha as cartas que vao para o topo (o resto vai para o fundo).",
                options, null, 0, list.size());
        if (answer == null) {
            final ImmutablePair<CardCollection, CardCollection> fb = kind.equals("scry")
                    ? super.arrangeForScry(topN) : super.arrangeForSurveil(topN);
            return fb;
        }
        final CardCollection toTop = new CardCollection();
        final CardCollection toBottom = new CardCollection();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < list.size()) {
                toTop.add(list.get(i));
            }
        }
        for (int i = 0; i < list.size(); i++) {
            final Card c = list.get(i);
            if (!toTop.contains(c)) {
                toBottom.add(c);
            }
        }
        return new ImmutablePair<>(toBottom, toTop);
    }

    // ------------------------------------------------------------------ mao
    @Override
    public boolean mulliganKeepHand(final Player firstPlayer, final int cardsToReturn) {
        final JsonArray options = new JsonArray();
        final JsonObject extra = new JsonObject();
        extra.add("hand", GameSession.cardsJson(player.getCardsIn(ZoneType.Hand)));
        extra.addProperty("cards_to_return", cardsToReturn);
        options.add(GameSession.option("Mantenho a mao"));
        options.add(GameSession.option("Mulligan (devolvo " + cardsToReturn + ")"));
        final JsonObject answer = ask("mulligan", "Mao inicial", "Voce mantem a mao inicial?",
                options, extra, 1, 1);
        if (answer == null) {
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }
        final List<Integer> choice = GameSession.choice(answer);
        if (!choice.isEmpty()) {
            return choice.get(0) == 0;
        }
        return super.mulliganKeepHand(firstPlayer, cardsToReturn);
    }

    // --------------------------------------------------------------- combate
    @Override
    public void declareAttackers(final Player attacker, final Combat combat) {
        final List<Player> targets = new ArrayList<>();
        final JsonArray opponentOptions = new JsonArray();
        for (final Player o : attacker.getOpponents()) {
            targets.add(o);
            opponentOptions.add(GameSession.option(o.getName() + " (" + o.getLife() + " vida)"));
        }
        if (targets.isEmpty()) {
            super.declareAttackers(attacker, combat);
            return;
        }
        final JsonObject defenderAnswer = ask("defender", "Quem voce ataca?",
                "Escolha o jogador que voce ataca.", opponentOptions, null, 1, 1);
        if (defenderAnswer == null) {
            super.declareAttackers(attacker, combat);
            return;
        }
        final List<Integer> dChoice = GameSession.choice(defenderAnswer);
        final Player defender = targets.get(dChoice.isEmpty() ? 0 : dChoice.get(0));

        // Candidatos: os atacantes LEGAIS da engine (AttackConstraints),
        // intersectados com o canAttack(). O canAttack() sozinho e fraco:
        // deixa passar criaturas que a engine recusa ao validar a declaracao
        // (restricao de ataque, "attacks alone", doenca de invocacao) -- e a
        // declaracao recusada virava loop (a engine perguntava de novo, o
        // agente repetia a escolha, para sempre).
        final List<Card> candidates = new ArrayList<>();
        final JsonArray options = new JsonArray();
        try {
            for (final Card c : combat.getAttackConstraints().getLegalAttackers().getLeft().keySet()) {
                try {
                    if (!combat.isAttacking(c) && CombatUtil.canAttack(c, defender)) {
                        candidates.add(c);
                        options.add(GameSession.option(c));
                    }
                } catch (final RuntimeException e) {
                    // criatura nao pode atacar agora
                }
            }
        } catch (final RuntimeException e) {
            // a engine nao calculou constraints: cai no canAttack abaixo
        }
        if (candidates.isEmpty()) {
            for (final Card c : attacker.getCreaturesInPlay()) {
                try {
                    if (CombatUtil.canAttack(c, defender)) {
                        candidates.add(c);
                        options.add(GameSession.option(c));
                    }
                } catch (final RuntimeException e) {
                    // criatura nao pode atacar agora
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        final JsonObject extra = new JsonObject();
        extra.addProperty("defender", defender.getName());
        final JsonObject answer = ask("attackers", "Com quais criaturas voce ataca?",
                "Escolha as criaturas que atacam (nenhuma = nao ataca).",
                options, extra, 0, candidates.size());
        if (answer == null) {
            super.declareAttackers(attacker, combat);
            return;
        }
        final List<Card> declarados = new ArrayList<>();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < candidates.size()) {
                combat.addAttacker(candidates.get(i), defender);
                declarados.add(candidates.get(i));
            }
        }
        // Declaracao ilegal (ex.: "can't attack or block alone") faz a engine
        // recusar e perguntar de novo. Desfaz e devolve o controle -- mas sem
        // plano B o agente repete a mesma escolha e o jogo trava em loop
        // (visto na mesa 'quatro' de 06/12: 377 'attackers' seguidos).
        if (!CombatUtil.validateAttackers(combat)) {
            for (final Card c : declarados) {
                combat.removeFromCombat(c);
            }
            // 1) subconjunto menor: talvez so uma criatura quebre a combinacao.
            for (int n = declarados.size() - 1; n > 0; n--) {
                final List<Card> sub = declarados.subList(0, n);
                for (final Card c : sub) {
                    combat.addAttacker(c, defender);
                }
                if (CombatUtil.validateAttackers(combat)) {
                    return;
                }
                for (final Card c : sub) {
                    combat.removeFromCombat(c);
                }
            }
            // 2) ultimo recurso: a IA declara (ela escolhe atacantes legais),
            //    o que garante que o combate sempre avanca.
            super.declareAttackers(attacker, combat);
        }
    }

    @Override
    public void declareBlockers(final Player defender, final Combat combat) {
        final List<Card> candidates = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card c : defender.getCreaturesInPlay()) {
            try {
                if (CombatUtil.canBlock(c, combat)) {
                    candidates.add(c);
                    options.add(GameSession.option(c));
                }
            } catch (final RuntimeException e) {
                // nao pode bloquear
            }
        }
        if (candidates.isEmpty()) {
            super.declareBlockers(defender, combat);
            return;
        }
        final JsonObject answer = ask("blockers", "Com quais criaturas voce bloqueia?",
                "Escolha os bloqueadores (nenhum = nao bloqueia).", options, null, 0, candidates.size());
        if (answer == null) {
            super.declareBlockers(defender, combat);
            return;
        }
        final List<Integer> choice = GameSession.choice(answer);
        for (final Integer i : choice) {
            if (i < 0 || i >= candidates.size()) {
                continue;
            }
            final Card blocker = candidates.get(i);
            final List<Card> attackers = new ArrayList<>();
            final JsonArray attackerOptions = new JsonArray();
            for (final Card a : combat.getAttackers()) {
                attackers.add(a);
                attackerOptions.add(GameSession.option(a));
            }
            if (attackers.isEmpty()) {
                continue;
            }
            final JsonObject aAnswer = ask("block_target", "O que " + blocker.getName() + " bloqueia?",
                    "Escolha o atacante bloqueado.", attackerOptions, null, 1, 1);
            if (aAnswer == null) {
                continue;
            }
            final List<Integer> aChoice = GameSession.choice(aAnswer);
            if (!aChoice.isEmpty()) {
                final int idx = aChoice.get(0);
                if (idx >= 0 && idx < attackers.size()) {
                    combat.addBlocker(attackers.get(idx), blocker);
                }
            }
        }
    }

    @Override
    public Map<Card, Integer> assignCombatDamage(final Card attacker, final CardCollectionView blockers,
            final CardCollectionView remaining, final int damageDealt, final GameEntity defender,
            final boolean overrideOrder) {
        if (blockers == null || blockers.isEmpty()) {
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        final List<Card> list = new ArrayList<>();
        final JsonArray options = new JsonArray();
        for (final Card b : blockers) {
            list.add(b);
            options.add(GameSession.option(b));
        }
        final JsonObject extra = new JsonObject();
        extra.addProperty("attacker", attacker == null ? null : attacker.getName());
        extra.addProperty("damage", damageDealt);
        final JsonObject answer = ask("damage", "Distribua o dano",
                "Responda com uma opcao por ponto de dano (o indice do bloqueador).",
                options, extra, 0, damageDealt);
        if (answer == null) {
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        final Map<Card, Integer> map = new HashMap<>();
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < list.size()) {
                map.merge(list.get(i), 1, Integer::sum);
            }
        }
        if (map.isEmpty()) {
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        return map;
    }
}

