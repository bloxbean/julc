package org.julclang.compiler.boundary;

import org.julclang.compiler.boundary.BoundaryReference.Decision;
import org.julclang.compiler.boundary.BoundaryRoutes.Judgement;
import org.julclang.compiler.boundary.BoundaryRoutes.Kind;
import org.julclang.compiler.boundary.BoundaryRoutes.Outcome;
import org.julclang.compiler.boundary.BoundaryRoutes.Route;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.cbor.PlutusDataCborEncoder;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.vm.ExBudget;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The pairs of one test of ADR-079's boundary oracle (V3), kept for the Haskell evaluator: V3 asks that every failing pair
 * also run there, old checker against new, with its complete log compared. The Java VM does not show the ledger's log
 * line of a failing builtin; {@code :julc-e2e-tests:boundaryLogOnChainTest} replays what is written here and compares it.
 * <p>
 * Every failing pair a test judges is counted, always. With the system property {@value #DIRECTORY} set, the test also
 * writes {@code <test>.v3} there, one line a record, tab separated:
 * <pre>
 * P  id  FLAT (hex)                                                     a program
 * F  old  new  mode  datum  redeemer  i4-allowed  i4-used  java-cause  traces  case-tag  label    a failing pair
 * A  safe  compact  datum  redeemer  cpu  memory  cpu  memory  label                    an accepting pair, with the Java VM's budgets
 * END  failing  accepting                                               the counts, which the reader checks
 * </pre>
 * {@code mode} is {@code L} where the ledger can carry the pair: the datum and the redeemer are {@code Data} in CBOR, and
 * the replay spends an output with that datum by that redeemer. It is {@code U} where no Haskell run can have that input:
 * plutus decodes a constructor tag as a 64-bit word, and {@code constrData} refuses an integer that does not fit one (the
 * Java VM does as well: "ConstrData: integer does not fit in Word64"; the replay probes Haskell for it). A tag of -1 or
 * 2^64 therefore reaches a script from no transaction and can be built by none. Such pairs are V3's on the Java VM
 * alone; they are written without data and counted apart, never dropped silently.
 */
final class BoundaryReplay {
    static final String DIRECTORY = "julc.v3.replay.dir";
    private static final HexFormat HEX = HexFormat.of();

    private final String test;
    private final boolean writing = System.getProperty(DIRECTORY) != null;
    private final Map<String, Integer> programs = new LinkedHashMap<>();
    private final List<String> lines = new ArrayList<>();
    private int failing;
    private int accepting;
    private int unreachable;

    BoundaryReplay(String test) {
        this.test = test;
    }

    int failing() {
        return failing;
    }

    /** The failing pairs whose input no Haskell run can have. */
    int unreachable() {
        return unreachable;
    }

    /** A judged pair: kept if the old checker's run failed. A pair the oracle does not pass is the test's to fail, not this. */
    void judged(String label, Route route, Program old, Program changed, PlutusData datum, PlutusData redeemer,
                Outcome oldOutcome, Decision reference, Judgement judgement) {
        if (oldOutcome.kind() != Kind.FAIL) return;
        failing++;
        boolean ledger = ledgerCanCarry(datum) && ledgerCanCarry(redeemer);
        if (!ledger) unreachable++;
        if (!writing) return;
        lines.add(String.join("\t", "F", id(old), id(changed), ledger ? "L" : "U", ledger ? hex(datum) : "-", ledger ? hex(redeemer) : "-",
                judgement.caseAllowed() ? "1" : "0", judgement.usedCaseException() ? "1" : "0",
                BoundaryRoutes.isPlainError(oldOutcome.text()) ? "E" : "B", traces(oldOutcome.traces()),
                judgement.caseAllowed() ? reference.tag().toString() : "-",
                test + ": " + route + ", " + clean(label)));
    }

    /** An accepting pair at two levels, with the Java VM's budgets. */
    void accepted(String label, Program safe, Program compact, PlutusData datum, PlutusData redeemer, ExBudget was, ExBudget is) {
        if (!ledgerCanCarry(datum) || !ledgerCanCarry(redeemer)) throw new IllegalArgumentException(label);
        accepting++;
        if (!writing) return;
        lines.add(String.join("\t", "A", id(safe), id(compact), hex(datum), hex(redeemer), String.valueOf(was.cpuSteps()),
                String.valueOf(was.memoryUnits()), String.valueOf(is.cpuSteps()), String.valueOf(is.memoryUnits()),
                test + ": " + clean(label)));
    }

    /** Writes the file, if asked to. Call once, at the end of the test, after its own assertions. */
    void write() {
        if (!writing) return;
        var all = new ArrayList<String>();
        programs.forEach((flat, id) -> all.add("P\t" + id + "\t" + flat));
        all.addAll(lines);
        all.add("END\t" + failing + "\t" + accepting);
        try {
            Path directory = Path.of(System.getProperty(DIRECTORY));
            Files.createDirectories(directory);
            Files.write(directory.resolve(test + ".v3"), all, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String id(Program program) {
        String flat = HEX.formatHex(UplcFlatEncoder.encodeProgram(program));
        return String.valueOf(programs.computeIfAbsent(flat, _ -> programs.size()));
    }

    private static String hex(PlutusData data) {
        return HEX.formatHex(PlutusDataCborEncoder.encode(data));
    }

    private static String traces(List<String> traces) {
        if (traces.isEmpty()) return "-";
        return String.join(",", traces.stream().map(t -> t.isEmpty() ? "00" : HEX.formatHex(t.getBytes(StandardCharsets.UTF_8))).toList());
    }

    private static String clean(String label) {
        return label.replaceAll("\\s+", " ");
    }

    /** Whether every constructor tag is a 64-bit word, as plutus decodes it from CBOR (tags 121-127, 1280-1400 and 102). */
    static boolean ledgerCanCarry(PlutusData data) {
        return switch (data) {
            case PlutusData.ConstrData c -> c.constructorTag().signum() >= 0 && c.constructorTag().bitLength() <= 64
                    && c.fields().stream().allMatch(BoundaryReplay::ledgerCanCarry);
            case PlutusData.ListData l -> l.items().stream().allMatch(BoundaryReplay::ledgerCanCarry);
            case PlutusData.MapData m -> m.entries().stream().allMatch(e -> ledgerCanCarry(e.key()) && ledgerCanCarry(e.value()));
            default -> true;
        };
    }
}
