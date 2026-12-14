#!/usr/bin/env python3
"""ADR-079 V6: each side condition of the rules and of eligibility removed in turn.

usage: mutate.py <julc worktree> <test classpath file> <work dir>
JOBS mutants run at a time (4), and each has TIMEOUT seconds (600): on a machine that is busy the tests of D9 take longer.
For each mutant the changed source is compiled over the module's classes, and the tests of the rule are run on it with the
JUnit console launcher, with the random tests and the directed ones apart (the directed ones: every test without 'programs').
"""
import os, re, subprocess, sys, shutil
root, cpfile, work = sys.argv[1], sys.argv[2], sys.argv[3]
SRC = root + '/julc-compiler/src/main/java/org/julclang/compiler/uplc/compact/'
COMPILER = root + '/julc-compiler/src/main/java/org/julclang/compiler/'
def source(f):
    """A file of the compact package by its name, or of another package by its path under the compiler's."""
    return (COMPILER + f) if '/' in f else (SRC + f)
cp = open(cpfile).read().strip()
J = os.environ['JAVA_HOME'] + '/bin/'
M = [
 ('D5a: value not a function', 'SingleUseInline.java', 'case FUNCTION -> reads == 1 && (value instanceof Node.Lam || value instanceof Node.Delay);', 'case FUNCTION -> reads == 1;'),
 ('D5a: read any number of times', 'SingleUseInline.java', 'case FUNCTION -> reads == 1 && (', 'case FUNCTION -> reads >= 1 && ('),
 ('D5a: delays left out', 'SingleUseInline.java', 'value instanceof Node.Lam || value instanceof Node.Delay', 'value instanceof Node.Lam'),
 ('D5c: forced builtins too', 'SingleUseInline.java', 'value instanceof Node.Const || value instanceof Node.Builtin)', 'value instanceof Node.Const || value instanceof Node.Builtin || value instanceof Node.Force)'),
 ('D5c: any use count', 'SingleUseInline.java', 'case CONSTANT -> reads == 1', 'case CONSTANT -> reads >= 1'),
 ('D5c: any value for a variable', 'SingleUseInline.java', 'case VARIABLE -> value instanceof Node.Var;', 'case VARIABLE -> !(value instanceof Node.Lam);'),
 ('D5b: any use count', 'SingleUseInline.java', 'case LEADING -> reads == 1 &&', 'case LEADING -> reads >= 1 &&'),
 ('D5b: needs not lead', 'SingleUseInline.java', 'reads == 1 && leading.contains(apply.let().binder())', 'reads == 1'),
 ('unused: any value', 'SingleUseInline.java', 'case UNUSED -> reads == 0 && trivial.isTrivial(value);', 'case UNUSED -> reads == 0;'),
 ('unused: though read', 'SingleUseInline.java', 'case UNUSED -> reads == 0 &&', 'case UNUSED -> reads <= 1 &&'),
 ('walks over one set of counts', 'SingleUseInline.java', 'var uses = uses(program);', 'var uses = STALE == null ? STALE = uses(program) : STALE;'),
 ('a value rewritten after its body', 'SingleUseInline.java', 'values.put(apply.let().binder(), value);', 'values.put(apply.let().binder(), apply.argument());'),
 ('sites: one left out', 'SingleUseInline.java', 'choice.sites().add(number);', 'if (choice.sites().isEmpty() || number % 2 == 0) choice.sites().add(number);'),
 ('trivial: over-forced builtins', 'Trivial.java', 'signature != null && forced.forces() <= signature.typeArity()', 'signature != null'),
 ('trivial: forces of an alias lost', 'Trivial.java', 'case Node.Var(var binder) -> trivial(node, aliases.get(binder));', 'case Node.Var(var binder) -> trivial(node, aliases.get(binder) == null ? null : new Spine(aliases.get(binder).fun(), 0, 0));'),
 ('trivial: under-forced applications', 'Trivial.java', 'spine.forces() == signature.typeArity()', 'spine.forces() <= signature.typeArity()'),
 ('trivial: saturated applications', 'Trivial.java', 'spine.arguments() + 1 < signature.valueArity()', 'spine.arguments() + 1 <= signature.valueArity()'),
 ('trivial: any argument', 'Trivial.java', '&& isTrivial(function) && isTrivial(argument)', '&& isTrivial(function)'),
 ('trivial: any constr', 'Trivial.java', 'fields.stream().allMatch(this::isTrivial) ? trivial(node, null)', 'true ? trivial(node, null)'),
 ('trivial: error', 'Trivial.java', 'case Node.Error _ -> Trampoline.done(null);', 'case Node.Error _ -> trivial(node, null);'),
 ('trivial: force of a partial application', 'Trivial.java', 'if (spine == null || spine.arguments() > 0)', 'if (spine == null)'),
 ('trivial: any force', 'Trivial.java', 'if (spine == null || spine.arguments() > 0) return Trampoline.done(null);', 'if (spine == null || spine.arguments() > 0) return trivial(node, null);'),
 ('trivial: let', 'Trivial.java', '                    trivial.add(((Node.Apply) node).function());\n', '                    trivial.add(((Node.Apply) node).function());\n                    if (isTrivial(body)) trivial.add(node);\n'),
 ('trivial: case', 'Trivial.java', '.then(_ -> Trampoline.each(branches, this::visit)).then(_ -> Trampoline.done(null));', '.then(_ -> Trampoline.each(branches, this::visit)).then(_ -> branches.stream().allMatch(this::isTrivial) ? trivial(node, null) : Trampoline.done(null));'),
 ('alias: anything forced is one', 'Trivial.java', 'if (Node.makesAlias(value)) aliases', 'if (spine != null) aliases'),
 ('leading: under a lambda', 'Leading.java', 'case Node.Lam(_, var body) -> pending.push(new Visit(body, regions++));', 'case Node.Lam(_, var body) -> pending.push(new Visit(body, region));'),
 ('leading: under a delay', 'Leading.java', 'case Node.Delay(var inner) -> pending.push(new Visit(inner, regions++));', 'case Node.Delay(var inner) -> pending.push(new Visit(inner, region));'),
 ('leading: in a branch', 'Leading.java', 'pending.push(new Visit(branch, regions++));', 'pending.push(new Visit(branch, region));'),
 ('leading: argument of any function', 'Leading.java', 'trivial.isTrivial(function) ? region : regions++', 'region'),
 ('leading: past any let', 'Leading.java', 'trivial.isTrivial(value) ? region : regions++', 'region'),
 ('leading: any field', 'Leading.java', 'first ? region : regions++', 'region'),
 ('leading: field after a non-trivial one', 'Leading.java', 'first = first && trivial.isTrivial(field);', 'first = trivial.isTrivial(field);'),
 ('eligibility: not asked', 'CompactPhase.java', 'if (ineligible.isPresent()) {\n            context.recordCompactReport(notRewritten(safe, ineligible.get()));', 'if (false) {\n            context.recordCompactReport(notRewritten(safe, ineligible.get()));'),
 ('eligibility: of the output not asked', 'CompactPhase.java', 'boolean emitted = ineligible == null && ', 'boolean emitted = '),
 ('choice: a tie is compact', 'CompactPhase.java', 'compactSize.flatBytes() < safeSize.flatBytes()', 'compactSize.flatBytes() <= safeSize.flatBytes()'),
 ('rounds: none after the first', 'CompactPhase.java', 'static final int ROUNDS = 12;', 'static final int ROUNDS = 0;'),
]
E = [  # eligibility, each part of it
 ('free variables', 'closed &= name.index() >= 1 && name.index() <= depth', 'closed &= true'),
 ('variable 0', 'closed &= name.index() >= 1 && name.index() <= depth', 'closed &= name.index() <= depth'),
 ('round trip', 'return SameTerm.same(program.term(), decoded.term()) ? Optional.empty()', 'return true ? Optional.empty()'),
 ('decode limits', 'UplcFlatEncoder.encodeProgram(program), limits)', 'UplcFlatEncoder.encodeProgram(program))'),
 ('kinds of list parameters', 'yield takes > 0 && kind(argument, depth + 1) == 0 ? takes - 1 : -1;', 'yield takes > 0 ? takes - 1 : -1;'),
 ('the version first', 'if (!UplcVersion.from(program).equals(context.target().uplcVersion())) return Optional.of("a program of another version");', ''),
 ('kinds of heads', 'yield takes > 0 && kind(argument', 'yield kind(argument'),
 ('element types', 'return values.stream().allMatch(value -> value.type().equals(type));', 'return true;'),
 ('the root type', "if (kind(root.type(), 0) != 0) return", "if (false) return"),
 ('key length', 'key.length <= MAX_VALUE_KEY_BYTES && ', ''),
 ('key order', '(previous == null || Arrays.compareUnsigned(previous, key) < 0)', 'true'),
 ('equal keys', 'Arrays.compareUnsigned(previous, key) < 0', 'Arrays.compareUnsigned(previous, key) <= 0'),
 ('signed key order', 'Arrays.compareUnsigned(previous, key) < 0', 'Arrays.compare(previous, key) < 0'),
 ('empty entries', ' || entry.tokens().isEmpty()', ''),
 ('zero quantities', 'token.quantity().signum() == 0\n                        || ', ''),
 ('wide quantities', '\n                        || token.quantity().bitLength() > MAX_VALUE_QUANTITY_BITS', ''),
 ('constants in a list', 'list.values().forEach(pending::push);', ''),
 ('constants in an array', 'array.values().forEach(pending::push);', ''),
 ('constants in a pair', 'pending.push(second);', ''),
 ('constants under a lambda', 'case Term.Lam(_, var body) -> pending.push(new Visit(body, depth + 1));', 'case Term.Lam _ -> { }'),
 ('constants in branches', 'branches.forEach(branch -> pending.push(new Visit(branch, depth)));', ''),
 ('constants in fields', 'case Term.Constr(_, var fields) -> fields.forEach(field -> pending.push(new Visit(field, depth)));', 'case Term.Constr _ -> { }'),
 ('the target', 'UplcTargetValidator.validate(program, context, "compact eligibility");', ''),
]
M += [('eligibility: ' + n, 'LedgerEligibility.java', a, b) for n, a, b in E]
M0 = M
S = [  # what is measured before a constant is read
 ('not asked', 'LedgerEligibility.java', 'if (read.beyond() != null) return Optional.of(read.beyond());', ''),
 ('what is encoded', 'LedgerEligibility.java', 'return read(program.term()).beyond() == null;', 'return true;'),
 ('what follows a free variable', 'LedgerEligibility.java', 'case Term.Var(var name) -> closed &= name.index() >= 1 && name.index() <= depth;', 'case Term.Var(var name) -> {\n                    if (name.index() < 1 || name.index() > depth) return new Read(false, constants, shape.beyond());\n                }'),
 ('heights', 'ConstantShape.java', 'if (depth > MAX_HEIGHT) throw new Beyond(TOO_DEEP);', ''),
 ('heights of what is known', 'ConstantShape.java', 'found.height() > MAX_HEIGHT || ', ''),
 ('types', 'ConstantShape.java', ' || found.type() > MAX_TYPE_NODES', ''),
 ('types of elements', 'ConstantShape.java', '2 + nodes(element)', '2'),
 ('types that share their parts', 'ConstantShape.java', 'while (!pending.isEmpty() && nodes <= MAX_TYPE_NODES) {', 'while (!pending.isEmpty()) {'),
 ('sizes', 'ConstantShape.java', 'if (size + more > MAX_SIZE) throw new Beyond(TOO_LARGE);', ''),
 ('what is shared', 'ConstantShape.java', 'known.put(constant, found);', ''),
 ('Data that is shared', 'ConstantShape.java', 'known.put(data, found);', ''),
 ('Data depth', 'ConstantShape.java', 'if (depth > MAX_DATA_DEPTH) throw new Beyond(DATA_TOO_DEEP);', ''),
 ('Data depth of what is known', 'ConstantShape.java', 'if (found.height() > MAX_DATA_DEPTH) throw new Beyond(DATA_TOO_DEEP);', ''),
 ('each constant alone', 'ConstantShape.java', 'size = sum(size, shape.size() + shape.type());', ''),
 ('types where they stand', 'ConstantShape.java', 'size = sum(size, shape.size() + shape.type());', 'size = sum(size, shape.size());'),
 ('read on', 'LedgerEligibility.java', 'while (!pending.isEmpty() && shape.beyond() == null) {', 'while (!pending.isEmpty()) {'),
 ('second of a pair', 'ConstantShape.java', 'sum(1 + one.size(), other.size())', '1 + one.size()'),
 ('type of a pair', 'ConstantShape.java', '3 + one.type() + other.type()', '3'),
 ('height of a pair', 'ConstantShape.java', '1 + Math.max(one.height(), other.height())', '1'),
 ('elements', 'ConstantShape.java', '            var part = of(value, depth + 1);\n            height = Math.max(height, part.height());\n            size = sum(size, part.size());', '            var part = of(value, depth + 1);\n            height = Math.max(height, part.height());'),
 ('Data in a constant', 'ConstantShape.java', '1 + of(data, 1).size(), 1)', '1, 1)'),
 ('fields of Data', 'ConstantShape.java', 'var part = of(field, depth + 1);\n                    height = Math.max(height, part.height());\n                    size = sum(size, part.size());', 'var part = of(field, depth + 1);\n                    height = Math.max(height, part.height());'),
 ('items of Data', 'ConstantShape.java', 'var part = of(item, depth + 1);\n                    height = Math.max(height, part.height());\n                    size = sum(size, part.size());', 'var part = of(item, depth + 1);\n                    height = Math.max(height, part.height());'),
 ('entries of Data', 'ConstantShape.java', 'size = sum(size, key.size() + value.size());', ''),
 ('keys of Data', 'ConstantShape.java', 'size = sum(size, key.size() + value.size());', 'size = sum(size, value.size());'),
 ('values of Data', 'ConstantShape.java', 'size = sum(size, key.size() + value.size());', 'size = sum(size, key.size());'),
 ('height of fields', 'ConstantShape.java', 'var part = of(field, depth + 1);\n                    height = Math.max(height, part.height());', 'var part = of(field, depth + 1);'),
 ('height of items', 'ConstantShape.java', 'var part = of(item, depth + 1);\n                    height = Math.max(height, part.height());', 'var part = of(item, depth + 1);'),
 ('height of entries', 'ConstantShape.java', 'height = Math.max(height, Math.max(key.height(), value.height()));', ''),
 ('bytes of a tag', 'ConstantShape.java', 'size = sum(size, constr.constructorTag().bitLength() / 8);', ''),
 ('integers in Data', 'ConstantShape.java', 'case PlutusData.IntData(var value) -> size = sum(size, value.bitLength() / 8);', 'case PlutusData.IntData _ -> { }'),
 ('bytes in Data', 'ConstantShape.java', 'case PlutusData.BytesData leaf -> size = sum(size, leaf.size());', 'case PlutusData.BytesData _ -> { }'),
 ('Value policies', 'ConstantShape.java', '1 + entry.policyId().length + tokens.size()', '1 + tokens.size()'),
 ('Value tables', 'ConstantShape.java', '1 + entry.policyId().length + tokens.size()', '1 + entry.policyId().length'),
 ('Value tokens', 'ConstantShape.java', '1 + token.tokenName().length + ', '1 + '),
 ('Value quantities', 'ConstantShape.java', ' + token.quantity().bitLength() / 8);', ');'),
 ('integers', 'ConstantShape.java', 'leaf(value.bitLength() / 8)', 'leaf(0)'),
 ('byte strings', 'ConstantShape.java', 'leaf(bytes.size())', 'leaf(0)'),
 ('strings', 'ConstantShape.java', 'leaf(3L * text.length())', 'leaf(text.length())'),
 ('G1', 'ConstantShape.java', 'case Constant.Bls12_381_G1Element element -> leaf(element.value().length);', 'case Constant.Bls12_381_G1Element element -> leaf(0);'),
 ('G2', 'ConstantShape.java', 'case Constant.Bls12_381_G2Element element -> leaf(element.value().length);', 'case Constant.Bls12_381_G2Element element -> leaf(0);'),
 ('ML', 'ConstantShape.java', 'case Constant.Bls12_381_MlResult element -> leaf(element.value().length);', 'case Constant.Bls12_381_MlResult element -> leaf(0);'),
 ('the same, names', 'SameTerm.java', 'name.index() == same.index()', 'name.equals(same)'),
 ('the same, variables', 'SameTerm.java', 'other instanceof Term.Var(var same) && name.index() == same.index()', 'other instanceof Term.Var(var same)'),
 ('the same, bodies', 'SameTerm.java', 'other instanceof Term.Lam(_, var same) && push(body, same)', 'other instanceof Term.Lam(_, var same)'),
 ('the same, functions', 'SameTerm.java', '                    && push(function, sameFunction) && push(argument, sameArgument);\n            case Term.Force', '                    && push(argument, sameArgument);\n            case Term.Force'),
 ('the same, arguments', 'SameTerm.java', '                    && push(function, sameFunction) && push(argument, sameArgument);\n            case Term.Force', '                    && push(function, sameFunction);\n            case Term.Force'),
 ('the same, forces', 'SameTerm.java', 'other instanceof Term.Force(var same) && push(inner, same)', 'other instanceof Term.Force(var same)'),
 ('the same, delays', 'SameTerm.java', 'other instanceof Term.Delay(var same) && push(inner, same)', 'other instanceof Term.Delay(var same)'),
 ('the same, tags', 'SameTerm.java', 'tag == sameTag && push(fields, same)', 'push(fields, same)'),
 ('the same, fields', 'SameTerm.java', 'tag == sameTag && push(fields, same)', 'tag == sameTag'),
 ('the same, scrutinees', 'SameTerm.java', '&& push(scrutinee, sameScrutinee) && push(branches, same)', '&& push(branches, same)'),
 ('the same, branches', 'SameTerm.java', '&& push(scrutinee, sameScrutinee) && push(branches, same)', '&& push(scrutinee, sameScrutinee)'),
 ('the same, constants', 'SameTerm.java', 'other instanceof Term.Const(var same) && push(value, same)', 'other instanceof Term.Const(var same)'),
 ('the same, list types', 'SameTerm.java', 'other instanceof Constant.ListConst same && push(list.elemType(), same.elemType())', 'other instanceof Constant.ListConst same'),
 ('the same, array types', 'SameTerm.java', 'other instanceof Constant.ArrayConst same && push(array.elemType(), same.elemType())', 'other instanceof Constant.ArrayConst same'),
 ('the same, list values', 'SameTerm.java', '&& push(list.values(), same.values())', ''),
 ('the same, array values', 'SameTerm.java', '&& push(array.values(), same.values())', ''),
 ('the same, firsts', 'SameTerm.java', '&& push(first, sameFirst) && push(second, sameSecond)', '&& push(second, sameSecond)'),
 ('the same, seconds', 'SameTerm.java', '&& push(first, sameFirst) && push(second, sameSecond)', '&& push(first, sameFirst)'),
 ('the same, Data', 'SameTerm.java', 'other instanceof Constant.DataConst(var same) && push(data, same)', 'other instanceof Constant.DataConst(var same)'),
 ('the same, Data tags', 'SameTerm.java', '&& constr.constructorTag().equals(same.constructorTag()) ', ''),
 ('the same, Data fields', 'SameTerm.java', ' && push(constr.fields(), same.fields())', ''),
 ('the same, Data items', 'SameTerm.java', 'other instanceof PlutusData.ListData(var same) && push(items, same)', 'other instanceof PlutusData.ListData(var same)'),
 ('the same, Data entries', 'SameTerm.java', 'other instanceof PlutusData.MapData(var same) && push(entries, same)', 'other instanceof PlutusData.MapData(var same)'),
 ('the same, Data keys', 'SameTerm.java', '&& push(key, sameKey) && push(value, sameValue)', '&& push(value, sameValue)'),
 ('the same, Data values', 'SameTerm.java', '&& push(key, sameKey) && push(value, sameValue)', '&& push(key, sameKey)'),
 ('the same, type functions', 'SameTerm.java', '                    && push(function, sameFunction) && push(argument, sameArgument);\n            // What', '                    && push(argument, sameArgument);\n            // What'),
 ('the same, type arguments', 'SameTerm.java', '                    && push(function, sameFunction) && push(argument, sameArgument);\n            // What', '                    && push(function, sameFunction);\n            // What'),
 ('the same, the rest', 'SameTerm.java', 'default -> one.equals(other);', 'default -> one.getClass() == other.getClass();'),
 ('the same, lengths', 'SameTerm.java', 'if (one.size() != other.size()) return false;', 'if (one.size() > other.size()) return false;'),
 ('the same, lengths the other way', 'SameTerm.java', 'for (int i = 0; i < one.size(); i++) push', 'for (int i = 0; i < one.size() - 1; i++) push'),
]
M0 += [('shape: ' + n, f, a, b) for n, f, a, b in S]
M2 = [
 ('D6: case True chooses the other', 'return constant ? one : zero;', 'return constant ? zero : one;'),
 ('D6: case c False True, unproven', 'Boolean.TRUE.equals(one.constant()) && condition.isBoolean())', 'Boolean.TRUE.equals(one.constant()))'),
 ('D6: case c True False too', 'if (Boolean.FALSE.equals(zero.constant()) && Boolean.TRUE.equals(one.constant())', 'if (zero.constant() != null && one.constant() != null && !zero.constant().equals(one.constant())'),
 ('D6: case of case, unproven', 'if (inner == null || !inner.scrutinee().isBoolean())', 'if (inner == null)'),
 ('D6: case of case, X = Y', 'if (x != null && y != null && !x.equals(y)) {', 'if (x != null && y != null) {'),
 ('D6: case of case, branches swapped', 'return built(inner.scrutinee(), x ? one : zero, y ? one : zero);', 'return built(inner.scrutinee(), zero, one);'),
 ('D6: literal branch, the other chosen', 'return built(inner.scrutinee(), x ? one : zero, built(', 'return built(inner.scrutinee(), x ? zero : one, built('),
 ('D6: mirror, the other chosen', 'built(inner.branch(0), zero, one), y ? one : zero);', 'built(inner.branch(0), zero, one), y ? zero : one);'),
 ('D6: the other branch is the middle', 'built(inner.branch(1), zero, one));', 'built(inner.branch(0), zero, one));'),
 ('D6: the middle is proven', 'part.bare() && part.trivial(), null, part.isBoolean());', 'part.bare() && part.trivial(), null, true);'),
 ('D6: the middle is trivial', 'part.bare() && part.trivial(), null, part.isBoolean());', 'true, null, part.isBoolean());'),
 ('D6: literal branch, any copied', 'if (x != null && (x ? one : zero).copies()) {', 'if (x != null) {'),
 ('D6: mirror, any copied', 'if (y != null && (y ? one : zero).copies()) {', 'if (y != null) {'),
 ('D6: middle and literal exchanged', 'return built(inner.scrutinee(), x ? one : zero, built(inner.branch(1), zero, one));', 'return built(inner.scrutinee(), built(inner.branch(1), zero, one), x ? one : zero);'),
 ('D6: middle forgotten', 'built(inner.branch(1), zero, one));', 'zero);'),
 ('D6: a list is proven', 'spine != null && BooleanProof.returnsBoolean(spine.fun()) && ', 'spine != null && '),
 ('D6: proven, forces', 'BooleanProof.returnsBoolean(spine.fun()) && spine.forces() == typeArity(spine)', 'BooleanProof.returnsBoolean(spine.fun())'),
 ('D6: proven, arguments', '\n                && spine.arguments() == valueArity(spine);', ';'),
 ('D6: proven, any constant', 'new Part(Lets.NONE, node, true, null, value instanceof Constant.BoolConst));', 'new Part(Lets.NONE, node, true, null, true));'),
 ('D6: proven, one branch', 'zero.isBoolean() && one.isBoolean());', 'zero.isBoolean() || one.isBoolean());'),
 ('D6: proven, a variable', 'new Part(Lets.NONE, node, true, aliases.get(binder), false));', 'new Part(Lets.NONE, node, true, aliases.get(binder), true));'),
 ('D6: proven, a failure', 'private static final Part FAILS = new Part(Lets.NONE, ERROR, false, null, false);', 'private static final Part FAILS = new Part(Lets.NONE, ERROR, false, null, true);'),
 ('D6: three branches', '} else if (branches.size() != 2) {', '} else if (branches.size() < 2) {'),
 ('D6: one branch', '} else if (branches.size() != 2) {', '} else if (branches.size() == 1) {\n            result = branches.get(0);\n        } else if (branches.size() != 2) {'),
 ('D6: alias of anything forced', 'if (value.bare() && Node.makesAlias(value.core())) aliases', 'if (value.bare() && value.spine() != null) aliases'),
 ('D6: alias past its bindings', 'if (value.bare() && Node.makesAlias', 'if (Node.makesAlias'),
 ('D6: forces of an alias lost', 'new Spine(inner.spine().fun(), inner.spine().forces() + 1, 0) : null;', 'new Spine(inner.spine().fun(), 1, 0) : null;'),
 ('D6: force of a partial application', 'inner.bare() && inner.spine() != null && inner.spine().arguments() == 0\n', 'inner.bare() && inner.spine() != null\n'),
 ('D6: force of error past bindings', 'if (inner.bare() && inner.core() instanceof Node.Error) {', 'if (inner.core() instanceof Node.Error) {'),
 ('D6: error after any function', 'core.isError() || core.trivial() && argument.isError()', 'core.isError() || argument.isError()'),
 ('D6: error argument, bindings of the function lost', 'return FAILS.under(function.lets());', 'return FAILS;'),
 ('D6: error scrutinee, bindings lost', 'return result.under(scrutinee.lets());', 'return core.isError() ? result : result.under(scrutinee.lets());'),
 ('D6: error behind bindings', 'return bare() && core instanceof Node.Error;', 'return core instanceof Node.Error;'),
 ('D6: literal behind bindings', 'return bare() && core instanceof Node.Const(Constant.BoolConst(var value)) ? value : null;', 'return core instanceof Node.Const(Constant.BoolConst(var value)) ? value : null;'),
 ('D6: error in a let body', 'if (value.isError()) {', 'if (value.isError() || body.isError()) {'),
 ('D6: trivial, over-forced', 'spine != null && spine.forces() <= typeArity(spine), spine,', 'spine != null, spine,'),
 ('D6: trivial, under-forced application', '&& spine.forces() == typeArity(spine) && spine.arguments() < valueArity(spine);', '&& spine.arguments() < valueArity(spine);'),
 ('D6: trivial, saturated', 'spine.arguments() < valueArity(spine);', 'spine.arguments() <= valueArity(spine);'),
 ('D6: trivial, any argument', 'spine != null && core.trivial() && argument.bare() && argument.trivial()', 'spine != null && core.trivial()'),
 ('D6: trivial, argument behind bindings', 'argument.bare() && argument.trivial()', 'argument.trivial()'),
 ('D6: trivial, any constr', 'parts.stream().allMatch(part -> part.bare() && part.trivial())', 'true'),
 ('D6: trivial, field behind bindings', 'part.bare() && part.trivial())', 'part.trivial())'),
 ('D6: trivial, a case', 'built(Part condition, Part zero, Part one) {', 'built(Part condition, Part zero, Part one) {\n        if (zero.trivial() && one.trivial()) return new Part(Lets.NONE, new Node.Case(condition.core(), List.of(whole(zero), whole(one))), true, null, zero.isBoolean() && one.isBoolean());'),
 ('D6: order of bindings', 'return this == NONE ? inner : inner == NONE ? this : new Both(this, inner);', 'return this == NONE ? inner : inner == NONE ? this : new Both(inner, this);'),
 ('D6: bindings wrapped inside out', 'for (int i = order.size() - 1; i >= 0; i--) {', 'for (int i = 0; i < order.size(); i++) {'),
 ('D6: copies a variable', 'return isError() || constant() != null;', 'return isError() || constant() != null || bare() && core instanceof Node.Var;'),
 ('D6: copies a function', 'return isError() || constant() != null;', 'return isError() || constant() != null || bare() && core instanceof Node.Lam;'),
 ('D6: a site left out', 'sites.add(numbers.get(site));', 'if (numbers.get(site) % 3 != 0) sites.add(numbers.get(site));'),
]
M3 = [
 ('D7: trace is a unit', 'LOGGING.contains(spine.fun()) || ', ''),
 ('D7: any forces', 'spine.forces() != signature.typeArity()\n                || ', ''),
 ('D7: forces not in the class', 'spine.forces() != signature.typeArity()\n', 'spine.forces() < signature.typeArity()\n'),
 ('D7: too few arguments', '|| spine.count() != signature.valueArity()) return;', '|| spine.count() > signature.valueArity()) return;'),
 ('D7: too many arguments', 'if (signature == null || function.count() >= signature.valueArity()) return;', 'if (signature == null) return;'),
 ('D7: any argument', 'if (function.classes() == null || argument == null) arguments = null;', 'if (function.classes() == null) arguments = null;\n        else if (argument == null) arguments.add(-7);'),
 ('D7: class without the builtin', 'number(keys, "unit " + spine.fun() + " " + arguments)', 'number(keys, "unit " + arguments)'),
 ('D7: class without the arguments', 'number(keys, "unit " + spine.fun() + " " + arguments)', 'number(keys, "unit " + spine.fun())'),
 ('D7: class of unordered arguments', 'number(keys, "unit " + spine.fun() + " " + arguments)', 'number(keys, "unit " + spine.fun() + " " + (arguments.stream().sorted().toList()))'),
 ('D7: constants by text', '"constant " + new String(flat, StandardCharsets.ISO_8859_1)', '"constant " + value'),
 ('D7: constants without their type', '"constant " + new String(flat, StandardCharsets.ISO_8859_1)', '"constant " + (value instanceof org.julclang.core.Constant.ListConst list ? list.values() : new String(flat, StandardCharsets.ISO_8859_1))'),
 ('D7: constants by their size', '"constant " + new String(flat, StandardCharsets.ISO_8859_1)', '"constant " + flat.length'),
 ('D7: text of other bytes', 'StandardCharsets.ISO_8859_1', 'StandardCharsets.UTF_8'),
 ('D7: variables by name', '"variable " + binders.get(binder)', '"variable " + binder.name'),
 ('D7: alias of anything forced', 'if (Node.makesAlias(value)) aliases.put(binder, spines.get(value));', 'if (spines.get(value) != null) aliases.put(binder, spines.get(value));'),
 ('D7: forces of an alias lost', 'spines.put(node, new Spine(spine.fun(), spine.forces() + 1, 0, List.of()));', 'spines.put(node, new Spine(spine.fun(), 1, 0, List.of()));'),
 ('D7: force of a partial application', 'if (spine != null && spine.count() == 0) spines', 'if (spine != null) spines'),
 ('D7: closed regions lead', 'if (!region.open) {\n                roots.add(new Root(node, false));\n                return Trampoline.done(false);\n            }', ''),
 ('D7: effects do not close', 'if (!trivial) region.open = false;', ''),
 ('D7: an error is nothing', 'case Node.Error _ -> Trampoline.done(false);', 'case Node.Error _ -> Trampoline.done(true);'),
 ('D7: any force is trivial', 'return signature != null && spine.forces() <= signature.typeArity();', 'return true;'),
 ('D7: over-forced is trivial', 'return signature != null && spine.forces() <= signature.typeArity();', 'return signature != null;'),
 ('D7: under-forced application is trivial', 'return f && a && signature != null && spine.forces() == signature.typeArity()\n                            && ', 'return f && a && signature != null && '),
 ('D7: saturated application is trivial', 'spine.count() < signature.valueArity();', 'spine.count() <= signature.valueArity();'),
 ('D7: application of anything trivial', 'return f && a && signature', 'return signature'),
 ('D7: any constr is trivial', '.map(_ -> all[0]);', '.map(_ -> true);'),
 ('D7: a let is trivial', 'return false; // a let is not trivial, so nothing after it leads', 'return region.open;'),
 ('D7: a let of anything leads', 'if (!region.open) {\n                    roots.add(new Root(body, true));\n                    return Trampoline.done(false);\n                }', ''),
 ('D7: a body is in its region', 'case Node.Lam(_, var body) -> later(body);', 'case Node.Lam(_, var body) -> walk(body, region).map(_ -> true);'),
 ('D7: a thunk is in its region', 'case Node.Delay(var inner) -> later(inner);', 'case Node.Delay(var inner) -> walk(inner, region).map(_ -> true);'),
 ('D7: a branch is in its region', 'branches.forEach(branch -> roots.add(new Root(branch, true)));\n                return false;', 'region.open = true;\n                walk(branches.getFirst(), region).run();\n                branches.subList(1, branches.size()).forEach(branch -> roots.add(new Root(branch, true)));\n                return false;'),
 ('D7: a scope that is left', 'region.scopes.removeLast();', ''),
 ('D7: order of bindings', 'region.from = index;', ''),
 ('D7: reads what the scope binds', 'if (region.scopes.get(middle).place.start <= place.reads) index = middle + 1;\n            else end = middle;', 'end = middle;'),
 ('D7: the innermost scope', 'if (index >= region.scopes.size()) return false;', 'if (index >= region.scopes.size()) return false;\n        index = region.scopes.size() - 1;'),
 ('D7: one occurrence is enough', 'if (unit.count(scope.place.start, scope.place.end) < 2) return false;', ''),
 ('D7: bits of the leading occurrence', 'saved += bits(occurrence, occurrence) - ', 'saved += bits(node, node) - '),
 ('D7: variables cost a byte', 'variableBits(lambdas);', 'variableBits(1);'),
 ('D7: bits not asked', 'return looks > 0 && saved > 0;', 'return true;'),
 ('D7: a call of three steps is bound', 'if (occurrence != node && steps < PAID_STEPS) return false;', ''),
 ('D7: the leading call too takes four steps', 'occurrence != node && steps < PAID_STEPS', 'steps < PAID_STEPS'),
 ('D7: three steps are enough', 'PAID_STEPS = 4;', 'PAID_STEPS = 3;'),
 ('D7: only some occurrences count', 'if (!unit.live(i)) continue;', 'if (saved > 0) break;\n            if (!unit.live(i)) continue;'),
 ('D7: what is looked at is not bounded', 'if (--looks <= 0) return false;', ''),
 ('D7: what is priced is not bounded', 'while (!pending.isEmpty() && --looks > 0) {', 'while (!pending.isEmpty()) {'),
 ('D7: a price that was cut short counts', 'return looks > 0 && saved > 0;', 'return saved > 0;'),
 ('D7: dropped occurrences are counted', 'if (unit.live(i)) dropAll(unit.nodes.get(i));', ''),
 ('D7: units in dropped ones are counted', 'children(node).forEach(pending::push);\n        }\n    }\n\n    /**\n     * Whether what', '}\n    }\n\n    /**\n     * Whether what'),
 ('D7: not bound in its scope', 'unit.bound.put(scope.place.start, scope.place.end);', ''),
 ('D7: a bound unit is an effect', 'if (unit != null && unit.boundAt(places.get(node).start)) yield Trampoline.done(true);', ''),
 ('D7: the region stays closed', 'region.open = true;\n        return true;', 'return true;'),
 ('D7: bindings inside out', 'for (int i = values.size() - 1; i >= 0; i--) {', 'for (int i = 0; i < values.size(); i++) {'),
 ('D7: readable past its scope', 'readable.remove(classes.get(scope.units.get(i)));', ''),
 ('D7: a site left out', 'sites.add(place.start);', 'if (sites.isEmpty()) sites.add(place.start);'),
]
M5 = [  # D9
 ('D9: negative tags fold', 'tag.signum() >= 0 && tag.compareTo', 'tag.compareTo'),
 ('D9: any tag folds', ' && tag.compareTo(BigInteger.valueOf(MAX_TAG)) <= 0', ' && tag.bitLength() < 63'),
 ('D9: a list of anything folds', '&& type instanceof DefaultUni.Data) {', ') {'),
 ('D9: an element of anything folds', 'if (!(value instanceof Constant.DataConst(var data))) return null;', 'if (!(value instanceof Constant.DataConst(var data))) continue;'),
 ('D9: a fold that grows', 'return bits(made, true) + TAG_BITS <= callBits(term) ? made : null;', 'return made;'),
 ('D9: the shortest padding', 'return bits(made, true) + TAG_BITS', 'return bits(made, false) + TAG_BITS'),
 ('D9: a call is a value', 'if (term instanceof Term.Const || term instanceof Term.Lam || term instanceof Term.Delay) return true;', 'if (term instanceof Term.Const || term instanceof Term.Lam || term instanceof Term.Delay || term instanceof Term.Apply) return true;'),
 ('D9: an over-forced builtin is a value', 'return signature != null && signature.typeArity() == forces;', 'return signature != null && signature.typeArity() <= forces;'),
 ('D9: an under-forced builtin is a value', 'return signature != null && signature.typeArity() == forces;', 'return signature != null && signature.typeArity() >= forces;'),
 ('D9: open values', 'index.candidate[node] = free == 0 && shareable(', 'index.candidate[node] = shareable('),
 ('D9: an open program', 'if (reach[0] != 0) return null;', ''),
 ('D9: a lambda closes nothing', 'case Term.Lam _ -> free = Math.max(0, free - 1);', 'case Term.Lam _ -> { }'),
 ('D9: one read is enough', 'if (reads[id] < 2) continue;', ''),
 ('D9: more than sixty-four', 'proposals < MAX_SHARED; proposals++', 'proposals <= MAX_SHARED; proposals++'),
 ('D9: larger values outside', 'with.sort(Comparator', 'if (false) with.sort(Comparator'),
 ('D9: kept though larger', 'if (builtSize < size) {', 'if (true) {'),
 ('D9: kept though no smaller', 'if (builtSize < size) {', 'if (builtSize <= size) {'),
 ('D9: a refused value is proposed again', 'refused[proposed] = true;', ''),
 ('D9: chosen values counted inside', ': first[id] == node ? node : GONE;', ': node;'),
 ('D9: a value reads itself', 'Integer slot = node == binding ? null : slots.get(index.id[node]);', 'Integer slot = slots.get(index.id[node]);'),
 ('D9: indexes off by one', 'new NamedDeBruijn(BINDER + (slot + 1), depth + inside - slot)', 'new NamedDeBruijn(BINDER + (slot + 1), depth + inside - slot - 1)'),
 ('D9: a force over anything', 'index.forces[node] = chain ? index.forces[children[0]] + 1 : -1;', 'index.forces[node] = index.forces[children[0]] + 1;'),
 ('D9: values sized as first counted', 'saved[id] += here[node] - variable;', 'saved[id] += index.bits[node] - variable;'),
 ('D9: every copy priced as the first', 'saved[id] += here[node] - variable;', 'saved[id] += here[first[id]] - variable;'),
 ('D9: a read priced beside the lambdas', 'here[node] = variableBits(lambdas(index, home, node) + binders(index, home, slot, shared, node) - slot[id]);', 'here[node] = variableBits(1);'),
 ('D9: the new read priced beside the lambdas', 'int variable = variableBits(lambdas(index, home, node) + binders(index, home, slot, shared, node) + 1 - place[node]);', 'int variable = variableBits(1);'),
 ('D9: a binding priced where it is first met', 'long total = saved[id] - (2L * TAG_BITS + own[first[id]]);', 'long total = saved[id] - (2L * TAG_BITS + here[first[id]]);'),
 ('D9: a deep read in a binding costs no more', 'far[value] += 8;', ''),
 ('D9: an integer priced as its program', 'if (padded(constant)) return', 'if (true) return'),
 ('D9: a pair counted as its first', 'valueBits(first, longest) + valueBits(second, longest)', 'valueBits(first, longest)'),
 ('D9: reads in values not reported', 'Term value = rebuild(index, node, 0, slots, slot, node, sites).run();', 'Term value = rebuild(index, node, 0, slots, slot, node, null).run();'),
 ('D9: one name for every binder', 'body = Term.apply(Term.lam(BINDER + (slot + 1), body), value);', 'body = Term.apply(Term.lam(BINDER, body), value);'),
 ('D9: names in identity', "key.add(name.index());", "key.add(name.index()); key.add(name.name());"),
 ('D9: fold numbering', 'next[0] += nodes(term) - 1;', ''),
 ('D9: after the rounds', 'program = walked(ClosedConstants.RULE, "SHARE", program, ClosedConstants.share(program), steps, observer);', 'program = walked(ClosedConstants.RULE, "SHARE", program, ClosedConstants.share(program), steps, observer); program = rounds(program, rules, steps, observer);'),
]
M4 = [  # D3 and I6's fork
 ('D3: mutual recursion is a fixpoint', 'codegen/BoundaryFunctions.java', 'if (name == null || !name.equals(frame.name)) return false;', ''),
 ('D3: duplicate tags', 'codegen/BoundaryFunctions.java', 'if (type instanceof PirType.SumType sum && !distinctTags(sum)) return false;', ''),
 ('D3: a short list fails otherwise (CX60)', 'codegen/BoundaryFunctions.java', 'PirTerm nil = call(type, builtin1(DefaultFun.HeadList, list_));', 'PirTerm nil = new PirTerm.Error(BOOL);'),
 ('D3: fields not ended', 'codegen/BoundaryFunctions.java', 'PirTerm rest = builtin1(DefaultFun.NullList, new PirTerm.Var(tailName(where, expected.size()), LIST_DATA));', 'PirTerm rest = bool(true);'),
 ('D3: a record of any tag', 'codegen/BoundaryFunctions.java', 'case PirType.RecordType record -> constructor(data, pair -> and(equalsInteger(tag(pair), 0),', 'case PirType.RecordType record -> constructor(data, pair -> and(bool(true),'),
 ('D3: bytes without equality (CX2)', 'codegen/BoundaryFunctions.java', 'today(name -> builtin1(DefaultFun.UnBData, data), "#__bytes", new PirType.ByteStringType(), DefaultFun.EqualsByteString)', 'new PirTerm.Let("#__bytes", builtin1(DefaultFun.UnBData, data), bool(true))'),
 ('D3: integers without equality', 'codegen/BoundaryFunctions.java', 'today(name -> builtin1(DefaultFun.UnIData, data), "#__integer", INTEGER, DefaultFun.EqualsInteger)', 'new PirTerm.Let("#__integer", builtin1(DefaultFun.UnIData, data), bool(true))'),
 ('D3: strings not decoded', 'codegen/BoundaryFunctions.java', 'today(name -> builtin1(DefaultFun.DecodeUtf8, builtin1(DefaultFun.UnBData, data)), "#__string", new PirType.StringType(), DefaultFun.EqualsString)', 'today(name -> builtin1(DefaultFun.UnBData, data), "#__string", new PirType.ByteStringType(), DefaultFun.EqualsByteString)'),
 ('D3: Optional Some has the wrong tag', 'codegen/BoundaryFunctions.java', 'and(equalsInteger(tag(pair), 0), fields(fields(pair), List.of(optional.elemType()), "some"))', 'and(equalsInteger(tag(pair), 1), fields(fields(pair), List.of(optional.elemType()), "some"))'),
 ('D3: a sum chain of one', 'codegen/BoundaryFunctions.java', '                    alternatives);', '                    bool(false));'),
 ('D3: list items unchecked', 'codegen/BoundaryFunctions.java', 'and(call(elementType, builtin1(DefaultFun.HeadList, list)), new PirTerm.App(self, builtin1(DefaultFun.TailList, list))));', 'new PirTerm.App(self, builtin1(DefaultFun.TailList, list)));'),
 ('D3: map values unchecked', 'codegen/BoundaryFunctions.java', 'and(call(valueType, builtin1(DefaultFun.SndPair, head)), new PirTerm.App(self, builtin1(DefaultFun.TailList, list)))', 'new PirTerm.App(self, builtin1(DefaultFun.TailList, list))'),
 ('D3: a record root not ended', 'codegen/BoundaryFunctions.java', 'PirTerm fieldsValid = builtin1(DefaultFun.NullList, remainingFields);', 'PirTerm fieldsValid = bool(true);'),
 ('D3: a list root unchecked', 'codegen/BoundaryFunctions.java', 'case PirType.ListType list -> form.listItems(decoded, list.elemType(), "#__d3-root-items");', 'case PirType.ListType list -> bool(true);'),
 ('D3: a fixpoint as a let', 'codegen/BoundaryFunctions.java', 'body = recursive.contains(i)', 'body = false'),
 ('D3: unknown sum tags accepted', 'codegen/BoundaryFunctions.java', 'PirTerm alternatives = bool(false);', 'PirTerm alternatives = bool(true);'),
 ('D3: Bool tag one rejected', 'codegen/BoundaryFunctions.java', 'or(equalsInteger(tag(pair), 0), equalsInteger(tag(pair), 1))', 'equalsInteger(tag(pair), 0)'),
 ('D3: unchecked sum tag', 'codegen/BoundaryFunctions.java', 'equalsInteger(tag(pair), constructor.tag())', 'bool(true)'),
 ('D3: ordering operand limit (CX-R45)', 'codegen/BoundaryFunctions.java', 'alternatives = new PirTerm.IfThenElse(equalsInteger(tag(pair), constructor.tag()),', 'alternatives = new PirTerm.IfThenElse(and(builtin2(DefaultFun.LessThanEqualsInteger, tag(pair), tag(pair)), equalsInteger(tag(pair), constructor.tag())),'),
 ('D11: a check kept in an operand is a site (CX-R41)', 'codegen/BoundaryForms.java', '            if (forms.containsKey(term)) {\n                number += size(children);\n                continue;\n            }\n', ''),
 ('CX-R44: a binder of D3 takes a name the backend knows', 'codegen/BoundaryFunctions.java', 'name = PirHelpers.hygienicName(base, avoid);', 'name = base;'),
 ('CX-R44: a D3 candidate though a binder of the check as it stands is a method', 'codegen/BoundaryForms.java', 'for (String binder : binders) if (reserved.contains(binder)) return Optional.empty();', ''),
 ('CX-R44: the backend names are not given', 'backend/BoundaryFork.java', 'var functions = forms.inFunctionForm(term, reserved);', 'var functions = forms.inFunctionForm(term);'),
 ('CX-R55: a form that reads what its check does not is used', 'codegen/BoundaryForms.java', 'if (!PirClosure.freeVariables(term).containsAll(PirClosure.freeVariables(form))) {', 'if (false) {'),
 ('CX-R55: a form that binds a plain name falls back', 'codegen/BoundaryForms.java', 'throw new IllegalStateException("D3\'s form of a check binds a name the compiler did not invent");', 'found.put(term, Boolean.FALSE); return Trampoline.done(term);'),
 ('CX-R30: an operand binders are checked', 'codegen/BoundaryForms.java', 'if (callers.contains(term)) continue;', ''),
 ('I9: a fixpoint by the object (CX-R22)', 'codegen/BoundaryFunctions.java', 'if (name == null || !name.equals(frame.name)) return false;', 'if (resolve(declared) != frame.type) return false;'),
 ('D11: a root that keeps its dispatcher is a site (CX-R16)', 'codegen/BoundaryForms.java', 'if (form == term) return Trampoline.done(term);', ''),
 ('O16: a method not given shared (CX-R15)', 'uplc/HandlerBindingSharing.java', 'if ((allowed == null || allowed.contains(entry.getKey()))\n                    && found.size()', 'if (found.size()'),
 ('fork: a selection given at any level (CX-R18)', './CompilationContext.java', 'if (heldLog == null || boundaryForms() == null)', 'if (heldLog == null)'),
 ('fork: a candidate that shares otherwise', 'backend/BoundaryFork.java', '&& sharesAsTheFirst(first.sharedSelections(), second.sharedSelections(), second.givenPresent())', ''),
 ('fork: a value the census found goes unshared', 'backend/BoundaryFork.java', 'return was.get(o17).containsAll(found) && is.get(o17).equals(found);', 'return was.get(o17).containsAll(is.get(o17));'),
 ('fork: the selection not given', 'backend/BoundaryFork.java', 'second.giveSharedSelections(first.sharedSelections());', ''),
 ('O17: a given value read once unshared', 'uplc/ClosedValueSharing.java', 'given.contains(candidate.name()) && !entry.getValue().isEmpty()', 'given.contains(candidate.name()) && entry.getValue().size() >= 2'),
 ('O17: a value not given shared', 'uplc/ClosedValueSharing.java', 'candidate != null && given.contains(candidate.name()) &&', 'candidate != null &&'),
 ('fork: no census, D3 taken', 'backend/BoundaryFork.java', 'if (found == null || !is.containsKey(o17)) return false;', 'if (found == null || !is.containsKey(o17)) return true;'),
 ('O16: the size test given or not', 'uplc/HandlerBindingSharing.java', 'if (given == null && encodedSize(result) >= encodedSize(term)) return term;', 'if (encodedSize(result) >= encodedSize(term)) return term;'),
 # 'O16: given nothing, shares' is gone: since CX-R15 an empty selection filters every method out, so removing the
 # early return for it changes nothing (an equivalent mutant, Codex CX-R27).
 ('D11: a compared candidate unreported', 'backend/BoundaryFork.java', 'var report = safeReport.withD3Compared(compared);', 'var report = safeReport;'),
 ('D11: D3 without sites', 'backend/BoundaryFork.java', 'forms.sites(term), d3Report.safe().flatBytes()', 'List.of(), d3Report.safe().flatBytes()'),
 ('M4a: identity kept everywhere', 'codegen/StrictRecordEntrypoint.java', 'rebuilds, forms != null);', 'rebuilds, true);'),
 ('fork: D3 shares more', 'backend/BoundaryFork.java', 'return was.get(o17).containsAll(found) && is.get(o17).equals(found);', 'return is.get(o17).equals(found);'),
 ('fork: O16 shares otherwise', 'backend/BoundaryFork.java', 'if (!Objects.equals(was.get(o16), is.get(o16))) return false;', ''),
 ('fork: an ineligible safe result can lose', 'backend/BoundaryFork.java', '|| safeReport.emitted() == CompactReport.Emitted.PV11_SAFE && !CompactPhase.eligible(safe.program(), first);', ';'),
 ('fork: a tie goes to D3', 'backend/BoundaryFork.java', '&& size(d3) < size(safe);', '&& size(d3) <= size(safe);'),
 ('fork: the first adopted', 'backend/BoundaryFork.java', '        context.adopt(second);\n        var result', '        context.adopt(first);\n        var result'),
 ('fork: an ineligible D3 result', 'backend/BoundaryFork.java', '&& CompactPhase.eligible(d3.program(), second)', ''),
]
M = M0 + [(n, 'CaseSimplify.java', a, b) for n, a, b in M2] + [(n, 'LeadingUnits.java', a, b) for n, a, b in M3] \
    + [(n, 'CompactPhase.java' if n == 'D9: after the rounds' else 'ClosedConstants.java', a, b) for n, a, b in M5] + M4
