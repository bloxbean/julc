package org.julclang.compiler.size;

import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTestVm;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.size.CounterBenchmarkTest.Naming;
import org.julclang.compiler.size.CounterBenchmarkTest.Run;
import org.julclang.compiler.size.CounterBenchmarkTest.Script;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.PlutusData.ConstrData;
import org.julclang.core.PlutusData.ListData;
import org.julclang.core.PlutusData.Pair;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.EvalResult;
import org.julclang.vm.JulcVm;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.julclang.compiler.size.CounterBenchmarkTest.SCENARIOS;
import static org.julclang.compiler.size.CounterBenchmarkTest.julc;
import static org.julclang.compiler.size.CounterBenchmarkTest.resource;
import static org.julclang.core.PlutusData.*;
import static org.junit.jupiter.api.Assertions.*;

/** ADR-080. These scripts all use the same seed formula and require a typed spending datum. */
class MatchedCounterTest {
    private static final String ROOT = "/size/matched/";
    private static Script control;
    private static Script safe;
    private static Script compact;

    @BeforeAll
    static void compile() throws IOException {
        control = read("control", HexFormat.of().parseHex(resource(ROOT + "control.flat.hex").strip()));
        var original = julc("original", resource(ROOT + "MatchedCounter.java.txt"), new CompilerOptions().setOptimizationLevel(OptimizationLevel.SAFE));
        assertArrayEquals(control.hash(), original.hash(), "original safe script drifted");
        String source = resource(ROOT + "CompactCounter.java.txt");
        safe = compiled(source, OptimizationLevel.SAFE);
        compact = compiled(source, OptimizationLevel.COMPACT);
    }

