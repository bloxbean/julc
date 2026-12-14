package org.julclang.compiler.boundary;

import org.julclang.compiler.CompilerException;
import org.julclang.compiler.boundary.BoundaryReference.Decision;
import org.julclang.compiler.boundary.BoundaryReference.Verdict;
import org.julclang.compiler.boundary.BoundaryRoutes.Compiled;
import org.julclang.compiler.boundary.BoundaryRoutes.Kind;
import org.julclang.compiler.boundary.BoundaryRoutes.Outcome;
import org.julclang.compiler.boundary.BoundaryRoutes.Route;
import org.julclang.compiler.boundary.BoundarySchemas.Profile;
import org.julclang.compiler.boundary.BoundarySchemas.RootKind;
import org.julclang.compiler.boundary.BoundarySchemas.Schema;
import org.julclang.compiler.CompilationContext;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.backend.BoundaryFork;
import org.julclang.compiler.codegen.ValidatorWrapper;
import org.julclang.compiler.pir.PirHelpers;
import org.julclang.core.recursion.Trampoline;
import org.julclang.compiler.backend.PirBackend;
import org.julclang.compiler.codegen.BoundaryForms;
import org.julclang.compiler.codegen.StrictBoundaryGenerator;
import java.util.Set;
import org.julclang.compiler.backend.Definition;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Function;

