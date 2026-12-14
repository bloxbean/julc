package org.julclang.compiler.codegen;

import org.julclang.compiler.backend.PirClosure;
import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.core.recursion.Trampoline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The datum and redeemer checks of one compilation, each with the form ADR-079 D3 gives it (I6). A check is the term that
 * {@link StrictBoundaryGenerator#checkPrepared} or {@link StrictBoundaryGenerator#checkRecordComponents} built, known by
 * identity: records of PIR are equal by value, and two checks of the same type in two handlers are equal.
 * <p>
 * I6's fork reads the assembled program twice: as it is, and with each check in D3's form. Nothing else differs, so the
 * frontend, its lookups and its provenance run once.
 */
public final class BoundaryForms {

    /**
     * For a test only: what makes D3's form of a check differ from today's, so that the fork's candidate can win and lose.
     * Null in a compilation; D3's form is then the one {@link StrictBoundaryGenerator} builds.
     */
    static final ThreadLocal<UnaryOperator<PirTerm>> TEST_FORM = new ThreadLocal<>();

    private final Map<PirTerm, Supplier<PirTerm>> forms = new IdentityHashMap<>();

    /** Records {@code check}, which the program holds, and how D3 writes it. */
    void record(PirTerm check, Supplier<PirTerm> functions) {
        if (forms.putIfAbsent(check, functions) != null) throw new IllegalStateException("a check recorded twice");
    }

    /** The checks recorded so far, which this no longer holds: each program's fork reads its own. */
    public BoundaryForms drain() {
        var drained = new BoundaryForms();
        drained.forms.putAll(forms);
        forms.clear();
        return drained;
    }

    /** Whether any check was built. */
    public boolean isEmpty() {
        return forms.isEmpty();
    }

    /**
     * {@code program} with every recorded check in D3's form, or empty if a check is not where it was built exactly once:
     * a pass between the generator and here that copied or dropped it. Then there is no D3 candidate, which is safe.
     */
    public Optional<PirTerm> inFunctionForm(PirTerm program) {
        var found = new IdentityHashMap<PirTerm, Boolean>();
        var test = TEST_FORM.get();
        PirTerm result = replace(program, found, test).run();
        if (found.size() != forms.size() || found.containsValue(Boolean.FALSE)) return Optional.empty();
        return Optional.of(result);
    }

    /**
     * A check binds only names the compiler invents (ADR-060), so nothing in it can capture a source name, and the frontend's
     * binder check, which holds for the program it replaces a check in, holds for the result.
     */
    private static void requireGeneratedBinders(PirTerm form) {
        var pending = new ArrayDeque<PirTerm>();
        pending.push(form);
        while (!pending.isEmpty()) {
            var term = pending.pop();
            var binders = new ArrayList<String>();
            switch (term) {
                case PirTerm.Let let -> binders.add(let.name());
                case PirTerm.Lam lam -> binders.add(lam.param());
                case PirTerm.LetRec letRec -> letRec.bindings().forEach(binding -> binders.add(binding.name()));
                case PirTerm.PairMatch match -> {
                    binders.add(match.firstName());
                    binders.add(match.secondName());
                }
                case PirTerm.ListMatch match -> {
                    binders.add(match.headName());
                    binders.add(match.tailName());
                }
                case PirTerm.DataMatch match -> match.branches().forEach(branch -> {
                    binders.addAll(branch.bindings());
                    if (branch.patternVar() != null) binders.add(branch.patternVar());
                });
                default -> { }
            }
            for (var binder : binders) {
                if (binder != null && !binder.startsWith("#")) throw new IllegalStateException("a check binds '" + binder + "'");
            }
            PirHelpers.traverseChildren(term, child -> {
                pending.push(child);
                return Trampoline.done(child);
            }).run();
        }
    }

    private Trampoline<PirTerm> replace(PirTerm term, Map<PirTerm, Boolean> found, UnaryOperator<PirTerm> test) {
        return Trampoline.defer(() -> {
            var functions = forms.get(term);
            if (functions != null) {
                // A second occurrence of one check means it was copied: the fork cannot tell which is which.
                found.put(term, !found.containsKey(term));
                PirTerm form = functions.get();
                if (test != null) form = test.apply(form);
                requireGeneratedBinders(form);
                // A form reads only what the check it replaces reads, the root's data and its decoded parts: nothing it
                // reads can resolve, in the program, to anything else (ADR-060 I13).
                if (!PirClosure.freeVariables(term).containsAll(PirClosure.freeVariables(form))) {
                    throw new IllegalStateException("D3's form of a check reads what the check does not");
                }
                return Trampoline.done(form);
            }
            return PirHelpers.traverseChildren(term, child -> replace(child, found, test));
        });
    }
}
