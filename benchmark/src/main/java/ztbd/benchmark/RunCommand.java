package ztbd.benchmark;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

@Component
@ConditionalOnProperty(name = "benchmark.request")
final class RunCommand implements CommandLineRunner {
    private final RunService service;
    private final ObjectMapper json;
    private final org.springframework.core.env.Environment environment;

    RunCommand(RunService service, ObjectMapper json, org.springframework.core.env.Environment environment) {
        this.service = service;
        this.json = json;
        this.environment = environment;
    }

    @Override
    public void run(String... args) throws Exception {
        Path input = Path.of(environment.getRequiredProperty("benchmark.request"));
        var request = json.readValue(input.toFile(), RunService.Request.class);
        var run = service.submit(request);
        System.out.println("results/runs/" + run.id());
        while (run.status() == RunService.Status.QUEUED || run.status() == RunService.Status.RUNNING) {
            Thread.sleep(1000);
            run = service.get(run.id());
        }
        if (run.status() != RunService.Status.SUCCEEDED) {
            throw new IllegalStateException("Benchmark finished with " + run.status() + ": " + run.message());
        }
    }
}
