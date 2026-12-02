package org.julclang.e2e;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Offline: how the V11 gate reads the node's report of a failure. Nothing here needs a node. */
@Tag("onchain-harness")
@Tag("compact-onchain")
class CompactGateReportTest {

    private static final String HASH = "b6aff5108eb1cca02da5dbd310c52d2e88c9ab29b501ce53e5e92deb";

    private static String report(String hash, String cause, String logs) {
        return "Command failed: transaction calculate-plutus-script-cost\n"
                + "Error: Plutus script at: ScriptWitnessIndexTxIn 0 with hash: Just \"" + hash + "\" errored with: Script hash: 581c" + hash + "\n"
                + "Script language: PlutusV3\n   TxInfo:\n     Fee: 1\n"
                + "Script evaluation error: An error has occurred:\n"
                + "The machine terminated because of an error, either from a built-in function or from an explicit use of 'error'.\n"
                + "Caused by: " + cause + "\n"
                + "Script execution logs:" + logs + "\n"
                + "Script base64 encoded arguments: 2Hmf/w==\n"
                + "Script base64 encoded bytes: AQE=\n\nCallStack (from HasCallStack):\n";
    }

    @Test
    void theScriptTheFailingTermAndTheLogAreReadApart() {
        var failure = CompactOnChainTest.parse(report(HASH, "[ (builtin unIData) (con data (B #06)) ]",
                " datum read\ndividing\nCannot divide by zero\n"));
        assertEquals(HASH, failure.witness());
        assertEquals("[ (builtin unIData) (con data (B #06)) ]", failure.cause());
        assertEquals(List.of("datum read", "dividing", "Cannot divide by zero"), failure.log());
    }

    @Test
    void aMessageKeepsItsSpacesAndAnEmptyLogIsEmpty() {
        assertEquals(List.of("A "), CompactOnChainTest.parse(report(HASH, "(error)", " A \n")).log());
        assertNotEquals(CompactOnChainTest.parse(report(HASH, "(error)", " A\n")).log(),
                CompactOnChainTest.parse(report(HASH, "(error)", " A \n")).log());
        assertEquals(List.of(), CompactOnChainTest.parse(report(HASH, "(error)", "")).log());
    }

    @Test
    void aTraceThatLooksLikeTheFooterDoesNotEndTheLog() {
        var failure = CompactOnChainTest.parse(report(HASH, "(error)", " first\nScript base64 encoded arguments: abc\nlast\n"));
        assertEquals(List.of("first", "Script base64 encoded arguments: abc", "last"), failure.log());
    }

    @Test
    void aCauseOverSeveralLinesIsKeptWhole() {
        String cause = "[\n  [ (builtin indexByteString) (con bytestring #00) ] (con integer 5)\n]";
        assertEquals(cause, CompactOnChainTest.parse(report(HASH, cause, " index\nIndex out of bounds\n")).cause());
    }

    @Test
    void aReportWithoutItsPartsIsRefused() {
        assertThrows(AssertionError.class, () -> CompactOnChainTest.parse("Command failed\nsomething else\n"));
        assertThrows(AssertionError.class, () -> CompactOnChainTest.parse(report("xyz", "(error)", "")));
    }
}
