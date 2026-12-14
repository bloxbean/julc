package org.julclang.compiler.codegen;

import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.CompilerTarget;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.backend.CompilerBackend;
import org.julclang.compiler.backend.FrontendProgram;
import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.core.recursion.Trampoline;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ADR-079 D3's checker as functions: what the review of its first version found, each pinned (Codex, round 2). */
class BoundaryFunctionsTest {

    private static final PirType DATA = new PirType.DataType();
    private static final PirType BOOL = new PirType.BoolType();
    private static final PirType INT = new PirType.IntegerType();

    /** A root read through a name the checker would bind is not captured: the functions take other names (ADR-060). */
    @Test
    void theRootIsNotCaptured() {
        for (String name : List.of("#__d3-check-0", "#__d3-root-items", "#__d3-root-items-go")) {
            var data = new PirTerm.Var(name, DATA);
            var decoded = new PirTerm.Var(name, new PirType.ListType(BOOL));
            for (PirType root : List.of(BOOL, new PirType.ListType(BOOL))) {
                var form = BoundaryFunctions.checkPrepared(Map.of(), data, decoded, root);
                assertNotNull(form);
                assertTrue(PirHelpers.freeVariables(form).contains(name), () -> name + " captured in " + form);
            }
        }
    }

    /** Both forms read the same fields: what the caller does with its list after the check is built changes neither. */
    @Test
    void theFieldsAreTakenWhenTheCheckIsBuilt() {
        var forms = new BoundaryForms();
        var generator = new StrictBoundaryGenerator(Map.of(), forms);
        var record = new PirType.RecordType("R", List.of(new PirType.Field("a", INT), new PirType.Field("b", BOOL)));
        var fields = new ArrayList<PirTerm>(List.of(new PirTerm.Var("#f0", DATA), new PirTerm.Var("#f1", DATA)));
        var pair = new PirTerm.Var("#pair", new PirType.PairType(INT, new PirType.ListType(DATA)));
        var rest = new PirTerm.Var("#rest", new PirType.ListType(DATA));
        var check = generator.checkRecordComponents(pair, fields, rest, record);
        fields.clear();
        fields.add(new PirTerm.Var("#other", DATA));
        var replaced = forms.inFunctionForm(check).orElseThrow();
        var free = PirHelpers.freeVariables(replaced);
        assertTrue(free.containsAll(List.of("#f0", "#f1")) && !free.contains("#other"), free::toString);
    }

    /**
     * A sum whose tags are 0..n-1 in another order than its constructors' keeps today's chain: selecting by case would read
     * tag i as the constructor at position i (Fable FB-D3-1).
     */
    @Test
    void aSumOfPermutedTagsKeepsTheChain() {
        var permuted = new PirType.SumType("P", List.of(
                new PirType.Constructor("B", 1, List.of(new PirType.Field("b", new PirType.ByteStringType()))),
                new PirType.Constructor("A", 0, List.of(new PirType.Field("a", INT)))));
        var ordered = new PirType.SumType("O", List.of(
                new PirType.Constructor("A", 0, List.of(new PirType.Field("a", INT))),
                new PirType.Constructor("B", 1, List.of(new PirType.Field("b", new PirType.ByteStringType())))));
        var data = new PirTerm.Var("#d", DATA);
        assertTrue(!holdsCase(BoundaryFunctions.checkPrepared(Map.of(), data, data, permuted)), "permuted tags: a chain");
        assertTrue(!holdsCase(BoundaryFunctions.checkPrepared(Map.of(), data, data, ordered)), "ordered tags also use equality");
    }

