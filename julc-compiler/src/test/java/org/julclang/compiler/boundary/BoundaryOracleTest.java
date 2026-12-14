package org.julclang.compiler.boundary;

import org.julclang.compiler.CompilerException;
import org.julclang.compiler.boundary.BoundaryReference.Decision;
import org.julclang.compiler.boundary.BoundaryReference.Verdict;
import org.julclang.compiler.boundary.BoundaryRoutes.Compiled;
import org.julclang.compiler.boundary.BoundaryRoutes.Kind;
import org.julclang.compiler.boundary.BoundaryRoutes.Outcome;
import org.julclang.compiler.boundary.BoundarySchemas.Profile;
import org.julclang.compiler.boundary.BoundarySchemas.RootKind;
import org.julclang.compiler.boundary.BoundarySchemas.Schema;
import org.julclang.compiler.pir.PirType;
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
 * level with every rule but D3's {@code pv11.o18.boundary-functions} switched off (b), and a plain Java decoder written
 * from verification ADR-015 and the PV11 operand limits (c, {@link BoundaryReference}).
 * <p>
 * Required of every datum and redeemer pair: (a) and (b) give the same outcome, traces and Java VM failure text (I1, I2,
 * I4, with I4's one exception), and both accept exactly what (c) accepts (I8). Until D3 exists (b) is (a)'s program, and
 * the comparison is then of today's checker with the decoder. The self-tests show that the same comparison catches each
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
            compare("generic seed " + i, schema, safe, compact, random, stats);
        }
        stats.print("randomTypesThroughTheGenericBackend");
        assertTrue(stats.get("reference ACCEPT") > 500 && stats.get("reference REJECT") > 500, stats.toString());
        assertTrue(stats.get("reference UNSPECIFIED") > 0, "no duplicate-tag value without an answer was drawn");
        for (var needed : List.of("recursive schemas", "schemas with sparse tags", "schemas with duplicate tags",
                "schemas with a dense sum of 5 or more", "schemas with a record of 8 or more fields"))
            assertTrue(stats.get(needed) > 5, needed + ": " + stats);
    }

    @Test
    void randomTypesThroughTheJavaRoute() {
        var stats = new Stats();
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
            compare("java seed " + i, schema, safe, compact, random, stats);
            // The same types through the generic backend: its checker must agree with the decoder as well.
            Compiled generic = BoundaryRoutes.genericRoute(schema, BoundaryRoutes.safe());
            compare("java seed " + i + " by the generic backend", schema, generic, generic, random, new Stats());
        }
        stats.print("randomTypesThroughTheJavaRoute");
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

    private static void compare(String what, Schema schema, Compiled safe, Compiled compact, Random random, Stats stats) {
        if (compact.boundaryFunctionsApplied()) stats.add("programs where " + BoundaryRoutes.BOUNDARY_FUNCTIONS_RULE + " applied");
        if (!compact.program().equals(safe.program())) stats.add("programs whose compact form differs");
        for (var c : cases(schema, random, stats)) {
            Decision reference = BoundaryRoutes.reference(schema, c.datum(), c.redeemer());
            Outcome old = BoundaryRoutes.run(safe.program(), c.datum(), c.redeemer());
            Outcome changed = compact.program().equals(safe.program()) ? old
                    : BoundaryRoutes.run(compact.program(), c.datum(), c.redeemer());
            var judgement = BoundaryRoutes.judge(old, changed, reference);
            if (!judgement.ok())
                fail(what + ", " + c.label() + ": " + judgement.problem() + "\n  reference " + reference + "\n  datum type "
                        + schema.datum() + "\n  redeemer type " + schema.redeemer() + "\n  named " + schema.named()
                        + "\n  datum " + shortly(c.datum()) + "\n  redeemer " + shortly(c.redeemer()));
            stats.add("cases");
            stats.add("reference " + reference.verdict());
            if (reference.verdict() == Verdict.UNSPECIFIED)
                stats.add("reference UNSPECIFIED, today's checker " + (old.kind() == Kind.ACCEPT ? "accepts" : "rejects"));
            if (judgement.usedCaseException()) stats.add("failure texts differing as I4 allows");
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
                Decision reference = BoundaryRoutes.reference(schema, d.datum(), d.redeemer());
                assertEquals(d.accepted() ? Verdict.ACCEPT : Verdict.REJECT, reference.verdict(), "reference decoder: " + d.what());
                Outcome old = BoundaryRoutes.run(compiled[0].program(), d.datum(), d.redeemer());
                Outcome changed = BoundaryRoutes.run(compiled[1].program(), d.datum(), d.redeemer());
                var judgement = BoundaryRoutes.judge(old, changed, reference);
                assertTrue(judgement.ok(), route + ", " + d.what() + ": " + judgement.problem());
                stats.add("cases " + route);
                stats.add(d.accepted() ? "accepted" : "rejected");
                if (judgement.usedCaseException()) stats.add("failure texts differing as I4 allows");
            }
        }
        stats.print("operandLimitsAndTagsAtEveryPosition");
    }

    // ---- I8: where the checks run ----

    private static final PirType.RecordType LEFT = new PirType.RecordType("Left", List.of(new PirType.Field("n", INT)));
    private static final PirType.RecordType RIGHT = new PirType.RecordType("Right", List.of(new PirType.Field("b", BYTES)));

    /**
     * Two malformed roots whose failures can be told apart: which fails first is today's, at both checkers. A Java
     * validator checks its redeemer record first; the generic backend checks the datum first (ADR-079 I8). Beside a
     * primitive root, the order pinned is the one observed today.
     */
    @Test
    void theOrderOfTwoMalformedRootsIsKept() {
        var stats = new Stats();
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
                        "datum", "datum"));
        for (var roots : all) {
            var schemaNamed = new LinkedHashMap<>(named);
            schemaNamed.put("Action", ACTION);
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
                    var judgement = BoundaryRoutes.judge(old, changed, BoundaryRoutes.reference(schema, pair[0], pair[1]));
                    assertTrue(judgement.ok(), route + ", " + roots.what() + ": " + judgement.problem());
                    outcomes.add(old);
                    stats.add("cases");
                }
                Outcome datumAlone = outcomes.get(0), redeemerAlone = outcomes.get(1), both = outcomes.get(2);
                assertNotEquals(datumAlone.text(), redeemerAlone.text(), route + ", " + roots.what() + ": the failures are not distinguishable");
                String first = both.text().equals(datumAlone.text()) ? "datum" : both.text().equals(redeemerAlone.text()) ? "redeemer" : "neither: " + both.text();
                stats.note(route + ", " + roots.what(), first + " first (\"" + both.text() + "\")");
                assertEquals(route.equals("java") ? roots.javaFirst() : roots.genericFirst(), first, route + ", " + roots.what());
            }
        }
        stats.print("theOrderOfTwoMalformedRootsIsKept");
    }

    private static final String JAVA_RECORD_BESIDE_PRIMITIVE = "redeemer";
    private static final String JAVA_PRIMITIVE_BESIDE_RECORD = "datum";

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
                var judgement = BoundaryRoutes.judge(old, changed, BoundaryRoutes.reference(schema, c.datum(), c.redeemer()));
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
