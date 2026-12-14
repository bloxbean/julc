package org.julclang.compiler.size;

import org.julclang.compiler.CompactReport;
import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.JulcCompiler;
import org.julclang.compiler.LibrarySource;
import org.julclang.compiler.LibrarySourceResolver;
import org.julclang.compiler.OptimizationLevel;
import org.julclang.compiler.uplc.compact.CompactPhase;
import org.julclang.core.flat.UplcFlatEncoder;
import org.julclang.stdlib.StdlibRegistry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR-079's corpus gate (V8), for the corpus that {@code adr/evidence/079/README.md} pins by commit and that is not in the
 * repository:
 * <pre>./gradlew :julc-compiler:compactCorpus -Padr079.corpus=&lt;dir&gt; [-Padr079.out=&lt;file.tsv&gt;]</pre>
 * Each validator is compiled at {@code PV11_SAFE}, at the compact level, and there with all of its rules off, which must give
 * {@code PV11_SAFE}'s bytes. The compact result must be eligible, no larger, and what its report says. The sizes are FLAT,
 * and CBOR wrapped once and twice, as a script is hashed and as a transaction carries it.
 */
@Tag("adr079-corpus")
class CompactCorpusTest {

    private static final Pattern VALIDATOR = Pattern.compile(
            "(?m)^@(Spending|Minting|Multi|Withdraw|Voting|Proposing|Certifying)Validator\\b");
    private static final Pattern CLASS = Pattern.compile("(?m)^\\s*(?:public\\s+|final\\s+)*class\\s+(\\w+)");

    private final Map<String, LibrarySource> classpath = LibrarySourceResolver.scanClasspathSources(
            CompactCorpusTest.class.getClassLoader(), path -> { });
    private final List<String> rows = new ArrayList<>();
    private final Map<String, int[]> totals = new TreeMap<>();

    @Test
    void theCorpus() throws IOException {
        Path corpus = Path.of(System.getProperty("adr079.corpus"));
        rows.add("set\tname\tsafe\tcompact\tsafe_cbor\tcompact_cbor\tsafe_cbor2\tcompact_cbor2\tsafe_nodes\tcompact_nodes\tsafe_ms\tcompact_ms");
        for (var set : List.of("counter", "jex", "cip113")) tree(set, corpus.resolve(set));
        for (var set : List.of("joust", "joustex")) {
            for (var dir : list(corpus.resolve(set))) {
                var libraries = new ArrayList<String>();
                for (var file : list(dir.resolve("libs"))) libraries.add(Files.readString(file));
                program(set, dir.getFileName().toString().replaceAll("-.*", ""), Files.readString(dir.resolve("validator.java")), libraries);
            }
        }
        totals.forEach((set, total) -> System.out.printf("%-9s %3d programs %7d -> %7d FLAT bytes (%.2f%%), smaller %d, larger 0%n",
                set, total[0], total[1], total[2], 100.0 * (total[2] - total[1]) / total[1], total[3]));
        assertEquals(133, totals.get("ALL")[0], "the pinned corpus");
        assertEquals(733_114, totals.get("ALL")[1], "the pinned corpus at PV11_SAFE");
        if (System.getProperty("adr079.out") != null) Files.write(Path.of(System.getProperty("adr079.out")), rows);
    }

    private void tree(String set, Path root) throws IOException {
        var sources = new ArrayList<String>();
        try (var files = Files.walk(root)) {
            for (var file : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) sources.add(Files.readString(file));
        }
        for (var source : sources) {
            if (!VALIDATOR.matcher(source).find()) continue;
            var name = CLASS.matcher(source);
            assertTrue(name.find());
            program(set, name.group(1), source, sources);
        }
    }

    private void program(String set, String name, String source, List<String> libraries) {
        Timed safe;
        try {
            safe = timed(source, libraries, OptimizationLevel.PV11_SAFE, false);
        } catch (CompilerException e) {
            // Ten of the sources use what this compiler does not accept, at any level; the count below is of the others.
            System.out.println("not compiled: " + set + "." + name + ": " + e.getMessage().lines().limit(2).toList());
            return;
        }
        var compact = timed(source, libraries, OptimizationLevel.PV11_COMPACT, false);
        var off = compile(source, libraries, OptimizationLevel.PV11_COMPACT, true);
        var label = set + "." + name;
        byte[] safeFlat = UplcFlatEncoder.encodeProgram(safe.result().program());
        byte[] compactFlat = UplcFlatEncoder.encodeProgram(compact.result().program());
        assertArrayEquals(safeFlat, UplcFlatEncoder.encodeProgram(off.program()), label);
        var report = compact.result().compactReport();
        assertEquals(null, report.ineligible(), label);
        assertTrue(compactFlat.length <= safeFlat.length, label);
        assertEquals(safeFlat.length, report.safe().flatBytes(), label);
        assertEquals(compactFlat.length, report.emitted() == CompactReport.Emitted.COMPACT ? report.compact().flatBytes()
                : report.safe().flatBytes(), label);
        rows.add(String.join("\t", set, name, "" + safeFlat.length, "" + compactFlat.length,
                "" + wrapped(safeFlat.length), "" + wrapped(compactFlat.length),
                "" + wrapped(wrapped(safeFlat.length)), "" + wrapped(wrapped(compactFlat.length)),
                "" + report.safe().nodes(), "" + (report.emitted() == CompactReport.Emitted.COMPACT ? report.compact().nodes()
                        : report.safe().nodes()), "" + safe.millis(), "" + compact.millis()));
        for (var total : List.of(set, "ALL")) {
            int[] sums = totals.computeIfAbsent(total, key -> new int[4]);
            sums[0]++;
            sums[1] += safeFlat.length;
            sums[2] += compactFlat.length;
            if (compactFlat.length < safeFlat.length) sums[3]++;
        }
    }

    private record Timed(CompileResult result, long millis) {
    }

    private Timed timed(String source, List<String> libraries, OptimizationLevel level, boolean off) {
        long start = System.nanoTime();
        var result = compile(source, libraries, level, off);
        return new Timed(result, (System.nanoTime() - start) / 1_000_000);
    }

    private CompileResult compile(String source, List<String> libraries, OptimizationLevel level, boolean off) {
        var pool = new LinkedHashMap<>(classpath);
        for (var library : libraries) {
            var found = LibrarySourceResolver.librarySource(library);
            if (found != null) pool.put(found.fqcn(), found);
        }
        var options = new CompilerOptions().setOptimizationLevel(level);
        if (off) CompactPhase.LEVEL_RULES.forEach(options::disableOptimizationRule);
        options.setJarLibrarySources(LibrarySourceResolver.jarSourceTexts(pool, classpath));
        var resolved = LibrarySourceResolver.resolveLibrarySources(source, pool).stream().map(LibrarySource::source).toList();
        var result = new JulcCompiler(StdlibRegistry.defaultRegistry(), options).compile(source, resolved);
        assertFalse(result.hasErrors(), () -> result.diagnostics().toString());
        return result;
    }

    /** The size of a CBOR byte string of {@code bytes} bytes. */
    private static int wrapped(int bytes) {
        return bytes + (bytes < 24 ? 1 : bytes < 256 ? 2 : bytes < 65_536 ? 3 : 5);
    }

    private static List<Path> list(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return files.sorted().toList();
        }
    }
}
