package org.julclang.clientlib.eval;

import com.bloxbean.cardano.client.address.AddressType;
import com.bloxbean.cardano.client.address.util.AddressUtil;
import org.julclang.ledger.Address;
import org.julclang.ledger.Credential;
import org.julclang.ledger.PubKeyHash;
import org.julclang.ledger.ScriptHash;
import org.julclang.ledger.StakingCredential;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * Converts CCL bech32 address strings to JuLC {@link Address}.
 */
final class CclAddressConverter {

    private CclAddressConverter() {}

    /**
     * Parse a bech32 address string into a JuLC {@link Address}.
     */
    static Address fromBech32(String bech32) {
        var cclAddr = new com.bloxbean.cardano.client.address.Address(bech32);
        return fromCclAddress(cclAddr);
    }

    /**
     * Whether {@code address} is a Byron (bootstrap) address, which a script context cannot express ({@code transAddr},
     * cardano-ledger-core Plutus/TxInfo.hs). CCL renders one in base58, and its header's address type is 8.
     */
    static boolean isByron(String address) {
        if (address == null || address.startsWith("addr")) {
            return false; // a Shelley address in bech32
        }
        try {
            byte[] bytes = AddressUtil.addressToBytes(address);
            return bytes.length > 0 && (bytes[0] & 0xf0) == 0x80;
        } catch (Exception e) {
            return false; // not an address CCL can read: the conversion reports it
        }
    }

    /**
     * Convert a CCL {@link com.bloxbean.cardano.client.address.Address} to JuLC {@link Address}.
     */
    static Address fromCclAddress(com.bloxbean.cardano.client.address.Address cclAddr) {
        // Payment credential
        Credential paymentCred = extractPaymentCredential(cclAddr);

        // Staking credential (optional)
        Optional<StakingCredential> stakingCred = extractStakingCredential(cclAddr);

        return new Address(paymentCred, stakingCred);
    }

    private static Credential extractPaymentCredential(com.bloxbean.cardano.client.address.Address cclAddr) {
        byte[] paymentHash = cclAddr.getPaymentCredentialHash()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Address has no payment credential: " + cclAddr.toBech32()));

        if (cclAddr.isScriptHashInPaymentPart()) {
            return new Credential.ScriptCredential(ScriptHash.of(paymentHash));
        } else {
            return new Credential.PubKeyCredential(PubKeyHash.of(paymentHash));
        }
    }

    private static Optional<StakingCredential> extractStakingCredential(
            com.bloxbean.cardano.client.address.Address cclAddr) {
        AddressType addrType = cclAddr.getAddressType();

        // Enterprise and Reward addresses have no delegation part
        if (addrType == AddressType.Enterprise || addrType == AddressType.Reward) {
            return Optional.empty();
        }

        if (addrType == AddressType.Ptr) {
            var bytes = ByteBuffer.wrap(cclAddr.getDelegationCredentialHash().orElseThrow());
            long slot = component(bytes);
            long tx = component(bytes);
            long cert = component(bytes);
            if (bytes.hasRemaining()) throw new IllegalArgumentException("Trailing pointer address bytes");
            // Ledger.Credential.mkPtrNormalized resets the entire pointer on overflow.
            if (slot > 0xffff_ffffL || tx > 0xffff || cert > 0xffff) {
                return Optional.of(new StakingCredential.StakingPtr(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO));
            }
            return Optional.of(new StakingCredential.StakingPtr(
                    BigInteger.valueOf(slot), BigInteger.valueOf(tx), BigInteger.valueOf(cert)));
        }

        return cclAddr.getDelegationCredentialHash().map(delegHash -> {
            Credential delegCred;
            if (cclAddr.isScriptHashInDelegationPart()) {
                delegCred = new Credential.ScriptCredential(ScriptHash.of(delegHash));
            } else {
                delegCred = new Credential.PubKeyCredential(PubKeyHash.of(delegHash));
            }
            return new StakingCredential.StakingHash(delegCred);
        });
    }

    // CCL Pointer narrows indices to int. Preserve overflow until all three bounds have been checked.
    private static long component(ByteBuffer bytes) {
        long value = 0;
        while (bytes.hasRemaining()) {
            int b = Byte.toUnsignedInt(bytes.get());
            if (value <= 0xffff_ffffL) value = (value << 7) | (b & 0x7f);
            if (b < 0x80) return value;
        }
        throw new IllegalArgumentException("Truncated pointer address");
    }
}
