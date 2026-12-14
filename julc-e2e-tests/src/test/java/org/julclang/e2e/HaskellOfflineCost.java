package org.julclang.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Haskell evaluation of transactions that are never on a chain: {@code cardano-cli conway transaction
 * calculate-plutus-script-cost offline}, on the developer's DevKit. Each transaction comes with the UTxO it spends, made
 * up for it, so nothing is locked, submitted or funded. The node is asked twice, read-only, for its protocol parameters
 * and its era history; the rest runs without it.
 * <p>
 * The tool reports the first failing script of a transaction only (measured with two failing inputs: one report), so a
 * transaction carries one script. A batch is copied to the CLI's side, evaluated there in parallel, and copied back.
 * Configured as {@link HaskellScriptCost}: a Docker container, or a native CLI and socket.
 */
final class HaskellOfflineCost implements AutoCloseable {
    record Result(int exitCode, String output) {}

    private static final String DOCKER_CLI = "/app/cardano-bin/cardano-cli";
    private static final String DOCKER_SOCKET = "/clusters/nodes/default/node/node.sock";
    private static final int PARALLEL = 8;

    private final String container;
    private final String cli;
    private final String socket;
    private final Path local;
    /** Where the CLI sees the files: {@link #local} natively, a directory of its own in the container. */
    private final String remote;
    private int batches;

    private HaskellOfflineCost(String container, String cli, String socket) throws IOException {
        this.container = container;
        this.cli = cli;
        this.socket = socket;
        this.local = Files.createTempDirectory("julc-offline-cost-");
        this.remote = container == null ? local.toString() : "/tmp/julc-offline-cost-" + UUID.randomUUID();
    }

