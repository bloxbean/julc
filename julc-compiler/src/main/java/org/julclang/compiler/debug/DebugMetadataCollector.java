package org.julclang.compiler.debug;

import org.julclang.compiler.CompileResult;
import org.julclang.compiler.CompilerException;
import org.julclang.compiler.CompilerOptions;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.compiler.pir.PirType;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.debug.DebugMetadata;
import org.julclang.core.source.SourceLocation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.julclang.core.debug.DebugMetadata.Availability.AVAILABLE;

/**
 * Compiler-owned declaration identities and final UPLC environment-slot proof.
 * <p>
 * The frontend scans its trees into declarations ({@code JavacDebugScan}, through {@link #forSources} and
 * {@link Declarations}). A declaration is keyed by the identity of the javac element it holds for it, and {@link #associate}
 * takes the same key where the frontend builds the declaration's binder, so provenance keys on PIR node identity and no name is read afterwards.
 */
public final class DebugMetadataCollector {
    /** A source the metadata names. */
    public record SourceText(String id, String uri, String content) {}

    private static final List<DebugMetadata.Layout> LAYOUTS = List.of(
            new DebugMetadata.Layout("layout:integer", DebugMetadata.LayoutKind.INTEGER, List.of()),
            new DebugMetadata.Layout("layout:bytes", DebugMetadata.LayoutKind.BYTE_STRING, List.of()),
            new DebugMetadata.Layout("layout:string", DebugMetadata.LayoutKind.STRING, List.of()),
            new DebugMetadata.Layout("layout:boolean", DebugMetadata.LayoutKind.BOOLEAN, List.of()),
            new DebugMetadata.Layout("layout:unit", DebugMetadata.LayoutKind.UNIT, List.of()),
            new DebugMetadata.Layout("layout:data", DebugMetadata.LayoutKind.RAW_DATA, List.of()),
            new DebugMetadata.Layout("layout:opaque", DebugMetadata.LayoutKind.OPAQUE, List.of()));

    private static final class BindingDraft {
        final String id;
        final String name;
        final DebugMetadata.SourceRange range;
        final String scopeId;
        final DebugMetadata.BindingKind kind;
        final String declaredSpelling;
        final boolean materializable;
        String typeId;
        String unavailableReason;

        BindingDraft(String id, String name, DebugMetadata.SourceRange range, String scopeId,
                     DebugMetadata.BindingKind kind, String declaredSpelling, boolean materializable) {
            this.id = id;
            this.name = name;
            this.range = range;
            this.scopeId = scopeId;
            this.kind = kind;
            this.declaredSpelling = declaredSpelling;
            this.materializable = materializable;
            this.unavailableReason = materializable ? null
                    : "reassignment/loop lowering is not identity-proven";
            this.typeId = typeId(declaredSpelling);
        }

        DebugMetadata.Binding build() {
            return new DebugMetadata.Binding(id, name, range, scopeId, kind, declaredSpelling, typeId);
        }
    }

    private final List<DebugMetadata.Source> sources = new ArrayList<>();
    private final List<DebugMetadata.Scope> scopes = new ArrayList<>();
    private final IdentityHashMap<Object, BindingDraft> bindingsByNode = new IdentityHashMap<>();
    private final LinkedHashMap<String, BindingDraft> bindings = new LinkedHashMap<>();
    private final LinkedHashMap<String, DebugMetadata.TypeInfo> types = new LinkedHashMap<>();
    private final IdentityHashMap<Object, String> scopeIds = new IdentityHashMap<>();
    private final List<SourceText> texts = new ArrayList<>();
    private final PirDebugProvenance provenance = new PirDebugProvenance();

    private DebugMetadataCollector() {
    }

    /**
     * A collector of {@code sources}, whose declarations a frontend's scan gives through {@link Declarations}; the scan
     * runs before any binder is built.
     */
    public static DebugMetadataCollector forSources(List<SourceText> sources, Consumer<Declarations> scan) {
        var collector = new DebugMetadataCollector();
        sources.forEach(collector::addSource);
        scan.accept(collector.new Declarations());
        if (collector.scopes.isEmpty()) throw new CompilerException("Java debug metadata found no method scopes");
        return collector;
    }

    private void addSource(SourceText source) {
        Objects.requireNonNull(source.content());
        texts.add(source);
        sources.add(new DebugMetadata.Source(source.id(), source.uri(),
                DebugMetadata.sha256(source.content().getBytes(StandardCharsets.UTF_8)), source.content(),
                lineStarts(source.content())));
    }

