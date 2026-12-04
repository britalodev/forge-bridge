package net.cardforge.bridge.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import forge.LobbyPlayer;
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
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Controller da cadeira controlada pelo cliente.
 *
 * <p>Estende o {@code PlayerControllerAi} do Forge: toda a mecânica (pagar mana,
 * resolver a stack, combate, triggers) continua sendo a da engine. O que muda e
 * o ponto de decisao — em vez do a heuristica da IA escolher, a pergunta vai
 * para o cliente.
 *
 * <p>Se o cliente nao responder a tempo, a decisao volta para a IA (o jogo
 * nunca trava por causa do cliente).
 */
public class RemoteController extends PlayerControllerAi {

    private final GameSession session;
    private final int seat;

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

    /** Descricao curta de uma carta. */
    private static String label(final Card c) {
        return c.getName() + " (" + c.getBasePower() + "/" + c.getBaseToughness() + ")";
    }

    /**
     * O spell pode ser conjurado AGORA?
     *
     * <p>A engine pergunta tambem a cadeira que nao esta jogando (prioridade).
     * Oferecer uma criatura fora da fase principal faz o motor recusar a
     * conjuracao, dar rollback e perguntar de novo -- loop. Entao aqui valida o
     * timing: feitiços so na fase principal, instantes a qualquer momento.
     */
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
                return true;
            }
            // so oferece o que o jogador consegue pagar: caso contrario o motor
            // recusa a conjuracao ("could not be put on the stack") e pergunta
            // de novo, em loop.
            if (!ComputerUtilCost.canPayCost(sa, player, false)) {
                return false;
            }
            final PhaseType phase = getGame().getPhaseHandler().getPhase();
            if (phase == PhaseType.MAIN1 || phase == PhaseType.MAIN2) {
                return true;
            }
            return host.isInstant();
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /**
     * Spells jogaveis agora.
     *
     * <p>Usa a mesma enumeracao da IA ({@code ComputerUtilAbility}), que ja
     * respeita fase, timing (instante x feitiço) e cartas disponiveis. Offers
     * only what the engine would actually accept: offering a creature during
     * the upkeep makes the engine roll the cast back and ask again.
     */
    private List<SpellAbility> playableSpells() {
        final List<SpellAbility> out = new ArrayList<>();
        try {
            final CardCollection cards = ComputerUtilAbility.getAvailableCards(getGame(), player);
            for (final SpellAbility sa : ComputerUtilAbility.getSpellAbilities(cards, player)) {
                if (canPlayNow(sa)) {
                    out.add(sa);
                }
            }
            return out;
        } catch (final RuntimeException e) {
            // fallback: tudo que a mao pode oferecer
            for (final Card c : player.getCardsIn(ZoneType.Hand)) {
                for (final SpellAbility sa : c.getAllPossibleAbilities(player, true)) {
                    if (canPlayNow(sa)) {
                        out.add(sa);
                    }
                }
            }
            return out;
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
        final JsonObject extra = ctx("hand_size", player.getZone(ZoneType.Hand).size());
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
        return Collections.singletonList(candidates.get(idx));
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

        final List<Card> candidates = new ArrayList<>();
        final JsonArray options = new JsonArray();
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
        for (final Integer i : GameSession.choice(answer)) {
            if (i >= 0 && i < candidates.size()) {
                combat.addAttacker(candidates.get(i), defender);
            }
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
