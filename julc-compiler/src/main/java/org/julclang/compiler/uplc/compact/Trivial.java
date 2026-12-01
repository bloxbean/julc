package org.julclang.compiler.uplc.compact;

import org.julclang.core.BuiltinSemantics;
import org.julclang.core.DefaultFun;
import org.julclang.core.recursion.Trampoline;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The trivial terms of one program (ADR-079): those whose evaluation succeeds, with no effect, whatever their variables
 * hold. Found in one walk, from the term alone.
 * <p>
 * Trivial are a variable, a constant, a lambda and a delay; a builtin forced at most its type arity; a builtin forced exactly
 * its type arity and applied to fewer trivial arguments than its value arity; and a {@code constr} of trivial fields. An
 * {@linkplain #alias alias} stands for its builtin. Only the arities of {@link BuiltinSemantics} are used, which
 * {@code julc-vm-java} compares with the VM's; what it says of a builtin's totality is not, since a saturated call is never
 * trivial.
 */
final class Trivial {

    /** A builtin under some forces, applied to some trivial arguments. */
    private record Spine(DefaultFun fun, int forces, int arguments) {
    }

    private final Set<Node> trivial = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Node.Binder, Spine> aliases = new IdentityHashMap<>();

    private Trivial() {
    }

    static Trivial of(Node program) {
        var facts = new Trivial();
        facts.visit(program).run();
        return facts;
    }

    boolean isTrivial(Node node) {
        return trivial.contains(node);
    }

    /** The spine of {@code node}, if it is one. A value is visited before the body it is bound in, so its aliases are known. */
    private Trampoline<Spine> visit(Node node) {
        return Trampoline.defer(() -> switch (node) {
            case Node.Var(var binder) -> trivial(node, aliases.get(binder));
            case Node.Const _ -> trivial(node, null);
            case Node.Builtin(var fun) -> trivial(node, new Spine(fun, 0, 0));
            case Node.Lam(_, var body) -> visit(body).then(_ -> trivial(node, null));
            case Node.Delay(var inner) -> visit(inner).then(_ -> trivial(node, null));
            case Node.Error _ -> Trampoline.done(null);
            case Node.Force(var inner) -> visit(inner).then(spine -> {
                if (spine == null || spine.arguments() > 0) return Trampoline.done(null);
                var forced = new Spine(spine.fun(), spine.forces() + 1, 0);
                var signature = BuiltinSemantics.find(spine.fun());
                // A spine forced too often is still one, so that an alias of it is never taken for something less forced.
                return signature != null && forced.forces() <= signature.typeArity()
                        ? trivial(node, forced) : Trampoline.done(forced);
            });
            case Node.Apply(Node.Lam(var binder, var body), var value) -> visit(value).then(spine -> {
                if (Node.makesAlias(value)) aliases.put(binder, spine);
                return visit(body).then(_ -> {
                    trivial.add(((Node.Apply) node).function());
                    return Trampoline.<Spine>done(null);
                });
            });
            case Node.Apply(var function, var argument) -> visit(function).then(spine -> visit(argument).then(_ -> {
                var signature = spine == null ? null : BuiltinSemantics.find(spine.fun());
                boolean partial = signature != null && spine.forces() == signature.typeArity()
                        && spine.arguments() + 1 < signature.valueArity()
                        && isTrivial(function) && isTrivial(argument);
                return partial ? trivial(node, new Spine(spine.fun(), spine.forces(), spine.arguments() + 1))
                        : Trampoline.done(null);
            }));
            case Node.Constr(_, var fields) -> Trampoline.each(fields, this::visit).then(_ ->
                    fields.stream().allMatch(this::isTrivial) ? trivial(node, null) : Trampoline.done(null));
            case Node.Case(var scrutinee, var branches) -> visit(scrutinee)
                    .then(_ -> Trampoline.each(branches, this::visit)).then(_ -> Trampoline.done(null));
        });
    }

    private Trampoline<Spine> trivial(Node node, Spine spine) {
        trivial.add(node);
        return Trampoline.done(spine);
    }
}