    /**
     * A sum with two constructors of one tag, which only a typed request of the generic backend can declare (Java's are
     * numbered by position), has no D3 form: its check stays today's.
     */
    @Test
    void aSumWithTwoConstructorsOfOneTagHasNoForm() {
        var twice = new PirType.SumType("T", List.of(
                new PirType.Constructor("A", 0, List.of(new PirType.Field("a", INT))),
                new PirType.Constructor("B", 0, List.of(new PirType.Field("b", new PirType.ByteStringType())))));
        var data = new PirTerm.Var("#d", DATA);
        assertNull(BoundaryFunctions.checkPrepared(Map.of(), data, data, twice));
        var record = new PirType.RecordType("R", List.of(new PirType.Field("t", twice)));
        assertNull(BoundaryFunctions.checkPrepared(Map.of(), data, data, record), "nor a type that reads one");
    }

    /**
     * An integer is checked as today: decoded, and compared with itself. The comparison cannot fail, but dropping it would
     * change what the check costs, which D3 keeps (ADR-079 r10: integer equality stays).
     */
    @Test
    void anIntegerIsCheckedAsToday() {
        var data = new PirTerm.Var("#d", DATA);
        var record = new PirType.RecordType("R", List.of(new PirType.Field("a", INT)));
        var form = BoundaryFunctions.checkPrepared(Map.of(), data, data, record);
        assertNotNull(form);
        var compared = new boolean[1];
        var pending = new ArrayDeque<PirTerm>();
        pending.push(form);
        while (!pending.isEmpty()) {
            var next = pending.pop();
            if (next instanceof PirTerm.Let(var name, PirTerm.App(PirTerm.Builtin(var decode), var ignored), var body)
                    && decode == DefaultFun.UnIData
                    && body instanceof PirTerm.App(PirTerm.App(PirTerm.Builtin(var equals), PirTerm.Var left), PirTerm.Var right)
                    && equals == DefaultFun.EqualsInteger && left.name().equals(name) && right.name().equals(name)) {
                compared[0] = true;
            }
            PirHelpers.traverseChildren(next, child -> {
                pending.push(child);
                return Trampoline.done(child);
            }).run();
        }
        assertTrue(compared[0], () -> "no integer compared with itself in " + form);
    }

    private static boolean holdsCase(PirTerm term) {
        var found = new boolean[1];
        var pending = new java.util.ArrayDeque<PirTerm>();
        pending.push(term);
        while (!pending.isEmpty()) {
            var next = pending.pop();
            if (next instanceof PirTerm.IntegerCase) found[0] = true;
            PirHelpers.traverseChildren(next, child -> {
                pending.push(child);
                return org.julclang.core.recursion.Trampoline.done(child);
            }).run();
        }
        return found[0];
    }

