package forge.ai.combatdrill;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import forge.ai.combatdrill.CombatDrillAttack.Config;
import forge.ai.combatdrill.CombatDrillSolver.BlockChoice;
import forge.ai.combatdrill.CombatDrillSolver.Creature;
import forge.ai.combatdrill.CombatDrillSolver.State;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.player.Player;

/**
 * Replaces the AI's block declaration with the result of the combat-drill search ({@link CombatDrillSolver}). The
 * search starts from the attack already declared, so plies are odd: their attack, our attack, their attack...
 * The original blocks are kept unless others are strictly better. Same limits as {@link CombatDrillAttack}: hands,
 * instants, mana and future draws are ignored.
 */
public final class CombatDrillBlock {

    private CombatDrillBlock() { }

    /** Possibly replaces {@code ai}'s blocks in {@code combat}. Returns true when the declaration changed. */
    public static boolean refine(final Player ai, final Combat combat, final Config cfg) {
        CombatDrillStats.blockCalls.incrementAndGet();
        final long t0 = System.nanoTime();
        if (ai.getGame().getPlayers().size() != 2 || ai.getOpponents().size() != 1) {
            return skip("players");
        }
        final Player opp = ai.getOpponents().getFirst();
        final List<Card> mine = new ArrayList<>(ai.getCreaturesInPlay());
        final List<Card> theirs = new ArrayList<>(opp.getCreaturesInPlay());
        final CardCollection attackers = combat.getAttackers();
        for (Card c : attackers) {
            final GameEntity d = combat.getDefenderByAttacker(c);
            if (d != ai || !theirs.contains(c)) {
                return skip("attack not on the player");
            }
        }
        final int max = Math.min(cfg.maxCreatures, CombatDrillSolver.MAX_PER_SIDE);
        if (mine.isEmpty() || attackers.isEmpty()) {
            return skip("no creatures");
        }
        if (mine.size() > max || theirs.size() > max) {
            return skip("too many creatures");
        }
        if (ai.getLife() > 900 || opp.getLife() > 900 || ai.getLife() <= 0 || opp.getLife() <= 0) {
            return skip("life");
        }
        if (!cfg.approx) {
            for (List<Card> side : Arrays.asList(mine, theirs)) {
                for (Card c : side) {
                    final String why = CombatDrillAttack.unsupportedReason(c);
                    if (why != null) {
                        return skip(why.startsWith("keyword") ? "keyword" : why);
                    }
                }
            }
        }

        final Creature[] me = new Creature[mine.size()];
        final Creature[] op = new Creature[theirs.size()];
        int attackMask = 0, oppTapped = 0, myTapped = 0;
        for (int i = 0; i < op.length; i++) {
            final Card c = theirs.get(i);
            op[i] = convert(c, cfg);
            if (combat.isAttacking(c)) {
                attackMask |= 1 << i;
            } else if (c.isTapped()) {
                oppTapped |= 1 << i;
            }
        }
        final int[] original = new int[me.length];
        for (int b = 0; b < me.length; b++) {
            final Card c = mine.get(b);
            me[b] = convert(c, cfg);
            final CardCollection blocked = combat.getAttackersBlockedBy(c);
            if (blocked.size() > 1) {
                return skip("blocks several attackers");
            }
            original[b] = blocked.isEmpty() ? -1 : theirs.indexOf(blocked.getFirst());
        }
        // legality comes from the rules engine, asked with no blocks declared
        setBlocks(combat, mine, theirs, null);
        final int[] legal = new int[me.length];
        for (int b = 0; b < me.length; b++) {
            for (int a = 0; a < op.length; a++) {
                if ((attackMask >> a & 1) != 0 && CombatUtil.canBlock(theirs.get(a), mine.get(b), combat)) {
                    legal[b] |= 1 << a;
                }
            }
            if (original[b] >= 0) {
                legal[b] |= 1 << original[b];
            }
            if (legal[b] == 0) {
                myTapped |= 1 << b; // cannot block now; untaps before our own attack
            }
        }
        setBlocks(combat, mine, theirs, original);

        final State root = new State((1 << me.length) - 1, (1 << op.length) - 1, ai.getLife(), opp.getLife(), 1, myTapped);
        CombatDrillStats.blockEligible.incrementAndGet();
        final long deadline = t0 + cfg.budgetMs * 1_000_000L;
        BlockChoice choice = null;
        CombatDrillSolver prev = null;
        int donePly = 0;
        for (int ply = cfg.minPly; ply <= cfg.maxPly; ply += 2) {
            final CombatDrillSolver solver = new CombatDrillSolver(me, op, ply);
            if (prev != null) {
                solver.shareCombatCache(prev);
            }
            prev = solver;
            solver.setRootBlocks(legal);
            solver.setRootOppStayTapped(oppTapped);
            solver.setDeadline(deadline);
            try {
                choice = solver.chooseBlock(root, attackMask, original);
                donePly = ply;
            } catch (CombatDrillSolver.TimeoutException e) {
                break;
            }
            if (CombatDrillSolver.classify(choice.value)[0] != 0) {
                break; // forced result: deeper search will not change the verdict
            }
        }
        CombatDrillStats.blockNanos.addAndGet(System.nanoTime() - t0);
        if (choice == null) {
            CombatDrillStats.blockTimeouts.incrementAndGet();
            return false;
        }
        if (Arrays.equals(choice.blocks, original)) {
            return false;
        }
        setBlocks(combat, mine, theirs, choice.blocks);
        if (CombatUtil.validateBlocks(combat, ai) != null) {
            // e.g. a block requirement the search does not know: put the original declaration back
            setBlocks(combat, mine, theirs, original);
            return skip("illegal block reverted");
        }
        CombatDrillStats.blockOverrides.incrementAndGet();
        final int now = CombatDrillSolver.classify(choice.value)[0], before = CombatDrillSolver.classify(choice.preferredValue)[0];
        if (now == 1 && before != 1) {
            CombatDrillStats.blockWins.incrementAndGet();
        } else if (before == -1 && now != -1) {
            CombatDrillStats.blockSaves.incrementAndGet();
        }
        if (cfg.verbose) {
            System.out.println("[combat-drill-block] me " + CombatDrillAttack.describe(me) + " vs op " + CombatDrillAttack.describe(op)
                    + " attackers " + Integer.toBinaryString(attackMask) + " life " + ai.getLife() + "-" + opp.getLife()
                    + " ply " + donePly + ": " + Arrays.toString(original) + " (" + choice.preferredValue + ") -> "
                    + Arrays.toString(choice.blocks) + " (" + choice.value + ")");
        }
        return true;
    }

    private static boolean skip(final String why) {
        CombatDrillStats.skip("block: " + why);
        return false;
    }

    private static Creature convert(final Card c, final Config cfg) {
        final Creature x = CombatDrillAttack.toCreature(c);
        if (cfg.approx) {
            x.t = Math.max(1, x.t - c.getDamage());
            x.xv = CombatDrillAttack.abilityValue(c);
        }
        return x;
    }

    /** Declares exactly these blocks for {@code mine}; null = none. */
    private static void setBlocks(final Combat combat, final List<Card> mine, final List<Card> theirs, final int[] blocks) {
        for (Card c : mine) {
            if (combat.isBlocking(c)) {
                combat.undoBlockingAssignment(c);
            }
        }
        if (blocks != null) {
            for (int b = 0; b < blocks.length; b++) {
                if (blocks[b] >= 0) {
                    combat.addBlocker(theirs.get(blocks[b]), mine.get(b));
                }
            }
        }
    }
}
