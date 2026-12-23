package forge.ai;

import java.util.List;

import forge.game.Game;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.card.CardUtil;
import forge.game.card.CounterEnumType;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Decisions for spells whose first effect says little about what the card does (a sweeper that starts with a
 * bookkeeping step, removal written as a power reduction...). The per-effect AIs judge each step alone and never cast
 * them. A card script opts in with the parameter {@code AIWhole$ <logic>} on its spell; the decision made here then
 * replaces the one of the main effect and of every sub ability.
 */
public final class WholeSpellAi {
    /** Creature value (see {@link ComputerUtilCard#evaluateCreature}) a sweeper has to gain to be worth a card. */
    private static final int SWEEP_GAIN = 200;
    /** A creature below this value is not worth a removal spell. */
    private static final int REMOVAL_VALUE = 130;

    private WholeSpellAi() { }

    /** Off only to compare with the AI as it was before these decisions. */
    public static boolean enabled(final Player ai) {
        return AiProfileUtil.getBoolProperty(ai, AiProps.WHOLE_SPELL_LOGIC);
    }

    /** The decision for a card with its own logic, or null to use the normal effect-by-effect checks. */
    static AiAbilityDecision consider(final Player ai, final SpellAbility sa) {
        final String logic = sa.getParam("AIWhole");
        if (logic == null) {
            return null;
        }
        if (!enabled(ai)) { // the AI as it was: these four were marked as never to be played, the rest used the normal checks
            return switch (logic) {
            case "KeepOneType", "KeepPower4", "BiteChosen", "BouncePair" -> new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
            default -> null;
            };
        }
        if (sa.getRestrictions() != null && !sa.getRestrictions().canPlay(sa.getHostCard(), sa)) {
            return new AiAbilityDecision(0, AiPlayDecision.CantPlaySa);
        }
        final boolean play;
        switch (logic) {
        case "CounterAll": play = counterAll(ai, sa); break;
        case "Redirect": play = redirect(ai, sa); break;
        case "DestroyCmcX": play = destroyCmcX(ai, sa); break;
        case "KeepOneType": play = keepOneType(ai); break;
        case "KeepPower4": play = keepPower(ai, 4); break;
        case "BlightDamageAll": play = blightDamageAll(ai, sa); break;
        case "CopyBoard": play = copyBoard(ai, sa); break;
        case "StunX": play = stunX(ai, sa); break;
        case "BiteChosen": play = biteChosen(ai, sa); break;
        case "BouncePair": play = bouncePair(ai, sa); break;
        case "DestroyWeak": play = destroyWeak(ai, sa); break;
        case "MenaceAlpha": play = menaceAlpha(ai, sa); break;
        case "DiesThisTurn": play = diesThisTurn(ai, sa); break;
        default: return null;
        }
        return play ? new AiAbilityDecision(100, AiPlayDecision.WillPlay) : new AiAbilityDecision(0, AiPlayDecision.CantPlayAi);
    }

    private static int value(final Iterable<Card> cards) {
        int v = 0;
        for (final Card c : cards) {
            v += ComputerUtilCard.evaluateCreature(c);
        }
        return v;
    }

    private static Card best(final CardCollectionView cards) {
        return cards.isEmpty() ? null : ComputerUtilCard.getBestCreatureAI(cards);
    }

    private static CardCollection targetable(final Player owner, final SpellAbility sa) {
        return CardLists.filter(owner.getCreaturesInPlay(), sa::canTarget);
    }

    private static boolean target(final SpellAbility sa, final Card... cards) {
        sa.resetTargets();
        for (final Card c : cards) {
            if (c == null || !sa.canTarget(c)) {
                sa.resetTargets();
                return false;
            }
            sa.getTargets().add(c);
        }
        return sa.isTargetNumberValid();
    }

