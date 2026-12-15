package org.julclang.compiler.size;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.size.CounterBenchmarkTest.Run;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.PlutusData.Pair;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.julclang.compiler.size.CounterBenchmarkTest.julc;
import static org.julclang.compiler.size.CounterBenchmarkTest.resource;
import static org.julclang.core.PlutusData.*;
import static org.junit.jupiter.api.Assertions.*;

/** ADR-081. Controlled predicates with explicit expected decisions, independent of either compiler. */
class PairedValidatorTest {
    private static final String ROOT = "/size/paired/";
    private static final PlutusData A = hash(1), B = hash(2), C = hash(3), POLICY = hash(4);
    private static final PlutusData SCRIPT = constr(1, hash(5));
    private static final PlutusData NAME = bytes(new byte[]{'x'}), OTHER = bytes(new byte[]{'y'});
    private static final PlutusData ADA = bytes(new byte[0]);
    private static final PlutusData REF = constr(0, bytes(new byte[32]), integer(1));
    private static final PlutusData SPEND = constr(1, REF, constr(1));
    private static final PlutusData INPUT = output(SCRIPT, 4_000_000, 0, NAME);

    private static PlutusData hash(int id) {
        byte[] bytes = new byte[28];
        Arrays.fill(bytes, (byte) id);
        return bytes(bytes);
    }

    private static Pair asset(PlutusData policy, PlutusData token, long quantity) {
        return new Pair(policy, map(new Pair(token, integer(quantity))));
    }

    private static PlutusData output(PlutusData owner, long lovelace, long quantity, PlutusData token) {
        return output(owner, BigInteger.valueOf(lovelace), quantity, token);
    }

    private static PlutusData output(PlutusData owner, BigInteger lovelace, long quantity, PlutusData token) {
        var ada = new Pair(ADA, map(new Pair(ADA, integer(lovelace))));
        var value = quantity == 0 ? map(ada) : map(ada, asset(POLICY, token, quantity));
        return constr(0, constr(0, owner, constr(1)), value, constr(0), constr(1));
    }

    // V3 TxInfo in ledger field order. No datum, finite lower bounds are inclusive.
    private static PlutusData context(PlutusData purpose, PlutusData redeemer, PlutusData input,
                                      PlutusData outputs, PlutusData mint, int time, PlutusData signers) {
        return context(purpose, redeemer, input, outputs, mint, time, signers, map());
    }

    private static PlutusData context(PlutusData purpose, PlutusData redeemer, PlutusData input,
                                      PlutusData outputs, PlutusData mint, int time, PlutusData signers,
                                      PlutusData withdrawals) {
        var lower = time < 0 ? constr(0) : constr(1, integer(time));
        var interval = constr(0, constr(0, lower, constr(1)), constr(0, constr(2), constr(1)));
        var inputs = input == null ? list() : list(constr(0, REF, input));
        var tx = constr(0, inputs, list(), outputs, integer(200_000), mint, list(), withdrawals, interval,
                signers, map(), map(), bytes(new byte[32]), map(), list(), constr(1), constr(1));
        return constr(0, tx, redeemer, purpose);
    }

    private static PlutusData spend(PlutusData redeemer, int time, PlutusData signers) {
        return context(SPEND, redeemer, INPUT, list(), map(), time, signers);
    }

