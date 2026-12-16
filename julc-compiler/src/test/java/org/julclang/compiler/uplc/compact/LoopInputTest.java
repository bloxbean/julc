package org.julclang.compiler.uplc.compact;

import org.julclang.core.DefaultFun;
import org.julclang.core.Term;
import org.julclang.vm.ExBudget;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.julclang.compiler.uplc.compact.CompactPrograms.*;
import static org.julclang.compiler.uplc.compact.TestTerms.Z;
import static org.junit.jupiter.api.Assertions.*;

class LoopInputTest {
    private static final Term X = Term.var(1);
    private static final Term DIRECT = Term.lam("x", call(X, X));
    private static final Term STEP = Term.lam("x", Term.lam("x", trace("body", X)));

    private static Term changed(Term program) {
        var result = SingleUseInline.loopInputs(Node.of(program));
        assertEquals(1, result.sites().size());
        var after = Node.term(result.program());
        CompactOracles.assertSame(program, after, () -> "loop argument");
        return after;
    }

    @Test
    void oneStrictArgumentStillRunsBeforeTheBody() {
        for (var builder : List.of(DIRECT, Z)) {
            var value = trace("input", integer(1));
            var before = let(value, call(builder, STEP, X));
            var old = CompactOracles.successBudget(before);
            var now = CompactOracles.successBudget(changed(before));
            assertEquals(old.cpuSteps() - 48_000, now.cpuSteps());
            assertEquals(old.memoryUnits() - 300, now.memoryUnits());
            changed(let(builder, let(value, call(Term.var(2), STEP, X))));
            changed(let(let(value, Term.error()), call(builder, STEP, X)));
            var capture = Term.lam("x", Term.lam("x", add(Term.var(4), X)));
            changed(let(integer(3), let(value, call(builder, capture, X))));
        }
    }

    @Test
    void failingArgumentPaysForClosureConstruction() {
        for (var builder : List.of(DIRECT, Z)) {
            var before = let(call(DefaultFun.UnMapData, data(0)), call(builder, STEP, X));
            assertEquals(new ExBudget(104_723, 632), CompactOracles.budget(before));
            var expected = builder == Z ? new ExBudget(248_723, 1_532) : new ExBudget(200_723, 1_232);
            assertEquals(expected, CompactOracles.budget(changed(before)));
        }
    }

    @Test
    void rejectUnknownBuildersEffectfulStepsAndOtherReads() {
        var value = trace("argument", integer(1));
        var unknown = Term.lam("x", trace("builder", X));
        var shortStep = Term.lam("x", trace("step", X));
        var capturesArgument = Term.lam("x", Term.lam("x", add(Term.var(3), X)));
        for (var program : List.of(let(value, call(unknown, STEP, X)),
                let(value, call(Z, shortStep, X)), let(value, call(DIRECT, capturesArgument, X)),
                let(Z, let(unknown, let(value, call(Term.var(2), STEP, X)))),
                let(value, call(Z, STEP, trace("later", X))), let(value, call(X, STEP, X)))) {
            assertTrue(SingleUseInline.loopInputs(Node.of(program)).sites().isEmpty());
        }
    }
}