    /**
     * What a scan declares: scopes and bindings, each keyed by the identity of the frontend's own object for it. Ids and
     * kinds follow the scheme the debug metadata has always had, so a declaration keeps its name.
     */
    public final class Declarations {
        private Declarations() {
        }

        /** The scope of {@code owner} if one was declared, or null. */
        public String scopeOf(Object owner) {
            return scopeIds.get(owner);
        }

        /** Declares the scope of {@code owner}, once, and returns its id. */
        public String scope(Object owner, String id, String parentId, String sourceId, DebugMetadata.SourceRange range,
                            DebugMetadata.ScopeKind kind, String ownerId) {
            String existing = scopeIds.get(owner);
            if (existing != null) return existing;
            scopes.add(new DebugMetadata.Scope(id, parentId, sourceId, range, kind, ownerId));
            scopeIds.put(owner, id);
            return id;
        }

        /** Declares the binding of {@code declaration}, once. */
        public void binding(Object declaration, String id, String name, DebugMetadata.SourceRange range, String scopeId,
                            DebugMetadata.BindingKind kind, String spelling, boolean materializable) {
            if (bindingsByNode.containsKey(declaration)) return;
            var draft = new BindingDraft("binding:" + id, name, range, scopeId, kind, spelling, materializable);
            bindingsByNode.put(declaration, draft);
            bindings.put(draft.id, draft);
            types.putIfAbsent(draft.typeId, new DebugMetadata.TypeInfo(draft.typeId, spelling));
        }
    }

    public PirDebugProvenance provenance() {
        return provenance;
    }

    /** Record a deliberately unsupported declaration lowering without inventing a binder. */
    public void markUnsupported(Object declaration, String reason) {
        BindingDraft draft = bindingsByNode.get(declaration);
        if (draft != null && draft.unavailableReason == null) draft.unavailableReason = reason;
    }

    /** Associate a Java declaration with the exact PIR binder created for it. */
    public void associate(Object declaration, PirTerm binder, PirType physicalType) {
        BindingDraft draft = bindingsByNode.get(declaration);
        if (draft == null || !draft.materializable) return;
        String display = displayType(physicalType);
        draft.typeId = typeId(display);
        types.putIfAbsent(draft.typeId, new DebugMetadata.TypeInfo(draft.typeId, display));
        provenance.associate(binder, new PirDebugProvenance.Association(
                draft.id, draft.name, draft.scopeId, draft.typeId, layoutId(physicalType)));
    }

    public DebugMetadata finish(CompileResult result, CompilerOptions options,
                                Map<Term.Lam, PirDebugProvenance.Association> emittedBinders,
                                Map<Term, SourceLocation> exactPositions) {
        Program program = result.program();
        String flatDigest = DebugMetadata.flatSha256(program);
        var artifact = new DebugMetadata.Artifact(
                "julc-" + result.optimizationReport().compilerVersion(),
                result.target().profileId(),
                optionsString(options),
                result.optimizationReport().toString(),
                flatDigest, flatDigest, program.versionString(), DebugMetadata.TRAVERSAL,
                DebugMetadata.occurrences(program.term()).size(), sourceManifestDigest(), List.of());

        var lowered = new ArrayList<DebugMetadata.LoweredBinding>();
        var points = new ArrayList<DebugMetadata.SuspensionPoint>();
        provenance.unavailableReasons().forEach((bindingId, reason) -> {
            BindingDraft draft = bindings.get(bindingId);
            if (draft != null && draft.unavailableReason == null) draft.unavailableReason = reason;
        });
        var emittedSourceBindings = emittedBinders.values().stream()
                .map(PirDebugProvenance.Association::bindingId).collect(Collectors.toSet());
        bindings.values().stream()
                .filter(binding -> binding.unavailableReason == null && !emittedSourceBindings.contains(binding.id))
                .forEach(binding -> binding.unavailableReason =
                        "declaration was not materialized by a proven final binder lowering");
        var occurrence = new int[]{0};
        walk(program.term(), emittedBinders, exactPositions, lowered, points, occurrence);

        var metadata = new DebugMetadata(DebugMetadata.FORMAT, DebugMetadata.MAJOR, DebugMetadata.MINOR,
                List.of("anchored-lambda-occurrences-v1", "exact-environment-slots-v1",
                        "scalar-values-v1", "raw-data-v1"), artifact,
                sources, scopes, bindings.values().stream().map(BindingDraft::build).toList(),
                List.copyOf(types.values()), LAYOUTS, lowered, points);
        metadata.validateArtifact(program);
        return metadata;
    }

    private record LexicalBinder(String id, PirDebugProvenance.Association association) {}