    private static Program read(byte[] flat) {
        var program = UplcFlatDecoder.decodeProgram(flat);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(program));
        return program;
    }

    private static Program compile(String source, OptimizationLevel level, List<PlutusData> params) {
        var options = new CompilerOptions().setOptimizationLevel(level);
        return julc(level.name(), source, options).program().applyParams(params);
    }

    private static Run run(JulcVm vm, Program program, PlutusData context, boolean expected, String label) {
        var result = vm.evaluateWithArgs(program, List.of(context));
        assertFalse(result instanceof EvalResult.BudgetExhausted, label);
        if (result instanceof EvalResult.Success s) assertEquals(Term.const_(Constant.unit()), s.resultTerm(), label);
        var run = Run.of(result);
        assertEquals(expected, run.accepted(), label);
        return run;
    }

    private record Pairing(JulcVm vm, String name, Program safe, Program compact, Program aiken, boolean compareErrors) {
        Run check(String scenario, boolean expected, PlutusData context) {
            String label = name + " " + scenario;
            var baseline = run(vm, safe, context, expected, label + " safe");
            var actual = run(vm, compact, context, expected, label + " compact");
            if (aiken != null) run(vm, aiken, context, expected, label + " Aiken");
            assertEquals(baseline.traces(), actual.traces(), label);
            // Scalus embeds the program text in diagnostics.
            if (compareErrors) assertEquals(baseline.error(), actual.error(), label);
            if (expected) {
                assertTrue(actual.budget().cpuSteps() <= baseline.budget().cpuSteps(), label + " CPU");
                assertTrue(actual.budget().memoryUnits() <= baseline.budget().memoryUnits(), label + " memory");
            }
            return actual;
        }
    }

    private Pairing pair(String name, int ceiling, PlutusData... args) throws IOException {
        var params = List.of(args);
        String source = resource(ROOT + name + ".java.txt");
        var safe = compile(source, OptimizationLevel.PV11_SAFE, params);
        var compact = UplcFlatEncoder.encodeProgram(compile(source, OptimizationLevel.PV11_COMPACT, params));
        System.out.printf("%s applied FLAT JuLC %d%n", name, compact.length);
        assertTrue(compact.length <= ceiling, name + " applied bytes " + compact.length);
        assertTrue(compact.length <= UplcFlatEncoder.encodeProgram(safe).length, name);
        Program reference = null;
        if (compareReference) {
            String referenceName = name.replace("BenchShared", "Bench")
                    .replace("PortScanIssuance", "PortIssuanceCborHexMint");
            reference = read(HexFormat.of().parseHex(resource(ROOT + referenceName + ".flat.hex").strip())).applyParams(params);
            int bytes = UplcFlatEncoder.encodeProgram(reference).length;
            if (!List.of("BenchSwap", "BenchLiquidity", "PortIssuanceCborHexMint").contains(name)) {
                assertTrue(compact.length * 100 <= bytes * 105, name + " exceeds 105% of reference");
            }
        }
        return new Pairing(vm, name, safe, read(compact), reference, compareErrors);
    }

    private JulcVm vm;
    private boolean compareErrors;
    private boolean compareReference;

    @Test
    @Tag("reference-benchmark")
    void pinnedReferences() throws IOException {
        compareReference = true;
        exercise("Java");
        exercise("Truffle");
        exercise("Scalus");
    }

    @Test
    void paired() throws IOException {
        exercise("Java");
    }

    @Test
    @Tag("pair-case-backends")
    void alternateBackends() throws IOException {
        exercise("Truffle");
        exercise("Scalus");
    }

    private void exercise(String engine) throws IOException {
        vm = CompilerTestVm.pv11(engine);
        compareErrors = !engine.equals("Scalus");
        signatures();
        governance();
        tokens();
        trees();
        pools();
        issuance();
        withdrawals();
    }

    private void signatures() throws IOException {
        var multisig = pair("BenchMultisig", 305, A, B, C);
        for (int mask = 0; mask < 8; mask++) {
            var keys = new ArrayList<PlutusData>();
            if ((mask & 1) != 0) keys.add(A);
            if ((mask & 2) != 0) keys.add(B);
            if ((mask & 4) != 0) keys.add(C);
            multisig.check("mask " + mask, keys.size() >= 2, spend(constr(0), -1, list(keys.toArray(PlutusData[]::new))));
        }
        var vesting = pair("BenchVesting", 294, A, B, integer(100));
        var escrow = pair("BenchEscrow", 337, A, B, integer(100));
        for (int time : new int[]{-1, 99, 100, 101}) {
            for (var keys : List.of(list(), list(A), list(B), list(A, B))) {
                String label = time + " " + keys;
                boolean both = keys.equals(list(A, B));
                if (!both) vesting.check(label, keys.equals(list(A)) || (keys.equals(list(B)) && time >= 100),
                        spend(constr(0), time, keys));
                escrow.check("release " + label, both, spend(constr(0), time, keys));
                escrow.check("refund " + label, time >= 100 && (both || keys.equals(list(A))), spend(constr(1), time, keys));
            }
        }
        for (var script : List.of(multisig, vesting, escrow)) {
            script.check("mint purpose", false, context(constr(0, POLICY), constr(0), INPUT, list(), map(), 102, list(A, B)));
            script.check("invalid signer list", false, spend(constr(0), 102, integer(0)));
            script.check("invalid signer", false, spend(constr(0), 102, list(integer(0), A, B)));
        }
        escrow.check("extra field", false, spend(constr(0, integer(0)), 102, list(A, B)));
        escrow.check("non-constructor", false, spend(integer(0), 102, list(A, B)));
        escrow.check("unknown", false, spend(constr(9), 102, list(A, B)));
    }

    private void governance() throws IOException {
        var voting = pair("BenchVoting", 188, A);
        for (int tag = 0; tag < 3; tag++) {
            for (var keys : List.of(list(), list(A), list(B))) {
                var vote = constr(4, constr(tag, tag == 2 ? A : SCRIPT));
                voting.check(tag + " " + keys, tag == 1 && keys.equals(list(A)),
                        context(vote, constr(0), null, list(), map(), -1, keys));
            }
        }
        for (var purpose : List.of(constr(0, POLICY), constr(2, SCRIPT))) {
            voting.check("wrong purpose " + purpose, false, context(purpose, constr(0), null, list(), map(), -1, list(A)));
        }
    }

    private void tokens() throws IOException {
        var mint = pair("BenchMint", 320, A, NAME);
        for (int q : new int[]{-1, 0, 1, 2}) {
            for (var keys : List.of(list(), list(A))) {
                var value = q == 0 ? map() : map(asset(POLICY, NAME, q));
                mint.check(q + " " + keys, q == 1 && keys.equals(list(A)),
                        context(constr(0, POLICY), constr(0), null, list(), value, -1, keys));
            }
        }
        mint.check("wrong purpose", false, context(constr(2, SCRIPT), constr(0), null, list(),
                map(asset(POLICY, NAME, 1)), -1, list(A)));
        mint.check("invalid signer list", false, context(constr(0, POLICY), constr(0), null, list(),
                map(asset(POLICY, NAME, 1)), -1, integer(0)));
        mint.check("wrong name", false, context(constr(0, POLICY), constr(0), null, list(),
                map(asset(POLICY, OTHER, 1)), -1, list(A)));
        var transfer = pair("BenchTransfer", 350, A, POLICY, NAME, integer(10));
        transfer.check("mint purpose", false, context(constr(0, POLICY), constr(0), INPUT,
                list(output(constr(0, A), 4_000_000, 10, NAME)), map(), -1, list()));
        for (var amounts : List.of(new int[]{10}, new int[]{9}, new int[]{11}, new int[]{2, 8},
                new int[]{3, 6}, new int[0], new int[30])) {
            if (amounts.length == 30) Arrays.fill(amounts, 1);
            var outs = Arrays.stream(amounts).mapToObj(q -> output(constr(0, A), 4_000_000, q, NAME));
            transfer.check(Arrays.toString(amounts), Arrays.stream(amounts).sum() >= 10,
                    context(SPEND, constr(0), INPUT, list(outs.toArray(PlutusData[]::new)), map(), -1, list()));
        }
        for (var wrong : List.of(output(constr(0, B), 4_000_000, 11, NAME), output(constr(0, A), 4_000_000, 15, OTHER))) {
            transfer.check("wrong recipient or token", false, context(SPEND, constr(0), INPUT, list(wrong), map(), -1, list()));
        }
    }

    private static PlutusData tree(int depth) {
        if (depth == 0) return constr(0, integer(1));
        return constr(1, tree(depth - 1), tree(depth - 1));
    }

    private void trees() throws IOException {
        var tree = pair("BenchTree", 322);
        for (int depth : new int[]{0, 1, 2, 4, 6, 8}) {
            for (int off : new int[]{0, 1}) {
                var run = tree.check(depth + " offset " + off, off == 0,
                        spend(constr(0, tree(depth), integer((1 << depth) + off)), -1, list()));
                if (depth == 8 && off == 0) {
                    assertTrue(run.budget().cpuSteps() <= 949_241_274, "recursive CPU");
                    assertTrue(run.budget().memoryUnits() <= 4_299_074, "recursive memory");
                }
            }
        }
        var leaf = tree(0);
        for (var bad : List.of(constr(2), constr(0), constr(1, leaf), constr(0, NAME), constr(1, leaf, constr(3)))) {
            tree.check("malformed " + bad, false, spend(constr(0, bad, integer(1)), -1, list()));
        }
    }

    private void pools() throws IOException {
        var swap = pair("BenchSwap", 850, POLICY, NAME);
        var liquidity = pair("BenchLiquidity", 824, POLICY, NAME);
        var sharedSwap = pair("BenchSharedSwap", 648, POLICY, NAME);
        var sharedLiquidity = pair("BenchSharedLiquidity", 623, POLICY, NAME);
        var input = output(SCRIPT, 10_000_000, 10, NAME);
        for (long[] item : new long[][]{{20,5,1}, {20,6,1}, {20,4,1}, {5,20,1}, {5,19,1}, {20,20,1},
                {5,5,1}, {5,6,1}, {10,10,1}, {15,15,1}, {20,0,1}, {20,5,0}, {20,5,2}, {15,15,2},
                {20,20,0}, {100_000_000_000_000L,1,1}}) {
            long x = item[0], y = item[1];
            var outputs = new PlutusData[(int) item[2]];
            Arrays.fill(outputs, output(SCRIPT, BigInteger.valueOf(x).multiply(BigInteger.valueOf(1_000_000)), y, NAME));
            var ctx = context(SPEND, constr(0), input, list(outputs), map(), -1, list());
            boolean unique = outputs.length == 1 && y > 0;
            compare(swap, sharedSwap, Arrays.toString(item), unique && (x - 10) * (y - 10) < 0 && x * y >= 100, ctx);
            compare(liquidity, sharedLiquidity, Arrays.toString(item), unique && x == y && x != 10, ctx);
        }
        var other = output(constr(0, B), 4_000_000, 1, NAME);
        for (boolean isSwap : List.of(true, false)) {
            var control = isSwap ? swap : liquidity;
            var shared = isSwap ? sharedSwap : sharedLiquidity;
            var good = output(SCRIPT, isSwap ? 20_000_000 : 5_000_000, 5, NAME);
            var many = new PlutusData[41];
            Arrays.fill(many, other);
            many[20] = good;
            for (var outs : List.of(list(other, good), list(good, other), list(many))) {
                compare(control, shared, "one match among unrelated outputs", true,
                        context(SPEND, constr(0), input, outs, map(), -1, list()));
            }
            for (var outs : List.of(list(other), list(good, other, good), list(output(SCRIPT, 0, 5, NAME)),
                    list(output(SCRIPT, -10, -10, NAME)), list(good, good, constr(0)))) {
                compare(control, shared, "bad reserves, missing, duplicate or malformed", false,
                        context(SPEND, constr(0), input, outs, map(), -1, list()));
            }
        }
    }

    private static void compare(Pairing control, Pairing candidate, String label, boolean expected, PlutusData ctx) {
        var before = control.check(label, expected, ctx);
        var after = candidate.check(label, expected, ctx);
        assertEquals(before.traces(), after.traces(), label);
        if (control.compareErrors()) assertEquals(before.error(), after.error(), label);
        if (expected) {
            assertTrue(after.budget().cpuSteps() <= before.budget().cpuSteps(), candidate.name() + " CPU " + label);
            assertTrue(after.budget().memoryUnits() <= before.budget().memoryUnits(), candidate.name() + " memory " + label);
        }
    }

    private static PlutusData issuance(PlutusData input, Pair... policies) {
        return context(constr(0, POLICY), constr(0), input, list(), map(policies), -1, list());
    }

    private void issuance() throws IOException {
        var original = pair("PortIssuanceCborHexMint", 580, REF);
        var scan = pair("PortScanIssuance", 344, REF);
        var token = bytes("IssuanceCborHex".getBytes(StandardCharsets.UTF_8));
        var valid = asset(POLICY, token, 1);
        var foreign = asset(A, NAME, 1);
        compare(original, scan, "one", true, issuance(INPUT, valid));
        compare(original, scan, "other policy", true, issuance(INPUT, foreign, valid));
        compare(original, scan, "no seed", false, issuance(null, valid));
        compare(original, scan, "absent", false, issuance(INPUT));
        compare(original, scan, "only foreign", false, issuance(INPUT, foreign));
        compare(original, scan, "wrong name", false, issuance(INPUT, asset(POLICY, NAME, 1)));
        for (int amount : new int[]{-1, 0, 2}) {
            compare(original, scan, "quantity " + amount, false, issuance(INPUT, asset(POLICY, token, amount)));
        }
        var entry = new Pair(token, integer(1));
        var extra = new Pair(OTHER, integer(2));
        compare(original, scan, "extra asset", false, issuance(INPUT, new Pair(POLICY, map(entry, extra))));
        // Host data can contain duplicates. A first-policy shortcut would accept the first case.
        compare(original, scan, "duplicate policy", false, issuance(INPUT, valid, foreign, valid));
        compare(original, scan, "duplicate name", false, issuance(INPUT, new Pair(POLICY, map(entry, entry))));
        compare(original, scan, "empty then valid", true, issuance(INPUT, new Pair(POLICY, map()), valid));
    }

    private void withdrawals() throws IOException {
        for (var credential : List.of(SCRIPT, constr(0, A))) {
            var base = pair("PortTypedLogicBase", 135, credential);
            var other = new Pair(constr(1, B), integer(0));
            var own = new Pair(credential, integer(0));
            for (var entries : List.of(map(), map(other), map(own), map(other, own))) {
                boolean present = entries.equals(map(own)) || entries.equals(map(other, own));
                base.check("withdrawals " + entries, present,
                        context(SPEND, constr(0), INPUT, list(), map(), -1, list(), entries));
            }
        }
    }
}
