package org.jetlinks.rule.engine.defaults;

import org.jetlinks.rule.engine.api.RuleData;
import org.jetlinks.rule.engine.api.scheduler.ScheduleJob;
import org.jetlinks.rule.engine.defaults.scope.InMemoryGlobalScope;
import org.jetlinks.supports.event.InternalEventBus;
import org.junit.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class TaskExecutionOutcomeTest {
    @Test
    public void taskSnapshotIncludesItsOwnOutcomeWithoutARegisteredChildMetric() {
        var job = new ScheduleJob();
        job.setInstanceId("rule"); job.setNodeId("function"); job.setConfiguration(Map.of()); job.setInputs(List.of());
        var context = new DefaultExecutionContext("task", job, new InternalEventBus(),
            (condition, ignored) -> true, new InMemoryGlobalScope());
        var executor = new FunctionTaskExecutor("function", context) {
            @Override protected Mono<RuleData> apply(RuleData input) { return Mono.just(input); }
        };
        var task = new DefaultTask("scheduler", "worker", context, executor);
        try {
            assertNull(task.runtime().block().getObservations());
            StepVerifier.create(context.observeExecution(Mono.error(new IllegalStateException("failed"))))
                .expectError(IllegalStateException.class).verify();
            var failed = task.runtime().block().getObservations();
            assertTrue(failed.getObservations().isEmpty());
            assertEquals(Boolean.TRUE, failed.getValues().get("lastExecutionFailed").value());
            context.observeExecution(Mono.empty()).block();
            assertEquals(Boolean.FALSE, task.runtime().block().getObservations().getValues().get("lastExecutionFailed").value());
        } finally {
            task.shutdown().block();
        }
    }
}
