package ztbd.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static ztbd.benchmark.ScenarioEngine.Database;

@Service
final class RunService {
    enum Dataset { K100, K500, M1, M5, M10 }

    private static final Map<String, Integer> DATASETS = Map.of(
            "100k", 100_000, "500k", 500_000, "1m", 1_000_000, "5m", 5_000_000, "10m", 10_000_000);
    enum Indexes { none, fk, full }
    enum Status { QUEUED, RUNNING, SUCCEEDED, TIMED_OUT, FAILED, INTERRUPTED }

    record Request(List<Database> databases, String dataset, List<Indexes> indexes,
                   List<Scenario> scenarios, Integer operationLimit) {}
    record Run(UUID id, Request request, Status status, Instant submittedAt, Instant startedAt,
               Instant finishedAt, int completed, int total, String current, String message) {
        Run update(Status state, int done, String phase, String detail) {
            Instant now = Instant.now();
            Instant start = state == Status.RUNNING && startedAt == null ? now : startedAt;
            Instant end = state == Status.QUEUED || state == Status.RUNNING ? null : now;
            return new Run(id, request, state, submittedAt, start, end, done, total, phase, detail);
        }
    }

    private record Trial(double ms, String checksum) {}

    private static final int TIMEOUT_SECONDS = 600;
    private static final int REPEATS = 3;
    private static final String HEADER =
            "db,dataset,scenario,indexes,trial,k,elapsed_ms,ms_per_op,ops_s,mean_ms_per_op,sd_ms_per_op,status,checksum\n";
    private final ObjectMapper json;
    private final Path root;
    private final Path results;
    private final String bash;
    private final FileChannel lockFile;
    private volatile Process runningScript;
    private final ThreadPoolExecutor queue = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32));

    RunService(ObjectMapper json, @Value("${benchmark.root}") String root,
               @Value("${benchmark.bash}") String bash) throws IOException {
        this.json = json;
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.results = this.root.resolve("results/runs");
        this.bash = bash;
        if (!Files.isRegularFile(this.root.resolve("scripts/load.sh"))) {
            throw new IllegalArgumentException("BENCHMARK_ROOT must point to the repository root");
        }
        Files.createDirectories(results);
        lockFile = FileChannel.open(results.resolve(".runner.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lockFile.tryLock() == null) {
                throw new IOException("A benchmark process already uses this repository");
            }
            recoverInterruptedRuns();
        } catch (IOException | RuntimeException error) {
            lockFile.close();
            throw error;
        }
    }

    private void recoverInterruptedRuns() throws IOException {
        try (var paths = Files.list(results)) {
            for (Path directory : paths.filter(Files::isDirectory).toList()) {
                Path metadata = directory.resolve("metadata.json");
                if (Files.isRegularFile(metadata)) {
                    Run run = json.readValue(metadata.toFile(), Run.class);
                    if (run.status() == Status.RUNNING || run.status() == Status.QUEUED) {
                        save(run.update(Status.INTERRUPTED, run.completed(), run.current(),
                                "Runner stopped before completion"));
                    }
                }
            }
        }
    }

    synchronized Run submit(Request request) throws IOException {
        if (queue.getQueue().remainingCapacity() == 0) {
            throw new java.util.concurrent.RejectedExecutionException("Benchmark queue is full");
        }
        validate(request);
        UUID id = UUID.randomUUID();
        int total = request.databases().size() * request.indexes().size() * request.scenarios().size();
        Run run = new Run(id, request, Status.QUEUED, Instant.now(), null, null, 0, total, null, null);
        Files.createDirectory(directory(id));
        Files.writeString(directory(id).resolve("measurements.csv"), HEADER);
        log(run, "Queued");
        save(run);
        queue.execute(() -> execute(run));
        return run;
    }

    private static void validate(Request request) {
        if (!DATASETS.containsKey(request.dataset() == null ? "" : request.dataset())) {
            throw new IllegalArgumentException("dataset must be one of 100k, 500k, 1m, 5m, 10m");
        }
        validateList(request.databases(), "databases");
        validateList(request.indexes(), "indexes");
        validateList(request.scenarios(), "scenarios");
        if (request.operationLimit() != null && (request.operationLimit() < 1 || request.operationLimit() > 1000)) {
            throw new IllegalArgumentException("operationLimit must be between 1 and 1000");
        }
    }

    private static void validateList(List<?> values, String name) {
        if (values == null || values.isEmpty() || values.stream().anyMatch(value -> value == null)
                || values.stream().distinct().count() != values.size()) {
            throw new IllegalArgumentException(name + " must contain distinct non-null values");
        }
    }

    synchronized Run get(UUID id) throws IOException {
        Path path = directory(id).resolve("metadata.json");
        return Files.exists(path) ? json.readValue(path.toFile(), Run.class) : null;
    }

    private void execute(Run submitted) {
        Run run = submitted;
        try {
            run = run.update(Status.RUNNING, 0, "generate", null);
            save(run);
            Request request = run.request();
            script(run, "generate.sh", request.dataset());
            JsonNode manifest = json.readTree(root.resolve("data/" + request.dataset() + "/manifest.json").toFile());
            if (manifest.path("order_items").asInt() != DATASETS.get(request.dataset())) {
                throw new IOException("Unexpected order_items in dataset manifest");
            }
            JsonNode counts = manifest.path("counts");
            int limit = request.operationLimit() == null ? Integer.MAX_VALUE : request.operationLimit();
            var parameters = new DatasetParameters(root.resolve("data/" + request.dataset() + "/sql"),
                    counts.path("users").asLong(), counts.path("orders").asLong(),
                    counts.path("products").asLong(), counts.path("order_items").asLong()).build(request.scenarios(), limit);
            json.writeValue(directory(run.id()).resolve("parameters.json").toFile(), parameters);
            Map<String, String> checksums = new LinkedHashMap<>();
            Map<String, String> settings = settings();
            log(run, "machine=" + ScenarioEngine.setting(settings, "MACHINE", "unknown"));
            boolean timedOut = false;
            for (Database database : request.databases()) {
                run = run.update(Status.RUNNING, run.completed(), database + "/load", null);
                save(run);
                script(run, "load.sh", database.name(), request.dataset(), "--keep");
                for (Indexes indexes : request.indexes()) {
                    run = run.update(Status.RUNNING, run.completed(), database + "/" + indexes + "/indexes", null);
                    save(run);
                    script(run, "db.sh", "indexes", database.name(), indexes.name());
                    try (ScenarioEngine engine = ScenarioEngine.connect(database, settings)) {
                        for (var entry : parameters.entrySet()) {
                            Scenario scenario = entry.getKey();
                            run = run.update(Status.RUNNING, run.completed(), database + "/" + indexes + "/" + scenario, null);
                            save(run);
                            timedOut |= measure(run, engine, database, indexes, scenario, entry.getValue(), checksums);
                            run = run.update(Status.RUNNING, run.completed() + 1, run.current(), null);
                            save(run);
                        }
                    }
                }
            }
            finish(run, timedOut ? Status.TIMED_OUT : Status.SUCCEEDED, null);
        } catch (Exception failure) {
            boolean interrupted = Thread.currentThread().isInterrupted() || failure instanceof InterruptedException;
            try (var writer = new java.io.PrintWriter(Files.newBufferedWriter(
                    directory(run.id()).resolve("run.log"), StandardCharsets.UTF_8, StandardOpenOption.APPEND))) {
                failure.printStackTrace(writer);
            } catch (IOException logError) {
                LoggerFactory.getLogger(RunService.class).warn("Could not write failure for run {}", run.id(), logError);
            }
            finish(run, interrupted ? Status.INTERRUPTED : Status.FAILED, failure.getClass().getSimpleName()
                    + ": " + failure.getMessage());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean measure(Run run, ScenarioEngine engine, Database database, Indexes indexes, Scenario scenario,
                            List<Scenario.Parameters> params, Map<String, String> checksums) throws Exception {
        String prefix = database + "," + run.request().dataset() + "," + scenario + "," + indexes + ",";
        int number = 0;
        try {
            log(run, run.current() + " warm-up");
            Trial warmUp = trial(engine, scenario, params);
            log(run, run.current() + " warm-up done: " + decimal(warmUp.ms()) + " ms (not recorded)");
            List<Trial> samples = new ArrayList<>();
            for (number = 1; number <= REPEATS; number++) {
                Trial trial = trial(engine, scenario, params);
                log(run, run.current() + " trial " + number + "/" + REPEATS + ": " + decimal(trial.ms()) + " ms, "
                        + decimal(trial.ms() / params.size()) + " ms/op");
                append(run, prefix + number + "," + params.size() + "," + decimal(trial.ms()) + ","
                        + decimal(trial.ms() / params.size()) + "," + decimal(1000 * params.size() / trial.ms())
                        + ",,,ok," + trial.checksum());
                samples.add(trial);
                if (scenario.readOnly() && run.request().dataset().equals("100k")
                        && !(scenario == Scenario.R5 && database == Database.neo4j)) {
                    String expected = checksums.putIfAbsent(scenario.name(), trial.checksum());
                    if (expected != null && !expected.equals(trial.checksum())) {
                        throw new IOException("Read checksum mismatch: " + run.current());
                    }
                }
            }
            double mean = samples.stream().mapToDouble(sample -> sample.ms() / params.size()).average().orElseThrow();
            double variance = samples.stream().mapToDouble(sample -> Math.pow(sample.ms() / params.size() - mean, 2))
                    .sum() / (samples.size() - 1);
            append(run, prefix + "summary," + params.size() + ",,,,"
                    + decimal(mean) + "," + decimal(Math.sqrt(variance)) + ",ok,");
            log(run, run.current() + " summary: mean " + decimal(mean) + " ms/op, sd " + decimal(Math.sqrt(variance)));
            return false;
        } catch (Exception error) {
            if (!isTimeout(error)) {
                append(run, prefix + number + "," + params.size() + ",,,,,,error,");
                throw error;
            }
            append(run, prefix + number + "," + params.size() + "," + TIMEOUT_SECONDS * 1000L + ",,,,," + "timeout,");
            log(run, run.current() + " timeout in trial " + number);
            return true;
        }
    }

    private Trial trial(ScenarioEngine engine, Scenario scenario, List<Scenario.Parameters> parameters) throws Exception {
        if (scenario.readOnly()) {
            return timedTrial(engine, scenario, parameters);
        }
        List<ScenarioEngine.Cleanup> cleanup = new ArrayList<>();
        Exception failure = null;
        try {
            for (Scenario.Parameters parameter : parameters) {
                cleanup.add(engine.capture(scenario, parameter, TIMEOUT_SECONDS));
                engine.setup(scenario, parameter, TIMEOUT_SECONDS);
            }
            return timedTrial(engine, scenario, parameters);
        } catch (Exception error) {
            failure = error;
            throw error;
        } finally {
            IOException restoration = null;
            for (int i = cleanup.size() - 1; i >= 0; i--) {
                try {
                    cleanup.get(i).restore();
                } catch (Exception error) {
                    if (restoration == null) restoration = new IOException("Could not restore data after " + scenario);
                    restoration.addSuppressed(error);
                }
            }
            if (restoration != null) {
                if (failure != null) restoration.addSuppressed(failure);
                throw restoration;
            }
        }
    }

    private Trial timedTrial(ScenarioEngine engine, Scenario scenario, List<Scenario.Parameters> parameters) throws Exception {
        MessageDigest checksum = MessageDigest.getInstance("SHA-256");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        long total = 0;
        for (Scenario.Parameters parameter : parameters) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException("Trial exceeded its time limit");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            int seconds = (int) Math.max(1, (remaining + 999_999_999L) / 1_000_000_000L);
            long start = System.nanoTime();
            var rows = engine.execute(scenario, parameter, seconds);
            total += System.nanoTime() - start;
            if (System.nanoTime() > deadline) {
                throw new TimeoutException("Trial exceeded its time limit");
            }
            for (var row : rows) {
                checksum.update(json.writeValueAsBytes(row.stream().map(RunService::canonical).toList()));
            }
            checksum.update((byte) '\n');
        }
        return new Trial(total / 1_000_000.0, scenario.readOnly() ? HexFormat.of().formatHex(checksum.digest()) : "");
    }

    private static String canonical(Object value) {
        if (value == null) return null;
        if (value instanceof java.time.LocalDateTime date) return date.toInstant(java.time.ZoneOffset.UTC).toString();
        if (value instanceof Date date) return date.toInstant().toString();
        if (value instanceof OffsetDateTime date) return date.toInstant().toString();
        if (value instanceof ZonedDateTime date) return date.toInstant().toString();
        if (value instanceof Number number) return new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
        return value.toString();
    }

    private static boolean isTimeout(Exception error) {
        return error instanceof TimeoutException || error instanceof java.sql.SQLTimeoutException
                || error instanceof java.sql.SQLException sql && "57014".equals(sql.getSQLState())
                || error instanceof com.mongodb.MongoOperationTimeoutException
                || error instanceof com.mongodb.MongoException mongo && mongo.getCode() == 50
                || error instanceof org.neo4j.driver.exceptions.Neo4jException neo
                    && neo.code() != null && neo.code().contains("TimedOut");
    }

    private static String decimal(double number) {
        return String.format(Locale.ROOT, "%.6f", number);
    }

    private void script(Run run, String script, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(bash, "scripts/" + script));
        command.addAll(List.of(arguments));
        log(run, String.join(" ", command));
        Process process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        runningScript = process;
        try (var output = Files.newOutputStream(directory(run.id()).resolve("run.log"), StandardOpenOption.APPEND);
             var input = process.getInputStream()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            input.transferTo(output);
            if (process.waitFor() != 0) {
                throw new IOException(script + " exited with code " + process.exitValue());
            }
        } finally {
            stopScript(process);
            runningScript = null;
        }
    }

    private static void stopScript(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private Map<String, String> settings() throws IOException {
        Map<String, String> settings = new LinkedHashMap<>();
        Path file = root.resolve("infra/.env");
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file)) {
                if (!line.isBlank() && !line.stripLeading().startsWith("#") && line.contains("=")) {
                    String[] pair = line.split("=", 2);
                    String value = pair[1].strip().replaceFirst("^(['\"])(.*)\\1$", "$2");
                    settings.put(pair[0].strip(), value);
                }
            }
        }
        return settings;
    }

    private Path directory(UUID id) { return results.resolve(id.toString()); }

    private synchronized void save(Run run) throws IOException {
        Path temporary = directory(run.id()).resolve("metadata.tmp");
        json.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), run);
        for (int attempt = 0; ; attempt++) {
            try {
                Files.move(temporary, directory(run.id()).resolve("metadata.json"),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (java.nio.file.AccessDeniedException busy) {
                if (attempt == 4) throw busy;
                try {
                    Thread.sleep(25L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while publishing benchmark status", busy);
                }
            }
        }
    }

    private void append(Run run, String line) throws IOException {
        Files.writeString(directory(run.id()).resolve("measurements.csv"), line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
    }

    private void log(Run run, String message) throws IOException {
        Files.writeString(directory(run.id()).resolve("run.log"), Instant.now() + " " + message + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private void finish(Run current, Status status, String message) {
        Run finalRun = current.update(status, current.completed(), current.current(), message);
        try {
            log(finalRun, status + (message == null ? "" : ": " + message));
            save(finalRun);
        } catch (IOException error) {
            LoggerFactory.getLogger(RunService.class).error("Could not finalize run {}", finalRun.id(), error);
        }
    }

    @PreDestroy
    void shutdown() throws IOException, InterruptedException {
        queue.shutdownNow();
        Process process = runningScript;
        if (process != null) stopScript(process);
        if (queue.awaitTermination(15, TimeUnit.SECONDS)) {
            lockFile.close();
        }
    }
}
