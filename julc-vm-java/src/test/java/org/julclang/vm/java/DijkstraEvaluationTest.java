package org.julclang.vm.java;

import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.DefaultUni;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.vm.EvalResult;
import org.julclang.vm.ExBudget;
import org.julclang.vm.LedgerEvaluationTarget;
import org.julclang.vm.PlutusLanguage;
import org.julclang.vm.ProtocolFeatureRegistry;
import org.julclang.vm.java.cost.CostModelParser;
import org.julclang.vm.java.cost.DefaultCostModel;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.LongStream;

import static org.julclang.vm.PlutusLanguage.PLUTUS_V3;
import static org.julclang.vm.PlutusLanguage.PLUTUS_V4;
import static org.junit.jupiter.api.Assertions.*;

class DijkstraEvaluationTest {
    private final JavaVmProvider vm = new JavaVmProvider();
    private final LedgerEvaluationTarget v4 = LedgerEvaluationTarget.pv12(PLUTUS_V4);

    @Test
    void dataCasePassesOneListAndRequiresBothGates() {
        var field = PlutusData.integer(83);
        var expr = Term.case_(Term.const_(Constant.data(PlutusData.constr(1, field))),
                Term.error(), Term.lam("fields", Term.var(1)));
        var expected = Term.const_(new Constant.ListConst(DefaultUni.DATA, List.of(Constant.data(field))));
        for (var lang : PlutusLanguage.values()) {
            var target = LedgerEvaluationTarget.pv12(lang);
            var success = assertInstanceOf(EvalResult.Success.class, vm.evaluate(Program.plutusV4(expr), target, null));
            assertEquals(expected, success.resultTerm());
            assertFalse(vm.evaluate(Program.plutusV3(expr), target, null).isSuccess());
        }
        assertFalse(vm.evaluate(Program.plutusV4(expr), LedgerEvaluationTarget.pv11(PLUTUS_V3), null).isSuccess());
        assertFalse(vm.evaluate(Program.plutusV4(Term.case_(Term.const_(Constant.data(field)), Term.error())), v4, null).isSuccess());
    }

    @Test
    void dijkstraRelaxesOnlyTheIntegerBound() {
        var large = Term.const_(Constant.integer(BigInteger.ONE.shiftLeft(262143)));
        var sum = Program.plutusV3(Term.apply(Term.apply(Term.builtin(DefaultFun.AddInteger), large), large));
        var bytes = Program.plutusV3(Term.apply(Term.builtin(DefaultFun.Sha2_256),
                Term.const_(Constant.byteString(new byte[65537]))));
        for (var lang : PlutusLanguage.values()) {
            if (lang != PLUTUS_V4) assertFalse(vm.evaluate(sum, LedgerEvaluationTarget.pv11(lang), null).isSuccess());
            assertTrue(vm.evaluate(sum, LedgerEvaluationTarget.pv12(lang), null).isSuccess());
            assertFalse(vm.evaluate(bytes, LedgerEvaluationTarget.pv12(lang), null).isSuccess());
        }
    }

    @Test
    void fullScopeIncludesUnusedBranchesAndDelayedFieldsBeforeCharging() {
        for (var term : List.of(Term.case_(Term.constr(0), Term.const_(Constant.unit()), Term.var(1)),
                Term.constr(0, Term.delay(Term.var(1))), Term.lam("x", Term.var(0)))) {
            var result = assertInstanceOf(EvalResult.Failure.class, vm.evaluate(Program.plutusV3(term), v4, null));
            assertEquals(ExBudget.ZERO, result.consumed());
            assertTrue(result.error().contains("Free variable"));
        }
    }

    @Test
    void configuredCostModelsRetainEveryPositionAndLanguage() {
        for (var lang : PlutusLanguage.values()) {
            int count = lang == PLUTUS_V3 || lang == PLUTUS_V4 ? 369 : 351;
            var values = LongStream.rangeClosed(1, count).toArray();
            var model = CostModelParser.parse(values, lang, 12, 0);
            assertTrue(model.warnings().isEmpty());
            assertArrayEquals(values, CostModelParser.toFlatArray(model.machineCosts(), model.builtinCostModel(), lang, 12));
            var shortModel = CostModelParser.parse(new long[251], lang, 12, 0);
            assertEquals(1, shortModel.warnings().size());
            assertEquals(Long.MAX_VALUE, CostModelParser.toFlatArray(shortModel.machineCosts(),
                    shortModel.builtinCostModel(), lang, 12)[count - 1]);
        }
    }

