package org.julclang.wasm;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The VM-only image is built from a class path without the compiler, the decompiler and cardano-client-lib
 * (build.gradle, {@code wasmImageVm}). This test runs every operation of that image on the JVM with the same class
 * path, so a class of the VM image that names one of their types where the JVM resolves it at link time (a catch
 * clause, a supertype) fails here and not first in the release workflow's image smoke.
 */
class VmImageClassPathTest {
    private static final String EVALUATE = "{\"script\":{\"script\":\"(program 1.1.0 (lam x x))\"},"
            + "\"args\":[{\"format\":\"json\",\"value\":\"{\\\"int\\\":42}\"}]}";
    private static final String SCRIPT = "{\"script\":{\"script\":\"46450101002499\",\"language\":\"V3\"}}";
    private static final String APPLY_PARAMS = "{\"language\":\"V3\",\"script\":{\"script\":\"46450101002499\"},"
            + "\"params\":[{\"format\":\"json\",\"value\":\"{\\\"int\\\":42}\"}]}";

    @Test
    void everyVmOperationRunsWithoutCompilerDecompilerAndCardanoClientLib() throws Exception {
        try (var loader = new URLClassLoader(vmImageClassPath(), ClassLoader.getPlatformClassLoader())) {
            for (String absent : List.of("org.julclang.decompiler.JulcDecompiler",
                    "org.julclang.compiler.JulcCompiler", "com.bloxbean.cardano.client.address.Address")) {
                assertThrows(ClassNotFoundException.class, () -> loader.loadClass(absent), absent);
            }
            Object api = loader.loadClass("org.julclang.wasm.JulcVmWasm").getMethod("create").invoke(null);
            Method invoke = api.getClass().getMethod("invoke", String.class, String.class);

            ok(invoke, api, "vm.decode", SCRIPT);
            ok(invoke, api, "vm.hash", SCRIPT);
            ok(invoke, api, "vm.prettyPrint", SCRIPT);
            assertEquals("4c0101003249930102182a0001",
                    ok(invoke, api, "vm.applyParams", APPLY_PARAMS).at("/body/cborHex").asText());
            JsonNode evaluated = ok(invoke, api, "vm.evaluate", EVALUATE);
            assertEquals("success", evaluated.at("/body/status").asText(), evaluated.toString());
            String session = ok(invoke, api, "vm.debug", EVALUATE).at("/body/sessionId").asText();
            assertFalse(session.isEmpty());
            ok(invoke, api, "debug.act", "{\"sessionId\":\"" + session + "\",\"action\":\"continue\"}");
            ok(invoke, api, "debug.close", "{\"sessionId\":\"" + session + "\"}");
        }
    }

    private static JsonNode ok(Method invoke, Object api, String operation, String body) throws Exception {
        JsonNode result = JsMarshalling.JSON.readTree((String) invoke.invoke(api, operation, body));
        assertEquals(200, result.get("status").intValue(), operation + ": " + result);
        return result;
    }

    /** The class path of {@code wasmImageVm}: this module, julc-tools and the jars build.gradle keeps for the image. */
    private static URL[] vmImageClassPath() throws Exception {
        List<String> prefixes = List.of(System.getProperty("julc.vmImageJarPrefixes").split(","));
        Path module = Path.of("").toAbsolutePath();
        var urls = new ArrayList<URL>();
        var names = new ArrayList<String>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            Path path = Path.of(entry).toAbsolutePath();
            String name = path.getFileName().toString();
            boolean mainOutput = path.startsWith(module.resolve("build"))
                    && path.getFileName().toString().equals("main");
            if (mainOutput || name.startsWith("julc-tools-") || prefixes.stream().anyMatch(name::startsWith)) {
                urls.add(path.toUri().toURL());
                names.add(mainOutput ? "julc-wasm" : name);
            }
        }
        for (String needed : List.of("julc-wasm", "julc-tools-", "julc-core-", "julc-vm-java-")) {
            assertTrue(names.stream().anyMatch(name -> name.startsWith(needed)), needed + " is not in " + names);
        }
        return urls.toArray(URL[]::new);
    }
}