TESTS = ['org.julclang.compiler.uplc.compact.SingleUseInlineTest', 'org.julclang.compiler.uplc.compact.CompactPhaseTest', 'org.julclang.compiler.uplc.compact.CaseSimplifyTest', 'org.julclang.compiler.uplc.compact.LeadingUnitsTest',
         'org.julclang.compiler.uplc.compact.LedgerEligibilityTest', 'org.julclang.compiler.CompactLevelTest']
RANDOM = {'theChosenProgramIsTheSmaller', 'renamingEveryBinderChangesNoByte', 'namingATermAndBackIsTheIdentity', 'theSameProgramGivesTheSameResult', 'aRunCostsAtMostWhatI5Allows', 'undoingTheBindingsGivesTheProgram', 'theRuleKeepsWhatAProgramDoes', 'oneWalkKeepsWhatAProgramDoes', 'theSitesAreWhatChanged', 'aRunCostsNoMore', 'everyWalkDoesExactlyWhatTheDefinitionsSay', 'eachWalkAloneKeepsWhatAProgramDoes', 'aRunThatSucceedsCostsNoMore',
          'everyCombinationOfRulesKeepsWhatAProgramDoes', 'everyStepOfTheRoundsKeepsWhatAProgramDoes', 'eachFoldIsWhatTheCallEvaluatesTo', 'aFoldNeverGrowsTheProgram'}
