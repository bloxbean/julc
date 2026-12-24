package org.julclang.cli.cmd.verify;

import org.julclang.compiler.OptimizationLevel;
import org.julclang.verification.dsl.ComposedDslPromotion;
import org.julclang.verification.dsl.ContractMetamodelGenerator;
import org.julclang.verification.dsl.type.ContractTypeProjection;
import org.julclang.verification.dsl.worker.DslWorkerRunner;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import javax.tools.ToolProvider;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InlineRecordVerificationTest {
    @TempDir
    Path project;

    private DslContractLoader.Loaded compile() throws Exception {
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("julc.toml"), """
                [project]
                name = "inline"
                version = "0.1.0"
                compiler = "local"
                """);
        Files.writeString(project.resolve("src/Protocol.java"), """
                import org.julclang.ledger.ScriptContext;
                import org.julclang.core.PlutusData;
                import org.julclang.stdlib.annotation.*;
                import java.math.BigInteger;

                @MultiValidator
                class Protocol {
                    record State(BigInteger count, byte[] owner) {}
                    sealed interface Call permits Reset, Increment {}
                    record Reset() implements Call {}
                    record Increment() implements Call {}
                    record Mint() {}

                    @Entrypoint(purpose = Purpose.SPEND)
                    static boolean spend(PlutusData datum, Call redeemer, ScriptContext ctx) {
                        return true;
                    }
                    @Entrypoint(purpose = Purpose.MINT)
                    static boolean mint(Mint redeemer, ScriptContext ctx) {
                        return true;
                    }
                }
                """);
        return DslContractLoader.load(project, "Protocol", VerificationPurpose.SPENDING);
    }

    @Test
    void dslInitChecksTheSelectedDeploymentBeforeProjectingInlineState() throws Exception {
        var loaded = compile();
        Path expected = project.resolve("deployment.hex");
        Path model = project.resolve("Model.java");
        Files.writeString(expected, loaded.resolved().artifact().compiledCode());
        String[] args = {project.toString(), "--validator", "Protocol", "--purpose", "spending",
                "--include-type", "Protocol.State", "--expected-cbor", expected.toString(),
                "--optimization", "compact", "--package", "demo", "--class", "Model", "--out", model.toString()};
        assertEquals(0, new CommandLine(new VerifyDslInitCommand())
                .setCaseInsensitiveEnumValuesAllowed(true).execute(args));
        assertTrue(Files.readString(model).contains("whenInlineState"));
        Files.delete(model);
        Files.writeString(expected, "00");
        assertEquals(1, new CommandLine(new VerifyDslInitCommand())
                .setCaseInsensitiveEnumValuesAllowed(true).execute(args));
        assertFalse(Files.exists(model));
    }

    @Test
    void refusesToBindAnUnappliedTemplateEvenIfItsBytesMatch() throws Exception {
        var loaded = compile();
        Path file = project.resolve("src/Protocol.java");
        Files.writeString(file, Files.readString(file).replace("class Protocol {",
                "class Protocol { @Param static BigInteger limit;"));
        DslContractLoader.load(project, "Protocol", VerificationPurpose.SPENDING);
        Path expected = loaded.blueprint().resolveSibling("Protocol.compiledCode.hex");
        var failure = assertThrows(IllegalArgumentException.class, () ->
                DslContractLoader.load(project, "Protocol", VerificationPurpose.SPENDING, expected));
        assertTrue(failure.getMessage().contains("unapplied parameterized validator"));
    }

    @Test
    void rejectsAConstrainedSchemaDescribedAsRawData() throws Exception {
        var loaded = compile();
        var blueprint = VerificationFiles.JSON.readTree(loaded.blueprint().toFile());
        var definitions = blueprint.path("definitions");
        var validator = blueprint.path("validators").findParents("datum").getFirst();
        var types = ContractTypeProjection.project(loaded.schema());
        VerificationProjectGenerator.validateProjectedTypesAgainstBlueprint(types, definitions, validator);
        ((ObjectNode) definitions.path("@julc:Data")).put("dataType", "bytes");
        assertThrows(UnsupportedVerificationException.class, () ->
                VerificationProjectGenerator.validateProjectedTypesAgainstBlueprint(types, definitions, validator));
    }

    @Test
    void checksTheSuppliedBytesBeforeBuildCanReplaceThem() throws Exception {
        var loaded = compile();
        Path expected = loaded.blueprint().resolveSibling("Protocol.compiledCode.hex");
        assertEquals(loaded.resolved().artifact().compiledCode(), Files.readString(expected).strip());
        DslContractLoader.load(project, "Protocol", VerificationPurpose.SPENDING, expected);
        Files.writeString(expected, "00");
        var failure = assertThrows(IllegalArgumentException.class, () ->
                DslContractLoader.load(project, "Protocol", VerificationPurpose.SPENDING, expected));
        assertTrue(failure.getMessage().contains("Expected CBOR differs"));
    }

    @Test
    void compilesRunsAndBindsTypedInlineDecoderWithoutPublishingAnAbiChange() throws Exception {
        var loaded = compile();
        var schema = loaded.schema();
        var records = List.of("Protocol.State");
        String blueprint = Files.readString(loaded.blueprint());
        assertFalse(blueprint.contains("\"State\""));
        assertFalse(ContractMetamodelGenerator.generate(schema, "demo", "Model")
                .contains("whenInlineState"));
        Path model = project.resolve("Model.java");
        Path spec = project.resolve("Owner.java");
        Files.writeString(model, ContractMetamodelGenerator.generate(schema, "demo", "Model", records));
        Files.writeString(spec, """
                package demo;
                import org.julclang.verification.dsl.*;
                import org.julclang.verification.dsl.ir.*;
                import static org.julclang.verification.dsl.VerificationDsl.property;

                public class Owner implements VerificationSpecification {
                    public DslPropertySet properties() {
                        var model = new Model();
                        var signed = model.whenOwnInputState(state ->
                                model.context().txInfo().signatories().contains(state.owner()));
                        return model.properties(property("reset.owner", DslDomain.NONE,
                                model.redeemer().exists(call -> call.isReset()).implies(signed)));
                    }
                }
                """);
        String cp = System.getProperty("java.class.path");
        Path classes = Files.createDirectory(project.resolve("classes"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-classpath", cp, "-d", classes.toString(), model.toString(), spec.toString()));
        var candidate = new DslWorkerRunner().run(classes + File.pathSeparator + cp, "demo.Owner",
                schema, project.resolve("worker"), Duration.ofSeconds(30), records);
        assertThrows(IllegalArgumentException.class, () ->
                ComposedDslPromotion.promote(candidate, schema, "Protocol", "Owner.java"));
        var property = ComposedDslPromotion.promote(candidate, schema, "Protocol", "Owner.java", records);
        Path out = project.resolve("workspace");
        VerificationProjectGenerator.generateComposedDsl(loaded, property, records, 1500, 4, out, false);
        assertEquals(blueprint, Files.readString(loaded.blueprint()));
        var lean = Files.readString(out.resolve("GeneratedSchemas.lean"));
        assertTrue(lean.contains("Data.Constr 0 [r_count, r_owner]"));
        assertTrue(lean.contains("IsData.fromData r_count, IsData.fromData r_owner"));
        var guarantee = Files.readString(out.resolve("SecurityProperty.lean"));
        assertTrue(guarantee.contains("findOwnInput"));
        assertTrue(guarantee.contains("Option JulcGenerated.Schemas.State"));
        assertTrue(guarantee.contains("txInfoSignatories"));
        var manifest = VerificationFiles.JSON.readTree(out.resolve("verification-manifest.json").toFile());
        assertEquals("Protocol.State", manifest.at("/verificationRecordRoots/0").asText());
        assertEquals("Protocol.spend", manifest.path("blueprintEntryTitle").asText());
        assertEquals(loaded.blueprintSha256(), manifest.path("blueprintSha256").asText());
        assertEquals(loaded.resolved().artifact().cardanoScriptHash(), manifest.path("cardanoScriptHash").asText());
        assertEquals(OptimizationLevel.DEFAULT.profileId(), loaded.optimizationProfile());
        assertEquals(loaded.optimizationProfile(), manifest.path("optimizationProfile").asText());
        Files.writeString(loaded.blueprint(), blueprint + "\n");
        var drift = assertThrows(IllegalStateException.class, () ->
                VerificationProjectGenerator.generateComposedDsl(loaded, property, records, 1500, 4, out, true));
        assertTrue(drift.getMessage().contains("Blueprint changed"));
    }
}