    /** A record of many fields is built without the stack (I11). */
    @Test
    void aWideRecordTakesNoStack() throws InterruptedException {
        var many = new ArrayList<PirType.Field>();
        for (int i = 0; i < 2_000; i++) many.add(new PirType.Field("f" + i, INT));
        var record = new PirType.RecordType("Wide", many);
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                assertNotNull(BoundaryFunctions.checkPrepared(Map.of(), new PirTerm.Var("#d", DATA), new PirTerm.Var("#d", DATA), record));
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(60_000);
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    /**
     * I11 (Codex CX-R19): a type nested as deeply as a program is long is walked without the stack. Hashing the type, as a
     * map keyed by it does, recurses to its depth.
     */
    @Test
    void aDeeplyNestedListTypeTakesNoStack() throws InterruptedException {
        PirType nested = INT;
        for (int i = 0; i < 50_000; i++) nested = new PirType.ListType(nested);
        PirType root = nested;
        var failure = new Throwable[1];
        var built = new boolean[1];
        var thread = new Thread(null, () -> {
            try {
                built[0] = BoundaryFunctions.checkPrepared(Map.of(), new PirTerm.Var("#d", DATA), new PirTerm.Var("#l", DATA), root) != null;
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(60_000);
        if (failure[0] != null) throw new AssertionError(failure[0].getClass().getName());
        assertTrue(built[0], "no form was built in time");
    }

    /**
     * I11 (Codex CX-R19): a self-recursive sum of n constructors, each reading the sum again by name, is walked once. A
     * lookup by the resolved type hashes all n constructors for each of the n references.
     */
    @Test
    void aWideSelfRecursiveSumIsWalkedOnce() {
        int n = 60_000;
        var self = new PirType.NamedTypeRef("T", "T", PirType.NamedKind.SUM);
        var constructors = new ArrayList<PirType.Constructor>();
        for (int i = 0; i < n; i++) constructors.add(new PirType.Constructor("C" + i, i, List.of(new PirType.Field("next", self))));
        var sum = new PirType.SumType("T", constructors);
        var named = Map.<String, PirType>of("T", sum);
        var data = new PirTerm.Var("#d", DATA);
        var form = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20),
                () -> BoundaryFunctions.checkPrepared(named, data, data, self));
        assertNotNull(form);
        assertTrue(form instanceof PirTerm.LetRec, "one function, which reads itself");
    }

    /**
     * D11 (Codex CX-R16): a root that keeps today's dispatcher is not a site of D3. Of a datum with two constructors of one
     * tag and a Boolean redeemer, only the redeemer's check is one.
     */
    @Test
    void aRootThatKeepsItsDispatcherIsNotASite() {
        var twice = new PirType.SumType("T", List.of(
                new PirType.Constructor("A", 0, List.of(new PirType.Field("a", INT))),
                new PirType.Constructor("B", 0, List.of(new PirType.Field("b", new PirType.ByteStringType())))));
        var forms = new BoundaryForms();
        var generator = new StrictBoundaryGenerator(Map.of(), forms);
        var datum = generator.checkPrepared(new PirTerm.Var("#d", DATA), new PirTerm.Var("#d", DATA), twice);
        var redeemer = generator.checkPrepared(new PirTerm.Var("#r", DATA), new PirTerm.Var("#r", DATA), BOOL);
        var error = new PirTerm.Error(new PirType.UnitType());
        PirTerm program = new PirTerm.Lam("#d", DATA, new PirTerm.Lam("#r", DATA, new PirTerm.IfThenElse(datum,
                new PirTerm.IfThenElse(redeemer, new PirTerm.Const(Constant.unit()), error), error)));
        var replaced = forms.inFunctionForm(program).orElseThrow();
        var sites = forms.sites(program);
        assertEquals(1, sites.size(), sites::toString);
        // The datum's check is still today's: the dispatcher's binder is in the program.
        assertTrue(replaced.toString().contains("#__julc-boundary-check"), "the datum keeps its dispatcher");
    }

    /**
     * I9 (Codex CX-R22): the form depends on the program's value and never on which objects hold it. Two names A and B of
     * one definition {@code End | Fork(A, B)} reach each other by name, so the root keeps its dispatcher, whether the two
     * map entries are one object or two equal ones.
     */
    @Test
    void equalDefinitionsGiveOneFormWhateverObjectsHoldThem() {
        var a = new PirType.NamedTypeRef("A", "A", PirType.NamedKind.SUM);
        var b = new PirType.NamedTypeRef("B", "B", PirType.NamedKind.SUM);
        java.util.function.Supplier<PirType> definition = () -> new PirType.SumType("T", List.of(
                new PirType.Constructor("End", 0, List.of()),
                new PirType.Constructor("Fork", 1, List.of(new PirType.Field("a", a), new PirType.Field("b", b)))));
        var one = definition.get();
        var shared = new java.util.LinkedHashMap<String, PirType>();
        shared.put("A", one);
        shared.put("B", one);
        var apart = new java.util.LinkedHashMap<String, PirType>();
        apart.put("A", definition.get());
        apart.put("B", definition.get());
        assertEquals(shared, apart);
        var data = new PirTerm.Var("#d", DATA);
        var first = BoundaryFunctions.checkPrepared(shared, data, data, a);
        var second = BoundaryFunctions.checkPrepared(apart, data, data, a);
        assertEquals(first, second, "one object or two");
        assertNull(first, "A and B reach each other: today's dispatcher");
        // One name that reads itself is a fixpoint, in whatever object.
        var self = new PirType.SumType("T", List.of(new PirType.Constructor("End", 0, List.of()),
                new PirType.Constructor("Fork", 1, List.of(new PirType.Field("a", a), new PirType.Field("b", a)))));
        assertTrue(BoundaryFunctions.checkPrepared(Map.of("A", self), data, data, a) instanceof PirTerm.LetRec);
    }

    /**
     * I11 (Codex CX-R26): sums whose shapes differ and whose shape lists hash alike (tags i and 10,000,000 - 961 i) are
     * each looked up once at the cost of one, not of all the others.
     */
    @Test
    void sumsOfCollidingShapesAreWalkedOnce() {
        var fields = new ArrayList<PirType.Field>();
        for (int i = 0; i < 60_000; i++) {
            fields.add(new PirType.Field("f" + i, new PirType.SumType("S" + i, List.of(
                    new PirType.Constructor("A", i, List.of()), new PirType.Constructor("B", 10_000_000 - 961 * i, List.of())))));
        }
        var record = new PirType.RecordType("Many", fields);
        var data = new PirTerm.Var("#d", DATA);
        assertNotNull(org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20),
                () -> BoundaryFunctions.checkPrepared(Map.of(), data, data, record)));
    }