    private static Script compiled(String source, OptimizationLevel level) {
        var options = new CompilerOptions().setOptimizationLevel(level);
        var flat = UplcFlatEncoder.encodeProgram(julc(level.name(), source, options).program());
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(julc(level.name(), source, options).program()));
        return read(level.name(), flat);
    }

    private static Script read(String label, byte[] flat) {
        var program = UplcFlatDecoder.decodeProgram(flat);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(program), label);
        return new Script(label, program, HexFormat.of().parseHex(JulcScriptAdapter.scriptHash(program)), Naming.JULC);
    }

    @Test
    void compareRawFlat() {
        assertEquals("b3869376caca83d14661317b38baf15c3964bd941663a5750664ccf1", HexFormat.of().formatHex(control.hash()));
        assertTrue(compact.flatSize() <= safe.flatSize());
        assertTrue(compact.flatSize() <= 1839, "compact bytes " + compact.flatSize());
    }

    @Test
    @Tag("reference-benchmark")
    void pinnedReference() throws IOException {
        var aiken = read("aiken", HexFormat.of().parseHex(resource(ROOT + "aiken.flat.hex").strip()));
        assertEquals("8d6fd3eb8d492c1df57273997ec11ac6c06bf4b9289d509f825710c3", HexFormat.of().formatHex(aiken.hash()));
        assertEquals(1795, aiken.flatSize());
        assertTrue(100L * compact.flatSize() <= 105L * aiken.flatSize(), "compact bytes " + compact.flatSize());
        compareBackends(aiken);
    }

    /** Even uncalled methods in a library can change NONE and source-map scripts. Pin the parent. */
    @Test
    void optInLeavesUnoptimizedAndMappedScriptsAlone() throws IOException {
        String source = resource(ROOT + "MatchedCounter.java.txt");
        var none = julc("none", source, new CompilerOptions().setOptimizationLevel(OptimizationLevel.NONE));
        var mapped = julc("mapped", source, new CompilerOptions().setSourceMapEnabled(true));
        assertEquals("3549a02146af5134b4d83c8a776ddfd464b79b7c62e16d040d7f2944", HexFormat.of().formatHex(none.hash()));
        assertEquals("2f48ff464511888345593f8e3792ac9bd10fe1e8ae153d21ef7f3b48", HexFormat.of().formatHex(mapped.hash()));
    }

    @Test
    void outcomesAndCosts() {
        compare("Java", null);
    }

    @Test
    @Tag("pair-case-backends")
    void independentBackends() {
        compareBackends(null);
    }

    private static void compareBackends(Script reference) {
        var java = compare("Java", reference);
        var truffle = compare("Truffle", reference);
        java.forEach((key, run) -> assertEquals(run.budget(), truffle.get(key).budget(), key));
        compare("Scalus", reference);
    }

    private record Case(boolean accepts, PlutusData context) {}

    private static Map<String, Run> compare(String backend, Script aiken) {
        JulcVm vm = CompilerTestVm.pv11(backend);
        var results = new LinkedHashMap<String, Run>();
        var scripts = aiken == null ? List.of(control, safe, compact) : List.of(control, aiken, safe, compact);
        for (var script : scripts) {
            var cases = cases(script);
            assertEquals(36, cases.size());
            // Aiken may stop at the first match. These synthetic inputs test JuLC's full scan.
            if (script != aiken) addFullScanCases(cases);
            cases.forEach((name, test) -> {
                String key = script.label() + "/" + name;
                var result = vm.evaluateWithArgs(script.program(), List.of(test.context()));
                assertFalse(result instanceof EvalResult.BudgetExhausted, key);
                if (result instanceof EvalResult.Success success) {
                    assertEquals(Term.const_(Constant.unit()), success.resultTerm(), key);
                }
                var run = Run.of(result);
                assertEquals(test.accepts(), run.accepted(), backend + " " + key + " " + run.error());
                assertEquals(List.of(), run.traces(), key);
                results.put(key, run);
                var before = results.get(control.label() + "/" + name);
                if (script != aiken && !backend.equals("Scalus")) {
                    // Scalus prints the failing term, which can change shape.
                    assertEquals(before.error(), run.error(), key);
                }
                if (script == compact) {
                    if (backend.equals("Java")) {
                        System.out.printf("%-28s CPU %d -> %d  memory %d -> %d%n", name, before.budget().cpuSteps(),
                                run.budget().cpuSteps(), before.budget().memoryUnits(), run.budget().memoryUnits());
                    }
                    if (test.accepts()) {
                        var candidate = results.get(safe.label() + "/" + name);
                        assertTrue(run.budget().cpuSteps() <= candidate.budget().cpuSteps(), key + " candidate CPU");
                        assertTrue(run.budget().memoryUnits() <= candidate.budget().memoryUnits(), key + " candidate memory");
                        assertTrue(run.budget().cpuSteps() <= before.budget().cpuSteps(), key);
                        assertTrue(run.budget().memoryUnits() <= before.budget().memoryUnits(), key);
                    }
                }
            });
        }
        return results;
    }

    private static Map<String, Case> cases(Script script) {
        var cases = new LinkedHashMap<String, Case>();
        SCENARIOS.forEach(s -> cases.put(s.name(), new Case(s.accepts(), s.context().apply(script))));
        var inc = cases.get("spend Increment by 5").context();
        var burn = cases.get("mint Burn").context();
        var outputs = ((ListData) field(field(inc, 0), 2)).items();
        var hit = outputs.getFirst();
        var other = outputs.getLast();
        cases.put("empty outputs", new Case(false, tx(inc, 2, list())));
        cases.put("no holder", new Case(false, tx(inc, 2, list(other))));
        cases.put("two holders", new Case(false, tx(inc, 2, list(hit, other, hit))));
        cases.put("last holder", new Case(true, tx(inc, 2, list(other, other, hit))));
        cases.put("bad value after holder", new Case(false, tx(inc, 2, list(hit, edit(other, 1, integer(2))))));
        cases.put("short output", new Case(false, tx(inc, 2, list(constr(0)))));
        var many = new ArrayList<>(Collections.nCopies(40, other));
        many.add(hit);
        cases.put("41 outputs", new Case(true, tx(inc, 2, new ListData(many))));
        cases.put("no inputs", new Case(false, tx(inc, 0, list())));
        cases.put("missing seed", new Case(false, tx(cases.get("mint Create").context(), 0, list())));
        var create = cases.get("mint Create").context();
        var seed = ((ListData) field(field(create, 0), 0)).items().getFirst();
        var inputs = ((ListData) field(field(inc, 0), 0)).items();
        cases.put("last seed", new Case(true, tx(create, 0, afterFortyInputs(inputs.getFirst(), seed))));
        cases.put("last own input", new Case(true, tx(inc, 0, afterFortyInputs(inputs.getFirst(), inputs.getLast()))));
        cases.put("first seed", new Case(true, tx(create, 0, list(seed, inputs.getFirst()))));
        cases.put("first own input", new Case(true, tx(inc, 0, list(inputs.getLast(), inputs.getFirst()))));
        cases.put("short redeemer", new Case(false, edit(inc, 1, constr(0))));
        cases.put("unknown tag", new Case(false, edit(inc, 1, constr(42))));
        // Corrupt ScriptInfo only. The resolved input still has its valid inline datum.
        cases.put("missing datum", new Case(false, datum(inc, constr(1))));
        cases.put("short datum", new Case(false, datum(inc, constr(0, constr(0)))));
        cases.put("wrong owner type", new Case(false, datum(inc, constr(0, constr(0, integer(3), integer(1))))));

        var policy = bytes(script.hash());
        var token = bytes(new byte[]{1});
        var ok = new Pair(token, integer(-1));
        var wrong = new Pair(bytes(new byte[]{2}), integer(1));
        cases.put("empty mint", new Case(true, tx(burn, 4, map())));
        cases.put("wrong then valid", new Case(false, tx(burn, 4, map(new Pair(policy, map(wrong, ok))))));
        cases.put("valid then wrong", new Case(false, tx(burn, 4, map(new Pair(policy, map(ok, wrong))))));
        var bad = new Pair(token, constr(0));
        cases.put("bad later quantity", new Case(false, tx(burn, 4, map(new Pair(policy, map(wrong, bad))))));
        cases.put("bad inner map", new Case(false, tx(burn, 4, map(new Pair(policy, integer(3))))));
        cases.put("duplicate policy", new Case(true, tx(burn, 4, map(new Pair(policy, map(ok)), new Pair(policy, map(wrong))))));
        return cases;
    }

    private static void addFullScanCases(Map<String, Case> cases) {
        var create = cases.get("mint Create").context();
        var inc = cases.get("spend Increment by 5").context();
        var seed = ((ListData) field(field(create, 0), 0)).items().getFirst();
        var own = ((ListData) field(field(inc, 0), 0)).items().getLast();
        cases.put("malformed after seed", new Case(false, tx(create, 0, list(seed, constr(0)))));
        cases.put("malformed after own", new Case(false, tx(inc, 0, list(own, constr(0)))));
        var duplicate = edit(own, 1, field(seed, 1));
        cases.put("last own wins", new Case(true, tx(inc, 0, list(duplicate, own))));
        cases.put("last own invalid", new Case(false, tx(inc, 0, list(own, duplicate))));
    }

    private static ListData afterFortyInputs(PlutusData wallet, PlutusData last) {
        var inputs = new ArrayList<PlutusData>();
        for (int index = 0; index < 40; index++) {
            var ref = edit(field(wallet, 0), 1, integer(index));
            inputs.add(edit(wallet, 0, ref));
        }
        inputs.add(last);
        return new ListData(inputs);
    }

    private static PlutusData datum(PlutusData context, PlutusData optional) {
        return edit(context, 2, edit(field(context, 2), 1, optional));
    }

    private static PlutusData tx(PlutusData context, int index, PlutusData value) {
        return edit(context, 0, edit(field(context, 0), index, value));
    }

    private static PlutusData field(PlutusData data, int index) {
        return ((ConstrData) data).fields().get(index);
    }

    private static PlutusData edit(PlutusData data, int index, PlutusData value) {
        var record = (ConstrData) data;
        var fields = new ArrayList<>(record.fields());
        fields.set(index, value);
        return new ConstrData(record.tag(), fields);
    }
}
