package org.julclang.stdlib.lib;

import org.julclang.core.PlutusData;
import org.julclang.ledger.TxInInfo;
import org.julclang.ledger.TxInfo;
import org.julclang.ledger.TxOutRef;
import org.julclang.ledger.Value;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;
import java.util.Optional;

/**
 * <strong>Experimental (ADR-080).</strong> Shared lookups for validators that read several keys. Measure the entire script
 * and its execution costs before choosing these helpers.
 */
@OnchainLibrary
public class CompactLookupLib {

    /**
     * Opt-in lookup for scripts that share the policy search with other reads, including
     * {@link #lovelaceOf}. Pass keys encoded once with {@link Builtins#bData(byte[])}.
     * The first matching policy and token decide. An absent key gives zero.
     * Both searches are recursive, so very large inputs can exhaust the JVM stack off-chain.
     */
    public static BigInteger assetOf(Value value, PlutusData.BytesData policy, PlutusData.BytesData token) {
        var tokens = ValuesLib._tokensOf(Builtins.unMapData(value), policy);
        return lookupAmount(Builtins.unMapData(tokens), token);
    }

    private static BigInteger lookupAmount(PlutusData pairs, PlutusData.BytesData token) {
        if (Builtins.nullList(pairs)) return BigInteger.ZERO;
        var pair = Builtins.headList(pairs);
        if (Builtins.equalsData(Builtins.fstPair(pair), token)) {
            return Builtins.unIData(Builtins.sndPair(pair));
        }
        return lookupAmount(Builtins.tailList(pairs), token);
    }

    /** Read ADA by key through the same search as {@link #assetOf}. */
    public static BigInteger lovelaceOf(Value value) {
        var empty = Builtins.bData(Builtins.emptyByteString());
        return assetOf(value, empty, empty);
    }

    /**
     * Check every quantity in a token map, including entries after a mismatch.
     * An empty map passes. Require presence separately when checking a mint or burn.
     * This recursive traversal uses JVM stack off-chain.
     */
    public static boolean allTokenAmountsEqual(PlutusData.MapData tokens, BigInteger expected) {
        return checkAmounts(Builtins.unMapData(tokens), expected, true);
    }

    private static boolean checkAmounts(PlutusData pairs, BigInteger expected, boolean ok) {
        if (Builtins.nullList(pairs)) return ok;
        var amount = Builtins.unIData(Builtins.sndPair(Builtins.headList(pairs)));
        boolean matches = amount.compareTo(expected) == 0;
        return checkAmounts(Builtins.tailList(pairs), expected, matches && ok);
    }

    /**
     * Scan all spending inputs for the supplied transaction id and index.
     * Return the last match, or empty if absent. The caller supplies the reference
     * and remains responsible for checking the script purpose.
     */
    public static Optional<TxInInfo> findInput(TxInfo tx, TxOutRef ref) {
        Optional<TxInInfo> result = Optional.empty();
        for (TxInInfo input : tx.inputs()) {
            if (Builtins.equalsData(input.outRef(), ref)) {
                result = Optional.of(input);
            }
        }
        return result;
    }
}