only = sys.argv[4:] 
alive = 0
inconclusive = 0
shutil.rmtree(work, ignore_errors=True); os.makedirs(work)
P = 'org.julclang.compiler.uplc.compact.'
def tests(f):
    own = {'ConstantShape.java': [P + 'LedgerEligibilityTest'], 'SameTerm.java': [P + 'LedgerEligibilityTest'],
           'CaseSimplify.java': [P + 'CaseSimplifyTest'], 'LeadingUnits.java': [P + 'LeadingUnitsTest'],
           'SingleUseInline.java': [P + 'SingleUseInlineTest'], 'Trivial.java': [P + 'SingleUseInlineTest'], 'Leading.java': [P + 'SingleUseInlineTest'],
           'LedgerEligibility.java': [P + 'LedgerEligibilityTest'], 'ClosedConstants.java': [P + 'ClosedConstantsTest'],
           'codegen/BoundaryFunctions.java': ['org.julclang.compiler.boundary.BoundaryOracleTest', 'org.julclang.compiler.codegen.BoundaryForkTest', 'org.julclang.compiler.codegen.BoundaryFunctionsTest'],
           'codegen/BoundaryForms.java': ['org.julclang.compiler.boundary.BoundaryOracleTest', 'org.julclang.compiler.codegen.BoundaryForkTest', 'org.julclang.compiler.codegen.BoundaryFunctionsTest'],
           './CompilationContext.java': ['org.julclang.compiler.backend.BoundaryForkSelectionTest', 'org.julclang.compiler.codegen.BoundaryForkTest'],
           'uplc/ClosedValueSharing.java': ['org.julclang.compiler.uplc.ClosedValueSharingTest', 'org.julclang.compiler.codegen.BoundaryForkTest', 'org.julclang.compiler.backend.BoundaryForkSelectionTest', 'org.julclang.compiler.boundary.BoundaryOracleTest'],
           'uplc/HandlerBindingSharing.java': ['org.julclang.compiler.uplc.HandlerBindingSharingTest', 'org.julclang.compiler.codegen.BoundaryForkTest', 'org.julclang.compiler.CompactLevelTest'],
           'codegen/StrictRecordEntrypoint.java': ['org.julclang.compiler.RecordRootSourceMapTest', 'org.julclang.compiler.codegen.BoundaryForkTest', 'org.julclang.compiler.CompactLevelTest'],
           'backend/BoundaryFork.java': ['org.julclang.compiler.backend.BoundaryForkSelectionTest', 'org.julclang.compiler.codegen.BoundaryForkTest', 'org.julclang.compiler.codegen.BoundaryFunctionsTest', 'org.julclang.compiler.boundary.BoundaryOracleTest', 'org.julclang.compiler.CompactLevelTest'], 'CompactPhase.java': [P + 'LedgerEligibilityTest', 'org.julclang.compiler.CompactLevelTest', P + 'SingleUseInlineTest', P + 'ClosedConstantsTest'],
           None: TESTS}
    return own[f] + ([P + 'CompactPhaseTest'] if f and f not in ('ConstantShape.java', 'SameTerm.java') and '/' not in f else [])