    /**
     * D11 (Codex CX-R41): a site is a check that was replaced, where it was replaced. A check that also stands in another
     * check's operand is kept there, with that operand, and is no second site.
     */
    @Test
    void aCheckKeptInAnOperandIsNotASite() {
        var wide = new PirType.SumType("Wide", List.of(new PirType.Constructor("A", 0, List.of()), new PirType.Constructor("B", 1, List.of()),
                new PirType.Constructor("C", 2, List.of(new PirType.Field("n", INT)))));
        var forms = new BoundaryForms();
        var generator = new StrictBoundaryGenerator(Map.of(), forms);
        var d = new PirTerm.Var("#d", DATA);
        var a = generator.checkPrepared(d, d, wide);
        var b = generator.checkPrepared(new PirTerm.IfThenElse(a, d, d), d, BOOL);
        var error = new PirTerm.Error(new PirType.UnitType());
        PirTerm program = new PirTerm.Lam("#d", DATA, new PirTerm.IfThenElse(a, new PirTerm.IfThenElse(b, new PirTerm.Const(Constant.unit()), error), error));
        var replaced = forms.inFunctionForm(program).orElseThrow();
        var sites = forms.sites(program);
        assertEquals(2, sites.size(), sites::toString);
        assertEquals(2, sites.getFirst(), "the lambda, the guard, its condition");
        // The kept occurrence is still today's dispatcher, inside the second check's form.
        assertTrue(replaced.toString().contains("#__julc-boundary-check"), "the operand keeps its check");
    }

    /** CX-R45. Equality, including on nested tags, has no extra operand limit. */
    @Test
    void allConstructorTagsUseEquality() {
        var sum = new PirType.SumType("S", List.of(new PirType.Constructor("A", 0, List.of(new PirType.Field("flag", BOOL))),
                new PirType.Constructor("B", 1, List.of(new PirType.Field("maybe", new PirType.OptionalType(INT)))),
                new PirType.Constructor("C", 2, List.of())));
        var data = new PirTerm.Var("#d", DATA);
        var form = BoundaryFunctions.checkPrepared(Map.of(), data, data, sum);
        int equalities = 0;
        var pending = new ArrayDeque<PirTerm>();
        pending.push(form);
        while (!pending.isEmpty()) {
            var next = pending.pop();
            assertTrue(!(next instanceof PirTerm.IntegerCase), "unknown tags must return false");
            if (next instanceof PirTerm.Builtin(var fun)) {
                assertTrue(fun != DefaultFun.LessThanInteger && fun != DefaultFun.LessThanEqualsInteger);
            }
            if (next instanceof PirTerm.App(PirTerm.App(PirTerm.Builtin(var fun), PirTerm.App(PirTerm.Builtin(var projection), _)), _)
                    && fun == DefaultFun.EqualsInteger && projection == DefaultFun.FstPair) equalities++;
            PirHelpers.traverseChildren(next, child -> {
                pending.push(child);
                return Trampoline.done(child);
            }).run();
        }
        assertEquals(7, equalities, "three sum variants and two tags each for Bool and Optional");
    }

