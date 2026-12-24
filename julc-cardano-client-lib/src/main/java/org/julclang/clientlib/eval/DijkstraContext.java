package org.julclang.clientlib.eval;

import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.transaction.raw.RawAccountBalanceInterval;
import com.bloxbean.cardano.client.transaction.raw.RawCredential;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import org.julclang.core.PlutusData;
import org.julclang.core.cbor.PlutusDataCborDecoder;
import org.julclang.ledger.*;

import java.math.BigInteger;
import java.util.*;
import java.util.function.BiFunction;

import static org.julclang.core.PlutusData.*;
import static org.julclang.ledger.PlutusDataHelper.*;

/** List-encoded Plutus V4 data, following PlutusLedgerApi.V4.Contexts and Dijkstra.TxInfo. */
final class DijkstraContext {
    // Guarding has no V3 purpose. Its index counts every guard, including key credentials.
    record Entry(String hash, ScriptPurpose purpose, int index, PlutusData data) {
        PlutusData hashData() {
            return bytes(HexFormat.of().parseHex(hash));
        }

        PlutusData key() {
            return switch (purpose) {
                case null -> constr(6, hashData(), integer(index));
                case ScriptPurpose.Minting(var policy) -> constr(0, hashData(), policy.toPlutusData());
                case ScriptPurpose.Spending(var ref) -> constr(1, hashData(), reference(ref));
                case ScriptPurpose.Rewarding(var account) -> constr(2, hashData(), account.toPlutusData());
                case ScriptPurpose.Certifying(var ix, var cert) -> constr(3, hashData(), integer(ix), certificate(cert));
                case ScriptPurpose.Voting(var voter) -> constr(4, hashData(), voter.toPlutusData());
                case ScriptPurpose.Proposing(var ix, var procedure) -> constr(5, hashData(), integer(ix), proposal(procedure));
            };
        }
    }

    final RawTxBody body;
    final TxInfo info;
    final List<Credential> guards;
    final Map<Credential, Optional<PlutusData>> required = new TreeMap<>(LedgerOrder.LEDGER_CREDENTIAL);
    final Map<Long, Entry> entries = new TreeMap<>();
    final Map<byte[], BigInteger> deposits = new TreeMap<>(LedgerOrder.ACCOUNT);
    private final OptionalInt index;
    private final List<DijkstraContext> children;

    DijkstraContext(RawTxBody body, OptionalInt index, TxInfo info, List<DijkstraContext> children) {
        this.body = body;
        this.index = index;
        this.info = info;
        this.children = List.copyOf(children);
        guards = body.guards().orElse(List.of()).stream().map(DijkstraContext::credential).toList();
        if (new HashSet<>(guards).size() != guards.size()) throw new IllegalArgumentException("Duplicate guard");
        for (var guard : body.requiredTopLevelGuards()) {
            var key = credential(guard.credential());
            var datum = Optional.ofNullable(guard.data()).map(d -> PlutusDataCborDecoder.decode(d.span().bytes()));
            if (key instanceof Credential.PubKeyCredential && datum.isPresent()) {
                throw new IllegalArgumentException("Key guard cannot receive a datum");
            }
            if (required.put(key, datum) != null) throw new IllegalArgumentException("Duplicate required guard");
        }
        for (var deposit : body.directDeposits()) deposits.put(deposit.rewardAccount(), deposit.coin());
    }

    private static Credential credential(RawCredential credential) {
        return credential.isScript() ? new Credential.ScriptCredential(ScriptHash.of(credential.hash()))
                : new Credential.PubKeyCredential(PubKeyHash.of(credential.hash()));
    }

    void checkDisjointInputs() {
        var spent = new HashSet<TxOutRef>();
        for (var input : info.inputs()) spent.add(input.outRef());
        for (var ref : info.referenceInputs()) {
            if (spent.contains(ref.outRef())) throw new BadTranslationException(
                    BadTranslationException.ContextError.ReferenceInputsNotDisjointFromInputs, ref.outRef().toString());
        }
    }