    /** Main phase with an empty stack, or the opponent's turn once the attack is known. */
    private static boolean removalTime(final Player ai) {
        final PhaseHandler ph = ai.getGame().getPhaseHandler();
        return ph.isPlayerTurn(ai) ? ph.getPhase().isMain() && ai.getGame().getStack().isEmpty()
                : ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS) || ph.is(PhaseType.END_OF_TURN);
    }

    /** The opponent's spell or ability on top of the stack that is worth answering, or null. */
    private static SpellAbility threatOnStack(final Player ai, final SpellAbility sa, final int minCmc) {
        final Game game = ai.getGame();
        if (game.getStack().isEmpty()) {
            return null;
        }
        final SpellAbility top = ComputerUtilAbility.getTopSpellAbilityOnStack(game, sa);
        if (top == null || top.getActivatingPlayer() == null || !top.getActivatingPlayer().isOpponentOf(ai)) {
            return null;
        }
        final boolean big = top.isSpell() && top.getHostCard() != null && top.getHostCard().getCMC() >= minCmc;
        return big || threatensUs(ai, sa, top) ? top : null;
    }

    private static boolean threatensUs(final Player ai, final SpellAbility sa, final SpellAbility top) {
        final List<GameObject> threatened = ComputerUtil.predictThreatenedObjects(ai, sa, true);
        for (final GameObject o : threatened) {
            if (o instanceof Card c && c.isCreature() && c.getController() == ai
                    && ComputerUtilCard.evaluateCreature(c) >= REMOVAL_VALUE) {
                return true;
            }
        }
        final int burn = ComputerUtil.predictDamageFromSpell(top, ai);
        return burn > 0 && burn >= Math.min(ai.getLife(), 5);
    }

    private static boolean counterAll(final Player ai, final SpellAbility sa) {
        final SpellAbility top = threatOnStack(ai, sa, 3);
        return top != null && (!top.isSpell() || top.isCounterableBy(sa));
    }

    private static boolean redirect(final Player ai, final SpellAbility sa) {
        // an opponent's spell with one target, aimed at us or at a creature of ours, is meant to hurt
        final Game game = ai.getGame();
        final SpellAbility top = game.getStack().isEmpty() ? null : ComputerUtilAbility.getTopSpellAbilityOnStack(game, sa);
        if (top == null || top.getActivatingPlayer() == null || !top.getActivatingPlayer().isOpponentOf(ai)
                || !top.usesTargeting() || top.getTargets().size() != 1 || !sa.canTargetSpellAbility(top)) {
            return false;
        }
        final GameObject old = top.getTargets().get(0);
        final boolean ours = old == ai && ComputerUtil.predictDamageFromSpell(top, ai) > 2
                || old instanceof Card c && c.getController() == ai && c.isCreature()
                && ComputerUtilCard.evaluateCreature(c) >= REMOVAL_VALUE;
        if (!ours || newTarget(ai, top) == null) {
            return false;
        }
        sa.resetTargets();
        sa.getTargets().add(top);
        return true;
    }

    /** The target {@code ai} would like an opponent's spell to have instead of its present one; null when there is none. */
    static GameObject newTarget(final Player ai, final SpellAbility spell) {
        final var old = spell.getTargets();
        spell.clearTargets();
        try {
            GameObject bestTarget = null;
            int bestValue = -1;
            for (final GameObject o : spell.getTargetRestrictions().getAllCandidates(spell)) {
                if (old.contains(o) || !spell.canTarget(o)) {
                    continue;
                }
                int v = -1;
                if (o instanceof Player p && p.isOpponentOf(ai)) {
                    v = 60;
                } else if (o instanceof Card c && c.getController().isOpponentOf(ai)) {
                    v = c.isCreature() ? ComputerUtilCard.evaluateCreature(c) : 50 + c.getCMC();
                }
                if (v > bestValue) {
                    bestValue = v;
                    bestTarget = o;
                }
            }
            return bestTarget;
        } finally {
            spell.setTargets(old);
        }
    }

    private static boolean destroyCmcX(final Player ai, final SpellAbility sa) {
        final int max = ComputerUtilMana.determineLeftoverMana(sa, ai, false);
        int bestX = -1, bestGain = SWEEP_GAIN - 1;
        for (int x = 0; x <= max; x++) {
            final int cmc = x;
            int gain = -value(CardLists.filter(ai.getCreaturesInPlay(), c -> c.getCMC() <= cmc));
            for (final Player opp : ai.getOpponents()) {
                gain += value(CardLists.filter(opp.getCreaturesInPlay(), c -> c.getCMC() <= cmc));
            }
            if (gain > bestGain) {
                bestGain = gain;
                bestX = x;
            }
        }
        if (bestX < 0) {
            return false;
        }
        sa.setXManaCostPaid(bestX);
        return true;
    }

    /** What stays when every creature sharing no creature type with {@code keep} is sacrificed. */
    private static int keptWith(final Card keep, final Iterable<Card> creatures) {
        int v = 0;
        for (final Card c : creatures) {
            if (c == keep || c.sharesCreatureTypeWith(keep)) {
                v += ComputerUtilCard.evaluateCreature(c);
            }
        }
        return v;
    }

    /** The creature to spare: the one that keeps most of our board, or least of an opponent's. */
    public static Card creatureToSpare(final Player ai, final Iterable<Card> creatures) {
        Card bestCard = null;
        int bestValue = 0;
        for (final Card c : creatures) {
            final int kept = keptWith(c, creatures);
            final int v = c.getController().isOpponentOf(ai) ? -kept : kept;
            if (bestCard == null || v > bestValue) {
                bestCard = c;
                bestValue = v;
            }
        }
        return bestCard;
    }

    private static boolean keepOneType(final Player ai) {
        int gain = 0;
        for (final Player p : ai.getGame().getPlayers()) {
            final CardCollectionView cs = p.getCreaturesInPlay();
            if (cs.isEmpty()) {
                continue;
            }
            final int lost = value(cs) - keptWith(creatureToSpare(ai, cs), cs);
            gain += p.isOpponentOf(ai) ? lost : -lost;
        }
        return gain >= SWEEP_GAIN;
    }

    private static int lostKeepingPower(final Player p, final int power) {
        final CardCollection left = new CardCollection(p.getCreaturesInPlay());
        int budget = power, lost = value(left);
        while (true) { // the best creature that still fits, again and again: what the AI does when the spell resolves
            final int b = budget;
            final Card c = best(CardLists.filter(left, x -> x.getNetPower() <= b));
            if (c == null) {
                return lost;
            }
            left.remove(c);
            budget -= Math.max(0, c.getNetPower());
            lost -= ComputerUtilCard.evaluateCreature(c);
        }
    }

    private static boolean keepPower(final Player ai, final int power) {
        int gain = -lostKeepingPower(ai, power);
        for (final Player opp : ai.getOpponents()) {
            gain += lostKeepingPower(opp, power);
        }
        return gain >= SWEEP_GAIN;
    }

    private static boolean blightDamageAll(final Player ai, final SpellAbility sa) {
        final CardCollectionView mine = ai.getCreaturesInPlay();
        if (mine.isEmpty()) {
            return false;
        }
        int max = 0;
        for (final Card c : mine) {
            max = Math.max(max, c.getNetToughness());
        }
        final Card paid = ComputerUtilCard.getWorstCreatureAI(mine); // see AiCostDecision for the blight cost
        int bestX = -1, bestGain = SWEEP_GAIN / 2;
        for (int x = 1; x <= max; x++) {
            final int dmg = x;
            int gain = x >= paid.getNetToughness() ? -ComputerUtilCard.evaluateCreature(paid) : -25 * x;
            for (final Player opp : ai.getOpponents()) {
                if (opp.getLife() <= x) {
                    gain += 10000;
                }
                gain += 10 * x + value(CardLists.filter(opp.getCreaturesInPlay(),
                        c -> !c.hasKeyword(Keyword.INDESTRUCTIBLE) && ComputerUtilCombat.getDamageToKill(c, false) <= dmg));
            }
            if (gain > bestGain) {
                bestGain = gain;
                bestX = x;
            }
        }
        if (bestX < 0) {
            return false;
        }
        sa.setXManaCostPaid(bestX);
        return true;
    }

    private static boolean copyBoard(final Player ai, final SpellAbility sa) {
        final PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.is(PhaseType.MAIN1, ai) && !(ph.is(PhaseType.COMBAT_DECLARE_ATTACKERS) && !ph.isPlayerTurn(ai))) {
            return false;
        }
        final CardCollection mine = CardLists.filter(ai.getCardsIn(ZoneType.Battlefield), c -> !c.isLand());
        final CardCollection targets = CardLists.filter(CardUtil.getValidCardsToTarget(sa),
                c -> c.isCreature() && !c.getType().isLegendary());
        final Card t = best(targets);
        if (t == null || mine.size() < 2) {
            return false;
        }
        int now = 0;
        for (final Card c : mine) {
            now += c.isCreature() ? ComputerUtilCard.evaluateCreature(c) : 60;
        }
        return mine.size() * ComputerUtilCard.evaluateCreature(t) - now >= SWEEP_GAIN && target(sa, t);
    }

    private static boolean stunX(final Player ai, final SpellAbility sa) {
        final PhaseHandler ph = ai.getGame().getPhaseHandler();
        if (!ph.is(PhaseType.MAIN1, ai)) {
            return false;
        }
        final CardCollection up = CardLists.filter(targetable(ai.getStrongestOpponent(), sa), CardPredicates.UNTAPPED);
        ComputerUtilCard.sortByEvaluateCreature(up);
        final int tapped = CardLists.count(ai.getStrongestOpponent().getCreaturesInPlay(),
                c -> c.isTapped() && c.getCounters(CounterEnumType.STUN) == 0);
        final int x = Math.min(Math.min(3, up.size()), ComputerUtilMana.determineLeftoverMana(sa, ai, false));
        if (Math.min(3, tapped) + x < 2) {
            return false;
        }
        sa.setXManaCostPaid(x);
        sa.resetTargets();
        for (int i = 0; i < x; i++) {
            sa.getTargets().add(up.get(i));
        }
        return sa.isTargetNumberValid();
    }

    private static boolean biteChosen(final Player ai, final SpellAbility sa) {
        if (!removalTime(ai)) {
            return false;
        }
        int power = 0;
        for (final Card c : ai.getCreaturesInPlay()) {
            power = Math.max(power, c.getNetPower());
        }
        final int dmg = power;
        final Card t = best(CardLists.filter(targetable(ai.getStrongestOpponent(), sa),
                c -> !c.hasKeyword(Keyword.INDESTRUCTIBLE) && ComputerUtilCombat.getDamageToKill(c, false) <= dmg));
        return t != null && ComputerUtilCard.evaluateCreature(t) >= REMOVAL_VALUE && target(sa, t);
    }

    private static boolean destroyWeak(final Player ai, final SpellAbility sa) {
        if (!removalTime(ai)) {
            return false;
        }
        final Card t = best(CardLists.filter(targetable(ai.getStrongestOpponent(), sa),
                c -> c.getNetPower() <= 3 && c.canBeDestroyed()));
        return t != null && ComputerUtilCard.evaluateCreature(t) >= REMOVAL_VALUE && target(sa, t);
    }

    private static boolean bouncePair(final Player ai, final SpellAbility sa) {
        final CardCollection mine = targetable(ai, sa);
        final Card theirs = best(targetable(ai.getStrongestOpponent(), sa));
        if (mine.isEmpty() || theirs == null) {
            return false;
        }
        // a creature we are about to lose is saved, whatever it takes along
        final Card dying = best(CardLists.filter(mine, c -> !c.isToken() && ComputerUtil.predictCreatureWillDieThisTurn(ai, c, sa)));
        if (dying != null && ComputerUtilCard.evaluateCreature(dying) >= REMOVAL_VALUE) {
            return target(sa, dying, theirs);
        }
        if (!removalTime(ai)) {
            return false;
        }
        final Card cheap = ComputerUtilCard.getWorstCreatureAI(mine);
        final int cost = cheap.isToken() ? 3 : cheap.getCMC();
        return (theirs.isToken() ? 4 : theirs.getCMC()) - cost >= 2 && target(sa, cheap, theirs);
    }

    /** After blocks on our own turn: +2/+0 for everybody is damage from each unblocked attacker. */
    private static boolean menaceAlpha(final Player ai, final SpellAbility sa) {
        final Game game = ai.getGame();
        final Combat combat = game.getCombat();
        if (combat == null || !game.getPhaseHandler().is(PhaseType.COMBAT_DECLARE_BLOCKERS, ai) || !game.getStack().isEmpty()) {
            return false;
        }
        int extra = 0, power = 0, kills = 0;
        for (final Card a : combat.getAttackers()) {
            if (combat.isUnblocked(a)) {
                extra += 2;
                power += a.getNetPower();
                continue;
            }
            for (final Card b : combat.getBlockers(a)) {
                final int need = ComputerUtilCombat.getDamageToKill(b, false);
                if (need > a.getNetPower() && need <= a.getNetPower() + 2) {
                    kills++;
                    break;
                }
            }
        }
        final int life = ai.getStrongestOpponent().getLife();
        if (power >= life || power + extra < life && extra + 4 * kills < 4) {
            return false;
        }
        final Card t = combat.getAttackers().isEmpty() ? null : combat.getAttackers().get(0);
        if (!target(sa, t)) {
            return false;
        }
        final SpellAbility pump = sa.getSubAbility();
        pump.resetTargets();
        pump.getTargets().add(ai);
        return true;
    }

    private static boolean diesThisTurn(final Player ai, final SpellAbility sa) {
        if (ai.getLandsInPlay().isEmpty()) {
            return false;
        }
        for (final Card c : CardLists.filter(ai.getGame().getCardsIn(ZoneType.Battlefield), CardPredicates.CREATURES)) {
            if (sa.canTarget(c) && ComputerUtil.predictCreatureWillDieThisTurn(c.getController(), c, sa)) {
                return target(sa, c);
            }
        }
        return false;
    }
}