import static org.julclang.compiler.boundary.BoundarySchemas.BOOL;
import static org.julclang.compiler.boundary.BoundarySchemas.BYTES;
import static org.julclang.compiler.boundary.BoundarySchemas.DATA;
import static org.julclang.compiler.boundary.BoundarySchemas.INT;
import static org.julclang.compiler.boundary.BoundarySchemas.INTEGER_LIMIT;
import static org.julclang.compiler.boundary.BoundarySchemas.STRING;
import static org.julclang.compiler.boundary.BoundarySchemas.UNIT;
import static org.julclang.compiler.boundary.BoundarySchemas.constr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * ADR-079 V3, the boundary oracle: today's {@code strict-data-v1} checker (a, {@code PV11_SAFE}), the checker of the compact
 * level with every rule of {@code CompactPhase.LEVEL_RULES} but D3's {@code pv11.o18.boundary-functions} switched off (b), and a plain Java decoder written
 * from verification ADR-015 and the PV11 operand limits (c, {@link BoundaryReference}).
 * <p>
 * Required of every datum and redeemer pair: (a) and (b) give the same outcome, traces and Java VM failure text (I1, I2,
 * I4, with no exception), and both accept exactly what (c) accepts (I8). Where D3's candidate is not emitted (b) is
 * (a)'s program, and the comparison is then of today's checker with the decoder; the compact report says where it is, and
 * the tests require that of a stated number of programs. The self-tests show that the same comparison catches each
 * defect of an earlier draft of D3 on random programs (V6).
 * <p>
 * Seeded and bounded: every number below is a function of {@link #SEED}. Each test prints a line starting {@code V3}.
 */
class BoundaryOracleTest {
    static final long SEED = 79_03L;
    /** The Java VM's failure text for an {@code error} term. */
    static final String ERROR_TEXT = "Error term encountered";
    private static final int CASES_PER_SCHEMA = 12;

    // ---- the comparison over random types ----

    @Test
    void randomTypesThroughTheGenericBackend() {
        var stats = new Stats();
        var replay = new BoundaryReplay("randomTypesThroughTheGenericBackend");
        for (int i = 0; stats.get("schemas") < 260; i++) {
            var random = new Random(SEED * 1_000_003L + i);
            var schema = BoundarySchemas.schema(random, Profile.GENERIC, rootKind(i), rootKind(i / 7 + 3));
            if (schema == null) {
                stats.add("unproductive draws");
                continue;
            }
            describe(schema, stats);
            Compiled safe = BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe());
            Compiled compact = BoundaryRoutes.genericRoute(schema, BoundaryRoutes.boundaryFunctionsOnly());
            Compiled whole = i % 4 == 0 ? BoundaryRoutes.genericRoute(schema, BoundaryRoutes.compact()) : null;
            compare("generic seed " + i, Route.GENERIC, schema, safe, compact, whole, random, stats, replay);
        }
        stats.print("randomTypesThroughTheGenericBackend", replay);
        // D3 has to have been emitted, or (b) equals (a) and the comparison judges nothing of it.
        assertTrue(stats.get(D3_EMITTED) >= GENERIC_D3_PROGRAMS, stats.toString());
        assertTrue(stats.get("cases run at the level whole") > 500, stats.toString());
        assertEquals(0, stats.get("failure texts differing as I4 allows"), stats.toString());
        assertTrue(stats.get("first failure reached UNDECLARED_DENSE_TAG") > 0, "no undeclared dense tag was judged: " + stats);
        assertTrue(stats.get("reference ACCEPT") > 500 && stats.get("reference REJECT") > 500, stats.toString());
        assertTrue(stats.get("reference UNSPECIFIED") > 0, "no duplicate-tag value without an answer was drawn");
        for (var needed : List.of("recursive schemas", "schemas with sparse tags", "schemas with duplicate tags",
                "schemas with a dense sum of 5 or more", "schemas with a record of 8 or more fields"))
            assertTrue(stats.get(needed) > 5, needed + ": " + stats);
    }

    @Test
    void randomTypesThroughTheJavaRoute() {
        var stats = new Stats();
        var replay = new BoundaryReplay("randomTypesThroughTheJavaRoute");
        for (int i = 0; stats.get("schemas") < 160; i++) {
            var random = new Random(SEED * 2_000_003L + i);
            // Two record roots (checkRecordComponents) half the time; otherwise one or both through checkPrepared.
            RootKind datum = i % 2 == 0 ? RootKind.RECORD : rootKind(i);
            RootKind redeemer = i % 4 < 2 ? RootKind.RECORD : rootKind(i / 4 + 1);
            var schema = BoundarySchemas.schema(random, Profile.JAVA, datum, redeemer);
            if (schema == null) {
                stats.add("unproductive draws");
                continue;
            }
            if (schema.resolve(schema.datum()) instanceof PirType.OptionalType) {
                // In a Java validator an Optional datum parameter says the ledger's datum may be absent; it is not a root type.
                stats.add("Optional datum roots left out");
                continue;
            }
            String source = BoundarySchemas.javaSource(schema, "Oracle" + i);
            Compiled safe;
            try {
                safe = BoundaryRoutes.javaRoute(source, BoundaryRoutes.safe());
            } catch (CompilerException e) {
                stats.add("sources the compiler rejects" + (e.getMessage().contains("no finite base constructor")
                        ? " (no finite base constructor)" : " (other)"));
                if (!e.getMessage().contains("no finite base constructor")) stats.note("first other rejection", e.getMessage());
                continue;
            }
            describe(schema, stats);
            stats.add("datum root " + rootForm(schema, schema.datum()));
            stats.add("redeemer root " + rootForm(schema, schema.redeemer()));
            Compiled compact = BoundaryRoutes.javaRoute(source, BoundaryRoutes.boundaryFunctionsOnly());
            Compiled whole = i % 4 == 0 ? BoundaryRoutes.javaRoute(source, BoundaryRoutes.compact()) : null;
            compare("java seed " + i, Route.JAVA, schema, safe, compact, whole, random, stats, replay);
            if (compact.boundaryFunctionsEmitted())
                stats.add("D3's candidate emitted: datum " + rootForm(schema, schema.datum()) + ", redeemer " + rootForm(schema, schema.redeemer()));
            // The same types through the generic backend: its checker must agree with the decoder as well.
            Compiled generic = BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe());
            compare("java seed " + i + " by the generic backend", Route.GENERIC, schema, generic, generic, random, new Stats(), replay);
        }
        stats.print("randomTypesThroughTheJavaRoute", replay);
        assertTrue(stats.get(D3_EMITTED) >= JAVA_D3_PROGRAMS, stats.toString());
        assertTrue(stats.get("cases run at the level whole") > 200, stats.toString());
        assertEquals(0, stats.get("failure texts differing as I4 allows"), stats.toString());
        assertTrue(stats.get("first failure reached UNDECLARED_DENSE_TAG") > 0, "no undeclared dense tag was judged: " + stats);
        assertEquals(0, stats.get("sources the compiler rejects (other)"), stats.toString());
        assertTrue(stats.get("reference ACCEPT") > 300 && stats.get("reference REJECT") > 300, stats.toString());
        assertTrue(stats.get("datum root record (checkRecordComponents)") > 30, stats.toString());
        assertTrue(stats.get("redeemer root sum (checkPrepared)") + stats.get("redeemer root list (checkPrepared)")
                + stats.get("redeemer root map (checkPrepared)") + stats.get("redeemer root primitive (checkPrepared)") > 20,
                stats.toString());
    }

    private static RootKind rootKind(int i) {
        return RootKind.values()[Math.floorMod(i, RootKind.values().length)];
    }

    private static String rootForm(Schema schema, PirType root) {
        return switch (schema.resolve(root)) {
            case PirType.RecordType _ -> "record (checkRecordComponents)";
            case PirType.SumType _ -> "sum (checkPrepared)";
            case PirType.ListType _ -> "list (checkPrepared)";
            case PirType.MapType _ -> "map (checkPrepared)";
            case PirType.OptionalType _ -> "optional (checkPrepared)";
            case PirType.DataType _ -> "opaque Data (no check)";
            default -> "primitive (checkPrepared)";
        };
    }

    private static void describe(Schema schema, Stats stats) {
        stats.add("schemas");
        if (schema.recursive()) stats.add("recursive schemas");
        if (schema.hasSparseTags()) stats.add("schemas with sparse tags");
        if (schema.hasDuplicateTags()) stats.add("schemas with duplicate tags");
        if (schema.all().values().stream().anyMatch(t -> t instanceof PirType.SumType s && BoundaryReference.isDense(s)
                && s.constructors().size() >= 5)) stats.add("schemas with a dense sum of 5 or more");
        if (schema.all().values().stream().anyMatch(t -> t instanceof PirType.RecordType r && r.fields().size() >= 8))
            stats.add("schemas with a record of 8 or more fields");
    }

    /** A datum and redeemer pair and how it was made. */
    record Case(PlutusData datum, PlutusData redeemer, String label) { }

    /** Three well-formed pairs, then pairs with one root mutated in one place, and one with both mutated. */
    private static List<Case> cases(Schema schema, Random random, Stats stats) {
        var cases = new ArrayList<Case>();
        for (int j = 0; j < CASES_PER_SCHEMA; j++) {
            PlutusData datum = BoundarySchemas.value(schema.datum(), schema, 3, random);
            PlutusData redeemer = BoundarySchemas.value(schema.redeemer(), schema, 3, random);
            String label = "well formed";
            if (j >= 3) {
                boolean both = j == CASES_PER_SCHEMA - 1;
                label = "";
                if (both || j % 2 == 0) {
                    var mutated = BoundarySchemas.mutate(schema.datum(), schema, datum, random);
                    datum = mutated.data();
                    label = "datum " + mutated.mutation();
                    stats.add("mutation " + mutated.mutation());
                }
                if (both || j % 2 == 1) {
                    var mutated = BoundarySchemas.mutate(schema.redeemer(), schema, redeemer, random);
                    redeemer = mutated.data();
                    label += (label.isEmpty() ? "" : ", ") + "redeemer " + mutated.mutation();
                    stats.add("mutation " + mutated.mutation());
                }
                stats.add(both ? "cases with both roots mutated" : "cases with one root mutated");
            } else {
                stats.add("cases well formed");
            }
            cases.add(new Case(datum, redeemer, label));
        }
        return cases;
    }

    private static final String D3_EMITTED = "programs where D3's candidate was emitted";
    /** D3's candidate must be emitted in at least this many of the random programs; measured: 113 of 260 and 67 of 160. */
    private static final int GENERIC_D3_PROGRAMS = 90;
    private static final int JAVA_D3_PROGRAMS = 50;

    /**
     * Whether (b) is D3's candidate, by the compact report and not by a difference of programs (review P1-5). With every
     * other rule of the level off, the program differs from (a)'s exactly then: anything else is not D3 alone.
     */
    private static boolean emitted(String what, Compiled safe, Compiled compact) {
        boolean emitted = compact != safe && compact.boundaryFunctionsEmitted();
        assertEquals(emitted, !compact.program().equals(safe.program()), what + ": (b) differs from (a) exactly where D3's "
                + "candidate is emitted; report " + compact.report());
        return emitted;
    }

    private static void compare(String what, Route route, Schema schema, Compiled safe, Compiled compact, Random random, Stats stats,
                                BoundaryReplay replay) {
        compare(what, route, schema, safe, compact, null, random, stats, replay);
    }

    /** {@code whole}: the same validator at the compact level with every rule on, or null where it is not compared. */
    private static void compare(String what, Route route, Schema schema, Compiled safe, Compiled compact, Compiled whole, Random random,
                                Stats stats, BoundaryReplay replay) {
        boolean d3 = emitted(what, safe, compact);
        if (d3) stats.add(D3_EMITTED);
        for (var c : cases(schema, random, stats)) {
            Decision reference = BoundaryRoutes.reference(route, schema, c.datum(), c.redeemer());
            Outcome old = BoundaryRoutes.run(safe.program(), c.datum(), c.redeemer());
            Outcome changed = compact.program().equals(safe.program()) ? old
                    : BoundaryRoutes.run(compact.program(), c.datum(), c.redeemer());
            var judgement = BoundaryRoutes.judge(old, changed, reference);
            if (!judgement.ok())
                fail(what + ", " + c.label() + ": " + judgement.problem() + "\n  reference " + reference + "\n  datum type "
                        + schema.datum() + "\n  redeemer type " + schema.redeemer() + "\n  named " + schema.named()
                        + "\n  datum " + shortly(c.datum()) + "\n  redeemer " + shortly(c.redeemer()));
            replay.judged(what + ", " + c.label(), route, safe.program(), compact.program(), c.datum(), c.redeemer(), old, reference, judgement);
            if (whole != null) {
                // The level as a user compiles at it, every rule on: the same judge (Fable FB-1).
                Outcome all = BoundaryRoutes.run(whole.program(), c.datum(), c.redeemer());
                var entire = BoundaryRoutes.judge(old, all, reference);
                if (!entire.ok()) fail(what + ", " + c.label() + ", the level whole: " + entire.problem() + "\n  datum " + shortly(c.datum())
                        + "\n  redeemer " + shortly(c.redeemer()));
                replay.judged(what + ", " + c.label() + ", the level whole", route, safe.program(), whole.program(), c.datum(), c.redeemer(), old, reference, entire);
                stats.add("cases run at the level whole");
            }
            stats.add("cases");
            stats.add("reference " + reference.verdict());
            if (reference.verdict() == Verdict.UNSPECIFIED)
                stats.add("reference UNSPECIFIED, today's checker " + (old.kind() == Kind.ACCEPT ? "accepts" : "rejects"));
            if (d3) stats.add("cases run against D3's candidate");
            if (judgement.usedCaseException()) stats.add("failure texts differing as I4 allows");
            if (reference.verdict() == Verdict.REJECT) stats.add("first failure reached " + reference.first());
            if (old.kind() == Kind.FAIL) stats.add(old.text().equals(ERROR_TEXT) ? "rejections by error" : "rejections by a failing builtin");
        }
    }

    private static String shortly(PlutusData data) {
        String text = data.toString();
        return text.length() > 600 ? text.substring(0, 600) + "... (" + text.length() + " chars)" : text;
    }

    // ---- directed values: operand limits and tags, through both routes and both entry forms ----

    private static final PirType.SumType ACTION = new PirType.SumType("Action", List.of(
            new PirType.Constructor("Pay", 0, List.of(new PirType.Field("amount", INT))),
            new PirType.Constructor("Cancel", 1, List.of()),
            new PirType.Constructor("Note", 2, List.of(new PirType.Field("text", STRING)))));
    private static final PirType.RecordType STATE = new PirType.RecordType("State", List.of(
            new PirType.Field("owner", BYTES), new PirType.Field("label", STRING), new PirType.Field("count", INT),
            new PirType.Field("open", BOOL), new PirType.Field("limit", new PirType.OptionalType(INT)),
            new PirType.Field("action", ACTION), new PirType.Field("keys", new PirType.ListType(BYTES)),
            new PirType.Field("names", new PirType.MapType(INT, STRING))));

    private static Schema directed(PirType redeemer) {
        var named = new LinkedHashMap<String, PirType>();
        named.put("Action", ACTION);
        named.put("State", STATE);
        return new Schema(named, STATE, redeemer);
    }

    private static PlutusData state(Function<List<PlutusData>, PlutusData> change) {
        return change.apply(new ArrayList<>(List.of(PlutusData.bytes(new byte[]{1}), bytes("x", 1), PlutusData.integer(1),
                constr(1, List.of()), constr(1, List.of()), constr(1, List.of()), new PlutusData.ListData(List.of()),
                new PlutusData.MapData(List.of()))));
    }

    private static PlutusData stateWith(int field, PlutusData value) {
        return state(fields -> {
            fields.set(field, value);
            return constr(0, fields);
        });
    }

    private static PlutusData bytes(String unit, int count) {
        return new PlutusData.BytesData(unit.repeat(count).getBytes());
    }

    private static PlutusData tagged(BigInteger tag, PlutusData... fields) {
        return new PlutusData.ConstrData(tag, List.of(fields));
    }

    @Test
    void operandLimitsAndTagsAtEveryPosition() {
        int limit = BoundaryReference.BYTE_STRING_LIMIT;
        var stats = new Stats();
        var replay = new BoundaryReplay("operandLimitsAndTagsAtEveryPosition");
        PlutusData good = stateWith(0, PlutusData.bytes(new byte[0]));
        // Expected answers are written out here, and not taken from the decoder: this is also the decoder's own test.
        record Directed(String what, PirType redeemerType, PlutusData datum, PlutusData redeemer, boolean accepted) { }
        var directed = new ArrayList<Directed>();
        for (int over = 0; over <= 1; over++) {
            boolean ok = over == 0;
            String size = (limit + over) + " bytes";
            PlutusData big = bytes("a", limit + over);
            directed.add(new Directed(size + ", byte string field", INT, stateWith(0, big), PlutusData.integer(0), ok));
            directed.add(new Directed(size + ", string field", INT, stateWith(1, big), PlutusData.integer(0), ok));
            directed.add(new Directed(size + ", string of a variant", INT, stateWith(5, constr(2, List.of(big))), PlutusData.integer(0), ok));
            directed.add(new Directed(size + ", list item", INT, stateWith(6, new PlutusData.ListData(List.of(big))), PlutusData.integer(0), ok));
            directed.add(new Directed(size + ", map value", INT, stateWith(7, new PlutusData.MapData(List.of(
                    new PlutusData.Pair(PlutusData.integer(1), big)))), PlutusData.integer(0), ok));
            directed.add(new Directed(size + ", byte string root", BYTES, good, big, ok));
            directed.add(new Directed(size + ", string root", STRING, good, big, ok));
            directed.add(new Directed(size + ", item of a list root", new PirType.ListType(BYTES), good,
                    new PlutusData.ListData(List.of(PlutusData.bytes(new byte[1]), big)), ok));
            directed.add(new Directed(size + ", key of a map root", new PirType.MapType(BYTES, INT), good,
                    new PlutusData.MapData(List.of(new PlutusData.Pair(big, PlutusData.integer(1)))), ok));
            directed.add(new Directed(size + ", opaque Data root", DATA, good, big, true));
        }
        // 2^16 two-byte characters are 131,072 bytes: the limit is on bytes.
        directed.add(new Directed("32,768 two-byte characters", STRING, good, bytes("é", limit / 2), true));
        directed.add(new Directed("32,769 two-byte characters", STRING, good, bytes("é", limit / 2 + 1), false));
        directed.add(new Directed("ill-formed UTF-8", STRING, good, new PlutusData.BytesData(new byte[]{(byte) 0xc0, (byte) 0x80}), false));
        for (var integer : List.of(INTEGER_LIMIT, INTEGER_LIMIT.subtract(BigInteger.ONE), INTEGER_LIMIT.negate(),
                INTEGER_LIMIT.negate().subtract(BigInteger.ONE), INTEGER_LIMIT.shiftLeft(1))) {
            String what = "integer of " + integer.bitLength() + " bits, sign " + integer.signum();
            directed.add(new Directed(what + ", field", INT, stateWith(2, PlutusData.integer(integer)), PlutusData.integer(0), true));
            directed.add(new Directed(what + ", optional", INT, stateWith(4, constr(0, List.of(PlutusData.integer(integer)))), PlutusData.integer(0), true));
            directed.add(new Directed(what + ", root", INT, good, PlutusData.integer(integer), true));
            directed.add(new Directed(what + ", list root", new PirType.ListType(INT), good, new PlutusData.ListData(List.of(PlutusData.integer(integer))), true));
        }
        for (var tag : BoundarySchemas.ODD_TAGS) {
            String what = "tag " + (tag.signum() < 0 ? "-1" : "2^" + (tag.bitLength() - 1));
            directed.add(new Directed(what + ", record root", INT, state(fields -> new PlutusData.ConstrData(tag, fields)), PlutusData.integer(0), false));
            directed.add(new Directed(what + ", Bool", INT, stateWith(3, tagged(tag)), PlutusData.integer(0), false));
            directed.add(new Directed(what + ", Optional", INT, stateWith(4, tagged(tag)), PlutusData.integer(0), false));
            directed.add(new Directed(what + ", Optional with a value", INT, stateWith(4, tagged(tag, PlutusData.integer(1))), PlutusData.integer(0), false));
            directed.add(new Directed(what + ", variant", INT, stateWith(5, tagged(tag)), PlutusData.integer(0), false));
            directed.add(new Directed(what + ", sum root", ACTION, good, tagged(tag, PlutusData.integer(1)), false));
            directed.add(new Directed(what + ", Unit root", UNIT, good, tagged(tag), false));
            directed.add(new Directed(what + ", Optional root", new PirType.OptionalType(INT), good, tagged(tag), false));
        }
        directed.add(new Directed("tag 3 of a three-variant sum", ACTION, good, constr(3, List.of()), false));
        directed.add(new Directed("short field list", INT, state(fields -> constr(0, fields.subList(0, 7))), PlutusData.integer(0), false));
        directed.add(new Directed("empty field list", INT, constr(0, List.of()), PlutusData.integer(0), false));
        directed.add(new Directed("long field list", INT, state(fields -> {
            fields.add(PlutusData.integer(0));
            return constr(0, fields);
        }), PlutusData.integer(0), false));
        directed.add(new Directed("short variant", ACTION, good, constr(0, List.of()), false));
        directed.add(new Directed("long variant", ACTION, good, constr(1, List.of(PlutusData.integer(0))), false));
        directed.add(new Directed("canonical", ACTION, good, constr(0, List.of(PlutusData.integer(5))), true));
        directed.add(new Directed("unit", UNIT, good, constr(0, List.of()), true));
        directed.add(new Directed("unit with a field", UNIT, good, constr(0, List.of(PlutusData.integer(0))), false));

        var programs = new LinkedHashMap<String, Compiled[]>();
        for (var d : directed) {
            Schema schema = directed(d.redeemerType());
            for (String route : List.of("generic", "java")) {
                if (route.equals("java") && d.redeemerType() == UNIT) continue; // Java sources have no unit type
                var compiled = programs.computeIfAbsent(route + d.redeemerType(), key -> route.equals("generic")
                        ? new Compiled[]{BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe()),
                                BoundaryRoutes.genericRoute(schema, BoundaryRoutes.boundaryFunctionsOnly())}
                        : new Compiled[]{BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, "Directed"), BoundaryRoutes.safe()),
                                BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, "Directed"), BoundaryRoutes.boundaryFunctionsOnly())});
                // The datum is a record of eight fields: D3's candidate is the smaller whatever the redeemer is.
                boolean d3 = emitted(route + ", " + d.what(), compiled[0], compiled[1]);
                stats.add("cases " + route + (d3 ? " against D3's candidate" : " where D3's candidate is not the smaller"));
                Decision reference = BoundaryRoutes.reference(route.equals("java") ? Route.JAVA : Route.GENERIC, schema, d.datum(), d.redeemer());
                assertEquals(d.accepted() ? Verdict.ACCEPT : Verdict.REJECT, reference.verdict(), "reference decoder: " + d.what());
                Outcome old = BoundaryRoutes.run(compiled[0].program(), d.datum(), d.redeemer());
                Outcome changed = BoundaryRoutes.run(compiled[1].program(), d.datum(), d.redeemer());
                var judgement = BoundaryRoutes.judge(old, changed, reference);
                assertTrue(judgement.ok(), route + ", " + d.what() + ": " + judgement.problem());
                replay.judged(d.what(), route.equals("java") ? Route.JAVA : Route.GENERIC, compiled[0].program(), compiled[1].program(),
                        d.datum(), d.redeemer(), old, reference, judgement);
                stats.add("cases " + route);
                stats.add(d.accepted() ? "accepted" : "rejected");
                if (reference.first() == BoundaryReference.Failure.UNDECLARED_DENSE_TAG) stats.add("first failure reached UNDECLARED_DENSE_TAG");
                if (judgement.usedCaseException()) stats.add("failure texts differing as I4 allows");
            }
        }
        stats.print("operandLimitsAndTagsAtEveryPosition", replay);
        // Beside an eight-field record the generic backend's D3 candidate is not the smaller (measured: never), and the Java
        // route's is except beside a map redeemer. The generic route's limits and tags against D3 are the next test's.
        assertTrue(stats.get("cases java against D3's candidate") >= 70, stats.toString());
    }

    /**
     * The limits and tags again, on roots small enough for D3's candidate to be the smaller on both routes: every case here
     * runs against D3's candidate, which the compact report has to say.
     */
    @Test
    void operandLimitsAndTagsWhereTheCandidateIsEmitted() {
        int limit = BoundaryReference.BYTE_STRING_LIMIT;
        var stats = new Stats();
        var replay = new BoundaryReplay("operandLimitsAndTagsWhereTheCandidateIsEmitted");
        PirType walked = new PirType.MapType(STRING, new PirType.ListType(new PirType.ListType(BYTES)));
        PirType items = new PirType.ListType(BYTES);
        PirType maybe = new PirType.OptionalType(BOOL);
        record Small(String what, PirType datumType, PirType redeemerType, PlutusData datum, PlutusData redeemer, boolean accepted) { }
        var small = new ArrayList<Small>();
        PlutusData one = PlutusData.bytes(new byte[1]), noItems = new PlutusData.ListData(List.of()), noEntries = new PlutusData.MapData(List.of());
        for (int over = 0; over <= 1; over++) {
            boolean ok = over == 0;
            String size = (limit + over) + " bytes";
            PlutusData big = bytes("a", limit + over);
            small.add(new Small(size + ", item of a list root", walked, items, noEntries, new PlutusData.ListData(List.of(one, big)), ok));
            small.add(new Small(size + ", string key of a map root", walked, items,
                    new PlutusData.MapData(List.of(new PlutusData.Pair(big, noItems))), noItems, ok));
            small.add(new Small(size + ", byte string two lists deep", walked, items, new PlutusData.MapData(List.of(new PlutusData.Pair(one,
                    new PlutusData.ListData(List.of(noItems, new PlutusData.ListData(List.of(one, big))))))), noItems, ok));
            small.add(new Small(size + ", byte string root", BYTES, ACTION, big, constr(1, List.of()), ok));
            small.add(new Small(size + ", string of a variant", BYTES, ACTION, one, constr(2, List.of(big)), ok));
            small.add(new Small(size + ", string root", STRING, maybe, big, constr(1, List.of()), ok));
        }
        small.add(new Small("ill-formed UTF-8 key", walked, items, new PlutusData.MapData(List.of(new PlutusData.Pair(
                new PlutusData.BytesData(new byte[]{(byte) 0xc0, (byte) 0x80}), noItems))), noItems, false));
        small.add(new Small("32,769 two-byte characters", STRING, maybe, bytes("é", limit / 2 + 1), constr(1, List.of()), false));
        for (var integer : List.of(INTEGER_LIMIT, INTEGER_LIMIT.negate().subtract(BigInteger.ONE), INTEGER_LIMIT.shiftLeft(1))) {
            String what = "integer of " + integer.bitLength() + " bits, sign " + integer.signum();
            small.add(new Small(what + ", root", INT, maybe, PlutusData.integer(integer), constr(1, List.of()), true));
            small.add(new Small(what + ", of a variant", BYTES, ACTION, one, constr(0, List.of(PlutusData.integer(integer))), true));
        }
        for (var tag : BoundarySchemas.ODD_TAGS) {
            String what = "tag " + (tag.signum() < 0 ? "-1" : "2^" + (tag.bitLength() - 1));
            small.add(new Small(what + ", sum root", BYTES, ACTION, one, tagged(tag, PlutusData.integer(1)), false));
            small.add(new Small(what + ", Optional root", INT, maybe, PlutusData.integer(1), tagged(tag), false));
            small.add(new Small(what + ", Bool of an Optional root", INT, maybe, PlutusData.integer(1), constr(0, List.of(tagged(tag))), false));
            small.add(new Small(what + ", Bool root", BOOL, BYTES, tagged(tag), one, false));
        }
        small.add(new Small("tag 3 of a three-variant sum", BYTES, ACTION, one, constr(3, List.of()), false));
        small.add(new Small("short variant", BYTES, ACTION, one, constr(0, List.of()), false));
        small.add(new Small("long variant", BYTES, ACTION, one, constr(1, List.of(PlutusData.integer(0))), false));
        small.add(new Small("Bool with a field", BOOL, BYTES, constr(1, List.of(one)), one, false));
        small.add(new Small("None with a field", INT, maybe, PlutusData.integer(1), constr(1, List.of(one)), false));
        small.add(new Small("Some without a field", INT, maybe, PlutusData.integer(1), constr(0, List.of()), false));
        small.add(new Small("canonical", INT, maybe, PlutusData.integer(1), constr(0, List.of(constr(0, List.of()))), true));

        var programs = new LinkedHashMap<String, Compiled[]>();
        for (var d : small) {
            var named = new LinkedHashMap<String, PirType>();
            named.put("Action", ACTION);
            Schema schema = new Schema(named, d.datumType(), d.redeemerType());
            for (Route route : Route.values()) {
                String name = route + ", " + d.what();
                var compiled = programs.computeIfAbsent(route + " " + d.datumType() + d.redeemerType(), key -> both(route, schema, "Small"));
                assertTrue(emitted(name, compiled[0], compiled[1]), name + ": D3's candidate was not emitted, report " + compiled[1].report());
                Decision reference = BoundaryRoutes.reference(route, schema, d.datum(), d.redeemer());
                assertEquals(d.accepted() ? Verdict.ACCEPT : Verdict.REJECT, reference.verdict(), "reference decoder: " + d.what());
                Outcome old = BoundaryRoutes.run(compiled[0].program(), d.datum(), d.redeemer());
                Outcome changed = BoundaryRoutes.run(compiled[1].program(), d.datum(), d.redeemer());
                var judgement = BoundaryRoutes.judge(old, changed, reference);
                assertTrue(judgement.ok(), name + ": " + judgement.problem());
                replay.judged(d.what(), route, compiled[0].program(), compiled[1].program(), d.datum(), d.redeemer(), old, reference, judgement);
                stats.add("cases " + route + " against D3's candidate");
                stats.add(d.accepted() ? "accepted" : "rejected");
                if (reference.first() == BoundaryReference.Failure.UNDECLARED_DENSE_TAG) stats.add("first failure reached UNDECLARED_DENSE_TAG");
                if (judgement.usedCaseException()) stats.add("failure texts differing as I4 allows");
            }
        }
        stats.print("operandLimitsAndTagsWhereTheCandidateIsEmitted", replay);
        assertEquals(0, stats.get("failure texts differing as I4 allows"), stats.toString());
        assertTrue(stats.get("first failure reached UNDECLARED_DENSE_TAG") > 0, "no undeclared dense tag was judged: " + stats);
    }

    /** (a) and (b) of one schema by one route. */
    private static Compiled[] both(Route route, Schema schema, String className) {
        return route == Route.GENERIC
                ? new Compiled[]{BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe()),
                        BoundaryRoutes.genericRoute(schema, BoundaryRoutes.boundaryFunctionsOnly())}
                : new Compiled[]{BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, className), BoundaryRoutes.safe()),
                        BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, className), BoundaryRoutes.boundaryFunctionsOnly())};
    }

    // ---- I4: the exception is judged by the first failure the checkers reach (review P2-6) ----

    private static final PirType.NamedTypeRef ACTION_REF = new PirType.NamedTypeRef("Action", "Action", PirType.NamedKind.SUM);
    private static final PirType.RecordType PROBE = new PirType.RecordType("Probe", List.of(
            new PirType.Field("maybe", new PirType.OptionalType(BOOL)), new PirType.Field("flag", BOOL),
            new PirType.Field("action", ACTION_REF), new PirType.Field("other", ACTION_REF),
            new PirType.Field("more", new PirType.OptionalType(BOOL))));

    private static PlutusData probe(int tag, PlutusData maybe, PlutusData flag, PlutusData... extra) {
        var fields = new ArrayList<>(List.of(maybe, flag, constr(1, List.of()), constr(1, List.of()), constr(1, List.of())));
        fields.addAll(List.of(extra));
        return constr(tag, fields);
    }

    /** What I4 says of a difference of failure texts: allowed, or not. */
    private enum Texts { MAY_DIFFER, MUST_BE_EQUAL }

    /**
     * Directed pairs in which an undeclared tag of a Bool, Optional or dense sum is in the data, and is or is not the first
     * failure the checkers reach. The expected first failure is written out, and each program is D3's candidate. Then, for
     * each pair, the judgement of a made-up difference (today's {@code error} against a {@code Case} out of range): allowed
     * exactly where the undeclared tag is reached first, whatever D3 does today.
     */
    @Test
    void theI4ExceptionIsJudgedByTheFirstFailureReached() {
        var stats = new Stats();
        var replay = new BoundaryReplay("theI4ExceptionIsJudgedByTheFirstFailureReached");
        PirType maybe = new PirType.OptionalType(BOOL);
        PirType deep = new PirType.OptionalType(new PirType.ListType(new PirType.MapType(BYTES, DATA)));
        PirType flags = new PirType.ListType(new PirType.ListType(BOOL));
        PlutusData one = PlutusData.bytes(new byte[1]), zero = PlutusData.integer(0), none = constr(1, List.of()), yes = constr(1, List.of());
        PlutusData oddBool = constr(2, List.of());
        PlutusData openIsOdd = stateWith(3, constr(7, List.of()));
        PlutusData longState = state(fields -> {
            fields.add(zero);
            return constr(0, fields);
        });
        record Pair(String what, Route route, PirType datumType, PirType redeemerType, PlutusData datum, PlutusData redeemer, Texts texts) { }
        var pairs = new ArrayList<Pair>();
        // (a) A field is read before the count of its constructor's fields is known.
        for (Route route : Route.values()) {
            // A Java validator's Optional datum parameter is not a root type; there the Optional is the redeemer.
            boolean java = route == Route.JAVA;
            record Root(String what, PlutusData value, Texts texts) { }
            for (var root : List.of(
                    new Root("Some(a Bool with an undeclared tag, and a field too many)", constr(0, List.of(oddBool, zero)), Texts.MAY_DIFFER),
                    new Root("Some(a Bool with an undeclared tag)", constr(0, List.of(oddBool)), Texts.MAY_DIFFER),
                    new Root("Some(true, and a field too many)", constr(0, List.of(yes, zero)), Texts.MUST_BE_EQUAL),
                    new Root("Some(a Bool with a field, and a field too many)", constr(0, List.of(constr(1, List.of(zero)), zero)), Texts.MUST_BE_EQUAL),
                    new Root("Some(an integer for the Bool, and a Bool with an undeclared tag too many)", constr(0, List.of(zero, oddBool)), Texts.MUST_BE_EQUAL),
                    new Root("None with a field, a Bool with an undeclared tag", constr(1, List.of(oddBool)), Texts.MUST_BE_EQUAL),
                    new Root("an Optional with an undeclared tag and a field", constr(2, List.of(zero)), Texts.MAY_DIFFER)))
                pairs.add(java ? new Pair(root.what(), route, BYTES, maybe, one, root.value(), root.texts())
                        : new Pair(root.what(), route, maybe, BYTES, root.value(), one, root.texts()));
        }
        pairs.add(new Pair("a record: a Bool with an undeclared tag, and a field too many", Route.JAVA, PROBE, INT,
                probe(0, none, oddBool, zero), zero, Texts.MAY_DIFFER));
        pairs.add(new Pair("a record: Some(a Bool with an undeclared tag, and a field too many)", Route.JAVA, PROBE, INT,
                probe(0, constr(0, List.of(oddBool, zero)), yes), zero, Texts.MAY_DIFFER));
        pairs.add(new Pair("a record with a wrong tag and a Bool with an undeclared tag", Route.JAVA, PROBE, INT,
                probe(1, none, oddBool), zero, Texts.MUST_BE_EQUAL));
        pairs.add(new Pair("a record: an integer for the Optional, then a Bool with an undeclared tag", Route.JAVA, PROBE, INT,
                probe(0, zero, oddBool), zero, Texts.MUST_BE_EQUAL));
        // (b) Two roots: a root that rejects otherwise, checked before the root with the undeclared tag, decides.
        pairs.add(new Pair("generic: a Bool datum with a field, before an Optional redeemer with an undeclared tag", Route.GENERIC,
                BOOL, deep, constr(0, List.of(zero)), constr(5, List.of()), Texts.MUST_BE_EQUAL));
        pairs.add(new Pair("generic: a Bool datum with an undeclared tag, before a None redeemer with a field", Route.GENERIC,
                BOOL, deep, constr(5, List.of()), constr(1, List.of(zero)), Texts.MAY_DIFFER));
        pairs.add(new Pair("generic: a Bool datum, and an Optional redeemer with an undeclared tag", Route.GENERIC,
                BOOL, deep, yes, constr(5, List.of()), Texts.MAY_DIFFER));
        pairs.add(new Pair("generic: lists of Bool, a Bool with a field in the datum, an undeclared tag in the redeemer", Route.GENERIC,
                flags, flags, new PlutusData.ListData(List.of(new PlutusData.ListData(List.of(yes, constr(0, List.of(zero)))))),
                new PlutusData.ListData(List.of(new PlutusData.ListData(List.of(oddBool)))), Texts.MUST_BE_EQUAL));
        pairs.add(new Pair("generic: lists of Bool, an undeclared tag in the datum, a Bool with a field in the redeemer", Route.GENERIC,
                flags, flags, new PlutusData.ListData(List.of(new PlutusData.ListData(List.of(yes, oddBool)))),
                new PlutusData.ListData(List.of(new PlutusData.ListData(List.of(constr(0, List.of(zero)))))), Texts.MAY_DIFFER));
        pairs.add(new Pair("generic: lists of Bool, a Bool with a field before one with an undeclared tag", Route.GENERIC,
                flags, flags, new PlutusData.ListData(List.of(new PlutusData.ListData(List.of(constr(0, List.of(zero)))),
                        new PlutusData.ListData(List.of(oddBool)))), new PlutusData.ListData(List.of()), Texts.MUST_BE_EQUAL));
        // A Java validator reads a redeemer that is not a record before its record datum.
        pairs.add(new Pair("java: a variant redeemer with a field too many, before a record datum's Bool with an undeclared tag",
                Route.JAVA, STATE, ACTION, openIsOdd, constr(1, List.of(zero)), Texts.MUST_BE_EQUAL));
        pairs.add(new Pair("java: a sum redeemer with an undeclared tag, before a record datum with a field too many",
                Route.JAVA, STATE, ACTION, longState, constr(3, List.of()), Texts.MAY_DIFFER));
        pairs.add(new Pair("java: a record datum's Bool with an undeclared tag, the redeemer well formed",
                Route.JAVA, STATE, ACTION, openIsOdd, constr(1, List.of()), Texts.MAY_DIFFER));

        var programs = new LinkedHashMap<String, Compiled[]>();
        Outcome error = new Outcome(Kind.FAIL, List.of(), ERROR_TEXT);
        Outcome caseOutOfRange = new Outcome(Kind.FAIL, List.of(), "Case: tag 5 out of range for 2 branches");
        assertTrue(BoundaryRoutes.isCaseOutOfRange(caseOutOfRange.text()));
        for (var pair : pairs) {
            var named = new LinkedHashMap<String, PirType>();
            named.put("Action", ACTION);
            named.put("State", STATE);
            named.put("Probe", PROBE);
            var schema = new Schema(named, pair.datumType(), pair.redeemerType());
            String name = pair.route() + ", " + pair.what();
            Decision reference = BoundaryRoutes.reference(pair.route(), schema, pair.datum(), pair.redeemer());
            assertEquals(Verdict.REJECT, reference.verdict(), name);
            assertEquals(pair.texts() == Texts.MAY_DIFFER ? BoundaryReference.Failure.UNDECLARED_DENSE_TAG : BoundaryReference.Failure.OTHER,
                    reference.first(), name + ": the first failure reached");
            // Even a case failure on exactly the undeclared tag would change the original failure.
            if (reference.tag() != null) {
                assertTrue(!BoundaryRoutes.judge(error, new Outcome(Kind.FAIL, List.of(), reference.caseText()), reference).ok(), name + ": no exception");
                assertTrue(!BoundaryRoutes.judge(error, new Outcome(Kind.FAIL, List.of("t"), reference.caseText()), reference).ok(), name + ": with a log");
            }
            assertTrue(!BoundaryRoutes.judge(error, new Outcome(Kind.FAIL, List.of(), "Case: tag 1234567 out of range for 2 branches"), reference).ok(),
                    name + ": a case on another tag");
            assertTrue(BoundaryRoutes.judge(error, error, reference).ok(), name);
            // And of the two checkers as they are.
            var compiled = programs.computeIfAbsent(pair.route() + " " + pair.datumType() + pair.redeemerType(), key -> both(pair.route(), schema, "First"));
            assertTrue(emitted(name, compiled[0], compiled[1]), name + ": D3's candidate was not emitted, report " + compiled[1].report());
            Outcome old = BoundaryRoutes.run(compiled[0].program(), pair.datum(), pair.redeemer());
            Outcome changed = BoundaryRoutes.run(compiled[1].program(), pair.datum(), pair.redeemer());
            var judgement = BoundaryRoutes.judge(old, changed, reference);
            assertTrue(judgement.ok(), name + ": " + judgement.problem());
            replay.judged(pair.what(), pair.route(), compiled[0].program(), compiled[1].program(), pair.datum(), pair.redeemer(), old, reference, judgement);
            stats.add("pairs " + pair.route());
            stats.add(pair.texts() + (judgement.usedCaseException() ? ", and they differ" : ", and they are equal"));
            stats.note(name, BoundaryRoutes.brief(old) + (old.equals(changed) ? " at both" : "; D3: " + BoundaryRoutes.brief(changed)));
        }
        stats.print("theI4ExceptionIsJudgedByTheFirstFailureReached", replay);
        assertEquals(0, stats.get(Texts.MUST_BE_EQUAL + ", and they differ"), stats.toString());
        assertEquals(0, stats.get(Texts.MAY_DIFFER + ", and they differ"), stats.toString());
        assertTrue(stats.get(Texts.MAY_DIFFER + ", and they are equal") > 0, stats.toString());
    }

    // ---- I8: where the checks run ----

    private static final PirType.RecordType LEFT = new PirType.RecordType("Left", List.of(new PirType.Field("n", INT)));
    private static final PirType.RecordType RIGHT = new PirType.RecordType("Right", List.of(new PirType.Field("b", BYTES)));

    private static final PirType.RecordType WIDE_LEFT = new PirType.RecordType("WideLeft", List.of(
            new PirType.Field("ns", new PirType.ListType(new PirType.ListType(INT)))));
    private static final PirType.RecordType WIDE_RIGHT = new PirType.RecordType("WideRight", List.of(
            new PirType.Field("bs", new PirType.ListType(new PirType.ListType(BYTES)))));

    /**
     * Two malformed roots whose failures can be told apart: which fails first is today's, at both checkers. A Java
     * validator checks its redeemer record first; the generic backend checks the datum first (ADR-079 I8). Beside a
     * primitive root, the order pinned is the one observed today.
     */
    @Test
    void theOrderOfTwoMalformedRootsIsKept() {
        var stats = new Stats();
        var replay = new BoundaryReplay("theOrderOfTwoMalformedRootsIsKept");
        var named = new LinkedHashMap<String, PirType>(Map.of("Left", LEFT, "Right", RIGHT));
        record Roots(String what, PirType datum, PirType redeemer, PlutusData badDatum, PlutusData goodDatum,
                     PlutusData badRedeemer, PlutusData goodRedeemer, String javaFirst, String genericFirst) { }
        PlutusData left = constr(0, List.of(PlutusData.integer(1))), right = constr(0, List.of(PlutusData.bytes(new byte[1])));
        // A wrong field kind fails in unIData or unBData; a wrong outer kind fails in unConstrData.
        PlutusData badLeft = constr(0, List.of(PlutusData.bytes(new byte[1]))), badRight = constr(0, List.of(PlutusData.integer(1)));
        var all = List.of(
                new Roots("two record roots", LEFT, RIGHT, badLeft, left, badRight, right, "redeemer", "datum"),
                new Roots("a record datum beside a primitive redeemer", LEFT, BYTES, badLeft, left,
                        PlutusData.integer(1), PlutusData.bytes(new byte[1]), JAVA_RECORD_BESIDE_PRIMITIVE, "datum"),
                new Roots("a primitive datum beside a record redeemer", INT, RIGHT, PlutusData.bytes(new byte[1]),
                        PlutusData.integer(1), badRight, right, JAVA_PRIMITIVE_BESIDE_RECORD, "datum"),
                new Roots("a sum datum beside a list redeemer", ACTION, new PirType.ListType(BYTES),
                        constr(0, List.of(PlutusData.bytes(new byte[1]))), constr(1, List.of()),
                        new PlutusData.ListData(List.of(PlutusData.integer(1))), new PlutusData.ListData(List.of()),
                        "datum", "datum"),
                // A wrong tag fails by error, a wrong field kind in a builtin: the tag of a record root is read with its fields.
                new Roots("two record roots, the datum's tag wrong", LEFT, RIGHT, constr(1, List.of(PlutusData.integer(1))), left,
                        badRight, right, "redeemer", "datum"),
                new Roots("two record roots, the redeemer's tag wrong", LEFT, RIGHT, badLeft, left,
                        constr(1, List.of(PlutusData.bytes(new byte[1]))), right, "redeemer", "datum"),
                new Roots("a sum datum with an undeclared tag beside a record redeemer", ACTION, RIGHT, constr(3, List.of()),
                        constr(1, List.of()), badRight, right, "datum", "datum"),
                new Roots("a record datum beside a sum redeemer with an undeclared tag", LEFT, ACTION, badLeft, left,
                        constr(3, List.of()), constr(1, List.of()), "redeemer", "datum"),
                new Roots("a record datum with a wrong tag beside a list redeemer", LEFT, new PirType.ListType(BYTES),
                        constr(1, List.of(PlutusData.integer(1))), left,
                        new PlutusData.ListData(List.of(PlutusData.integer(1))), new PlutusData.ListData(List.of()),
                        "redeemer", "datum"),
                // Roots that are walked: there D3's candidate is the smaller on both routes, and it is the order of D3's checks.
                new Roots("two roots of lists of lists", new PirType.ListType(new PirType.ListType(INT)),
                        new PirType.ListType(new PirType.ListType(BYTES)), lists(PlutusData.bytes(new byte[1])), lists(PlutusData.integer(1)),
                        lists(PlutusData.integer(1)), lists(PlutusData.bytes(new byte[1])), "datum", "datum"),
                new Roots("a map datum beside a list redeemer", new PirType.MapType(STRING, new PirType.ListType(new PirType.ListType(BYTES))),
                        new PirType.ListType(INT), new PlutusData.ListData(List.of()), new PlutusData.MapData(List.of()),
                        new PlutusData.ListData(List.of(PlutusData.bytes(new byte[1]))), new PlutusData.ListData(List.of()), "datum", "datum"),
                new Roots("two record roots of lists of lists", WIDE_LEFT, WIDE_RIGHT, constr(0, List.of(lists(PlutusData.bytes(new byte[1])))),
                        constr(0, List.of(lists(PlutusData.integer(1)))), constr(0, List.of(lists(PlutusData.integer(1)))),
                        constr(0, List.of(lists(PlutusData.bytes(new byte[1])))), "redeemer", "datum"));
        for (var roots : all) {
            var schemaNamed = new LinkedHashMap<>(named);
            schemaNamed.put("Action", ACTION);
            schemaNamed.put("WideLeft", WIDE_LEFT);
            schemaNamed.put("WideRight", WIDE_RIGHT);
            var schema = new Schema(schemaNamed, roots.datum(), roots.redeemer());
            for (String route : List.of("java", "generic")) {
                Compiled safe = route.equals("java") ? BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, "Order"), BoundaryRoutes.safe())
                        : BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe());
                Compiled compact = route.equals("java") ? BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, "Order"), BoundaryRoutes.boundaryFunctionsOnly())
                        : BoundaryRoutes.genericRoute(schema, BoundaryRoutes.boundaryFunctionsOnly());
                var outcomes = new ArrayList<Outcome>();
                for (var pair : List.of(new PlutusData[]{roots.badDatum(), roots.goodRedeemer()},
                        new PlutusData[]{roots.goodDatum(), roots.badRedeemer()}, new PlutusData[]{roots.badDatum(), roots.badRedeemer()},
                        new PlutusData[]{roots.goodDatum(), roots.goodRedeemer()})) {
                    Outcome old = BoundaryRoutes.run(safe.program(), pair[0], pair[1]);
                    Outcome changed = BoundaryRoutes.run(compact.program(), pair[0], pair[1]);
                    Decision reference = BoundaryRoutes.reference(route.equals("java") ? Route.JAVA : Route.GENERIC, schema, pair[0], pair[1]);
                    var judgement = BoundaryRoutes.judge(old, changed, reference);
                    assertTrue(judgement.ok(), route + ", " + roots.what() + ": " + judgement.problem());
                    replay.judged(roots.what(), route.equals("java") ? Route.JAVA : Route.GENERIC, safe.program(), compact.program(),
                            pair[0], pair[1], old, reference, judgement);
                    outcomes.add(old);
                    stats.add("cases");
                }
                Outcome datumAlone = outcomes.get(0), redeemerAlone = outcomes.get(1), both = outcomes.get(2);
                assertNotEquals(datumAlone.text(), redeemerAlone.text(), route + ", " + roots.what() + ": the failures are not distinguishable");
                String first = both.text().equals(datumAlone.text()) ? "datum" : both.text().equals(redeemerAlone.text()) ? "redeemer" : "neither: " + both.text();
                stats.note(route + ", " + roots.what(), first + " first (\"" + both.text() + "\")");
                assertEquals(route.equals("java") ? roots.javaFirst() : roots.genericFirst(), first, route + ", " + roots.what());
                // The order the reference decoder reads the roots in, to find the first failure, is this one.
                assertEquals(first.equals("datum"), (route.equals("java") ? Route.JAVA : Route.GENERIC).datumFirst(schema),
                        route + ", " + roots.what() + ": the reference decoder's root order");
                stats.add(route + " programs " + (emitted(route + ", " + roots.what(), safe, compact) ? "with" : "without") + " D3's candidate");
                if (compact != safe && compact.boundaryFunctionsEmitted()) stats.note(route + ", " + roots.what() + ", D3", "emitted");
            }
        }
        stats.print("theOrderOfTwoMalformedRootsIsKept", replay);
        // The order has to have been D3's as well as today's, on both routes (measured: 4 and 5; of two record roots in Java, D3's
        // candidate is not the smaller in any row here).
        assertTrue(stats.get("java programs with D3's candidate") >= 4 && stats.get("generic programs with D3's candidate") >= 4,
                stats.toString());
    }

    private static PlutusData lists(PlutusData item) {
        return new PlutusData.ListData(List.of(new PlutusData.ListData(List.of(item))));
    }

    private static final String JAVA_RECORD_BESIDE_PRIMITIVE = "redeemer";
    private static final String JAVA_PRIMITIVE_BESIDE_RECORD = "datum";

    // ---- CX-R5: a failure that a later alternative of the same tag recovers from explains nothing ----

    /**
     * A generic datum with two alternatives of tag 0, {@code A(Bool)} and {@code B(Data)}, given {@code Constr 0 [Constr 9
     * []]}: today's dispatcher gets false from {@code A} and accepts through {@code B}. The undeclared tag met in
     * {@code A} ended nothing, and must not allow a difference of failure texts where the redeemer then fails an ordinary
     * check. Where every alternative of the tag rejects, only an undeclared dense tag in each of them is I4's.
     */
    @Test
    void aFailureAnotherAlternativeRecoversFromAllowsNoException() {
        var stats = new Stats();
        var replay = new BoundaryReplay("aFailureAnotherAlternativeRecoversFromAllowsNoException");
        PirType.SumType recovered = twin("Recovered", BOOL, DATA), other = twin("Other", BOOL, INT), same = twin("Same", BOOL, BOOL);
        PlutusData oddBool = constr(9, List.of()), unit = constr(0, List.of()), notUnit = constr(1, List.of());
        PlutusData value = constr(0, List.of(oddBool));
        Outcome error = new Outcome(Kind.FAIL, List.of(), ERROR_TEXT);
        Outcome caseOutOfRange = new Outcome(Kind.FAIL, List.of(), "Case: tag 9 out of range for 2 branches");
        record Twin(String what, PirType.SumType datumType, PlutusData redeemer, Verdict verdict, BoundaryReference.Failure first) { }
        for (var twin : List.of(
                new Twin("recovered by B(Data), the redeemer well formed", recovered, unit, Verdict.UNSPECIFIED, null),
                new Twin("recovered by B(Data), the redeemer's unit tag wrong", recovered, notUnit, Verdict.REJECT, BoundaryReference.Failure.OTHER),
                new Twin("A(Bool) and B(Integer) both reject", other, unit, Verdict.REJECT, BoundaryReference.Failure.OTHER),
                new Twin("A(Bool) and B(Bool) both reject by the undeclared tag", same, unit, Verdict.REJECT,
                        BoundaryReference.Failure.UNDECLARED_DENSE_TAG))) {
            // Written in place: a named sum of the generic backend has tags 0..n-1 in order.
            var schema = new Schema(new LinkedHashMap<>(), twin.datumType(), UNIT);
            Decision reference = BoundaryRoutes.reference(Route.GENERIC, schema, value, twin.redeemer());
            assertEquals(twin.verdict(), reference.verdict(), twin.what());
            assertEquals(twin.first(), reference.first(), twin.what() + ": the failure that ends the decode");
            // A made-up difference, today's error against a Case out of range, is allowed only by a failure that ended the decode.
            // And by none here at all: a sum with two constructors of one tag keeps today's dispatcher whole, so even where
            // every alternative rejects by an undeclared tag the failure stays the wrapper's error (Codex CX-R17).
            assertTrue(BoundaryReference.keepsDispatcher(schema.named(), twin.datumType()), twin.what() + ": the root keeps its dispatcher");
            if (twin.first() == BoundaryReference.Failure.UNDECLARED_DENSE_TAG) assertTrue(reference.dispatcher() && !reference.firstFailureIsUndeclaredDenseTag(), twin.what());
            if (twin.verdict() == Verdict.REJECT)
                assertTrue(!BoundaryRoutes.judge(error, caseOutOfRange, reference).ok(), twin.what() + ": a made-up difference");
            // The two checkers as they are.
            Compiled[] compiled = both(Route.GENERIC, schema, "Twin");
            Outcome old = BoundaryRoutes.run(compiled[0].program(), value, twin.redeemer());
            Outcome changed = BoundaryRoutes.run(compiled[1].program(), value, twin.redeemer());
            var judgement = BoundaryRoutes.judge(old, changed, reference);
            assertTrue(judgement.ok(), twin.what() + ": " + judgement.problem());
            assertEquals(old, changed, twin.what() + ": a root that keeps its dispatcher fails exactly as today");
            replay.judged(twin.what(), Route.GENERIC, compiled[0].program(), compiled[1].program(), value, twin.redeemer(), old, reference, judgement);
            stats.add("pairs");
            stats.add(emitted(twin.what(), compiled[0], compiled[1]) ? "pairs against D3's candidate" : "pairs where D3's candidate is not the smaller");
            stats.note(twin.what(), reference + "; " + BoundaryRoutes.brief(old) + (old.equals(changed) ? " at both" : "; D3: " + BoundaryRoutes.brief(changed)));
            if (twin.verdict() == Verdict.UNSPECIFIED) assertEquals(Kind.ACCEPT, old.kind(), "today's dispatcher accepts through B");
        }
        stats.print("aFailureAnotherAlternativeRecoversFromAllowsNoException", replay);
    }

    /**
     * The reference's dispatcher rule is one of names (Codex CX-R22): A and B, two names of the definition
     * {@code End | Fork(A, B)}, reach each other whether one object holds it or two; one name that reads itself does not.
     */
    @Test
    void theReferenceTellsTypesApartByName() {
        var a = new PirType.NamedTypeRef("A", "A", PirType.NamedKind.SUM);
        var b = new PirType.NamedTypeRef("B", "B", PirType.NamedKind.SUM);
        java.util.function.Supplier<PirType> definition = () -> new PirType.SumType("T", List.of(
                new PirType.Constructor("End", 0, List.of()),
                new PirType.Constructor("Fork", 1, List.of(new PirType.Field("a", a), new PirType.Field("b", b)))));
        var one = definition.get();
        var shared = new LinkedHashMap<String, PirType>();
        shared.put("A", one);
        shared.put("B", one);
        var apart = new LinkedHashMap<String, PirType>();
        apart.put("A", definition.get());
        apart.put("B", definition.get());
        assertTrue(BoundaryReference.keepsDispatcher(shared, a), "one object");
        assertTrue(BoundaryReference.keepsDispatcher(apart, a), "two equal objects");
        var self = new PirType.SumType("T", List.of(new PirType.Constructor("End", 0, List.of()),
                new PirType.Constructor("Fork", 1, List.of(new PirType.Field("a", a), new PirType.Field("b", a)))));
        assertTrue(!BoundaryReference.keepsDispatcher(Map.of("A", self), a), "a name that reads itself is a fixpoint");
        // And the compiler agrees, on both: the two programs are one, and neither has D3's candidate for this root alone.
        var replay = new BoundaryReplay("theReferenceTellsTypesApartByName");
        for (var named : List.of(shared, apart)) {
            var schema = new Schema(named, a, UNIT);
            Compiled[] compiled = both(Route.GENERIC, schema, "Names");
            PlutusData value = constr(1, List.of(constr(0, List.of()), constr(7, List.of())));
            Outcome old = BoundaryRoutes.run(compiled[0].program(), value, constr(0, List.of()));
            assertEquals(new Outcome(Kind.FAIL, List.of(), ERROR_TEXT), old);
            Outcome changed = BoundaryRoutes.run(compiled[1].program(), value, constr(0, List.of()));
            assertEquals(old, changed, "a dispatcher root fails as today");
            Decision reference = BoundaryRoutes.reference(Route.GENERIC, schema, value, constr(0, List.of()));
            var judgement = BoundaryRoutes.judge(old, changed, reference);
            assertTrue(judgement.ok() && !judgement.caseAllowed(), judgement.toString());
            replay.judged(named == shared ? "one object" : "two equal objects", Route.GENERIC, compiled[0].program(), compiled[1].program(),
                    value, constr(0, List.of()), old, reference, judgement);
        }
        assertEquals(2, replay.failing());
        replay.write();
        assertEquals(both(Route.GENERIC, new Schema(shared, a, UNIT), "Names")[1].program(),
                both(Route.GENERIC, new Schema(apart, a, UNIT), "Names")[1].program(), "equal programs in, equal programs out");
    }

    /**
     * The reference's own walks take no stack and read a type once (Codex CX-R33): 12,000 nested Optionals around a Bool, and
     * forty levels of a record written in place whose two fields are the level before.
     */
    @Test
    void theReferenceWalksDeepAndSharedTypesOnce() throws InterruptedException {
        PirType nested = BOOL;
        for (int i = 0; i < 12_000; i++) nested = new PirType.OptionalType(nested);
        PirType shared = BOOL;
        for (int i = 0; i < 40; i++) shared = new PirType.RecordType("L" + i, List.of(new PirType.Field("a", shared), new PirType.Field("b", shared)));
        PirType deep = nested, wide = shared;
        var result = new Object[3];
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> {
            try {
                result[0] = BoundaryReference.decide(deep, Map.of(), constr(7, List.of()));
                PlutusData value = constr(7, List.of());
                for (int i = 0; i < 12_000; i++) value = constr(0, List.of(value));
                result[2] = BoundaryReference.decide(deep, Map.of(), value);
                result[1] = BoundaryReference.keepsDispatcher(Map.of(), wide);
            } catch (Throwable e) {
                failure[0] = e;
            }
        }, "small stack", 256 << 10);
        thread.start();
        thread.join(30_000);
        if (failure[0] != null) throw new AssertionError(failure[0].getClass().getName());
        assertTrue(result[0] instanceof Decision decision && decision.firstFailureIsUndeclaredDenseTag(), "the outermost Optional's tag: " + result[0]);
        assertEquals(false, result[1], "no walk ended in time");
        assertTrue(result[2] instanceof Decision inner && inner.firstFailureIsUndeclaredDenseTag() && inner.tag().intValue() == 7,
                "the innermost Bool's tag, under 12,000 matching Some constructors: " + (result[2] == null ? null : ((Decision) result[2]).verdict()));
    }

    // ---- programs the lowering API accepts that no wrapper builds (Codex CX-R36 to CX-R40) ----

    /** {@code build}'s program, whose checks are recorded in the compilation's own forms, lowered as a validator's is. */
    private static Program lowered(CompilerOptions options, Function<BoundaryForms, PirTerm> build, Set<String> methods) {
        return loweredWhole(options, build, methods).program();
    }

    /** {@link #lowered} with the compact report: whether D3's candidate is the program is read from it, not assumed. */
    private static Compiled loweredWhole(CompilerOptions options, Function<BoundaryForms, PirTerm> build, Set<String> methods) {
        var context = CompilationContext.resolve(options);
        PirTerm program = build.apply(context.boundaryForms());
        var result = BoundaryFork.lower(program, context, null, null, new PirBackend.Bindings(methods, Set.of()));
        return new Compiled(result.program(), result.pir(), result.compactReport());
    }

    /** {@code term} with each guard {@code if check then … else error} of a boundary check made {@code else ()}: the check is the same object. */
    private static Trampoline<PirTerm> withoutItsError(PirTerm term) {
        return Trampoline.defer(() -> term instanceof PirTerm.IfThenElse(var check, var then, PirTerm.Error _) && check instanceof PirTerm.LetRec
                ? withoutItsError(then).map(rest -> (PirTerm) new PirTerm.IfThenElse(check, rest, new PirTerm.Const(Constant.unit())))
                : PirHelpers.traverseChildren(term, BoundaryOracleTest::withoutItsError));
    }

    /**
     * D3's check answers as today's on every input, wherever a program puts it: the lowering API accepts programs no
     * wrapper builds, and each of these broke a rule that read from the program where an undeclared tag might fail at a
     * case. The guard rebuilt with {@code else ()} (CX-R36); the wrapper applied to a traced context (CX-R37); an equal copy
     * of the wrapper's lambda (CX-R38); the wrapper's result bound as a method, which the backend delays past a trace
     * (CX-R39); a check built with an operand it does not read (CX-R40). An undeclared tag of a twelve-constructor sum
     * does in each what it does at {@code PV11_SAFE}, with the same log.
     */
    @Test
    void aCheckAnswersAsTodaysWhereverAProgramPutsIt() {
        var replay = new BoundaryReplay("aCheckAnswersAsTodaysWhereverAProgramPutsIt");
        PirTerm handler = new PirTerm.Lam("r", WIDE, new PirTerm.Lam("c", DATA, new PirTerm.Const(Constant.bool(true))));
        PlutusData odd = constr(42, List.of()), any = constr(0, List.of());
        PirTerm unit = new PirTerm.Const(Constant.unit()), early = new PirTerm.Const(Constant.string("early"));
        Function<BoundaryForms, PirTerm> wrapper = forms -> new ValidatorWrapper(Map.of(), forms).wrapMintingPolicy(handler, WIDE);
        // The redeemer, read from the context as the wrapper reads it.
        Function<PirTerm, PirTerm> redeemer = context -> new PirTerm.App(new PirTerm.Builtin(DefaultFun.HeadList), new PirTerm.App(
                new PirTerm.Builtin(DefaultFun.TailList), new PirTerm.App(new PirTerm.Builtin(DefaultFun.SndPair),
                new PirTerm.App(new PirTerm.Builtin(DefaultFun.UnConstrData), context))));
        Function<PirTerm, Function<BoundaryForms, PirTerm>> withOperand = decoded -> forms -> new PirTerm.Lam("#c", DATA, new PirTerm.Let("#d",
                redeemer.apply(new PirTerm.Var("#c", DATA)), new PirTerm.IfThenElse(new StrictBoundaryGenerator(Map.of(), forms)
                .checkPrepared(new PirTerm.Var("#d", DATA), decoded, WIDE), unit, new PirTerm.Error(UNIT))));
        Outcome error = new Outcome(Kind.FAIL, List.of(), ERROR_TEXT), errorAfterTrace = new Outcome(Kind.FAIL, List.of("early"), ERROR_TEXT);
        record Shape(String what, Function<BoundaryForms, PirTerm> build, Set<String> methods, Outcome todays) { }
        for (var shape : List.of(
                new Shape("the wrapper as it is", wrapper, Set.of(), error),
                new Shape("the guard rebuilt with else ()", forms -> withoutItsError(wrapper.apply(forms)).run(), Set.of(),
                        new Outcome(Kind.ACCEPT, List.of(), "Const[value=UnitConst[]]")),
                new Shape("the wrapper applied to a traced context", forms -> new PirTerm.Lam("#outer", DATA,
                        new PirTerm.App(wrapper.apply(forms), new PirTerm.Trace(early, new PirTerm.Var("#outer", DATA)))), Set.of(), errorAfterTrace),
                new Shape("the wrapper's result bound as a method, read after a trace", forms -> new PirTerm.Lam("#ctx", DATA,
                        new PirTerm.Let("m", new PirTerm.App(wrapper.apply(forms), new PirTerm.Var("#ctx", DATA)),
                                new PirTerm.Let("#t", new PirTerm.Trace(early, unit), new PirTerm.Var("m", UNIT)))), Set.of("m"), errorAfterTrace),
                new Shape("a check of its own operand", withOperand.apply(new PirTerm.Var("#d", DATA)), Set.of(), error),
                new Shape("a check with a constant for the operand it does not read",
                        withOperand.apply(new PirTerm.Const(new Constant.DataConst(odd))), Set.of(), error))) {
            Program safe = lowered(BoundaryRoutes.safe(), shape.build(), shape.methods());
            Outcome old = BoundaryRoutes.run(safe, any, odd);
            assertEquals(shape.todays(), old, shape.what() + ": today's");
            Decision reference = BoundaryReference.decide(WIDE, Map.of(), odd);
            for (var options : List.of(BoundaryRoutes.boundaryFunctionsOnly(), BoundaryRoutes.compact())) {
                Compiled compiled = loweredWhole(options, shape.build(), shape.methods());
                // D3's candidate has to be the program, or the comparison is of PV11_SAFE with itself (Codex CX-R49).
                assertTrue(compiled.boundaryFunctionsEmitted(), shape.what() + ": D3's candidate is not the program, " + compiled.report());
                Program changed = compiled.program();
                Outcome is = BoundaryRoutes.run(changed, any, odd);
                assertEquals(old, is, shape.what() + ": nothing may differ");
                // A well-formed redeemer is accepted by both.
                assertEquals(BoundaryRoutes.run(safe, any, constr(0, List.of())), BoundaryRoutes.run(changed, any, constr(0, List.of())), shape.what());
                replay.judged(shape.what() + (options.getDisabledOptimizationRules().isEmpty() ? ", the level whole" : ""), Route.GENERIC, safe, changed,
                        any, odd, old, reference, BoundaryRoutes.judge(old, is, reference));
            }
        }
        // The decision is of the program's value: a wrapper under an equal copy of its own lambda gives the same bytes.
        Function<BoundaryForms, PirTerm> copied = forms -> {
            var lambda = (PirTerm.Lam) wrapper.apply(forms);
            return new PirTerm.Lam(lambda.param(), lambda.paramType(), lambda.body());
        };
        assertEquals(lowered(BoundaryRoutes.boundaryFunctionsOnly(), wrapper, Set.of()), lowered(BoundaryRoutes.boundaryFunctionsOnly(), copied, Set.of()),
                "an equal program, another object at its root");
        assertEquals(10, replay.failing(), "five failing shapes, at D3's rule alone and at the level whole");
        replay.write();
    }

    /**
     * The backend knows a method by its binder's spelling (Codex CX-R44): a method named as a binder of a check would have
     * that binder delayed as the method is. D3's binders take names that nothing in the program or among the names the
     * backend is given has; and where such a name is a binder of today's check, which is then what the backend delays at
     * {@code PV11_SAFE} too, there is no D3 candidate, so the program is the one of that level. Either way nothing differs.
     */
    @Test
    void aMethodNamedAsABinderOfACheckChangesNothing() {
        var empty = new PirType.SumType("Empty", List.of());
        var holds = new PirType.SumType("Holds", java.util.stream.IntStream.range(0, 12).mapToObj(i -> new PirType.Constructor("H" + i, i,
                i == 1 ? List.of(new PirType.Field("none", empty), new PirType.Field("bytes", BYTES)) : List.<PirType.Field>of())).toList());
        PirTerm unit = new PirTerm.Const(Constant.unit());
        Function<BoundaryForms, PirTerm> program = forms -> new PirTerm.Lam("#c", DATA, new PirTerm.Let("#d",
                new PirTerm.App(new PirTerm.Builtin(DefaultFun.HeadList), new PirTerm.App(new PirTerm.Builtin(DefaultFun.TailList),
                        new PirTerm.App(new PirTerm.Builtin(DefaultFun.SndPair), new PirTerm.App(new PirTerm.Builtin(DefaultFun.UnConstrData),
                                new PirTerm.Var("#c", DATA))))),
                new PirTerm.IfThenElse(new StrictBoundaryGenerator(Map.of(), forms).checkPrepared(new PirTerm.Var("#d", DATA),
                        new PirTerm.Var("#d", DATA), holds), new PirTerm.Error(UNIT), unit)));
        PlutusData any = constr(0, List.of());
        var redeemers = List.of(constr(1, List.of(PlutusData.integer(0), PlutusData.bytes(new byte[0]))), constr(1, List.of()),
                constr(1, List.of(constr(0, List.of()))), constr(0, List.of()), constr(12, List.of()));
        for (String method : List.of("#__d3-pair", "#__d3-data", "#__d3-tag", "#__d3-variant1-fields", "#__d3-variant1-field-0", "#__d3-check-0",
                "#__field-0", "#__fields-1", "#__sum-pair", "#__julc-boundary-check", "#d")) {
            Program safe = lowered(BoundaryRoutes.safe(), program, Set.of(method));
            for (var options : List.of(BoundaryRoutes.boundaryFunctionsOnly(), BoundaryRoutes.compact())) {
                Program changed = lowered(options, program, Set.of(method));
                for (var redeemer : redeemers)
                    assertEquals(BoundaryRoutes.run(safe, any, redeemer), BoundaryRoutes.run(changed, any, redeemer),
                            "a method named " + method + ", redeemer " + redeemer);
            }
        }
    }

    /** CX-R45. Test both sides of the ordering operand limit, including negative host tags. */
    private static List<BigInteger> hostTags() {
        BigInteger limit = BigInteger.ONE.shiftLeft(262143);
        return List.of(BigInteger.ONE.negate(), BigInteger.ONE.shiftLeft(64), limit.subtract(BigInteger.ONE),
                limit, limit.negate(), limit.negate().subtract(BigInteger.ONE));
    }

    @Test
    void hostTagsPreserveTheWrapperFailure() {
        var schema = directed(ACTION);
        Compiled[] compiled = both(Route.GENERIC, schema, "Limit");
        assertTrue(emitted("the operand limit", compiled[0], compiled[1]), "D3's candidate is not the program: " + compiled[1].report());
        PlutusData good = stateWith(3, constr(1, List.of()));
        for (var tag : hostTags()) {
            String what = "tag sign " + tag.signum() + ", bits " + tag.bitLength();
            PlutusData redeemer = new PlutusData.ConstrData(tag, List.of());
            assertTrue(!BoundaryReplay.ledgerCanCarry(redeemer), what);
            for (var pair : List.of(List.of(good, redeemer), List.of(stateWith(3, redeemer), constr(1, List.of())))) {
                Outcome old = BoundaryRoutes.run(compiled[0].program(), pair.get(0), pair.get(1));
                Outcome changed = BoundaryRoutes.run(compiled[1].program(), pair.get(0), pair.get(1));
                assertEquals(new Outcome(Kind.FAIL, List.of(), ERROR_TEXT), old, what);
                assertEquals(old, changed, what);
            }
        }
    }

    /** CX-R45. A generic guard can observe false directly, without the wrapper's error. */
    @Test
    void aGuardCanObserveFalseForUnknownTagsAndExtraFields() {
        PirTerm unit = new PirTerm.Const(Constant.unit());
        Function<BoundaryForms, PirTerm> program = forms -> new PirTerm.Lam("#c", DATA, new PirTerm.Let("#d",
                new PirTerm.App(new PirTerm.Builtin(DefaultFun.HeadList), new PirTerm.App(new PirTerm.Builtin(DefaultFun.TailList),
                        new PirTerm.App(new PirTerm.Builtin(DefaultFun.SndPair), new PirTerm.App(new PirTerm.Builtin(DefaultFun.UnConstrData),
                                new PirTerm.Var("#c", DATA))))),
                new PirTerm.IfThenElse(new StrictBoundaryGenerator(Map.of(), forms).checkPrepared(new PirTerm.Var("#d", DATA),
                        new PirTerm.Var("#d", DATA), WIDE), new PirTerm.Error(UNIT), unit)));
        Program safe = lowered(BoundaryRoutes.safe(), program, Set.of());
        Compiled compact = loweredWhole(BoundaryRoutes.boundaryFunctionsOnly(), program, Set.of());
        assertTrue(compact.boundaryFunctionsEmitted(), "D3's candidate is not the program: " + compact.report());
        Outcome accepted = new Outcome(Kind.ACCEPT, List.of(), "Const[value=UnitConst[]]");
        var tags = new ArrayList<>(hostTags());
        tags.add(BigInteger.valueOf(12));
        for (var tag : tags) {
            String what = "tag sign " + tag.signum() + ", bits " + tag.bitLength();
            PlutusData redeemer = new PlutusData.ConstrData(tag, List.of());
            Outcome old = BoundaryRoutes.run(safe, constr(0, List.of()), redeemer);
            Outcome changed = BoundaryRoutes.run(compact.program(), constr(0, List.of()), redeemer);
            assertEquals(accepted, old, what);
            assertEquals(old, changed, what);
        }
        // W0 has no fields. W1 requires an integer followed by bytes. A matched
        // constructor with extra fields returns false, while a bad read fails.
        var one = PlutusData.integer(1);
        var bytes = PlutusData.bytes(new byte[0]);
        for (var extra : List.of(constr(0, List.of(one)), constr(1, List.of(one, bytes, one)))) {
            assertEquals(accepted, BoundaryRoutes.run(safe, constr(0, List.of()), extra));
            assertEquals(accepted, BoundaryRoutes.run(compact.program(), constr(0, List.of()), extra));
        }
        for (var bad : List.of(constr(1, List.of(one)), constr(1, List.of(bytes, bytes)))) {
            var old = BoundaryRoutes.run(safe, constr(0, List.of()), bad);
            assertTrue(old.kind() != Kind.ACCEPT);
            assertEquals(old, BoundaryRoutes.run(compact.program(), constr(0, List.of()), bad));
        }
    }

    /**
     * Codex CX-R53: a name that resolves to a name is not a type, and the boundary's public entry says so in a diagnostic,
     * as it did; the dispatcher's walk resolves each type it meets once.
     */
    @Test
    void aNameOfANameIsReportedAndNotAnError() {
        var a = new PirType.NamedTypeRef("A", "A", PirType.NamedKind.RECORD);
        var named = new LinkedHashMap<String, PirType>();
        named.put("A", new PirType.NamedTypeRef("B", "B", PirType.NamedKind.RECORD));
        named.put("B", new PirType.RecordType("B", List.of()));
        for (var options : List.of(BoundaryRoutes.safe(), BoundaryRoutes.compact())) {
            var thrown = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                    () -> org.julclang.compiler.backend.BoundaryPrograms.check(a, named, options));
            // The catalogued diagnostic of the public entry, not a bare exception that happens to carry its words.
            assertTrue(thrown instanceof org.julclang.compiler.backend.BackendException, thrown.getClass() + ": " + thrown.getMessage());
            assertEquals(org.julclang.compiler.error.DiagnosticCodes.BACKEND_INVALID_DESCRIPTOR.code(),
                    ((org.julclang.compiler.backend.BackendException) thrown).code());
            assertTrue(String.valueOf(thrown.getMessage()).contains("Named type was not resolved"), thrown.getClass() + ": " + thrown.getMessage());
        }
    }

    /**
     * Codex CX-R55 through the lowering API: an outer function named as today's dispatcher, and an integer root whose
     * decoded operand reads that name. The program compiles at the compact level as it does at {@code PV11_SAFE}, and
     * runs alike.
     */
    @Test
    void aProgramWhoseCheckCapturesAnOuterNameCompilesAsItDid() {
        var dispatcher = new PirType.FunType(INT, new PirType.FunType(DATA, BOOL));
        PirTerm unit = new PirTerm.Const(Constant.unit());
        Function<BoundaryForms, PirTerm> program = forms -> new PirTerm.Lam("#c", DATA, new PirTerm.Let("#__julc-boundary-check",
                new PirTerm.Lam("#i", INT, new PirTerm.Lam("#x", DATA, new PirTerm.Const(Constant.bool(true)))),
                new PirTerm.Let("#d", new PirTerm.App(new PirTerm.Builtin(DefaultFun.HeadList), new PirTerm.App(new PirTerm.Builtin(DefaultFun.TailList),
                        new PirTerm.App(new PirTerm.Builtin(DefaultFun.SndPair), new PirTerm.App(new PirTerm.Builtin(DefaultFun.UnConstrData),
                                new PirTerm.Var("#c", DATA))))),
                        new PirTerm.IfThenElse(new StrictBoundaryGenerator(Map.of(), forms).checkPrepared(new PirTerm.Var("#d", DATA),
                                new PirTerm.Let("#unused", new PirTerm.Var("#__julc-boundary-check", dispatcher), new PirTerm.Const(Constant.integer(BigInteger.ONE))),
                                INT), unit, new PirTerm.Error(UNIT)))));
        Program safe = lowered(BoundaryRoutes.safe(), program, Set.of());
        for (var options : List.of(BoundaryRoutes.boundaryFunctionsOnly(), BoundaryRoutes.compact())) {
            Program changed = lowered(options, program, Set.of());
            for (var redeemer : List.of(PlutusData.integer(1), constr(0, List.of())))
                assertEquals(BoundaryRoutes.run(safe, constr(0, List.of()), redeemer), BoundaryRoutes.run(changed, constr(0, List.of()), redeemer));
        }
        assertEquals(new Outcome(Kind.ACCEPT, List.of(), "Const[value=UnitConst[]]"), BoundaryRoutes.run(safe, constr(0, List.of()), PlutusData.integer(1)));
    }

    /**
     * The reference reads a value as a given type once (Codex CX-R42): twelve constructors of one tag, each holding the
     * sum again, over a value forty deep that every one of them rejects, are 12^40 reads without that.
     */
    @Test
    void theReferenceReadsAValueAsATypeOnce() {
        var self = new PirType.NamedTypeRef("S", "S", PirType.NamedKind.SUM);
        var constructors = new ArrayList<PirType.Constructor>();
        for (int i = 0; i < 12; i++) constructors.add(new PirType.Constructor("C" + i, 0, List.of(new PirType.Field("next", self))));
        constructors.add(new PirType.Constructor("End", 1, List.of()));
        var named = Map.<String, PirType>of("S", new PirType.SumType("S", constructors));
        PlutusData rejected = constr(5, List.of()), accepted = constr(1, List.of());
        for (int i = 0; i < 40; i++) {
            rejected = constr(0, List.of(rejected));
            accepted = constr(0, List.of(accepted));
        }
        PlutusData bad = rejected, good = accepted;
        var decisions = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20),
                () -> List.of(BoundaryReference.decide(self, named, bad), BoundaryReference.decide(self, named, good)));
        assertEquals(Verdict.REJECT, decisions.get(0).verdict());
        assertEquals(Verdict.ACCEPT, decisions.get(1).verdict(), "the first constructor of the tag accepts, as today's chain");
    }

    private static PirType.SumType twin(String name, PirType first, PirType second) {
        return new PirType.SumType(name, List.of(
                new PirType.Constructor(name + "A", 0, List.of(new PirType.Field("a", first))),
                new PirType.Constructor(name + "B", 0, List.of(new PirType.Field("b", second)))));
    }

    // ---- I8: a Java validator's static initializers ----

    private static final String TRACING_INITIALIZER = """
                static final BigInteger K = Builtins.unIData(Builtins.trace("initializer", Builtins.iData(BigInteger.ONE)));
            """;
    private static final String FAILING_INITIALIZER = """
                static final BigInteger K = BigInteger.ONE.divide(Builtins.unIData(Builtins.trace("initializer", Builtins.iData(BigInteger.ZERO))));
            """;
    private static final String INITIALIZER_TRACE = "initializer";

    /**
     * A tracing and a failing static initializer beside malformed roots (ADR-079 I8): a Java validator checks a record
     * root after its static initializers, and a root that is not a record where it is prepared. Whether the initializer's
     * trace is in the log of a rejection, and whether the initializer's failure or the root's is the one seen, is today's
     * at both checkers; what today's is, is pinned per row. The generic backend has no initializers.
     */
    @Test
    void staticInitializersRunWhereTheyDidBesideMalformedRoots() {
        var stats = new Stats();
        var replay = new BoundaryReplay("staticInitializersRunWhereTheyDidBesideMalformedRoots");
        PirType listsOfInts = new PirType.ListType(new PirType.ListType(INT)), listsOfBytes = new PirType.ListType(new PirType.ListType(BYTES));
        PlutusData one = PlutusData.bytes(new byte[1]), number = PlutusData.integer(1);
        /** {@code *First}: whether the initializer has run when the malformed root is rejected. */
        record Roots(String what, PirType datum, PirType redeemer, PlutusData badDatum, PlutusData goodDatum,
                     PlutusData badRedeemer, PlutusData goodRedeemer, boolean beforeDatum, boolean beforeRedeemer) { }
        var all = List.of(
                new Roots("two record roots", WIDE_LEFT, WIDE_RIGHT, constr(0, List.of(lists(one))), constr(0, List.of(lists(number))),
                        constr(0, List.of(lists(number))), constr(0, List.of(lists(one))), INITIALIZER_BEFORE_RECORD, INITIALIZER_BEFORE_RECORD),
                new Roots("a record datum beside a sum redeemer", STATE, ACTION, stateWith(2, one), stateWith(2, number),
                        constr(0, List.of(one)), constr(1, List.of()), INITIALIZER_BEFORE_RECORD, INITIALIZER_BEFORE_PREPARED),
                new Roots("a primitive datum beside a record redeemer", INT, WIDE_RIGHT, one, number,
                        constr(0, List.of(lists(number))), constr(0, List.of(lists(one))), INITIALIZER_BEFORE_PREPARED, INITIALIZER_BEFORE_RECORD),
                new Roots("two roots of lists of lists", listsOfInts, listsOfBytes, lists(one), lists(number), lists(number), lists(one),
                        INITIALIZER_BEFORE_PREPARED, INITIALIZER_BEFORE_PREPARED));
        for (var roots : all) {
            var named = new LinkedHashMap<String, PirType>();
            named.put("Action", ACTION);
            named.put("State", STATE);
            named.put("WideLeft", WIDE_LEFT);
            named.put("WideRight", WIDE_RIGHT);
            var schema = new Schema(named, roots.datum(), roots.redeemer());
            for (boolean failing : List.of(false, true)) {
                String name = (failing ? "a failing" : "a tracing") + " initializer, " + roots.what();
                String source = BoundarySchemas.javaSource(schema, "Initial", failing ? FAILING_INITIALIZER : TRACING_INITIALIZER,
                        "return K.equals(BigInteger.ONE);");
                Compiled safe = BoundaryRoutes.javaRoute(source, BoundaryRoutes.safe());
                Compiled compact = BoundaryRoutes.javaRoute(source, BoundaryRoutes.boundaryFunctionsOnly());
                stats.add("programs " + (emitted(name, safe, compact) ? "with" : "without") + " D3's candidate");
                record Run(String what, PlutusData datum, PlutusData redeemer, Boolean initializerFirst) { }
                // Of two malformed roots the one checked first decides (the order test above pins which that is).
                boolean datumFirst = Route.JAVA.datumFirst(schema);
                for (var run : List.of(new Run("the datum malformed", roots.badDatum(), roots.goodRedeemer(), roots.beforeDatum()),
                        new Run("the redeemer malformed", roots.goodDatum(), roots.badRedeemer(), roots.beforeRedeemer()),
                        new Run("both malformed", roots.badDatum(), roots.badRedeemer(), datumFirst ? roots.beforeDatum() : roots.beforeRedeemer()),
                        new Run("both well formed", roots.goodDatum(), roots.goodRedeemer(), null))) {
                    String what = name + ", " + run.what();
                    Outcome old = BoundaryRoutes.run(safe.program(), run.datum(), run.redeemer());
                    Outcome changed = BoundaryRoutes.run(compact.program(), run.datum(), run.redeemer());
                    Decision reference = BoundaryRoutes.reference(Route.JAVA, schema, run.datum(), run.redeemer());
                    // A failing initializer fails every run, so the decoder's verdict is not the run's: there (a) = (b) exactly.
                    var judgement = failing ? new BoundaryRoutes.Judgement(old.equals(changed) ? null
                            : "old and new checker differ: old " + BoundaryRoutes.brief(old) + ", new " + BoundaryRoutes.brief(changed), false)
                            : BoundaryRoutes.judge(old, changed, reference);
                    assertTrue(judgement.ok(), what + ": " + judgement.problem());
                    stats.note(what, BoundaryRoutes.brief(old));
                    boolean wellFormed = run.initializerFirst() == null;
                    assertEquals(wellFormed && !failing ? Kind.ACCEPT : Kind.FAIL, old.kind(), what);
                    // Whether the initializer ran first: its trace is in the log, and its failure is the one seen.
                    boolean ran = old.traces().equals(List.of(INITIALIZER_TRACE));
                    assertTrue(ran || old.traces().isEmpty(), what + ": " + old.traces());
                    assertEquals(wellFormed || run.initializerFirst(), ran, what + ": whether the initializer ran before the rejection");
                    if (failing) assertEquals(ran, old.text().contains(DIVISION_BY_ZERO), what + ": " + old.text());
                    else assertTrue(!old.text().contains(DIVISION_BY_ZERO), what);
                    replay.judged(what, Route.JAVA, safe.program(), compact.program(), run.datum(), run.redeemer(), old, reference, judgement);
                    stats.add("runs");
                    if (old.kind() == Kind.FAIL) stats.add(ran ? "rejections after the initializer" : "rejections before the initializer");
                }
            }
        }
        stats.print("staticInitializersRunWhereTheyDidBesideMalformedRoots", replay);
        assertTrue(stats.get("programs with D3's candidate") >= INITIALIZER_D3_PROGRAMS, stats.toString());
        assertTrue(stats.get("rejections after the initializer") > 0 && stats.get("rejections before the initializer") > 0, stats.toString());
    }

    /**
     * I4's exception needs an empty log (Codex CX-R14). A Java validator's record root is checked after its static
     * initializers, and a generic validator's roots after its producer's definitions: where one of those has traced, an
     * undeclared tag of a Bool, an Optional or a dense sum fails exactly as today, by the wrapper's {@code error}, with
     * the trace in the log. D3's candidate is still the program: its functions select no tag by case there.
     */
    @Test
    void anUndeclaredDenseTagAfterATraceFailsAsToday() {
        var stats = new Stats();
        var replay = new BoundaryReplay("anUndeclaredDenseTagAfterATraceFailsAsToday");
        PlutusData odd = constr(7, List.of()), cancel = constr(1, List.of());
        record Field(String what, int index) { }
        var fields = List.of(new Field("a Bool field", 3), new Field("an Optional field", 4), new Field("a dense sum field", 5));

        // The Java route: Codex's counterexample, and the same in an Optional and in a dense sum.
        var schema = directed(ACTION);
        String source = BoundarySchemas.javaSource(schema, "Logged", TRACING_INITIALIZER, "return K.equals(BigInteger.ONE);");
        Compiled safe = BoundaryRoutes.javaRoute(source, BoundaryRoutes.safe());
        for (var options : List.of(BoundaryRoutes.boundaryFunctionsOnly(), BoundaryRoutes.compact())) {
            Compiled compact = BoundaryRoutes.javaRoute(source, options);
            boolean alone = options.getDisabledOptimizationRules().size() > 0;
            if (alone) assertTrue(emitted("java, after an initializer", safe, compact), "D3's candidate is not the program: " + compact.report());
            for (var field : fields) {
                String what = "java, a tracing initializer, " + field.what() + (alone ? "" : ", the level whole");
                PlutusData datum = stateWith(field.index(), odd);
                Outcome old = BoundaryRoutes.run(safe.program(), datum, cancel);
                Outcome changed = BoundaryRoutes.run(compact.program(), datum, cancel);
                assertEquals(new Outcome(Kind.FAIL, List.of(INITIALIZER_TRACE), ERROR_TEXT), old, what);
                assertEquals(old, changed, what + ": after a trace nothing may differ");
                Decision reference = BoundaryRoutes.reference(Route.JAVA, schema, datum, cancel);
                assertTrue(reference.firstFailureIsUndeclaredDenseTag(), what);
                var judgement = BoundaryRoutes.judge(old, changed, reference);
                assertTrue(judgement.ok() && !judgement.usedCaseException(), what + ": " + judgement.problem());
                replay.judged(what, Route.JAVA, safe.program(), compact.program(), datum, cancel, old, reference, judgement);
                stats.add("pairs after a trace");
            }
        }

        // The generic backend: a producer's definition that traces is evaluated before the roots are prepared.
        var definitions = new LinkedHashMap<String, Definition>();
        definitions.put("oracle.early", new Definition(INT, new PirTerm.Trace(new PirTerm.Const(Constant.string(INITIALIZER_TRACE)),
                new PirTerm.Const(Constant.integer(BigInteger.ONE)))));
        PirTerm body = new PirTerm.App(new PirTerm.App(new PirTerm.Builtin(DefaultFun.EqualsInteger), new PirTerm.Var("oracle.early", INT)),
                new PirTerm.Const(Constant.integer(BigInteger.ONE)));
        record Root(String what, PirType type, PlutusData good) { }
        for (var root : List.of(new Root("a Bool root", BOOL, constr(1, List.of())),
                new Root("an Optional root", new PirType.OptionalType(INT), constr(1, List.of())),
                new Root("a dense sum root", ACTION, cancel))) {
            var named = new LinkedHashMap<String, PirType>();
            named.put("Action", ACTION);
            named.put("State", STATE);
            var generic = new Schema(named, STATE, root.type());
            Compiled old = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.safe(), definitions, body);
            Compiled changed = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.boundaryFunctionsOnly(), definitions, body);
            if (emitted("generic, after a definition", old, changed)) stats.add("generic programs with D3's candidate");
            record Run(String what, PlutusData datum, PlutusData redeemer) { }
            for (var run : List.of(new Run("the datum's Bool field", stateWith(3, odd), root.good()),
                    new Run("the redeemer", stateWith(2, PlutusData.integer(1)), odd))) {
                String what = "generic, a tracing definition, " + root.what() + ", " + run.what();
                Outcome was = BoundaryRoutes.run(old.program(), run.datum(), run.redeemer());
                Outcome is = BoundaryRoutes.run(changed.program(), run.datum(), run.redeemer());
                assertEquals(new Outcome(Kind.FAIL, List.of(INITIALIZER_TRACE), ERROR_TEXT), was, what);
                assertEquals(was, is, what + ": after a trace nothing may differ");
                Decision reference = BoundaryRoutes.reference(Route.GENERIC, generic, run.datum(), run.redeemer());
                var judgement = BoundaryRoutes.judge(was, is, reference);
                assertTrue(judgement.ok() && !judgement.usedCaseException(), what + ": " + judgement.problem());
                replay.judged(what, Route.GENERIC, old.program(), changed.program(), run.datum(), run.redeemer(), was, reference, judgement);
                stats.add("pairs after a trace");
            }
        }
        stats.print("anUndeclaredDenseTagAfterATraceFailsAsToday", replay);
        assertEquals(12, stats.get("pairs after a trace"), stats.toString());
        assertTrue(stats.get("generic programs with D3's candidate") >= 2, stats.toString());
    }

    /**
     * Shapes the random schemas do not draw or do not say they drew (Fable FB-2, FB-3), each evaluated with D3's candidate
     * the program, and at the level whole: a sum whose tags are 0..n-1 in another order than its constructors (a chain,
     * never a case: tag 0 is the second constructor); a sum that reads itself, whose checker is one function bound as a
     * fixpoint; and a Java handler that reads fields of the roots the checks have just read.
     */
    @Test
    void permutedTagsAFixpointAndHandlersThatReadTheirRoots() {
        var stats = new Stats();
        var replay = new BoundaryReplay("permutedTagsAFixpointAndHandlersThatReadTheirRoots");
        PlutusData one = PlutusData.bytes(new byte[1]), number = PlutusData.integer(1), cancel = constr(1, List.of());

        // Generic: a permuted sum (written in place) beside a self-recursive one.
        var permuted = new PirType.SumType("Permuted", List.of(
                new PirType.Constructor("B", 1, List.of(new PirType.Field("b", BYTES))),
                new PirType.Constructor("A", 0, List.of(new PirType.Field("a", INT)))));
        var chainRef = new PirType.NamedTypeRef("Chain", "Chain", PirType.NamedKind.SUM);
        var chain = new PirType.SumType("Chain", List.of(new PirType.Constructor("End", 0, List.of()),
                new PirType.Constructor("Link", 1, List.of(new PirType.Field("n", INT), new PirType.Field("next", chainRef)))));
        var named = new LinkedHashMap<String, PirType>();
        named.put("Chain", chain);
        var generic = new Schema(named, chainRef, permuted);
        assertTrue(!BoundaryReference.keepsDispatcher(named, chainRef) && !BoundaryReference.isDense(permuted));
        Compiled safe = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.safe());
        Compiled alone = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.boundaryFunctionsOnly());
        Compiled whole = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.compact());
        assertTrue(emitted("generic, permuted and recursive", safe, alone), "D3's candidate is not the program: " + alone.report());
        assertTrue(whole.boundaryFunctionsEmitted(), "nor at the level whole: " + whole.report());
        PlutusData end = constr(0, List.of()), links = constr(1, List.of(number, constr(1, List.of(number, end))));
        record Pair(String what, PlutusData datum, PlutusData redeemer, Verdict verdict) { }
        var pairs = new ArrayList<Pair>(List.of(
                new Pair("tag 0 with A's integer", links, constr(0, List.of(number)), Verdict.ACCEPT),
                new Pair("tag 1 with B's bytes", links, constr(1, List.of(one)), Verdict.ACCEPT),
                new Pair("tag 0 with B's bytes: the position is not the tag", links, constr(0, List.of(one)), Verdict.REJECT),
                new Pair("tag 1 with A's integer", links, constr(1, List.of(number)), Verdict.REJECT),
                new Pair("tag 2 of the permuted sum: a chain answers false", links, constr(2, List.of()), Verdict.REJECT),
                new Pair("a chain of no link", end, constr(0, List.of(number)), Verdict.ACCEPT),
                new Pair("the second link malformed", constr(1, List.of(number, constr(1, List.of(one, end)))), constr(0, List.of(number)), Verdict.REJECT),
                new Pair("the second link's tag undeclared", constr(1, List.of(number, constr(5, List.of()))), constr(0, List.of(number)), Verdict.REJECT),
                new Pair("the second link short", constr(1, List.of(number, constr(1, List.of(number)))), constr(0, List.of(number)), Verdict.REJECT)));
        for (var pair : pairs) {
            Decision reference = BoundaryRoutes.reference(Route.GENERIC, generic, pair.datum(), pair.redeemer());
            assertEquals(pair.verdict(), reference.verdict(), pair.what());
            Outcome old = BoundaryRoutes.run(safe.program(), pair.datum(), pair.redeemer());
            for (var changed : List.of(alone, whole)) {
                String what = "generic, " + pair.what() + (changed == whole ? ", the level whole" : "");
                var judgement = BoundaryRoutes.judge(old, BoundaryRoutes.run(changed.program(), pair.datum(), pair.redeemer()), reference);
                assertTrue(judgement.ok(), what + ": " + judgement.problem());
                if (judgement.usedCaseException()) stats.add("generic: failure texts differing as I4 allows");
                replay.judged(what, Route.GENERIC, safe.program(), changed.program(), pair.datum(), pair.redeemer(), old, reference, judgement);
                stats.add("generic pairs");
            }
        }
        assertEquals(0, stats.get("generic: failure texts differing as I4 allows"), stats.toString());

        // Java: a handler that reads the record datum's fields and the redeemer the checks have read.
        var schema = directed(ACTION);
        String source = BoundarySchemas.javaSource(schema, "Reads", "", "return datum.count().equals(BigInteger.ONE) && datum.open();");
        Compiled javaSafe = BoundaryRoutes.javaRoute(source, BoundaryRoutes.safe());
        Compiled javaAlone = BoundaryRoutes.javaRoute(source, BoundaryRoutes.boundaryFunctionsOnly());
        Compiled javaWhole = BoundaryRoutes.javaRoute(source, BoundaryRoutes.compact());
        assertTrue(emitted("java, a handler that reads", javaSafe, javaAlone), "D3's candidate is not the program: " + javaAlone.report());
        var good = stateWith(3, constr(1, List.of()));
        for (var pair : List.of(new Pair("well formed", good, cancel, Verdict.ACCEPT),
                new Pair("open's tag undeclared", stateWith(3, constr(7, List.of())), cancel, Verdict.REJECT),
                new Pair("limit's tag undeclared", stateWith(4, constr(7, List.of())), cancel, Verdict.REJECT),
                new Pair("count is bytes", stateWith(2, one), cancel, Verdict.REJECT),
                new Pair("a field too few", state(fields -> constr(0, fields.subList(0, 7))), cancel, Verdict.REJECT),
                new Pair("a field too many", state(fields -> { fields.add(number); return constr(0, fields); }), cancel, Verdict.REJECT),
                new Pair("the redeemer's tag undeclared", good, constr(9, List.of()), Verdict.REJECT),
                new Pair("the redeemer's field is bytes", good, constr(0, List.of(one)), Verdict.REJECT))) {
            Decision reference = BoundaryRoutes.reference(Route.JAVA, schema, pair.datum(), pair.redeemer());
            assertEquals(pair.verdict(), reference.verdict(), pair.what());
            Outcome old = BoundaryRoutes.run(javaSafe.program(), pair.datum(), pair.redeemer());
            for (var changed : List.of(javaAlone, javaWhole)) {
                String what = "java, a handler that reads, " + pair.what() + (changed == javaWhole ? ", the level whole" : "");
                var judgement = BoundaryRoutes.judge(old, BoundaryRoutes.run(changed.program(), pair.datum(), pair.redeemer()), reference);
                assertTrue(judgement.ok(), what + ": " + judgement.problem());
                if (judgement.usedCaseException()) stats.add("java: failure texts differing as I4 allows");
                replay.judged(what, Route.JAVA, javaSafe.program(), changed.program(), pair.datum(), pair.redeemer(), old, reference, judgement);
                stats.add("java pairs");
            }
        }
        stats.print("permutedTagsAFixpointAndHandlersThatReadTheirRoots", replay);
        assertEquals(0, stats.get("java: failure texts differing as I4 allows"), stats.toString());
    }

    /**
     * I4 again, where the trace is not in the definition's own term but in a function it calls: the call may log, so an
     * undeclared tag after it fails as today, with the trace in the log.
     */
    @Test
    void anUndeclaredDenseTagAfterACallThatTracesFailsAsToday() {
        var stats = new Stats();
        PlutusData odd = constr(7, List.of()), cancel = constr(1, List.of());
        Outcome todays = new Outcome(Kind.FAIL, List.of(INITIALIZER_TRACE), ERROR_TEXT);

        // The generic backend only: a Java static initializer cannot call a method of its class ("static field initializers
        // cannot call methods of their class"), so no Java source puts a call that traces before a record root's check.
        // Generic: a definition that calls another, which traces; then a Bool datum.
        var noisy = new PirType.FunType(UNIT, INT);
        var definitions = new LinkedHashMap<String, Definition>();
        definitions.put("oracle.noisy", new Definition(noisy, new PirTerm.Lam("u", UNIT,
                new PirTerm.Trace(new PirTerm.Const(Constant.string(INITIALIZER_TRACE)), new PirTerm.Const(Constant.integer(BigInteger.ONE))))));
        definitions.put("oracle.early", new Definition(INT, new PirTerm.App(new PirTerm.Var("oracle.noisy", noisy), new PirTerm.Const(Constant.unit()))));
        PirTerm body = new PirTerm.App(new PirTerm.App(new PirTerm.Builtin(DefaultFun.EqualsInteger), new PirTerm.Var("oracle.early", INT)),
                new PirTerm.Const(Constant.integer(BigInteger.ONE)));
        var named = new LinkedHashMap<String, PirType>();
        named.put("Action", ACTION);
        named.put("State", STATE);
        var generic = new Schema(named, STATE, BOOL);
        Compiled old = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.safe(), definitions, body);
        Compiled changed = BoundaryRoutes.genericRoute(generic, BoundaryRoutes.boundaryFunctionsOnly(), definitions, body);
        assertTrue(emitted("generic, after a call", old, changed), "D3's candidate is not the program: " + changed.report());
        var replay = new BoundaryReplay("anUndeclaredDenseTagAfterACallThatTracesFailsAsToday");
        for (var pair : List.of(List.of(stateWith(3, odd), constr(1, List.of())), List.of(stateWith(2, PlutusData.integer(1)), odd))) {
            assertEquals(todays, BoundaryRoutes.run(old.program(), pair.get(0), pair.get(1)), "generic");
            Outcome is = BoundaryRoutes.run(changed.program(), pair.get(0), pair.get(1));
            assertEquals(todays, is, "generic: after a call that traces nothing may differ");
            Decision reference = BoundaryRoutes.reference(Route.GENERIC, generic, pair.get(0), pair.get(1));
            var judgement = BoundaryRoutes.judge(todays, is, reference);
            assertTrue(judgement.ok() && !judgement.usedCaseException(), judgement.toString());
            replay.judged("generic, a definition that calls one that traces", Route.GENERIC, old.program(), changed.program(), pair.get(0), pair.get(1),
                    todays, reference, judgement);
            stats.add("generic pairs");
        }
        assertEquals(2, replay.failing());
        stats.print("anUndeclaredDenseTagAfterACallThatTracesFailsAsToday", replay);
    }

    /** Today's: a record root is checked after the static initializers, a root that is not a record before them. */
    private static final boolean INITIALIZER_BEFORE_RECORD = true;
    private static final boolean INITIALIZER_BEFORE_PREPARED = false;
    private static final String DIVISION_BY_ZERO = "zero";
    private static final int INITIALIZER_D3_PROGRAMS = 6; // measured: 8 of 8

    // ---- I5: what an accepting run costs ----

    /** A dense sum of twelve variants. */
    private static final PirType.SumType WIDE = new PirType.SumType("Wide", java.util.stream.IntStream.range(0, 12)
            .mapToObj(i -> new PirType.Constructor("W" + i, i, i % 3 == 0 ? List.<PirType.Field>of()
                    : List.of(new PirType.Field("n", INT), new PirType.Field("b", BYTES)))).toList());
    /** A record of ten fields, of which a handler reads the first. */
    private static final PirType.RecordType LONG = new PirType.RecordType("Long", List.of(
            new PirType.Field("first", INT), new PirType.Field("b", BYTES), new PirType.Field("s", STRING), new PirType.Field("flag", BOOL),
            new PirType.Field("maybe", new PirType.OptionalType(INT)), new PirType.Field("items", new PirType.ListType(INT)),
            new PirType.Field("names", new PirType.MapType(INT, BYTES)), new PirType.Field("n", INT), new PirType.Field("m", INT),
            new PirType.Field("last", BYTES)));

    /**
     * The CPU and memory of accepting runs over a wide sum and a record whose later fields are unread, at {@code PV11_SAFE},
     * with D3's rule alone, and at the compact level whole, on the Java VM. ADR-079 I5 lets D3 add three steps for each
     * shared checker; what is required here is that these runs cost no more, and the figures are printed.
     */
    @Test
    void acceptingRunsOverAWideSumAndUnreadFieldsCostNoMore() {
        var stats = new Stats();
        var replay = new BoundaryReplay("acceptingRunsOverAWideSumAndUnreadFieldsCostNoMore");
        var named = new LinkedHashMap<String, PirType>();
        named.put("Wide", WIDE);
        named.put("Long", LONG);
        PlutusData one = PlutusData.bytes(new byte[1]), number = PlutusData.integer(7);
        PlutusData record = constr(0, List.of(number, one, bytes("x", 3), constr(1, List.of()), constr(0, List.of(number)),
                new PlutusData.ListData(List.of(number, number, number)), new PlutusData.MapData(List.of(new PlutusData.Pair(number, one))),
                number, number, one));
        record Roots(String what, PirType datum, PirType redeemer, List<PlutusData[]> pairs, String body) { }
        var variants = new ArrayList<PlutusData[]>();
        for (int tag : List.of(0, 5, 11))
            variants.add(new PlutusData[]{record, constr(tag, tag % 3 == 0 ? List.of() : List.of(number, one))});
        var swapped = variants.stream().map(pair -> new PlutusData[]{pair[1], pair[0]}).toList();
        for (var roots : List.of(
                new Roots("a record datum of ten fields, the first read, beside a sum redeemer of twelve variants", LONG, WIDE, variants,
                        "return datum.first().signum() >= 0;"),
                new Roots("a sum datum of twelve variants beside a record redeemer of ten fields, the first read", WIDE, LONG, swapped,
                        "return redeemer.first().signum() >= 0;"))) {
            var schema = new Schema(named, roots.datum(), roots.redeemer());
            for (Route route : Route.values()) {
                // The generic backend's handler reads no field at all.
                Function<org.julclang.compiler.CompilerOptions, Compiled> compile = options -> route == Route.GENERIC
                        ? BoundaryRoutes.genericRoute(schema, options)
                        : BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, "Cost", "", roots.body()), options);
                Compiled safe = compile.apply(BoundaryRoutes.safe()), alone = compile.apply(BoundaryRoutes.boundaryFunctionsOnly()),
                        whole = compile.apply(BoundaryRoutes.compact());
                String name = route + ", " + roots.what();
                boolean d3 = emitted(name, safe, alone);
                stats.add("programs " + (d3 ? "with" : "without") + " D3's candidate");
                assertNotEquals(safe.program(), whole.program(), name + ": the compact level's program is PV11_SAFE's");
                for (var pair : roots.pairs()) {
                    String what = name + ", variant " + ((PlutusData.ConstrData) (roots.datum() == WIDE ? pair[0] : pair[1])).constructorTag();
                    var was = BoundaryRoutes.budget(safe.program(), pair[0], pair[1]);
                    var with = BoundaryRoutes.budget(alone.program(), pair[0], pair[1]);
                    var is = BoundaryRoutes.budget(whole.program(), pair[0], pair[1]);
                    System.out.printf("V3 BUDGET %s: PV11_SAFE cpu=%d mem=%d; D3 alone cpu=%d mem=%d; compact cpu=%d mem=%d%n", what,
                            was.cpuSteps(), was.memoryUnits(), with.cpuSteps(), with.memoryUnits(), is.cpuSteps(), is.memoryUnits());
                    assertTrue(with.cpuSteps() <= was.cpuSteps() && with.memoryUnits() <= was.memoryUnits(), what + ": D3 alone costs more");
                    assertTrue(is.cpuSteps() <= was.cpuSteps() && is.memoryUnits() <= was.memoryUnits(), what + ": the compact level costs more");
                    replay.accepted(what, safe.program(), whole.program(), pair[0], pair[1], was, is);
                    if (d3) replay.accepted(what + ", D3 alone", safe.program(), alone.program(), pair[0], pair[1], was, with);
                    stats.add("accepting runs");
                }
            }
        }
        stats.print("acceptingRunsOverAWideSumAndUnreadFieldsCostNoMore", replay);
        assertTrue(stats.get("programs with D3's candidate") >= 2, stats.toString());
    }

    // ---- V6: the oracle catches every earlier draft's defect, on random programs ----

    /** What a self-test run found for one defective checker. */
    record Caught(int programs, int programsWithSites, int firstProgram, int firstCase, int cases, int flagged, String first) { }

    private static Caught hunt(BoundaryMutants mutant, Profile profile, int programs, long salt) {
        int tried = 0, withSites = 0, firstProgram = -1, firstCase = -1, cases = 0, flagged = 0;
        String first = null;
        for (int i = 0; tried < programs; i++) {
            var random = new Random(SEED * salt + i);
            boolean java = profile == Profile.JAVA;
            var schema = BoundarySchemas.schema(random, profile, java && i % 2 == 0 ? RootKind.RECORD : rootKind(i),
                    java && i % 4 < 2 ? RootKind.RECORD : rootKind(i / 7 + 3));
            if (schema == null || java && schema.resolve(schema.datum()) instanceof PirType.OptionalType) continue;
            Compiled safe;
            try {
                safe = java ? BoundaryRoutes.javaRoute(BoundarySchemas.javaSource(schema, "Hunt" + i), BoundaryRoutes.safe())
                        : BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe());
            } catch (CompilerException e) {
                continue;
            }
            tried++;
            Program defective = safe.program();
            if (mutant != null) {
                var rewritten = mutant.apply(safe.pir());
                if (rewritten.sites() == 0) continue;
                defective = BoundaryRoutes.lower(rewritten.term());
            } else {
                // The control: the same lowering without a defect must be the compiler's own program.
                assertEquals(safe.program(), BoundaryRoutes.lower(safe.pir()), "lowering a validator's PIR again changed it");
            }
            withSites++;
            for (var c : cases(schema, random, new Stats())) {
                cases++;
                Outcome old = BoundaryRoutes.run(safe.program(), c.datum(), c.redeemer());
                Outcome changed = BoundaryRoutes.run(defective, c.datum(), c.redeemer());
                var judgement = BoundaryRoutes.judge(old, changed, BoundaryRoutes.reference(
                        java ? Route.JAVA : Route.GENERIC, schema, c.datum(), c.redeemer()));
                if (judgement.ok()) continue;
                flagged++;
                if (first == null) {
                    first = c.label() + ": " + judgement.problem() + (mutant == null ? " datum type " + schema.datum()
                            + " redeemer type " + schema.redeemer() + " named " + schema.named() + " datum " + shortly(c.datum())
                            + " redeemer " + shortly(c.redeemer()) : "");
                    firstProgram = tried;
                    firstCase = cases;
                }
            }
        }
        return new Caught(tried, withSites, firstProgram, firstCase, cases, flagged, first);
    }

    @Test
    void theOracleCatchesEveryEarlierDefectOnRandomGenericPrograms() {
        var stats = new Stats();
        var control = hunt(null, Profile.GENERIC, 150, 3_000_017L);
        stats.note("control (no defect)", control.toString());
        assertEquals(0, control.flagged(), "the oracle flags today's checker against itself: " + control.first());
        for (var mutant : BoundaryMutants.values()) {
            var caught = hunt(mutant, Profile.GENERIC, 150, 3_000_017L);
            stats.note(mutant + " (" + mutant.defect + ")", caught.toString());
            assertTrue(caught.flagged() > 0 && caught.firstProgram() <= GENERIC_BOUND,
                    mutant + " was not caught by random programs within " + GENERIC_BOUND + " programs: " + caught);
        }
        stats.print("theOracleCatchesEveryEarlierDefectOnRandomGenericPrograms");
    }

    /** In the Java route a record root is checked by checkRecordComponents, which the root-form defects must reach. */
    @Test
    void theOracleCatchesTheDefectsOnRandomJavaPrograms() {
        var stats = new Stats();
        var control = hunt(null, Profile.JAVA, 80, 4_000_037L);
        stats.note("control (no defect)", control.toString());
        assertEquals(0, control.flagged(), "the oracle flags today's checker against itself: " + control.first());
        for (var mutant : BoundaryMutants.values()) {
            var caught = hunt(mutant, Profile.JAVA, 80, 4_000_037L);
            stats.note(mutant + " (" + mutant.defect + ")", caught.toString());
            switch (mutant) {
                // Java variants are numbered 0, 1, 2, ...: no sparse chain to break, and no duplicate tag to tell the
                // first-tag rule from today's. The second is so a control: an equivalent rewrite is not flagged.
                case FAILS_ON_SPARSE_TAG_MISMATCH -> assertEquals(0, caught.programsWithSites(), caught.toString());
                case FIRST_TAG_DECIDES -> assertEquals(0, caught.flagged(), caught.toString());
                default -> assertTrue(caught.flagged() > 0 && caught.firstProgram() <= JAVA_BOUND,
                        mutant + " was not caught by random programs within " + JAVA_BOUND + " programs: " + caught);
            }
        }
        stats.print("theOracleCatchesTheDefectsOnRandomJavaPrograms");
    }

    /** The programs within which each defect must first be caught; measured first catches are 1 to 19 and 1 to 5. */
    private static final int GENERIC_BOUND = 60;
    private static final int JAVA_BOUND = 30;

    // ---- counting ----

    private static final class Stats {
        private final Map<String, Integer> counts = new TreeMap<>();
        private final Map<String, String> notes = new LinkedHashMap<>();

        void add(String key) {
            counts.merge(key, 1, Integer::sum);
        }

        int get(String key) {
            return counts.getOrDefault(key, 0);
        }

        void note(String key, String value) {
            notes.putIfAbsent(key, value);
        }

        /** Prints, and writes the test's failing pairs for the Haskell evaluator where that is asked for. */
        void print(String test, BoundaryReplay replay) {
            counts.put("failing pairs kept for the Haskell evaluator", replay.failing());
            counts.put("failing pairs with a tag outside a 64-bit word, which no Haskell run can have", replay.unreachable());
            print(test);
            replay.write();
        }

        void print(String test) {
            System.out.println("V3 " + test + " (seed " + SEED + ")");
            counts.forEach((key, value) -> System.out.println("V3   " + key + ": " + value));
            notes.forEach((key, value) -> System.out.println("V3   " + key + ": " + value));
        }

        @Override
        public String toString() {
            return counts + " " + notes;
        }
    }
}
