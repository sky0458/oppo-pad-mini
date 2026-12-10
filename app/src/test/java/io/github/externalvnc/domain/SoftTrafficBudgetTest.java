package io.github.externalvnc.domain;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;

import io.github.externalvnc.common.TrafficAction;
import io.github.externalvnc.common.TrafficAction.Kind;
import io.github.externalvnc.common.TrafficAction.Result;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class SoftTrafficBudgetTest {
    @Test public void refusalCoolsOnlyTheSameProposalAndCannotChangeTheCommittedCap() {
        var budget = new SoftTrafficBudget();
        var first = proposal(1, 60, 30);
        budget.plan(first);
        budget.applied(1, 30, 0);
        assertEquals(30, budget.cap());
        assertFalse(budget.rollback(0, first, 60));
        assertFalse(budget.rollback(2, first, 60));
        assertFalse(budget.rollback(1, first, 30));

        var next = proposal(2, 30, 20);
        var previous = TrafficAction.none();
        budget.plan(next);
        assertSame(previous, budget.rejected(0, 1, previous));
        assertSame(previous, budget.rejected(1, 1, previous));
        assertEquals(Result.REJECTED, budget.rejected(2, 1, previous).result());
        assertEquals(Kind.NONE, budget.applied(2, 20, 2).kind());
        assertEquals(30, budget.cap());
        assertEquals(Kind.NONE, budget.eligible(next, 2).kind());
        var differentRate = proposal(3, 20, 15);
        assertSame(differentRate, budget.eligible(differentRate, 2));
        var differentStep = proposal(4, 30, 15);
        assertSame(differentStep, budget.eligible(differentStep, 2));
        assertSame(previous, budget.eligible(previous, 2));
        assertSame(next, budget.eligible(next, TimeUnit.SECONDS.toNanos(6) + 1));
        budget.resetRefusal();
        assertSame(next, budget.eligible(next, 2));
    }

    private static TrafficAction proposal(long token, int from, int to) {
        return new TrafficAction(token, Kind.ADJUST_FPS, Result.PENDING, "", from, to, null, null, 0);
    }
}
