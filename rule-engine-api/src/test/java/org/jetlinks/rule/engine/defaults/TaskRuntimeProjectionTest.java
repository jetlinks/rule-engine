package org.jetlinks.rule.engine.defaults;

import org.jetlinks.rule.engine.api.RuleData;
import org.jetlinks.core.annotation.metric.Gauge;
import org.jetlinks.core.annotation.ui.Presentation;
import org.jetlinks.core.monitor.DefaultMonitor;
import org.jetlinks.core.monitor.Monitor;
import org.jetlinks.core.monitor.metrics.Metrics;
import org.jetlinks.rule.engine.api.scheduler.ScheduleJob;
import org.jetlinks.rule.engine.api.task.TaskRuntimeSnapshot;
import org.jetlinks.rule.engine.defaults.scope.InMemoryGlobalScope;
import org.jetlinks.supports.event.InternalEventBus;
import org.junit.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class TaskRuntimeProjectionTest {
    public interface NodeMetrics {
        @Gauge @Presentation(primary = true)
        long getWaiting();
    }
    @Test
    public void lightweightProjectionKeepsRolesAndMetricsWithoutSerializingConfiguration() throws Exception {
        var job = new ScheduleJob();
        job.setInstanceId("rule");
        job.setNodeId("entry");
        job.setExecutor("test");
        job.setInputs(List.of("other"));
        job.setConfiguration(Map.of("secret", "must-not-ship-runtime-configuration"));
        var context = new DefaultExecutionContext("worker", job, new InternalEventBus(),
            (condition, data) -> true, new InMemoryGlobalScope());
        var waiting = new AtomicLong(7);
        var registration = context.monitor().metrics().observe("queue", NodeMetrics.class, waiting::get);
        assertTrue(registration.isSupported());
        var executor = new FunctionTaskExecutor("test", context) {
            @Override protected Mono<RuleData> apply(RuleData input) { return Mono.just(input); }
        };
        var task = new DefaultTask("scheduler", "worker", context, executor);
        task.execute(RuleData.create("input")).block();
        TaskRuntimeSnapshot snapshot = task.runtime().block();
        assertNotNull(snapshot);
        assertEquals("rule", snapshot.getInstanceId());
        assertEquals(Boolean.FALSE, snapshot.getEntry());
        assertEquals(Boolean.TRUE, snapshot.getTerminal());
        assertEquals(1, snapshot.getOutputMetrics().getCount());
        assertEquals(1, snapshot.getMetrics().getExecutionCount());
        var health = (Map<?, ?>) ((List<?>) snapshot.getObservations().getMetadata().get("properties")).getFirst();
        var healthMetric = (Map<?, ?>) ((Map<?, ?>) health.get("expands")).get("metric");
        assertEquals("execution", healthMetric.get("activity"));
        assertFalse("a predicate definition is not the current execution result", healthMetric.containsKey("outcome"));
        assertFalse(((Map<?, ?>) ((Map<?, ?>) health.get("expands")).get("presentation")).containsKey("icon"));
        var observed = snapshot.getObservations().getObservations().get("queue");
        assertEquals(7L, observed.getValues().get("waiting").getValue());
        assertNotNull(observed.getMetadata());
        waiting.set(11);
        assertEquals(11L, task.runtime().block().getObservations().getObservations().get("queue").getValues().get("waiting").getValue());
        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) { output.writeObject(snapshot); }
        assertFalse(bytes.toString(StandardCharsets.ISO_8859_1).contains("must-not-ship-runtime-configuration"));
        job.setInputs(List.of());
        assertEquals(Boolean.TRUE, task.runtime().block().getEntry());
        job.setEvents(List.of(new ScheduleJob.Event("complete", "upstream")));
        assertEquals(Boolean.FALSE, task.runtime().block().getEntry());
        job.setEventOutputs(List.of(new ScheduleJob.Event("complete", "downstream")));
        assertEquals(Boolean.FALSE, task.runtime().block().getTerminal());
        job.setEventOutputs(List.of());
        job.setOutputs(List.of(new ScheduleJob.Output("downstream", null)));
        assertEquals(Boolean.FALSE, task.runtime().block().getTerminal());
        task.shutdown().block();
        assertTrue(registration.isDisposed());
        assertNull(task.runtime().block().getObservations());
        assertFalse(context.monitor().metrics().observe("late", NodeMetrics.class, waiting::get).isSupported());
    }

    @Test
    public void monitorRegistrationsSurviveReloadAndOldHandlesCannotRemoveReplacements() {
        var context = context();
        var executor = new FunctionTaskExecutor("test", context) {
            @Override protected Mono<RuleData> apply(RuleData input) { return Mono.just(input); }
        };
        var task = new DefaultTask("scheduler", "worker", context, executor);
        assertNull(task.runtime().block().getObservations());
        var metrics = context.monitor().metrics();
        var old = metrics.observe("queue", NodeMetrics.class, () -> 7L);
        var before = task.runtime().block().getObservations().getObservations().get("queue");
        context.reload();
        assertSame(metrics, context.monitor().metrics());
        assertEquals(before.getInstanceId(), task.runtime().block().getObservations().getObservations().get("queue").getInstanceId());
        var replacement = metrics.observe("queue", NodeMetrics.class, () -> 9L);
        old.dispose();
        var after = task.runtime().block().getObservations().getObservations().get("queue");
        assertNotEquals(before.getInstanceId(), after.getInstanceId());
        assertEquals(9L, after.getValues().get("waiting").getValue());
        context.doShutdown();
        assertTrue(replacement.isDisposed());
        assertNull(task.runtime().block().getObservations());
    }

    @Test
    public void pushMetricsContinueToFollowTheCurrentMonitorAfterReload() {
        var base = context();
        var first = new ArrayList<Object>();
        var second = new ArrayList<Object>();
        var delegate = new AtomicReference<>(recordingMetrics(first));
        var noop = Monitor.noop();
        var context = new AbstractExecutionContext(base.getJob(), base.getEventBus(),
            job -> new DefaultMonitor(noop.logger(), noop.tracer(), delegate.get()),
            job -> base.getInput(), job -> base.getOutput(), job -> Map.of(), job -> new InMemoryGlobalScope()) {};
        var metrics = context.monitor().metrics();
        var error = new IllegalStateException("test");
        metrics.count("input", 2);
        metrics.value("load", 3.5);
        metrics.error("execute", error);
        var expected = List.of(List.of("count", "input", 2), List.of("value", "load", 3.5), List.of("error", "execute", error));
        assertEquals(expected, first);
        delegate.set(recordingMetrics(second));
        context.reload();
        metrics.count("input", 2);
        metrics.value("load", 3.5);
        metrics.error("execute", error);
        assertEquals(expected, first);
        assertEquals(expected, second);
        context.doShutdown();
    }

    @Test
    public void failedStartReleasesMonitorRegistrations() {
        var context = context();
        var registration = context.monitor().metrics().observe("queue", NodeMetrics.class, () -> 7L);
        var failure = new IllegalStateException("start failed");
        var executor = new FunctionTaskExecutor("test", context) {
            @Override protected Mono<RuleData> apply(RuleData input) { return Mono.just(input); }
            @Override protected Disposable doStart() { throw failure; }
        };
        var task = new DefaultTask("scheduler", "worker", context, executor);
        StepVerifier.create(task.start()).expectErrorMatches(error -> error == failure).verify();
        assertTrue(registration.isDisposed());
        assertNull(task.runtime().block().getObservations());
        assertFalse(context.monitor().metrics().observe("late", NodeMetrics.class, () -> 1L).isSupported());
    }

    @Test
    public void failedShutdownStillReleasesMonitorRegistrations() {
        var context = context();
        var registration = context.monitor().metrics().observe("queue", NodeMetrics.class, () -> 7L);
        var failure = new IllegalStateException("shutdown failed");
        var executor = new FunctionTaskExecutor("test", context) {
            @Override protected Mono<RuleData> apply(RuleData input) { return Mono.just(input); }
            @Override public void shutdown() { super.shutdown(); throw failure; }
        };
        var task = new DefaultTask("scheduler", "worker", context, executor);
        StepVerifier.create(task.shutdown()).expectErrorMatches(error -> error == failure).verify();
        assertTrue(registration.isDisposed());
        assertNull(task.runtime().block().getObservations());
    }

    private DefaultExecutionContext context() {
        var job = new ScheduleJob();
        job.setInstanceId("rule");
        job.setNodeId("entry");
        job.setExecutor("test");
        return new DefaultExecutionContext("worker", job, new InternalEventBus(),
            (condition, data) -> true, new InMemoryGlobalScope());
    }

    private Metrics recordingMetrics(List<Object> calls) {
        return new Metrics() {
            @Override public void count(String operation, int inc) { calls.add(List.of("count", operation, inc)); }
            @Override public void value(String operation, double value) { calls.add(List.of("value", operation, value)); }
            @Override public void error(String operation, Throwable error) { calls.add(List.of("error", operation, error)); }
        };
    }

    @Test
    public void stoppedRuleQueriesDoNotRetainEmptyIndexesAndScopeIsBounded() throws Exception {
        var scheduler = new LocalScheduler("scheduler");
        for (int i = 0; i < 1000; i++) scheduler.getRuntime(List.of("stopped-" + i)).block();
        var field = LocalScheduler.class.getDeclaredField("executors");
        field.setAccessible(true);
        assertTrue(((Map<?, ?>) field.get(scheduler)).isEmpty());
        StepVerifier.create(scheduler.getRuntime(java.util.Collections.nCopies(65, "rule")))
            .expectError(IllegalArgumentException.class).verify();
        StepVerifier.create(scheduler.getRuntime(List.of("")))
            .expectError(IllegalArgumentException.class).verify();
    }
}