def one(i, name, f, a, b):
    if f and expected(f) is None: return name, 'INCONCLUSIVE: the unmutated tests of %s did not end in TIMEOUT=%s s' % (f, os.environ.get('TIMEOUT', '600'))
    out = '%s/classes%d' % (work, i); os.makedirs(out)
    if f:
        s = open(source(f)).read()
        assert s.count(a) >= 1, (name, a)
        s = s.replace(a, b, 1)
        if 'STALE' in b: s = s.replace('    private SingleUseInline() {', '    private static Map<Node.Binder, Integer> STALE;\n\n    private SingleUseInline() {', 1).replace('    static CompactPhase.Walked run(Walk walk, Node program) {', '    static CompactPhase.Walked run(Walk walk, Node program) {\n        if (walk == Walk.FUNCTION) STALE = null;', 1)
        os.makedirs('%s/src%d' % (work, i)); p = '%s/src%d/%s' % (work, i, os.path.basename(f)); open(p, 'w').write(s)
        r = subprocess.run([J + 'javac', '-proc:none', '-nowarn', '-d', out, '-cp', cp, p], capture_output=True, text=True)
        if r.returncode: return name, 'DOES NOT COMPILE ' + r.stderr[:300]
    cmd = [J + 'java', '-Xmx2g', '-Djulc.verifyBinderNamespace=true', '--enable-native-access=ALL-UNNAMED', '-cp', out + ':' + cp, 'org.junit.platform.console.ConsoleLauncher',
           'execute', '--details=tree', '--details-theme=ascii', '--disable-banner', '--disable-ansi-colors'] + ['--select-class=' + t for t in tests(f)]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=int(os.environ.get('TIMEOUT', '600'))); text = r.stdout
    except subprocess.TimeoutExpired: return name, 'killed by time'
    failed = sorted(set(re.findall(r'(\w+)\(\) (?:\d+ ms )?\[X\]', text)))
    rnd = [t for t in failed if t in RANDOM]
    ran = re.search(r'\[\s*(\d+) tests successful\s*\]', text)
    if f is None: return name, 'passes' if r.returncode == 0 and ran else 'FAILS ' + str(failed) + r.stderr[:500] + text[-500:]
    if failed: return name, 'killed random:%s directed:%s' % (','.join(rnd) or '-', ','.join(t for t in failed if t not in RANDOM) or '-')
    # Alive only if the JVM says that every test ran and succeeded: one that crashed, or ran out of memory, is no survivor.
    if r.returncode == 0 and ran and ran.group(1) == str(expected(f)): return name, 'ALIVE'
    return name, 'killed by a crash, exit %d %s' % (r.returncode, ' '.join(r.stderr.split())[:120])

