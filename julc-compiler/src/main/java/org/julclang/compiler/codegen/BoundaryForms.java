package org.julclang.compiler.codegen;

import org.julclang.compiler.backend.PirClosure;
import org.julclang.compiler.pir.PirHelpers;
import org.julclang.compiler.pir.PirTerm;
import org.julclang.core.recursion.Trampoline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    /** How D3 writes a check. */
    interface Form {
        /**
         * The check as functions, or null where the root keeps today's dispatcher whole: the check then stays the term it
         * is, and nothing is built for it.
         *
         * @param avoid  every name of the program the form goes into, and every name the backend is given: no binder takes one
         * @param chosen the names chosen so far against {@code avoid}, by base, for all the forms of the program
         */
        PirTerm build(Set<String> avoid, Map<String, String> chosen);
    }

    private record Recorded(Form form, List<PirTerm> operands) { }

    private final Map<PirTerm, Recorded> forms = new IdentityHashMap<>();
    /** The checks that the last {@link #inFunctionForm} wrote as functions: D3's sites (D11). */
    private final Set<PirTerm> written = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * Records {@code check}, which the program holds, and how D3 writes it.
     *
     * @param operands the caller's terms the check reads, whose binders are the caller's
     */
    void record(PirTerm check, Form functions, List<PirTerm> operands) {
        if (forms.putIfAbsent(check, new Recorded(functions, List.copyOf(operands))) != null)
            throw new IllegalStateException("a check recorded twice");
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

    /** {@link #inFunctionForm(PirTerm, Set)} of a program the backend is given no names for. */
    public Optional<PirTerm> inFunctionForm(PirTerm program) {
        return inFunctionForm(program, Set.of());
    }

    /**
     * {@code program} with every recorded check in D3's form, or empty if a check is not where it was built exactly once:
     * a pass between the generator and here that copied or dropped it. Then there is no D3 candidate, which is safe. Empty
     * as well if no check has a form as functions: the program would be the one given.
     *
     * @param reserved the names the backend is given with the program, by which it knows a method, a field or a handler's
     *                 binding: a binder spelled as one is treated as that one (the methods are delayed). No binder of D3
     *                 takes a name of the program or one of these. And if one of these is a binder of a check as it
     *                 stands, today's, the backend treats that binder so at {@code PV11_SAFE} too: there is then no D3
     *                 candidate, and the program is that level's (Codex CX-R44).
     */
    public Optional<PirTerm> inFunctionForm(PirTerm program, Set<String> reserved) {
        var found = new IdentityHashMap<PirTerm, Boolean>();
        var test = TEST_FORM.get();
        written.clear();
        if (!reserved.isEmpty()) {
            for (var recorded : forms.entrySet()) {
                Set<PirTerm> callers = Collections.newSetFromMap(new IdentityHashMap<>());
                callers.addAll(recorded.getValue().operands());
                var binders = new java.util.HashSet<String>();
                names(recorded.getKey(), callers, binders, null);
                // Each binder of the check is looked up among the names; the names are not walked for each check (I11).
                for (String binder : binders) if (reserved.contains(binder)) return Optional.empty();
            }
        }
        var avoid = new java.util.HashSet<>(reserved);
        names(program, Set.of(), avoid, avoid);
        PirTerm result = replace(program, found, test, avoid, new java.util.HashMap<>()).run();
        if (found.size() != forms.size() || found.containsValue(Boolean.FALSE) || written.isEmpty()) {
            written.clear();
            return Optional.empty();
        }
        return Optional.of(result);
    }

    /** The names {@code term} binds, into {@code binders}, and reads, into {@code read} if not null; nothing of {@code skipped} is looked at. */
    private static void names(PirTerm term, Set<PirTerm> skipped, Set<String> binders, Set<String> read) {
        var pending = new ArrayDeque<PirTerm>();
        pending.push(term);
        while (!pending.isEmpty()) {
            var next = pending.pop();
            if (skipped.contains(next)) continue;
            switch (next) {
                case PirTerm.Var variable -> {
                    if (read != null) read.add(variable.name());
                }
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
            PirHelpers.traverseChildren(next, child -> {
                pending.push(child);
                return Trampoline.done(child);
            }).run();
        }
        binders.remove(null);
    }

    /**
     * Whether D3's form of a check binds only names the compiler invents (ADR-060), so that nothing in it can capture a
     * source name, and the frontend's binder check, which holds for the program it replaces a check in, holds for the
     * result. The {@code operands} are the caller's terms, spliced into the form as they are in the check it replaces:
     * their binders are the caller's and were checked with the program.
     */
    private static boolean bindsOnlyGeneratedNames(PirTerm form, List<PirTerm> operands) {
        Set<PirTerm> callers = Collections.newSetFromMap(new IdentityHashMap<>());
        callers.addAll(operands);
        var pending = new ArrayDeque<PirTerm>();
        pending.push(form);
        while (!pending.isEmpty()) {
            var term = pending.pop();
            if (callers.contains(term)) continue;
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
                if (binder != null && !binder.startsWith("#")) return false;
            }
            PirHelpers.traverseChildren(term, child -> {
                pending.push(child);
                return Trampoline.done(child);
            }).run();
        }
        return true;
    }

    /**
     * The pre-order numbers, in {@code program}, of the checks that the last {@link #inFunctionForm} wrote as functions,
     * in that order: D11's sites for D3, which ADR-079 r11 defines as the checks D3 replaced. A root that keeps today's
     * dispatcher is not replaced and is not one. Nor is anything inside a recorded check: a check is replaced whole, with
     * its operands as they are, so a check that stands in another's operand as well is kept there (Codex CX-R41).
     */
    public List<Integer> sites(PirTerm program) {
        var sites = new ArrayList<Integer>();
        var pending = new ArrayDeque<PirTerm>();
        pending.push(program);
        int number = 0;
        while (!pending.isEmpty()) {
            var term = pending.pop();
            if (written.contains(term)) sites.add(number);
            number++;
            var children = new ArrayList<PirTerm>();
            PirHelpers.traverseChildren(term, child -> {
                children.add(child);
                return Trampoline.done(child);
            }).run();
            // The numbers are of the whole program; only the walk for sites stops at a recorded check.
            if (forms.containsKey(term)) {
                number += size(children);
                continue;
            }
            for (int i = children.size() - 1; i >= 0; i--) pending.push(children.get(i));
        }
        return List.copyOf(sites);
    }

    /** The number of terms in {@code roots} and below them. */
    private static int size(List<PirTerm> roots) {
        int size = 0;
        var pending = new ArrayDeque<PirTerm>(roots);
        while (!pending.isEmpty()) {
            size++;
            PirHelpers.traverseChildren(pending.pop(), child -> {
                pending.push(child);
                return Trampoline.done(child);
            }).run();
        }
        return size;
    }

    private Trampoline<PirTerm> replace(PirTerm term, Map<PirTerm, Boolean> found, UnaryOperator<PirTerm> test, Set<String> avoid,
                                        Map<String, String> chosen) {
        return Trampoline.defer(() -> {
            var recorded = forms.get(term);
            if (recorded != null) {
                // A second occurrence of one check means it was copied: the fork cannot tell which is which.
                found.put(term, !found.containsKey(term));
                PirTerm functions = recorded.form().build(avoid, chosen);
                // A root that keeps today's dispatcher whole: the check as it stands, the same term.
                PirTerm form = functions != null ? functions : term;
                if (test != null) form = test.apply(form);
                if (form == term) return Trampoline.done(term);
                // A form binds only generated names (ADR-060). The walk skips the caller's operands, so a plain name it
                // finds is one the form itself binds: an error of D3's own, which fails the compilation (ADR-079: an
                // error while building a candidate is an error of the compilation).
                if (!bindsOnlyGeneratedNames(form, recorded.operands())) {
                    throw new IllegalStateException("D3's form of a check binds a name the compiler did not invent");
                }
                // A form reads only what the check reads, the root's data and its decoded parts, so that nothing it reads
                // resolves, in the program, to anything else (ADR-060 I13). A form that does not, for whatever program
                // brought that about, is not used: there is then no D3 candidate, and the compilation is the one without
                // it. (Today's check binds its dispatcher around its operands, so an operand that reads an outer binding
                // of that name reads the dispatcher instead; the functions do not capture it. Codex CX-R55.)
                if (!PirClosure.freeVariables(term).containsAll(PirClosure.freeVariables(form))) {
                    found.put(term, Boolean.FALSE);
                    return Trampoline.done(term);
                }
                written.add(term);
                return Trampoline.done(form);
            }
            return PirHelpers.traverseChildren(term, child -> replace(child, found, test, avoid, chosen));
        });
    }
}
