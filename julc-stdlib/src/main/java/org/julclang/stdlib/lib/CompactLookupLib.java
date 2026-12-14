package org.julclang.stdlib.lib;

import org.julclang.core.PlutusData;
import org.julclang.ledger.Value;
import org.julclang.stdlib.Builtins;
import org.julclang.stdlib.annotation.OnchainLibrary;

import java.math.BigInteger;

/**
 * Shared lookups for validators that read several keys. Measure the entire script
 * and its execution costs before choosing these alternatives to ValuesLib.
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
}