    @Test
    void pv11LengthAtPv12RetainsParserWarningAndHaskellPadding() {
        for (var lang : List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2, PLUTUS_V3)) {
            int count = lang == PLUTUS_V3 ? 350 : 332;
            var values = LongStream.rangeClosed(1, count).toArray();
            var model = CostModelParser.parse(values, lang, 12, 0);
            assertEquals(List.of(new CostModelParser.TooFewParametersWarning(lang, 12, count + 19, count)),
                    model.warnings());
            var padded = Arrays.copyOf(values, count + 19);
            Arrays.fill(padded, count, padded.length, Long.MAX_VALUE);
            assertArrayEquals(padded, CostModelParser.toFlatArray(
                    model.machineCosts(), model.builtinCostModel(), lang, 12));
        }
    }

    @Test
    void onlyPv11LengthsForExistingLanguagesAtPv12LogAtDebug() {
        var logger = Logger.getLogger(JavaVmProvider.class.getName());
        var previous = logger.getLevel();
        var records = new ArrayList<LogRecord>();
        var handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            logger.setLevel(Level.ALL);
            vm.setCostModelParams(new long[332], PlutusLanguage.PLUTUS_V1, 12, 0);
            vm.setCostModelParams(new long[332], PlutusLanguage.PLUTUS_V2, 12, 0);
            vm.setCostModelParams(new long[350], PLUTUS_V3, 12, 0);
            vm.setCostModelParams(new long[349], PLUTUS_V3, 12, 0);
            vm.setCostModelParams(new long[351], PLUTUS_V3, 12, 0);
            vm.setCostModelParams(new long[350], PLUTUS_V4, 12, 0);
            vm.setCostModelParams(new long[370], PLUTUS_V4, 12, 0);
            vm.setCostModelParams(new long[349], PLUTUS_V3, 11, 0);
            vm.setCostModelParams(new long[369], PLUTUS_V4, 12, 0);
        } finally {
            logger.setLevel(previous);
            logger.removeHandler(handler);
        }
        assertEquals(List.of(Level.FINE, Level.FINE, Level.FINE, Level.WARNING, Level.WARNING,
                Level.WARNING, Level.WARNING, Level.WARNING), records.stream().map(LogRecord::getLevel).toList());
        assertTrue(records.getFirst().getMessage().contains("PV11-length"));
    }

    @Test
    void budgetBoundaryAndProviderReconfiguration() {
        var term = Term.apply(Term.builtin(DefaultFun.AssetCount), Term.const_(new Constant.ValueConst(List.of())));
        var program = Program.plutusV3(term);
        var profile = ProtocolFeatureRegistry.resolve(v4);
        var vector = CostModelParser.toFlatArray(DefaultCostModel.defaultMachineCosts(profile),
                DefaultCostModel.defaultBuiltinCostModel(profile), PLUTUS_V4, 12);
        var exact = new ExBudget(177143, 410); // upstream assetCount-01
        vm.setCostModelParams(vector, PLUTUS_V4, 12, 0);
        assertTrue(vm.evaluate(program, v4, exact).isSuccess());
        assertInstanceOf(EvalResult.BudgetExhausted.class, vm.evaluate(program, v4, new ExBudget(177142, 410)));
        assertInstanceOf(EvalResult.BudgetExhausted.class, vm.evaluate(program, v4, new ExBudget(177143, 409)));
        var old = LedgerEvaluationTarget.pv11(PLUTUS_V3);
        assertFalse(vm.evaluate(program, old, null).isSuccess());
        vm.setCostModelParams(vector, PLUTUS_V3, 12, 0);
        assertTrue(vm.evaluate(program, LedgerEvaluationTarget.pv12(PLUTUS_V3), exact).isSuccess());
        vm.setCostModelParams(new long[350], PLUTUS_V3, 11, 0);
        assertFalse(vm.evaluate(program, old, null).isSuccess());
        assertTrue(vm.evaluate(program, v4, exact).isSuccess());
    }
}
