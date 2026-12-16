package org.julclang.e2e;

import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.Constant;
import org.julclang.core.DefaultFun;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatDecoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.OptimizationCostProfiles;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ADR-079 V3's complete-log gate: {@code :julc-e2e-tests:boundaryLogOnChainTest -Pe2e}.
 * <p>
 * "Every failing pair also runs on the Haskell evaluator with its complete log compared, old checker against new." The
 * pairs are those of {@code BoundaryOracleTest}, random and directed, by both routes, written by
 * {@code :julc-compiler:boundaryReplayExport} (see {@code BoundaryReplay} there for the format). Each is evaluated by
 * {@code cardano-cli}'s offline script-cost command (see {@link HaskellOfflineCost}): nothing is submitted, and the devnet
 * is only read. Required of every failing pair:
 * <ul>
 *   <li>both programs fail on Haskell, each named by its hash;</li>
 *   <li>the complete logs are equal, in order;</li>
 *   <li>the failing terms are equal, including on unknown tags;</li>
 *   <li>Haskell agrees with the Java VM's run of the old checker: an {@code error} is an {@code error}, and the log is the
 *       Java VM's traces, followed by one line where a builtin failed.</li>
 * </ul>
 * The number of pairs replayed is the number V3 produced: each test's file ends with its count, every expected file must
 * be there, and every record is replayed. The one exception is counted and has to add up: a pair with a constructor tag
 * outside a 64-bit word (V3's -1 and 2^64) is the input of no Haskell run, since CBOR cannot carry the tag and
 * {@code constrData} refuses it, which is probed here. Those pairs are the Java VM's alone. The accepting pairs of V3's cost fixtures are evaluated too: the compact
 * program may cost no more on Haskell, and costs exactly what the Java VM said.
 */
@Tag("boundary-log-onchain")
class BoundaryLogOnChainTest {
    static final String DIRECTORY = "julc.v3.replay.dir";
    private static final HexFormat HEX = HexFormat.of();

    /** The tests of {@code BoundaryOracleTest} that judge pairs: each must have written its file. */
    private static final Set<String> TESTS = Set.of("randomTypesThroughTheGenericBackend", "randomTypesThroughTheJavaRoute",
            "operandLimitsAndTagsAtEveryPosition", "operandLimitsAndTagsWhereTheCandidateIsEmitted",
            "theI4ExceptionIsJudgedByTheFirstFailureReached", "theOrderOfTwoMalformedRootsIsKept",
            "aFailureAnotherAlternativeRecoversFromAllowsNoException", "staticInitializersRunWhereTheyDidBesideMalformedRoots",
            "anUndeclaredDenseTagAfterATraceFailsAsToday", "permutedTagsAFixpointAndHandlersThatReadTheirRoots",
            "theReferenceTellsTypesApartByName", "anUndeclaredDenseTagAfterACallThatTracesFailsAsToday",
            "aCheckAnswersAsTodaysWhereverAProgramPutsIt",
            "acceptingRunsOverAWideSumAndUnreadFieldsCostNoMore");

    private record Failing(String old, String changed, boolean ledger, String datum, String redeemer, boolean caseAllowed,
                           boolean caseUsed, boolean javaError, List<String> javaTraces, String caseTag, String label) {}

    private record Accepting(String safe, String compact, String datum, String redeemer, long javaSafeCpu, long javaSafeMemory,
                             long javaCompactCpu, long javaCompactMemory, String label) {}

    private record Script(byte[] witness, String hash, String address) {}

    /** D3's failure at an undeclared dense tag on Haskell: the case's scrutinee, the tag, which selects no branch. */
    private static final Pattern CASE_ON_THE_TAG = Pattern.compile("\\(con integer -?[0-9]+\\)");

    private static final Pattern BUILTIN = Pattern.compile("\\(builtin [A-Za-z0-9]+\\)");

    @Test
    void everyFailingPairOfTheBoundaryOracleHasTheSameCompleteLogOnHaskell() throws Exception {
        String directory = System.getProperty(DIRECTORY);
        assertNotNull(directory, "run through :julc-e2e-tests:boundaryLogOnChainTest, which exports V3's pairs first");
        var failing = new ArrayList<Failing>();
        var accepting = new ArrayList<Accepting>();
        int produced = read(Path.of(directory), failing, accepting);
        // The count V3 produced is the count replayed: nothing is sampled, and nothing is left out but what no Haskell run
        // can have as its input, a constructor tag outside a 64-bit word, which is counted and probed below.
        assertEquals(produced, failing.size());
        int unreachable = (int) failing.stream().filter(pair -> !pair.ledger()).count();
        failing.removeIf(pair -> !pair.ledger());

        long started = System.nanoTime();
        try (var haskell = HaskellOfflineCost.open(System.getenv())) {
            var parameters = new ObjectMapper().readTree(haskell.protocolParameters());
            assertEquals(11, parameters.path("protocolVersion").path("major").asInt());
            var costs = parameters.path("costModels").path("PlutusV3");
            long[] expected = OptimizationCostProfiles.PLUTUS_V3_PV11_COSTS_V1.costModelParameters();
            assertEquals(expected.length, costs.size());
            for (int i = 0; i < expected.length; i++) assertEquals(expected[i], costs.get(i).asLong(), "cost model parameter " + i);

            var scripts = new LinkedHashMap<String, Script>();
            var evaluations = haskell.batch();
            for (var pair : failing)
                for (String program : List.of(pair.old(), pair.changed())) add(evaluations, scripts, program, pair.datum(), pair.redeemer());
            for (var pair : accepting)
                for (String program : List.of(pair.safe(), pair.compact())) add(evaluations, scripts, program, pair.datum(), pair.redeemer());
            // Why the pairs left out cannot run: constrData refuses the tags that CBOR cannot carry.
            var probes = new LinkedHashMap<String, String>();
            for (var tag : List.of(BigInteger.ONE.negate(), BigInteger.ONE.shiftLeft(64), BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE))) {
                var probe = new Program(1, 1, 0, Term.lam("ctx", Term.apply(Term.lam("data", Term.const_(Constant.unit())),
                        Term.apply(Term.apply(Term.builtin(DefaultFun.ConstrData), Term.const_(Constant.integer(tag))),
                                Term.apply(Term.builtin(DefaultFun.MkNilData), Term.const_(Constant.unit()))))));
                String flat = HEX.formatHex(UplcFlatEncoder.encodeProgram(probe));
                probes.put(tag.toString(), flat);
                add(evaluations, scripts, flat, "d87980", "d87980");
            }
            evaluations.run();
            var results = evaluations;
            for (var probe : probes.entrySet()) {
                var result = results.result(key(probe.getValue(), "d87980", "d87980"));
                boolean fits = probe.getKey().equals(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE).toString());
                System.out.printf("V3_LOG_GATE_PROBE constrData %s on Haskell: %s%n", probe.getKey(), result.exitCode() == 0 ? "builds it"
                        : CompactOnChainTest.parse(result.output()).cause().strip() + " " + CompactOnChainTest.parse(result.output()).log());
                assertEquals(fits, result.exitCode() == 0, "constrData " + probe.getKey() + ": " + brief(result.output()));
                if (!fits) {
                    assertTrue(CompactOnChainTest.parse(result.output()).cause().contains("(builtin constrData)"), brief(result.output()));
                    assertEquals(List.of(probe.getKey() + " is not within the bounds of Word64"), CompactOnChainTest.parse(result.output()).log());
                }
            }

            var counts = new TreeMap<String, Integer>();
            var causes = new TreeSet<String>();
            var problems = new ArrayList<String>();
            for (var pair : failing) {
                String problem = judge(pair, scripts, results, counts, causes);
                if (problem != null) problems.add(pair.label() + ": " + problem);
            }
            for (var pair : accepting) {
                long[] was = units(pair.label(), scripts.get(pair.safe()), results.result(key(pair.safe(), pair.datum(), pair.redeemer())));
                long[] is = units(pair.label(), scripts.get(pair.compact()), results.result(key(pair.compact(), pair.datum(), pair.redeemer())));
                System.out.printf("V3_LOG_GATE_BUDGET %s: PV11_SAFE cpu=%d mem=%d; compact cpu=%d mem=%d (Java VM: %d/%d and %d/%d)%n",
                        pair.label(), was[0], was[1], is[0], is[1], pair.javaSafeCpu(), pair.javaSafeMemory(), pair.javaCompactCpu(),
                        pair.javaCompactMemory());
                if (is[0] > was[0] || is[1] > was[1]) problems.add(pair.label() + ": the compact program costs more on Haskell");
                if (was[0] != pair.javaSafeCpu() || was[1] != pair.javaSafeMemory() || is[0] != pair.javaCompactCpu()
                        || is[1] != pair.javaCompactMemory()) problems.add(pair.label() + ": Haskell's budget is not the Java VM's");
                counts.merge("accepting pairs evaluated", 1, Integer::sum);
            }
            System.out.printf("V3_LOG_GATE failing pairs V3 produced=%d replayed=%d with a tag no Haskell run can have=%d evaluations=%d seconds=%d%n",
                    produced, counts.getOrDefault("failing pairs replayed", 0), unreachable, evaluations.size(), (System.nanoTime() - started) / 1_000_000_000L);
            counts.forEach((key, value) -> System.out.printf("V3_LOG_GATE   %s: %d%n", key, value));
            System.out.printf("V3_LOG_GATE   failing terms seen: %s%n", causes);
            assertTrue(problems.isEmpty(), problems.size() + " problems, the first: " + problems.stream().limit(5).toList());
            assertEquals(produced, counts.getOrDefault("failing pairs replayed", 0) + unreachable);
            assertTrue(unreachable * 5 < produced, "too many pairs cannot run on Haskell: " + unreachable + " of " + produced);
            assertEquals(accepting.size(), counts.getOrDefault("accepting pairs evaluated", 0));
            // Require coverage of builtin log lines and pairs with distinct programs.
            assertTrue(counts.getOrDefault("logs compared between two different programs", 0) > 500, counts.toString());
            assertTrue(counts.getOrDefault("logs with a builtin's failure line", 0) > 100, counts.toString());
            assertTrue(counts.getOrDefault("logs with a trace", 0) > 0, counts.toString());
        }
    }

    /** One failing pair: null if it is as required, or what is wrong. */
    private static String judge(Failing pair, Map<String, Script> scripts, HaskellOfflineCost.Batch results,
                                Map<String, Integer> counts, Set<String> causes) throws Exception {
        var reports = new ArrayList<CompactOnChainTest.Failure>();
        for (String program : pair.old().equals(pair.changed()) ? List.of(pair.old()) : List.of(pair.old(), pair.changed())) {
            var result = results.result(key(program, pair.datum(), pair.redeemer()));
            if (result.exitCode() == 0) return "accepted on Haskell: " + result.output();
            if (!result.output().contains("\nCaused by: ")) return "not a script failure: " + brief(result.output());
            var report = CompactOnChainTest.parse(result.output());
            if (!report.witness().equals(scripts.get(program).hash())) return "the failing script is " + report.witness();
            reports.add(report);
        }
        var was = reports.getFirst();
        var is = reports.getLast();
        String cause = was.cause().strip();
        var builtin = BUILTIN.matcher(cause);
        causes.add(builtin.find() ? builtin.group() : CASE_ON_THE_TAG.matcher(cause).matches() ? "(con integer _)" : cause.replaceAll("\\s+", " "));
        // Old checker against new: the complete log, and the failing term.
        if (!was.log().equals(is.log())) return "the logs differ: old " + was.log() + ", new " + is.log();
        if (!was.cause().equals(is.cause()))
            return "the failing terms differ: old " + cause + ", new " + is.cause().strip();
        if (pair.caseAllowed() || pair.caseUsed()) return "unexpected failure-text exception in Java replay";
        // Haskell against the Java VM's run of the old checker.
        if (pair.javaError() != cause.equals("(error)")) return "the Java VM failed " + (pair.javaError() ? "at error" : "in a builtin") + ", Haskell at " + cause;
        int extra = was.log().size() - pair.javaTraces().size();
        if (extra < 0 || extra > (pair.javaError() ? 0 : 1) || !was.log().subList(0, pair.javaTraces().size()).equals(pair.javaTraces()))
            return "the log " + was.log() + " is not the Java VM's traces " + pair.javaTraces() + (pair.javaError() ? "" : " and at most a builtin's line");
        count(counts, "failing pairs replayed");
        count(counts, reports.size() == 2 ? "logs compared between two different programs" : "pairs whose two programs are one (D3's candidate not emitted)");
        if (extra == 1) count(counts, "logs with a builtin's failure line");
        if (!pair.javaTraces().isEmpty()) count(counts, "logs with a trace");
        if (was.log().isEmpty()) count(counts, "logs that are empty");
        return null;
    }

    private static void count(Map<String, Integer> counts, String key) {
        counts.merge(key, 1, Integer::sum);
    }

    private static String brief(String output) {
        return output.length() > 400 ? output.substring(0, 400) + "..." : output;
    }

    /** CPU and memory of an accepting run, of the script expected. */
    private static long[] units(String label, Script script, HaskellOfflineCost.Result result) throws Exception {
        assertEquals(0, result.exitCode(), label + ": " + brief(result.output()));
        var costs = new ObjectMapper().readTree(result.output());
        assertEquals(1, costs.size(), label);
        assertEquals(script.hash(), costs.get(0).path("scriptHash").asText(), label);
        var units = costs.get(0).path("executionUnits");
        return new long[]{units.path("steps").asLong(), units.path("memory").asLong()};
    }

    // ---- reading V3's pairs ----

    /** Reads every test's file; returns the number of failing pairs the tests say they produced. */
    private static int read(Path directory, List<Failing> failing, List<Accepting> accepting) throws Exception {
        var found = new TreeSet<String>();
        try (var files = Files.list(directory)) {
            files.filter(f -> f.getFileName().toString().endsWith(".v3")).forEach(f -> found.add(f.getFileName().toString().replace(".v3", "")));
        }
        assertEquals(new TreeSet<>(TESTS), found, "the files of V3's tests in " + directory);
        int produced = 0;
        for (String test : found) {
            var programs = new LinkedHashMap<String, String>();
            int before = failing.size(), acceptingBefore = accepting.size();
            boolean ended = false;
            for (String line : Files.readAllLines(directory.resolve(test + ".v3"), StandardCharsets.UTF_8)) {
                String[] f = line.split("\t", -1);
                assertFalse(ended, test + ": a record after the end");
                switch (f[0]) {
                    case "P" -> programs.put(f[1], f[2]);
                    case "F" -> failing.add(new Failing(program(programs, f[1]), program(programs, f[2]), mode(f[3]), f[4], f[5],
                            f[6].equals("1"), f[7].equals("1"), f[8].equals("E"), traces(f[9]), f[10], f[11]));
                    case "A" -> accepting.add(new Accepting(program(programs, f[1]), program(programs, f[2]), f[3], f[4],
                            Long.parseLong(f[5]), Long.parseLong(f[6]), Long.parseLong(f[7]), Long.parseLong(f[8]), f[9]));
                    case "END" -> {
                        assertEquals(Integer.parseInt(f[1]), failing.size() - before, test + ": failing pairs written");
                        assertEquals(Integer.parseInt(f[2]), accepting.size() - acceptingBefore, test + ": accepting pairs written");
                        produced += Integer.parseInt(f[1]);
                        ended = true;
                    }
                    default -> fail(test + ": " + f[0]);
                }
            }
            assertTrue(ended, test + ": the file is cut short");
            System.out.printf("V3_LOG_GATE_INPUT %s failing=%d accepting=%d%n", test, failing.size() - before, accepting.size() - acceptingBefore);
        }
        return produced;
    }

    private static boolean mode(String mode) {
        assertTrue(mode.equals("L") || mode.equals("U"), mode);
        return mode.equals("L");
    }

    private static String program(Map<String, String> programs, String id) {
        return java.util.Objects.requireNonNull(programs.get(id), id);
    }

    private static List<String> traces(String field) {
        if (field.equals("-")) return List.of();
        var traces = new ArrayList<String>();
        for (String trace : field.split(",")) traces.add(trace.equals("00") ? "" : new String(HEX.parseHex(trace), StandardCharsets.UTF_8));
        return traces;
    }

    // ---- a transaction that spends one made-up output of the script ----

    /** Short: thousands of keys of whole programs and data would not fit in memory. */
    private static String key(String program, String datum, String redeemer) {
        return HEX.formatHex(Blake2bUtil.blake2bHash256((program + "|" + datum + "|" + redeemer).getBytes(StandardCharsets.US_ASCII)));
    }

    private static void add(HaskellOfflineCost.Batch evaluations, Map<String, Script> scripts, String program,
                            String datum, String redeemer) throws Exception {
        String key = key(program, datum, redeemer);
        if (evaluations.contains(key)) return;
        Script script = scripts.computeIfAbsent(program, BoundaryLogOnChainTest::script);
        byte[] datumBytes = HEX.parseHex(datum);
        byte[] input = new byte[32];
        input[0] = 1;
        var body = new ByteArrayOutputStream();
        head(body, 5, 3);
        // inputs: the made-up output
        head(body, 0, 0);
        head(body, 4, 1);
        head(body, 4, 2);
        bytes(body, input);
        head(body, 0, 0);
        // outputs: one, to a key address
        head(body, 0, 1);
        head(body, 4, 1);
        head(body, 4, 2);
        byte[] address = new byte[29];
        address[0] = 0x60;
        bytes(body, address);
        head(body, 0, 1_000_000);
        // fee
        head(body, 0, 2);
        head(body, 0, 200_000);
        var witnesses = new ByteArrayOutputStream();
        head(witnesses, 5, 3);
        head(witnesses, 0, 7);
        head(witnesses, 4, 1);
        witnesses.writeBytes(script.witness());
        head(witnesses, 0, 4);
        head(witnesses, 4, 1);
        witnesses.writeBytes(datumBytes);
        head(witnesses, 0, 5);
        head(witnesses, 4, 1);
        head(witnesses, 4, 4);
        head(witnesses, 0, 0);
        head(witnesses, 0, 0);
        witnesses.writeBytes(HEX.parseHex(redeemer));
        head(witnesses, 4, 2);
        head(witnesses, 0, 1_000_000);
        head(witnesses, 0, 1_000_000_000);
        var transaction = new ByteArrayOutputStream();
        head(transaction, 4, 4);
        transaction.writeBytes(body.toByteArray());
        transaction.writeBytes(witnesses.toByteArray());
        transaction.write(0xf5);
        transaction.write(0xf6);
        String envelope = "{\"type\":\"Tx ConwayEra\",\"description\":\"JuLC V3\",\"cborHex\":\"" + HEX.formatHex(transaction.toByteArray()) + "\"}";
        String utxo = "{\"" + HEX.formatHex(input) + "#0\":{\"address\":\"" + script.address() + "\",\"value\":{\"lovelace\":5000000},"
                + "\"datumhash\":\"" + HEX.formatHex(Blake2bUtil.blake2bHash256(datumBytes)) + "\",\"datum\":null,\"inlineDatum\":null,"
                + "\"inlineDatumRaw\":null,\"referenceScript\":null}}";
        evaluations.add(key, envelope, utxo);
    }

    /** The script of a program's FLAT bytes, which must decode and encode to themselves. */
    private static Script script(String flatHex) {
        byte[] flat = HEX.parseHex(flatHex);
        var program = UplcFlatDecoder.decodeProgram(flat);
        assertArrayEquals(flat, UplcFlatEncoder.encodeProgram(program));
        var script = JulcScriptAdapter.fromProgram(program);
        return new Script(HEX.parseHex(script.getCborHex()), JulcScriptAdapter.scriptHash(program),
                AddressProvider.getEntAddress(script, Networks.testnet()).toBech32());
    }

    private static void head(ByteArrayOutputStream out, int major, long value) {
        int m = major << 5;
        if (value < 24) out.write(m | (int) value);
        else if (value < 0x100) {
            out.write(m | 24);
            out.write((int) value);
        } else if (value < 0x10000) {
            out.write(m | 25);
            out.write((int) (value >> 8));
            out.write((int) value);
        } else if (value < 0x100000000L) {
            out.write(m | 26);
            for (int shift = 24; shift >= 0; shift -= 8) out.write((int) (value >> shift));
        } else {
            out.write(m | 27);
            for (int shift = 56; shift >= 0; shift -= 8) out.write((int) (value >> shift));
        }
    }

    private static void bytes(ByteArrayOutputStream out, byte[] value) {
        head(out, 2, value.length);
        out.writeBytes(value);
    }
}
