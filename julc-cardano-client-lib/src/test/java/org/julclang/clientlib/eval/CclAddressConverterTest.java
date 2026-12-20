package org.julclang.clientlib.eval;

import org.julclang.ledger.Address;
import org.julclang.ledger.Credential;
import org.julclang.ledger.OutputDatum;
import org.julclang.ledger.StakingCredential;
import org.julclang.ledger.TxOut;
import org.julclang.ledger.Value;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class CclAddressConverterTest {

    private static Address pointer(String header, String fields) {
        var bytes = HexFormat.of().parseHex(header + "01".repeat(28) + fields);
        return CclAddressConverter.fromCclAddress(new com.bloxbean.cardano.client.address.Address(bytes));
    }

    @Test
    void pointerIsNotAStakingHash() {
        var key = pointer("40", "010101");
        var script = pointer("50", "81000102");
        assertInstanceOf(Credential.PubKeyCredential.class, key.credential());
        assertInstanceOf(Credential.ScriptCredential.class, script.credential());
        assertEquals(new StakingCredential.StakingPtr(BigInteger.ONE, BigInteger.ONE, BigInteger.ONE),
                key.stakingCredential().orElseThrow());
        assertEquals(new StakingCredential.StakingPtr(BigInteger.valueOf(128), BigInteger.ONE, BigInteger.TWO),
                script.stakingCredential().orElseThrow());
    }

    @Test
    void pointerBoundsAreAppliedBeforeNarrowing() {
        var max = pointer("40", "8fffffff7f83ff7f83ff7f");
        assertEquals(new StakingCredential.StakingPtr(BigInteger.valueOf(0xffffffffL),
                BigInteger.valueOf(65535), BigInteger.valueOf(65535)), max.stakingCredential().orElseThrow());
        for (var fields : new String[]{"90808080000102", "0184800002", "01029080808001"}) {
            assertEquals(new StakingCredential.StakingPtr(BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO),
                    pointer("40", fields).stakingCredential().orElseThrow());
        }
        assertThrows(IllegalArgumentException.class, () -> pointer("40", "010280"));
    }

    @Test
    void v4RejectsPointerAddressesDuringCollection() {
        var out = new TxOut(pointer("40", "010101"), Value.zero(), new OutputDatum.NoOutputDatum(), Optional.empty());
        var error = assertThrows(BadTranslationException.class, () -> DijkstraContext.output(out));
        assertEquals("PointerPresentInOutput", error.contextError().name());
    }

    @Test
    void fromBech32_enterprisePubKey() {
        // Build an enterprise PubKey address using CCL
        byte[] pubKeyHash = new byte[28];
        java.util.Arrays.fill(pubKeyHash, (byte) 0x01);

        var cclAddr = com.bloxbean.cardano.client.address.AddressProvider
                .getEntAddress(
                        com.bloxbean.cardano.client.address.Credential.fromKey(pubKeyHash),
                        com.bloxbean.cardano.client.common.model.Networks.testnet());
        Address address = CclAddressConverter.fromCclAddress(
                new com.bloxbean.cardano.client.address.Address(cclAddr.toBech32()));

        assertNotNull(address);
        assertInstanceOf(Credential.PubKeyCredential.class, address.credential());
        assertTrue(address.stakingCredential().isEmpty());
    }

    @Test
    void fromBech32_scriptAddress() {
        // Build a script address using CCL's Address utilities
        byte[] scriptHash = new byte[28];
        java.util.Arrays.fill(scriptHash, (byte) 0xAB);

        var cclAddr = com.bloxbean.cardano.client.address.AddressProvider
                .getEntAddress(
                        com.bloxbean.cardano.client.address.Credential.fromScript(scriptHash),
                        com.bloxbean.cardano.client.common.model.Networks.testnet());

        Address address = CclAddressConverter.fromCclAddress(
                new com.bloxbean.cardano.client.address.Address(cclAddr.toBech32()));

        assertNotNull(address);
        assertInstanceOf(Credential.ScriptCredential.class, address.credential());
    }

    @Test
    void fromBech32_baseAddress_pubKeyWithStaking() {
        // Base testnet address with staking credential
        // Use AddressService to create one
        byte[] paymentHash = new byte[28];
        byte[] stakingHash = new byte[28];
        java.util.Arrays.fill(paymentHash, (byte) 0x01);
        java.util.Arrays.fill(stakingHash, (byte) 0x02);

        var cclAddr = com.bloxbean.cardano.client.address.AddressProvider
                .getBaseAddress(
                        com.bloxbean.cardano.client.address.Credential.fromKey(paymentHash),
                        com.bloxbean.cardano.client.address.Credential.fromKey(stakingHash),
                        com.bloxbean.cardano.client.common.model.Networks.testnet());

        Address address = CclAddressConverter.fromCclAddress(
                new com.bloxbean.cardano.client.address.Address(cclAddr.toBech32()));

        assertNotNull(address);
        assertInstanceOf(Credential.PubKeyCredential.class, address.credential());
        assertTrue(address.stakingCredential().isPresent());
        assertInstanceOf(StakingCredential.StakingHash.class, address.stakingCredential().get());

        var stakingCred = (StakingCredential.StakingHash) address.stakingCredential().get();
        assertInstanceOf(Credential.PubKeyCredential.class, stakingCred.credential());
    }
}
