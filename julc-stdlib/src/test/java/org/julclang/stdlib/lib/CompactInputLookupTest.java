package org.julclang.stdlib.lib;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.core.PlutusData;
import org.julclang.ledger.ScriptContextBuilder;
import org.julclang.ledger.TxId;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxOutRef;
import org.julclang.stdlib.StdlibRegistry;
import org.julclang.vm.EvalOptions;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.julclang.vm.TermExtractor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.julclang.stdlib.lib.StdlibTestHelpers.*;
import static org.junit.jupiter.api.Assertions.*;

class CompactInputLookupTest {
    private static final String SOURCE = """
            import java.util.Optional;
            import org.julclang.ledger.TxInInfo;
            import org.julclang.ledger.TxInfo;
            import org.julclang.ledger.TxOutRef;
            import org.julclang.stdlib.lib.CompactLookupLib;

            class Lookup {
                static Optional<TxInInfo> find(TxInfo tx, TxOutRef ref) {
                    return CompactLookupLib.findInput(tx, ref);
                }
            }
            """;

    @ParameterizedTest
    @EnumSource(OptimizationLevel.class)
    void returnsLastMatchingSpendingInputAndScansTheTail(OptimizationLevel level) {
        var compiler = new JulcCompiler(StdlibRegistry.defaultRegistry(), new CompilerOptions().setOptimizationLevel(level));
        var method = compiler.compileMethod(SOURCE, "find");
        var vm = JulcVm.create();
        var id = new TxId(makeBytes(32, 1));
        var ref = new TxOutRef(id, BigInteger.ZERO);
        var addr = pubKeyAddress(makeBytes(28, 2));
        var first = new TxInInfo(ref, simpleTxOut(addr, 10));
        var last = new TxInInfo(ref, simpleTxOut(addr, 20));
        var other = new TxInInfo(new TxOutRef(id, BigInteger.ONE), simpleTxOut(addr, 30));
        var different = new TxInInfo(new TxOutRef(new TxId(makeBytes(32, 3)), BigInteger.ZERO), first.resolved());
        for (var inputs : List.of(List.<TxInInfo>of(), List.of(other, different),
                List.of(first, other), List.of(first, last, different))) {
            var builder = ScriptContextBuilder.spending(ref).referenceInput(first);
            inputs.forEach(builder::input);
            var tx = builder.build().txInfo();
            var expected = inputs.contains(last) ? Optional.of(last)
                    : inputs.contains(first) ? Optional.of(first) : Optional.<TxInInfo>empty();
            assertEquals(expected, CompactLookupLib.findInput(tx, ref));
            var result = vm.evaluateWithArgs(method.program(), method.target().ledgerTarget(),
                    List.of(tx.toPlutusData(), ref.toPlutusData()), null, EvalOptions.DEFAULT);
            var success = assertInstanceOf(EvalResult.Success.class, result);
            assertEquals(expected.map(TxInInfo::toPlutusData), TermExtractor.extractOptional(success.resultTerm()));
        }

        var fields = new ArrayList<>(ScriptContextBuilder.spending(ref).build().txInfo().toPlutusData().fields());
        fields.set(0, PlutusData.list(first.toPlutusData(), PlutusData.constr(0)));
        var malformed = new PlutusData.ConstrData(0, fields);
        var result = vm.evaluateWithArgs(method.program(), method.target().ledgerTarget(),
                List.of(malformed, ref.toPlutusData()), null, EvalOptions.DEFAULT);
        assertInstanceOf(EvalResult.Failure.class, result);
    }
}