    /** A term still to visit, with the binders in scope at it, innermost first. */
    private record Pending(Term term, List<LexicalBinder> lexical) {}

    /**
     * Records a suspension point for every term of {@code root}, and a lowered binding for every lambda, in pre-order,
     * children left to right. The terms still to visit are kept on a heap stack, so a term of any depth needs a bounded
     * amount of Java stack (issue #327). Package-private for its depth test.
     */
    void walk(Term root,
                      Map<Term.Lam, PirDebugProvenance.Association> emittedBinders,
                      Map<Term, SourceLocation> exactPositions,
                      List<DebugMetadata.LoweredBinding> lowered,
                      List<DebugMetadata.SuspensionPoint> points, int[] occurrence) {
        var pending = new ArrayDeque<Pending>();
        pending.push(new Pending(root, List.of()));
        while (!pending.isEmpty()) {
            var next = pending.pop();
            var term = next.term();
            var inner = visit(term, next.lexical(), emittedBinders, exactPositions, lowered, points, occurrence);
            var children = switch (term) {
                case Term.Lam lambda -> List.of(lambda.body());
                case Term.Apply value -> List.of(value.function(), value.argument());
                case Term.Force value -> List.of(value.term());
                case Term.Delay value -> List.of(value.term());
                case Term.Constr value -> value.fields();
                case Term.Case value -> {
                    var all = new ArrayList<Term>(value.branches().size() + 1);
                    all.add(value.scrutinee());
                    all.addAll(value.branches());
                    yield all;
                }
                default -> List.<Term>of();
            };
            for (int i = children.size() - 1; i >= 0; i--) pending.push(new Pending(children.get(i), inner));
        }
    }

    /** Records {@code term}'s suspension point, and its lowered binding if it is a lambda; returns its children's scope. */
    private List<LexicalBinder> visit(Term term, List<LexicalBinder> lexical,
                                      Map<Term.Lam, PirDebugProvenance.Association> emittedBinders,
                                      Map<Term, SourceLocation> exactPositions,
                                      List<DebugMetadata.LoweredBinding> lowered,
                                      List<DebugMetadata.SuspensionPoint> points, int[] occurrence) {
        int id = occurrence[0]++;
        SourceLocation position = exactPositions.get(term);
        var context = position == null ? DebugMetadata.SourceContext.GENERATED : DebugMetadata.SourceContext.EXACT;
        DebugMetadata.SourceRange range = position == null ? null : range(position);
        String sourceId = range == null ? null : range.sourceId();

        var expected = lexical.stream().map(LexicalBinder::id).toList();
        var visible = new ArrayList<DebugMetadata.VisibleBinding>();
        var seenNames = new LinkedHashSet<String>();
        var visibleIds = new LinkedHashSet<String>();
        var scopeChain = new ArrayList<String>();
        for (int index = 0; index < lexical.size(); index++) {
            var association = lexical.get(index).association();
            if (association == null) continue;
            boolean shadowed = !seenNames.add(association.sourceName());
            if (!scopeChain.contains(association.scopeId())) scopeChain.add(association.scopeId());
            visible.add(new DebugMetadata.VisibleBinding(association.bindingId(), AVAILABLE,
                    new DebugMetadata.EnvironmentSlot(index + 1, lexical.get(index).id(), association.layoutId()),
                    null, shadowed));
            visibleIds.add(association.bindingId());
        }
        if (range != null) {
            bindings.values().stream()
                    .filter(binding -> binding.unavailableReason != null && !visibleIds.contains(binding.id))
                    .filter(binding -> isLexicallyVisible(binding, range))
                    .sorted(Comparator
                            .comparingInt((BindingDraft binding) -> scopeSpan(binding.scopeId))
                            .thenComparing((BindingDraft binding) -> -binding.range.startUtf16()))
                    .forEach(binding -> {
                        boolean shadowed = !seenNames.add(binding.name);
                        if (!scopeChain.contains(binding.scopeId)) scopeChain.add(binding.scopeId);
                        visible.add(new DebugMetadata.VisibleBinding(binding.id,
                                DebugMetadata.Availability.UNSUPPORTED_LOWERING, null,
                                binding.unavailableReason, shadowed));
                    });
        }
        points.add(new DebugMetadata.SuspensionPoint(id, DebugMetadata.termKind(term), context, sourceId, range,
                scopeChain, expected, visible, position == null ? "generated or unmapped term" : null));

        if (term instanceof Term.Lam lambda) {
            var association = emittedBinders.get(lambda);
            String loweredId = association == null ? "lowered:generated:" + id
                    : "lowered:" + association.bindingId() + ":" + id;
            lowered.add(new DebugMetadata.LoweredBinding(loweredId,
                    association == null ? null : association.bindingId(),
                    association == null ? "generated" : "source-binder",
                    association == null ? "layout:opaque" : association.layoutId(), id));
            var inner = new ArrayList<LexicalBinder>(lexical.size() + 1);
            inner.add(new LexicalBinder(loweredId, association));
            inner.addAll(lexical);
            return List.copyOf(inner);
        }
        return lexical;
    }