    /** Access to an existing node, never a new one; the same environment as {@link HaskellScriptCost#command}. */
    static HaskellOfflineCost open(Map<String, String> env) throws Exception {
        String container = env.getOrDefault("JULC_E2E_CARDANO_CONTAINER", "").trim();
        String cli = env.getOrDefault("JULC_E2E_CARDANO_CLI", "").trim();
        String socket = env.getOrDefault("JULC_E2E_CARDANO_SOCKET", "").trim();
        HaskellOfflineCost cost;
        if (!container.isEmpty()) {
            if (!cli.isEmpty() || !socket.isEmpty()) throw new IllegalArgumentException("Choose Docker container OR native CLI/socket, not both");
            if (!container.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")) throw new IllegalArgumentException("Invalid container name");
            cost = new HaskellOfflineCost(container, DOCKER_CLI, DOCKER_SOCKET);
        } else if (cli.isEmpty() || socket.isEmpty()) {
            throw new IllegalArgumentException("Set JULC_E2E_CARDANO_CONTAINER, or both JULC_E2E_CARDANO_CLI and "
                    + "JULC_E2E_CARDANO_SOCKET for a running DevKit");
        } else {
            cost = new HaskellOfflineCost(null, cli, socket);
        }
        cost.prepare();
        return cost;
    }

    private String protocolParameters;

    /** The node's protocol parameters, as JSON. */
    String protocolParameters() {
        return protocolParameters;
    }

    /** The two read-only queries, and the directory on the CLI's side. */
    private void prepare() throws Exception {
        protocolParameters = query("protocol-parameters");
        String eraHistory = query("era-history");
        if (container != null) {
            run(List.of("docker", "exec", container, "mkdir", "-p", remote), null, 30);
            pipe("pp.json", protocolParameters);
            pipe("era.json", eraHistory);
        } else {
            Files.writeString(local.resolve("pp.json"), protocolParameters);
            Files.writeString(local.resolve("era.json"), eraHistory);
        }
    }

    private String query(String what) throws Exception {
        var command = new ArrayList<String>();
        if (container != null) command.addAll(List.of("docker", "exec", container));
        command.addAll(List.of(cli, "conway", "query", what, "--testnet-magic", "42", "--socket-path", socket));
        Result result = run(command, null, 60);
        if (result.exitCode() != 0) throw new IllegalStateException("query " + what + ": " + result.output());
        return result.output();
    }

    private void pipe(String name, String content) throws Exception {
        Result result = run(List.of("docker", "exec", "-i", container, "sh", "-c", "cat > " + remote + "/" + name), content, 60);
        if (result.exitCode() != 0) throw new IllegalStateException(name + ": " + result.output());
    }

    /**
     * Transactions to evaluate, each alone. They are written as they are added and their reports are read as they are
     * asked for, so that thousands of them, some with large data, are never in memory together.
     */
    final class Batch {
        private final Path directory;
        private final String there;
        private final Map<String, Integer> keys = new LinkedHashMap<>();
        private boolean ran;

        private Batch() throws IOException {
            String name = "batch" + batches++;
            directory = Files.createDirectory(local.resolve(name));
            there = remote + "/" + name;
        }

        boolean contains(String key) {
            return keys.containsKey(key);
        }

        int size() {
            return keys.size();
        }

        /** A transaction (a text envelope) and the UTxO it spends, as the CLI reads them. */
        void add(String key, String transaction, String utxo) throws IOException {
            if (ran || keys.containsKey(key)) throw new IllegalStateException(key);
            int index = keys.size();
            keys.put(key, index);
            Files.writeString(directory.resolve(index + ".tx"), transaction);
            Files.writeString(directory.resolve(index + ".utxo"), utxo);
        }

        /**
         * Evaluates them. The start time given is not the chain's: the transactions have no validity interval, so no slot
         * is converted to a time.
         */
        void run() throws Exception {
            ran = true;
            if (container != null) copy(List.of("docker", "cp", "-q", directory.toString(), container + ":" + there));
            // The executable and the directories are arguments of the two shells, never text of their scripts: a path may
            // hold an apostrophe or a space (Codex CX-R21). $1 the CLI, $2 its files, $3 a transaction's number.
            String one = "\"$1\" conway transaction calculate-plutus-script-cost offline --start-time-posix 0"
                    + " --unsafe-extend-safe-zone --era-history-file \"$2/era.json\" --protocol-params-file \"$2/pp.json\""
                    + " --utxo-file \"$3.utxo\" --tx-file \"$3.tx\" > \"$3.out\" 2>&1; echo $? > \"$3.rc\"; rm \"$3.tx\" \"$3.utxo\"";
            if (one.contains("'")) throw new IllegalStateException("the inner script is quoted by apostrophes");
            String all = "cd \"$1\" && seq 0 " + (keys.size() - 1) + " | xargs -P " + PARALLEL + " -I{} sh -c '" + one
                    + "' sh \"$2\" \"$3\" {}";
            var command = new ArrayList<String>();
            if (container != null) command.addAll(List.of("docker", "exec", container));
            command.addAll(List.of("sh", "-c", all, "sh", there, cli, remote));
            // A failing evaluation is an exit code in its .rc file; xargs then exits with 123, which is not an error here.
            HaskellOfflineCost.run(command, null, 1800);
            if (container != null) {
                copy(List.of("docker", "cp", "-q", container + ":" + there + "/.", directory.toString()));
                HaskellOfflineCost.run(List.of("docker", "exec", container, "rm", "-rf", there), null, 60);
            }
        }

        /** The CLI's exit code and output for a transaction. */
        Result result(String key) throws IOException {
            Integer index = keys.get(key);
            if (!ran || index == null) throw new IllegalStateException(key);
            Path code = directory.resolve(index + ".rc");
            if (!Files.exists(code)) throw new IllegalStateException("no result for " + key);
            return new Result(Integer.parseInt(Files.readString(code).strip()), Files.readString(directory.resolve(index + ".out")));
        }
    }

    Batch batch() throws IOException {
        return new Batch();
    }

    private static void copy(List<String> command) throws Exception {
        Result result = run(command, null, 600);
        if (result.exitCode() != 0) throw new IllegalStateException(String.join(" ", command) + ": " + result.output());
    }

    private static Result run(List<String> command, String input, int seconds) throws Exception {
        var output = Files.createTempFile("julc-offline-cost-", ".log");
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try (var stdin = process.getOutputStream()) {
                if (input != null) stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) throw new IllegalStateException("timed out: " + String.join(" ", command));
            return new Result(process.exitValue(), Files.readString(output));
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(output);
        }
    }

    /** Removes the directory on the CLI's side and the local one. */
    @Override
    public void close() throws Exception {
        if (container != null) run(List.of("docker", "exec", container, "rm", "-rf", remote), null, 60);
        try (var files = Files.walk(local)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
