package ztbd.benchmark;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

@RestController
final class RunController {
    private final RunService service;

    RunController(RunService service) {
        this.service = service;
    }

    record ScenarioInfo(Scenario id, int operations, int batchSize, boolean implemented) {}

    @GetMapping("/scenarios")
    List<ScenarioInfo> scenarios() {
        return Arrays.stream(Scenario.values())
                .map(s -> new ScenarioInfo(s, s.operations, s.batchSize, true)).toList();
    }

    @PostMapping("/runs")
    ResponseEntity<RunService.Run> submit(@RequestBody RunService.Request request) throws IOException {
        RunService.Run run = service.submit(request);
        return ResponseEntity.accepted().location(URI.create("/runs/" + run.id())).body(run);
    }

    @GetMapping("/runs/{id}")
    ResponseEntity<RunService.Run> status(@PathVariable("id") UUID id) throws IOException {
        RunService.Run run = service.get(id);
        return run == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(run);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalidRequest(IllegalArgumentException error) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, error.getMessage());
    }

    @ExceptionHandler(RejectedExecutionException.class)
    ProblemDetail queueFull(RejectedExecutionException error) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, error.getMessage());
    }
}