    void checkLegacy() {
        String unsupported = "Dijkstra body cannot be translated to a legacy script context";
        if (index.isPresent() || !deposits.isEmpty() || !body.accountBalanceIntervals().isEmpty()) {
            throw new IllegalArgumentException(unsupported);
        }
        if (!body.startingAccountBalanceIntervals().isEmpty()) {
            throw new BadTranslationException(
                    BadTranslationException.ContextError.StartingAccountBalanceIntervalsNotSupported, unsupported);
        }
        if (!required.isEmpty() || guards.stream().anyMatch(Credential.ScriptCredential.class::isInstance)) {
            throw new IllegalArgumentException(unsupported);
        }
    }

    private static long pointer(Redeemer r) {
        return OriginalTxBytes.pointer(r.getTag().value, r.getIndex().longValueExact());
    }

    void add(Redeemer r, CclTxConverter converter, BiFunction<ScriptPurpose, TxInfo, String> resolve) {
        int ix = r.getIndex().intValueExact();
        String hash;
        ScriptPurpose purpose = null;
        if (r.getTag() == RedeemerTag.Guarding) {
            if (ix < 0 || ix >= guards.size() || !(guards.get(ix) instanceof Credential.ScriptCredential script)) {
                throw new IllegalArgumentException("Guarding[" + ix + "] does not identify a script guard");
            }
            hash = HexFormat.of().formatHex(script.hash().hash());
        } else {
            purpose = converter.redeemerToScriptPurpose(r);
            hash = resolve.apply(purpose, info);
        }
        if (entries.put(pointer(r), new Entry(hash, purpose, ix, converter.redeemerData(r))) != null) {
            throw new IllegalArgumentException("Duplicate redeemer " + r.getTag() + "[" + ix + "]");
        }
    }

    Entry entry(Redeemer r) {
        return entries.get(pointer(r));
    }

    PlutusData argument(Entry entry) {
        PlutusData scriptInfo = switch (entry.purpose()) {
            case null -> constr(6, integer(entry.index()), index.isPresent() ? constr(1)
                    : constr(0, DijkstraBatch.encode(this, children, guards.get(entry.index()))));
            case ScriptPurpose.Spending(var ref) -> constr(1, reference(ref),
                    encodeOptional(JulcTransactionEvaluator.spendingDatum(ref, info), d -> d));
            case ScriptPurpose.Certifying(var ix, var cert) -> constr(3, integer(ix), certificate(cert));
            case ScriptPurpose.Proposing(var ix, var procedure) -> constr(5, integer(ix), proposal(procedure));
            default -> entry.purpose().toPlutusData();
        };
        return list(txInfo(), entry.data(), scriptInfo, entry.hashData());
    }

    PlutusData txInfo() {
        checkDisjointInputs();
        var redeemers = new MapData(entries.values().stream().map(e -> new Pair(e.key(), e.data())).toList());
        return list(info.id().toPlutusData(), index.isPresent() ? constr(0, integer(index.getAsInt())) : constr(1),
                encodeList(info.inputs(), DijkstraContext::input), encodeList(info.referenceInputs(), DijkstraContext::input),
                encodeList(info.outputs(), DijkstraContext::output), info.mint().toPlutusData(),
                encodeList(info.certificates(), DijkstraContext::certificate),
                encodeJulcMap(info.withdrawals(), Credential::toPlutusData, PlutusData::integer),
                accounts(deposits), intervals(body.accountBalanceIntervals()),
                list(bound(info.validRange().from()), bound(info.validRange().to())),
                encodeList(guards, Credential::toPlutusData),
                encodeMap(required, Credential::toPlutusData, opt -> encodeOptional(opt, d -> d)),
                redeemers, encodeJulcMap(info.datums(), DatumHash::toPlutusData, d -> d),
                encodeJulcMap(info.votes(), Voter::toPlutusData,
                        m -> encodeJulcMap(m, DijkstraContext::actionId, Vote::toPlutusData)),
                encodeList(info.proposalProcedures(), DijkstraContext::proposal),
                encodeOptional(info.currentTreasuryAmount(), PlutusData::integer),
                integer(info.treasuryDonation().orElse(BigInteger.ZERO)));
    }

