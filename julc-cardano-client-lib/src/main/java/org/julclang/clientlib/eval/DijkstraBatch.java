package org.julclang.clientlib.eval;

import org.julclang.core.PlutusData;
import org.julclang.ledger.*;

import java.math.BigInteger;
import java.util.*;

import static org.julclang.core.PlutusData.*;
import static org.julclang.ledger.PlutusDataHelper.*;

/** The extra view visible only to a top-level GuardingScript, children first and parent last. */
final class DijkstraBatch {
    private final List<PlutusData> ids = new ArrayList<>();
    private final List<PlutusData> inputs = new ArrayList<>();
    private final List<PlutusData> references = new ArrayList<>();
    private final List<PlutusData> outputs = new ArrayList<>();
    private final Map<byte[], Map<byte[], BigInteger>> mints = new TreeMap<>(LedgerOrder.BYTES);
    private final Map<byte[], Map<byte[], BigInteger>> burns = new TreeMap<>(LedgerOrder.BYTES);
    private final List<PlutusData> certs = new ArrayList<>();
    private final Map<byte[], BigInteger> withdrawals = new TreeMap<>(LedgerOrder.ACCOUNT);
    private final Map<byte[], BigInteger> deposits = new TreeMap<>(LedgerOrder.ACCOUNT);
    private BigInteger lower;
    private BigInteger upper;
    private final List<Credential> guards = new ArrayList<>();
    private final Set<Credential> required = new TreeSet<>(LedgerOrder.LEDGER_CREDENTIAL);
    private final Set<byte[]> hashes = new TreeSet<>(LedgerOrder.BYTES);
    private final Map<byte[], PlutusData> datums = new TreeMap<>(LedgerOrder.BYTES);
    private final Map<Voter, Map<GovernanceActionId, Vote>> votes = new TreeMap<>(LedgerOrder.VOTER);
    private final List<PlutusData> proposals = new ArrayList<>();
    private Optional<BigInteger> treasury = Optional.empty();
    private BigInteger donation = BigInteger.ZERO;
    private final Map<byte[], PlutusData> guardDatums = new TreeMap<>(LedgerOrder.BYTES);

    static PlutusData encode(DijkstraContext parent, List<DijkstraContext> children, Credential guard) {
        var batch = new DijkstraBatch();
        for (var child : children) batch.add(child, guard);
        batch.add(parent, guard);
        return list(encodeList(children, DijkstraContext::txInfo),
                encodeMap(batch.guardDatums, PlutusData::bytes, d -> d),
                DijkstraContext.intervals(parent.body.startingAccountBalanceIntervals()), batch.simplified());
    }

    private void add(DijkstraContext context, Credential guard) {
        var info = context.info;
        if (context.required.containsKey(guard)) {
            guardDatums.put(info.id().hash(), context.required.get(guard).orElseThrow(() ->
                    new IllegalArgumentException("Missing required guard datum for " + info.id())));
        }
        ids.add(info.id().toPlutusData());
        for (var input : info.inputs()) inputs.add(DijkstraContext.input(input));
        for (var ref : info.referenceInputs()) references.add(DijkstraContext.input(ref));
        for (var output : info.outputs()) outputs.add(DijkstraContext.output(output));
        for (var policy : info.mint().inner().keys()) {
            var assets = info.mint().inner().get(policy);
            for (var token : assets.keys()) {
                var amount = assets.get(token);
                if (amount.signum() == 0) continue;
                var totals = amount.signum() > 0 ? mints : burns;
                totals.computeIfAbsent(policy.hash(), k -> new TreeMap<>(LedgerOrder.BYTES))
                        .merge(token.name(), amount, BigInteger::add);
            }
        }
        for (var cert : info.certificates()) certs.add(DijkstraContext.certificate(cert));
        for (var withdrawal : context.body.withdrawals()) {
            withdrawals.merge(withdrawal.rewardAccount(), withdrawal.coin(), BigInteger::add);
        }
        context.deposits.forEach((k, v) -> deposits.merge(k, v, BigInteger::add));
        if (info.validRange().from().boundType() instanceof IntervalBoundType.Finite(var t)) {
            lower = lower == null ? t : lower.max(t);
        }
        if (info.validRange().to().boundType() instanceof IntervalBoundType.Finite(var t)) {
            upper = upper == null ? t : upper.min(t);
        }
        guards.addAll(context.guards);
        required.addAll(context.required.keySet());
        for (var entry : context.entries.values()) hashes.add(HexFormat.of().parseHex(entry.hash()));
        for (var key : info.datums().keys()) datums.putIfAbsent(key.hash(), info.datums().get(key));
        for (var voter : info.votes().keys()) {
            var ballot = info.votes().get(voter);
            var merged = votes.computeIfAbsent(voter, k -> new TreeMap<>(LedgerOrder.GOV_ACTION_ID));
            // W51 VotingProcedures replaces an earlier vote for the same voter and action.
            for (var key : ballot.keys()) merged.put(key, ballot.get(key));
        }
        for (var proposal : info.proposalProcedures()) proposals.add(DijkstraContext.proposal(proposal));
        if (treasury.isEmpty()) treasury = info.currentTreasuryAmount();
        donation = donation.add(info.treasuryDonation().orElse(BigInteger.ZERO));
    }

    private static PlutusData assets(Map<byte[], Map<byte[], BigInteger>> amounts) {
        return encodeMap(amounts, PlutusData::bytes, m -> encodeMap(m, PlutusData::bytes, PlutusData::integer));
    }

    private PlutusData simplified() {
        return list(new ListData(ids), new ListData(inputs), new ListData(references), new ListData(outputs),
                assets(mints), assets(burns), new ListData(certs), DijkstraContext.accounts(withdrawals),
                DijkstraContext.accounts(deposits),
                list(encodeOptional(Optional.ofNullable(lower), PlutusData::integer),
                        encodeOptional(Optional.ofNullable(upper), PlutusData::integer)),
                encodeList(guards, Credential::toPlutusData), encodeList(required, Credential::toPlutusData),
                encodeList(hashes, PlutusData::bytes), encodeMap(datums, PlutusData::bytes, d -> d),
                encodeMap(votes, Voter::toPlutusData, m -> encodeMap(m, DijkstraContext::actionId, Vote::toPlutusData)),
                new ListData(proposals), encodeOptional(treasury, PlutusData::integer), integer(donation));
    }
}