    private DebugMetadata.SourceRange range(SourceLocation location) {
        if (location.fileName() == null) return null;
        List<SourceText> matches = texts.stream()
                .filter(value -> location.fileName() != null && (value.uri().equals(location.fileName())
                        || value.uri().endsWith("/" + location.fileName())
                        || value.uri().endsWith("\\" + location.fileName())))
                .toList();
        // A missing or non-unique source identity is unmapped. Choosing the first source would
        // manufacture an exact-looking Java location for a different compilation unit.
        if (matches.size() != 1) return null;
        SourceText input = matches.getFirst();
        int start = offset(input.content(), location.line(), Math.max(1, location.column()));
        int end = Math.min(input.content().length(), start + 1);
        return new DebugMetadata.SourceRange(input.id(), start, end, location.line(), Math.max(1, location.column()),
                location.line(), Math.max(2, location.column() + 1));
    }

    private static int offset(String content, int line, int column) {
        List<Integer> starts = lineStarts(content);
        int start = starts.get(Math.max(1, Math.min(line, starts.size())) - 1);
        return Math.min(content.length(), start + Math.max(0, column - 1));
    }

    private static List<Integer> lineStarts(String content) {
        var result = new ArrayList<Integer>();
        result.add(0);
        for (int i = 0; i < content.length(); i++) if (content.charAt(i) == '\n') result.add(i + 1);
        return List.copyOf(result);
    }

    private boolean isLexicallyVisible(BindingDraft binding, DebugMetadata.SourceRange point) {
        DebugMetadata.Scope scope = scopes.stream().filter(value -> value.id().equals(binding.scopeId))
                .findFirst().orElse(null);
        if (scope == null || !scope.sourceId().equals(point.sourceId())) return false;
        return point.startUtf16() >= binding.range.endUtf16()
                && point.startUtf16() >= scope.range().startUtf16()
                && point.startUtf16() < scope.range().endUtf16();
    }

    private int scopeSpan(String scopeId) {
        return scopes.stream().filter(value -> value.id().equals(scopeId))
                .map(scope -> scope.range().endUtf16() - scope.range().startUtf16())
                .findFirst().orElse(Integer.MAX_VALUE);
    }

    private static String layoutId(PirType type) {
        return switch (type) {
            case PirType.IntegerType ignored -> "layout:integer";
            case PirType.ByteStringType ignored -> "layout:bytes";
            case PirType.StringType ignored -> "layout:string";
            case PirType.BoolType ignored -> "layout:boolean";
            case PirType.UnitType ignored -> "layout:unit";
            case PirType.DataType _, PirType.RecordType _, PirType.SumType _,
                    PirType.NamedTypeRef _ -> "layout:data";
            default -> "layout:opaque";
        };
    }

    private static String displayType(PirType type) {
        return switch (type) {
            case PirType.IntegerType ignored -> "BigInteger";
            case PirType.ByteStringType ignored -> "byte[]";
            case PirType.StringType ignored -> "String";
            case PirType.BoolType ignored -> "boolean";
            case PirType.UnitType ignored -> "void";
            case PirType.DataType ignored -> "PlutusData";
            case PirType.RecordType value -> value.name();
            case PirType.SumType value -> value.name();
            case PirType.NamedTypeRef value -> value.name();
            default -> type.toString();
        };
    }

    private static String typeId(String display) {
        String digest = DebugMetadata.sha256(display.getBytes(StandardCharsets.UTF_8));
        return "type:" + digest.substring(0, 20);
    }

    private String sourceManifestDigest() {
        var text = new StringBuilder();
        sources.forEach(source -> text.append(source.id()).append('\0').append(source.uri()).append('\0')
                .append(source.contentSha256()).append('\n'));
        return DebugMetadata.sha256(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String optionsString(CompilerOptions options) {
        return "target=" + options.getTarget().profileId()
                + ",optimization=" + options.getOptimizationLevel()
                + (options.isListToArrayPromotion() ? ",listToArrayPromotion=true" : "")
                + ",disabledRules=" + options.getDisabledOptimizationRules()
                + ",sourceMap=" + options.isSourceMapEnabled();
    }
}