    static PlutusData accounts(Map<byte[], BigInteger> accounts) {
        return encodeMap(accounts, k -> CclTxConverter.accountCredential(k).toPlutusData(), PlutusData::integer);
    }

    static PlutusData intervals(List<RawAccountBalanceInterval> intervals) {
        var sorted = new TreeMap<byte[], PlutusData>(LedgerOrder.ACCOUNT);
        for (var i : intervals) {
            if (i.exact() == null && i.lower() == null && i.upper() == null) {
                throw new IllegalArgumentException("Missing both account balance bounds");
            }
            var value = i.exact() != null ? constr(3, integer(i.exact()))
                    : i.lower() == null ? constr(1, integer(i.upper()))
                    : i.upper() == null ? constr(0, integer(i.lower()))
                    : constr(2, integer(i.lower()), integer(i.upper()));
            sorted.put(i.rewardAccount(), value);
        }
        return encodeMap(sorted, k -> CclTxConverter.accountCredential(k).toPlutusData(), d -> d);
    }

    private static PlutusData bound(IntervalBound bound) {
        return bound.boundType() instanceof IntervalBoundType.Finite(var t) ? constr(0, integer(t)) : constr(1);
    }

    private static PlutusData reference(TxOutRef ref) {
        return list(ref.txId().toPlutusData(), integer(ref.index()));
    }

    static PlutusData input(TxInInfo input) {
        return list(reference(input.outRef()), output(input.resolved()));
    }

    static PlutusData output(TxOut out) {
        var address = out.address();
        var stake = encodeOptional(address.stakingCredential(), credential -> switch (credential) {
            case StakingCredential.StakingHash(var hash) -> hash.toPlutusData();
            case StakingCredential.StakingPtr ignored -> throw new BadTranslationException(
                    BadTranslationException.ContextError.PointerPresentInOutput, "V4 pointer address");
        });
        return list(list(address.credential().toPlutusData(), stake), out.value().toPlutusData(),
                out.datum().toPlutusData(), encodeOptional(out.referenceScript(), ScriptHash::toPlutusData));
    }

    static PlutusData certificate(TxCert cert) {
        return switch (cert) {
            case TxCert.RegStaking(var cred, var deposit) -> constr(0, cred.toPlutusData(), integer(deposit.orElseThrow()));
            case TxCert.UnRegStaking(var cred, var refund) -> constr(1, cred.toPlutusData(), integer(refund.orElseThrow()));
            default -> cert.toPlutusData();
        };
    }

    static PlutusData actionId(GovernanceActionId id) {
        return list(id.txId().toPlutusData(), integer(id.govActionIx()));
    }

    static PlutusData proposal(ProposalProcedure p) {
        var action = switch (p.governanceAction()) {
            case GovernanceAction.ParameterChange(var prev, var params, var script) ->
                    constr(0, previous(prev), params, encodeOptional(script, ScriptHash::toPlutusData));
            case GovernanceAction.HardForkInitiation(var prev, var version) ->
                    constr(1, previous(prev), list(integer(version.major()), integer(version.minor())));
            case GovernanceAction.TreasuryWithdrawals a -> a.toPlutusData();
            case GovernanceAction.NoConfidence(var prev) -> constr(3, previous(prev));
            case GovernanceAction.UpdateCommittee(var prev, var removed, var added, var quorum) ->
                    constr(4, previous(prev), encodeList(removed, Credential::toPlutusData),
                            encodeJulcMap(added, Credential::toPlutusData, PlutusData::integer),
                            list(integer(quorum.numerator()), integer(quorum.denominator())));
            case GovernanceAction.NewConstitution(var prev, var constitution) ->
                    constr(5, previous(prev), list(encodeOptional(constitution.script(), ScriptHash::toPlutusData)));
            case GovernanceAction.InfoAction a -> a.toPlutusData();
        };
        return list(integer(p.deposit()), p.returnAddress().toPlutusData(), action);
    }

    private static PlutusData previous(Optional<GovernanceActionId> id) {
        return encodeOptional(id, DijkstraContext::actionId);
    }
}