EXPECTED = {}
def expected(f):
    """How many tests run for the file when nothing is changed."""
    if f not in EXPECTED:
        cmd = [J + 'java', '-Xmx2g', '-Djulc.verifyBinderNamespace=true', '--enable-native-access=ALL-UNNAMED', '-cp', cp, 'org.junit.platform.console.ConsoleLauncher',
               'execute', '--details=summary', '--disable-banner', '--disable-ansi-colors'] + ['--select-class=' + t for t in tests(f)]
        try:
            p = subprocess.run(cmd, capture_output=True, text=True, timeout=int(os.environ.get('TIMEOUT', '600'))); text = p.stdout
        except subprocess.TimeoutExpired:
            # The unmutated tests did not end in the time a mutant gets: a mutant "killed by time" would say nothing.
            EXPECTED[f] = None
            return None
        m = re.search(r'\[\s*(\d+) tests successful\s*\]', text)
        found = re.search(r'\[\s*(\d+) tests found\s*\]', text)
        # Every test that was found ran and succeeded, and no class failed before its tests.
        assert p.returncode == 0 and m and found and 0 < int(m.group(1)) == int(found.group(1)) and re.search(r'\[\s*0 containers failed\s*\]', text), (f, p.returncode, text[-500:])
        EXPECTED[f] = int(m.group(1))
    return EXPECTED[f]

from concurrent.futures import ThreadPoolExecutor
# A mutant whose text is no longer in the source says nothing, so all are looked for before any is run.
for n, f, a, b in M: assert open(source(f)).read().count(a) >= 1, 'not in %s: %s' % (f, n)
todo = [m for m in M if not only or any(o in m[0] for o in only)]
with ThreadPoolExecutor(int(os.environ.get('JOBS', '4'))) as pool:
    for f, n in pool.map(lambda f: (f, expected(f)), sorted({m[1] for m in todo}, key=str)):
        print('%s: %s' % (f, 'the unmutated tests did not end in time, INCONCLUSIVE' if n is None else '%d tests' % n), flush=True)
with ThreadPoolExecutor(int(os.environ.get('JOBS', '4'))) as pool:
    for name, verdict in pool.map(lambda t: one(t[0], *t[1]), enumerate(todo)):
        alive += verdict.startswith('ALIVE'); inconclusive += verdict.startswith('INCONCLUSIVE'); print('%-46s %s' % (name, verdict), flush=True)
print('%d mutants, %d alive, %d inconclusive' % (len(todo), alive, inconclusive))