    /** Codex CX-R30: a binder in a caller's operand is the caller's; D3's own binders are the ones that must be generated. */
    @Test
    void aBinderInAnOperandIsTheCallers() {
        var forms = new BoundaryForms();
        PirTerm raw = new PirTerm.Let("local", new PirTerm.Var("#d", DATA), new PirTerm.Var("local", DATA));
        var check = new StrictBoundaryGenerator(Map.of(), forms).checkPrepared(raw, new PirTerm.Var("#d", DATA), BOOL);
        PirTerm program = new PirTerm.Lam("#d", DATA, new PirTerm.IfThenElse(check, new PirTerm.Const(Constant.unit()),
                new PirTerm.Error(new PirType.UnitType())));
        var replaced = forms.inFunctionForm(program).orElseThrow();
        assertTrue(replaced.toString().contains("#__d3-check-0") && replaced.toString().contains("name=local"), replaced::toString);
    }

    /**
     * I11 (Codex CX-R31): many names of one definition, each read by a field of the root, are read at the cost of the
     * definition once, not once for each name.
     */
    @Test
    void manyNamesOfOneDefinitionAreWalkedOnce() {
        int n = 12_000;
        var flags = new ArrayList<PirType.Field>();
        for (int i = 0; i < n; i++) flags.add(new PirType.Field("b" + i, BOOL));
        var definition = new PirType.RecordType("Flags", flags);
        var named = new java.util.HashMap<String, PirType>();
        var fields = new ArrayList<PirType.Field>();
        for (int i = 0; i < n; i++) {
            named.put("N" + i, definition);
            fields.add(new PirType.Field("f" + i, new PirType.NamedTypeRef("N" + i, "N" + i, PirType.NamedKind.RECORD)));
        }
        var root = new PirType.RecordType("Root", fields);
        var data = new PirTerm.Var("#d", DATA);
        var form = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(15),
                () -> BoundaryFunctions.checkPrepared(named, data, data, root));
        assertNotNull(form);
    }

    /**
     * I11 (Codex CX-R31): the names of the definitions are looked up in a table that orders names of one hash. 131,072
     * stable ids of one Java hash (every string of "Aa" and "BB" has its length's) name one record.
     */
    @Test
    void namesOfOneHashAreLookedUpInOrder() {
        var ids = new ArrayList<String>(List.of(""));
        for (int i = 0; i < 17; i++) {
            var next = new ArrayList<String>();
            for (String id : ids) {
                next.add(id + "Aa");
                next.add(id + "BB");
            }
            ids = next;
        }
        var flags = new PirType.RecordType("Flags", List.of(new PirType.Field("b", BOOL)));
        var named = new java.util.HashMap<String, PirType>();
        var constructors = new ArrayList<PirType.Constructor>();
        for (int i = 0; i < ids.size(); i++) {
            named.put(ids.get(i), flags);
            constructors.add(new PirType.Constructor("C" + i, i, List.of(new PirType.Field("f",
                    new PirType.NamedTypeRef(ids.get(i), ids.get(i), PirType.NamedKind.RECORD)))));
        }
        var root = new PirType.SumType("Root", constructors);
        var data = new PirTerm.Var("#d", DATA);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(15), () -> {
            var generator = new StrictBoundaryGenerator(named);
            generator.ensureSupported(root);
            return null;
        });
    }

    /**
     * Codex CX-R47: an operand the form does not read is not read to build it. A dense sum's check reads {@code data};
     * its {@code decoded}, forty choices deep with each branch the same object, is 2^40 terms to anything that walks it.
     */
    @Test
    void anOperandThatIsNotReadIsNotWalked() {
        PirTerm shared = new PirTerm.Var("#x", DATA);
        for (int i = 0; i < 40; i++) shared = new PirTerm.IfThenElse(new PirTerm.Const(Constant.bool(true)), shared, shared);
        PirTerm decoded = shared;
        var sum = new PirType.SumType("S", List.of(new PirType.Constructor("A", 0, List.of()), new PirType.Constructor("B", 1, List.of())));
        var data = new PirTerm.Var("#d", DATA);
        var form = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(15), () -> {
            var forms = new BoundaryForms();
            var check = new StrictBoundaryGenerator(Map.of(), forms).checkPrepared(data, decoded, sum);
            return forms.inFunctionForm(new PirTerm.Lam("#d", DATA, check)).orElseThrow();
        });
        assertTrue(!PirHelpers.freeVariables(form).contains("#x"));
    }

    /**
     * I11 (Codex CX-R48): a type whose parts are one object many times, forty maps each of the map before to itself, is
     * given its id at the cost of its forty objects; hashing it as a value walks 2^40 of them.
     */
    @Test
    void aTypeOfSharedPartsIsRegisteredOnce() {
        PirType shared = INT;
        for (int i = 0; i < 40; i++) shared = new PirType.MapType(shared, shared);
        PirType root = shared;
        var data = new PirTerm.Var("#d", DATA);
        var form = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(15), () -> {
            new StrictBoundaryGenerator(Map.of()).ensureSupported(root);
            return BoundaryFunctions.checkPrepared(Map.of(), data, data, new PirType.RecordType("R", List.of(new PirType.Field("m", root))));
        });
        assertNotNull(form);
    }

    /**
     * I11 (Codex CX-R50): the dispatcher's own walk of a type, which every compilation runs before D3's, takes no stack
     * either: the type as deep as a program is long, through the generator's public entry.
     */
    @Test
    void aDeeplyNestedListTypeIsRegisteredWithoutTheStack() throws InterruptedException {
        PirType nested = INT;
        for (int i = 0; i < 50_000; i++) nested = new PirType.ListType(nested);
        PirType root = nested;
        var failure = new Throwable[1];
        var done = new boolean[1];
        var thread = new Thread(null, () -> {
            try {
                new StrictBoundaryGenerator(Map.of()).ensureSupported(root);
                done[0] = true;
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(60_000);
        if (failure[0] != null) throw new AssertionError(failure[0].getClass().getName());
        assertTrue(done[0], "the type was not registered in time");
    }

    /**
     * I11 (Codex CX-R51): a binder's name is chosen once for each base. Where the names to avoid hold a base and its
     * suffixes 1 to N, and the root has N checkers that each bind it, the search is made once and not N times.
     */
    @Test
    void aBinderNameIsChosenOnceForEachBase() {
        int n = 60_000;
        var avoid = new java.util.HashSet<String>(List.of("#__d3-data"));
        for (int i = 1; i <= n; i++) avoid.add("#__d3-data#" + i);
        var fields = new ArrayList<PirType.Field>();
        for (int i = 0; i < n; i++) {
            fields.add(new PirType.Field("f" + i, new PirType.SumType("S" + i, List.of(
                    new PirType.Constructor("A", i + 5, List.of()), new PirType.Constructor("B", i + 7, List.of())))));
        }
        var data = new PirTerm.Var("#d", DATA);
        var form = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20),
                () -> BoundaryFunctions.checkPrepared(Map.of(), data, data, new PirType.RecordType("Many", fields), avoid, new java.util.HashMap<>()));
        assertNotNull(form);
        assertTrue(form instanceof PirTerm.Let(var ignored, PirTerm.Lam function, var body) && function.param().equals("#__d3-data#" + (n + 1)),
                "the name is the first that is free");
    }

    /**
     * Codex CX-R52: a generator used again remembers the types of the ids it has now, not of every use before. Its ids
     * start again with each root; so does what it remembered to give them.
     */
    @Test
    void aGeneratorUsedAgainRemembersOnlyItsRoot() {
        var generator = new StrictBoundaryGenerator(Map.of());
        for (int i = 0; i < 1_000; i++) generator.ensureSupported(new PirType.RecordType("R" + i, List.of(new PirType.Field("n", new PirType.IntegerType()))));
        assertEquals(2, generator.remembered(), "the last record and its integer");
        // A shared checker's ids live as long as it does, and what it remembers with them.
        var shared = StrictBoundaryGenerator.shared(Map.of(), "#check");
        for (int i = 0; i < 10; i++) shared.checkShared(new PirTerm.Var("#d", DATA), new PirType.ListType(new PirType.IntegerType()));
        assertEquals(20, shared.remembered(), "every object seen while the ids stand");
    }

    /**
     * I11 (Codex CX-R51, across roots): the checks of one program have the same names to avoid, so a name is chosen once
     * for the program. 30,000 Boolean checks, where the backend's names hold the base and its 30,000 suffixes.
     */
    @Test
    void aBinderNameIsChosenOnceForAProgram() {
        int n = 30_000;
        var reserved = new java.util.HashSet<String>(List.of("#__d3-data"));
        for (int i = 1; i <= n; i++) reserved.add("#__d3-data#" + i);
        var forms = new BoundaryForms();
        var generator = new StrictBoundaryGenerator(Map.of(), forms);
        PirTerm program = new PirTerm.Const(Constant.unit());
        for (int i = 0; i < n; i++) {
            var d = new PirTerm.Var("#d", DATA);
            program = new PirTerm.IfThenElse(generator.checkPrepared(d, d, BOOL), program, new PirTerm.Error(new PirType.UnitType()));
        }
        PirTerm whole = new PirTerm.Lam("#d", DATA, program);
        var replaced = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(30),
                () -> forms.inFunctionForm(whole, reserved).orElseThrow());
        assertTrue(replaced instanceof PirTerm.Lam(var p, var t, PirTerm.IfThenElse(PirTerm.Let(var name, PirTerm.Lam function, var body), var then, var otherwise))
                && function.param().equals("#__d3-data#" + (n + 1)), "the name is the first that is free, in each form");
    }

    /**
     * I7: of two names without a definition the first one read is the one reported, as it was when the walk was a
     * recursion (Codex, on aa27d148).
     */
    @Test
    void theFirstMissingNameIsReported() {
        var record = new PirType.RecordType("R", List.of(
                new PirType.Field("a", new PirType.NamedTypeRef("A", "A", PirType.NamedKind.RECORD)),
                new PirType.Field("b", new PirType.NamedTypeRef("B", "B", PirType.NamedKind.RECORD))));
        var error = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new StrictBoundaryGenerator(Map.of()).ensureSupported(record));
        assertTrue(error.getMessage().contains("'A'"), error::getMessage);
        // And of a missing name and a type that has no check, the one read first.
        var mixed = new PirType.RecordType("M", List.of(
                new PirType.Field("f", new PirType.FunType(INT, INT)),
                new PirType.Field("b", new PirType.NamedTypeRef("B", "B", PirType.NamedKind.RECORD))));
        var unsupported = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new StrictBoundaryGenerator(Map.of()).ensureSupported(mixed));
        assertTrue(unsupported.getMessage().contains("FunType"), unsupported::getMessage);
    }

    /**
     * Codex CX-R55: today's check binds its dispatcher around its operands, so an operand that reads an outer binding of
     * that name reads the dispatcher; the functions would let it read the outer one. D3's form is then not the check
     * written otherwise, and there is no D3 candidate: the program compiles as it does without D3, and does not fail.
     */
    @Test
    void aFormThatReadsWhatItsCheckDoesNotIsNoCandidate() {
        var forms = new BoundaryForms();
        var dispatcher = new PirType.FunType(INT, new PirType.FunType(DATA, BOOL));
        PirTerm decoded = new PirTerm.Let("#unused", new PirTerm.Var("#__julc-boundary-check", dispatcher), new PirTerm.Const(Constant.integer(1)));
        var check = new StrictBoundaryGenerator(Map.of(), forms).checkPrepared(new PirTerm.Var("#d", DATA), decoded, INT);
        PirTerm program = new PirTerm.Lam("#d", DATA, new PirTerm.Let("#__julc-boundary-check",
                new PirTerm.Lam("#i", INT, new PirTerm.Lam("#x", DATA, new PirTerm.Const(Constant.bool(true)))),
                new PirTerm.IfThenElse(check, new PirTerm.Const(Constant.unit()), new PirTerm.Error(new PirType.UnitType()))));
        assertTrue(forms.inFunctionForm(program).isEmpty(), "no D3 candidate");
        assertTrue(forms.sites(program).isEmpty());
    }

    /**
     * I11 (Codex CX-R56): a root that keeps today's dispatcher is the check as it stands; nothing is built for it, and the
     * table of definitions is not copied for it. 20,000 such roots of a generator with 20,000 definitions.
     */
    @Test
    void aRootThatKeepsItsDispatcherBuildsNothing() {
        int n = 20_000;
        var named = new java.util.HashMap<String, PirType>();
        for (int i = 0; i < n; i++) named.put("N" + i, new PirType.RecordType("N" + i, List.of(new PirType.Field("n", INT))));
        var twice = new PirType.SumType("T", List.of(new PirType.Constructor("A", 0, List.of()), new PirType.Constructor("B", 0, List.of())));
        var forms = new BoundaryForms();
        var generator = new StrictBoundaryGenerator(named, forms);
        var checks = new ArrayList<PirTerm>();
        PirTerm program = new PirTerm.Const(Constant.unit());
        for (int i = 0; i < n; i++) {
            var d = new PirTerm.Var("#d", DATA);
            var check = generator.checkPrepared(d, d, twice);
            checks.add(check);
            program = new PirTerm.IfThenElse(check, program, new PirTerm.Error(new PirType.UnitType()));
        }
        PirTerm whole = new PirTerm.Lam("#d", DATA, program);
        var replaced = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () -> forms.inFunctionForm(whole));
        assertTrue(replaced.isEmpty(), "no check has a form as functions: no D3 candidate");
    }

    /**
     * A spending validator of Boolean datum and redeemer: PV11_SAFE's program shares the fixpoint combinator, which D3's
     * program no longer uses. I5 asks only that the values that still occur are shared, so D3's smaller program is taken
     * (Codex's case: 145 bytes against 96).
     */
    @Test
    void aValueThatNoLongerOccursNeedNotBeShared() {
        var term = new PirTerm.Lam("datum", BOOL, new PirTerm.Lam("redeemer", BOOL, new PirTerm.Lam("context", DATA,
                new PirTerm.Const(Constant.bool(true)))));
        var type = new PirType.FunType(BOOL, new PirType.FunType(BOOL, new PirType.FunType(DATA, BOOL)));
        var program = new FrontendProgram(term, type, CompilerTarget.PLUTUS_V3_PV11,
                new FrontendProgram.Entrypoint("bools", FrontendProgram.Purpose.SPEND, "julc-strict-v1"), Map.of());
        var backend = new CompilerBackend();
        var withD3 = backend.compile(program, new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT));
        var withoutD3 = backend.compile(program, new CompilerOptions().setOptimizationLevel(OptimizationLevel.PV11_COMPACT)
                .disableOptimizationRule(CompactPhase.BOUNDARY_FUNCTIONS_RULE));
        int with = UplcFlatEncoder.encodeProgram(withD3.program()).length;
        int without = UplcFlatEncoder.encodeProgram(withoutD3.program()).length;
        assertTrue(with < without, with + " with D3, " + without + " without");
        assertEquals(CompactPhase.BOUNDARY_FUNCTIONS_RULE, withD3.compactReport().steps().getFirst().rule());
        assertEquals(without, withD3.compactReport().withoutD3().flatBytes());
    }
}
