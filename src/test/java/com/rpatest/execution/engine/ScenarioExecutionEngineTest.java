package com.rpatest.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.rpatest.execution.domain.RunStatus;
import com.rpatest.execution.domain.ScenarioRun;
import com.rpatest.execution.domain.StepRun;
import com.rpatest.execution.repository.ScenarioRunRepository;
import com.rpatest.execution.repository.StepRunRepository;
import com.rpatest.scenario.domain.ScenarioStep;
import com.rpatest.scenario.domain.ScenarioStepEdge;
import com.rpatest.scenario.domain.ScenarioStepType;
import com.rpatest.scenario.repository.ScenarioStepEdgeRepository;
import com.rpatest.scenario.repository.ScenarioStepRepository;

class ScenarioExecutionEngineTest {

    private ScenarioStepRepository stepRepository;
    private ScenarioStepEdgeRepository edgeRepository;
    private ScenarioRunRepository runRepository;
    private StepRunRepository stepRunRepository;
    private Map<Long, StepRun> savedStepRunsById;
    private ScenarioRun run;
    private RunCancellationChecker cancellationChecker;

    @BeforeEach
    void setUp() {
        stepRepository = mock(ScenarioStepRepository.class);
        edgeRepository = mock(ScenarioStepEdgeRepository.class);
        runRepository = mock(ScenarioRunRepository.class);
        stepRunRepository = mock(StepRunRepository.class);
        cancellationChecker = mock(RunCancellationChecker.class);
        savedStepRunsById = new ConcurrentHashMap<>();

        run = new ScenarioRun(100L, "tester");
        setId(run, 10L);
        when(runRepository.findById(10L)).thenReturn(Optional.of(run));
        when(runRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AtomicLong stepRunIdSeq = new AtomicLong(1);
        when(stepRunRepository.save(any())).thenAnswer(inv -> {
            StepRun stepRun = inv.getArgument(0);
            if (stepRun.getId() == null) {
                setId(stepRun, stepRunIdSeq.getAndIncrement());
            }
            savedStepRunsById.put(stepRun.getId(), stepRun);
            return stepRun;
        });
        when(stepRunRepository.saveAll(any())).thenAnswer(inv -> {
            List<StepRun> toSave = inv.getArgument(0);
            List<StepRun> saved = new ArrayList<>();
            for (StepRun stepRun : toSave) {
                if (stepRun.getId() == null) {
                    setId(stepRun, stepRunIdSeq.getAndIncrement());
                }
                savedStepRunsById.put(stepRun.getId(), stepRun);
                saved.add(stepRun);
            }
            return saved;
        });
        when(stepRunRepository.findByScenarioRunId(10L)).thenAnswer(inv -> List.copyOf(savedStepRunsById.values()));
        when(stepRunRepository.findByScenarioRunIdAndStepId(anyLong(), anyLong())).thenAnswer(inv -> {
            Long scenarioRunId = inv.getArgument(0);
            Long stepId = inv.getArgument(1);
            return savedStepRunsById.values().stream()
                    .filter(sr -> sr.getScenarioRunId().equals(scenarioRunId) && sr.getStepId().equals(stepId))
                    .findFirst();
        });
    }

    @Test
    void executesFanOutBranchesAfterJobSucceeds() {
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        ScenarioStep queueA = step(2L, ScenarioStepType.QUEUE, "queueA");
        ScenarioStep queueB = step(3L, ScenarioStepType.QUEUE, "queueB");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job, queueA, queueB));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(
                new ScenarioStepEdge(1L, 2L), new ScenarioStepEdge(1L, 3L)));

        StepExecutor succeedingExecutor = new RecordingExecutor(null);
        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(succeedingExecutor, alsoSupports(succeedingExecutor, ScenarioStepType.QUEUE)),
                Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        Set<Long> executedStepIds = savedStepRunsById.values().stream().map(StepRun::getStepId)
                .collect(java.util.stream.Collectors.toSet());
        assertThat(executedStepIds).containsExactlyInAnyOrder(1L, 2L, 3L);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void preCreatedStepRunsCarryDenormalizedStepNameAndType() {
        // имя/тип шага записываются на StepRun сразу при пре-создании (PENDING), а не
        // только когда
        // движок реально дошёл до шага — переживает последующее удаление/пересоздание
        // scenario_step
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "My Job");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of());

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(new RecordingExecutor(null)), Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        StepRun stepRun = stepRunFor(1L);
        assertThat(stepRun.getStepName()).isEqualTo("My Job");
        assertThat(stepRun.getStepType()).isEqualTo(ScenarioStepType.JOB);
    }

    @Test
    void skipsChildStepsWhenParentFails() {
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        ScenarioStep queueA = step(2L, ScenarioStepType.QUEUE, "queueA");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job, queueA));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(new ScenarioStepEdge(1L, 2L)));

        StepExecutor failingJobExecutor = new RecordingExecutor("boom") {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.JOB;
            }
        };
        StepExecutor queueExecutor = new RecordingExecutor(null) {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.QUEUE;
            }
        };

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(failingJobExecutor, queueExecutor), Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        // queueA пре-создаётся как PENDING вместе со всеми шагами сценария (см. новый
        // тест ниже),
        // но так и остаётся PENDING — до него обход DAG не доходит, потому что job упал
        assertThat(savedStepRunsById).hasSize(2);
        StepRun jobRun = stepRunFor(1L);
        StepRun queueARun = stepRunFor(2L);
        assertThat(jobRun.getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(queueARun.getStatus()).isEqualTo(RunStatus.PENDING);
        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
    }

    @Test
    void preCreatesPendingStepRunsForNotYetReachedStepsSoFullTopologyIsVisibleImmediately()
            throws InterruptedException {
        // Пользователь: пока JOB ещё выполняется, последующий QUEUE_CHECK вообще не
        // виден в
        // GET /api/v1/runs/{runId} — непонятно, что это за этап и вообще есть ли он в
        // сценарии.
        // StepRun для шага раньше создавался только когда обход DAG до него реально
        // доходил;
        // теперь все StepRun сценария заводятся как PENDING сразу в начале runScenario,
        // до обхода.
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        ScenarioStep checkInput = step(2L, ScenarioStepType.QUEUE_CHECK, "checkInput");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job, checkInput));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(new ScenarioStepEdge(1L, 2L)));

        CountDownLatch jobStarted = new CountDownLatch(1);
        CountDownLatch releaseJob = new CountDownLatch(1);
        StepExecutor blockingJobExecutor = new StepExecutor() {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.JOB;
            }

            @Override
            public void execute(StepRun stepRun, ScenarioStep step) {
                jobStarted.countDown();
                try {
                    assertThat(releaseJob.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        StepExecutor queueCheckExecutor = new RecordingExecutor(null) {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.QUEUE_CHECK;
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                    stepRepository, edgeRepository, runRepository, stepRunRepository,
                    List.of(blockingJobExecutor, queueCheckExecutor), pool, cancellationChecker);

            CompletableFuture<Void> runFuture = CompletableFuture.runAsync(() -> engine.runScenario(10L), pool);
            assertThat(jobStarted.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(stepRunFor(2L).getStatus()).isEqualTo(RunStatus.PENDING);

            releaseJob.countDown();
            runFuture.join();
        } finally {
            pool.shutdownNow();
        }

        assertThat(stepRunFor(2L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void startStepIdSkipsAncestorsAndBeginsTraversalAtThatStep() {
        // queueIn -> job -> checkInput; запуск сразу с job не должен трогать queueIn
        ScenarioStep queueIn = step(1L, ScenarioStepType.QUEUE, "queueIn");
        ScenarioStep job = step(2L, ScenarioStepType.JOB, "job");
        ScenarioStep checkInput = step(3L, ScenarioStepType.QUEUE_CHECK, "checkInput");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(queueIn, job, checkInput));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(
                new ScenarioStepEdge(1L, 2L), new ScenarioStepEdge(2L, 3L)));

        StepExecutor succeedingExecutor = new RecordingExecutor(null);
        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(succeedingExecutor,
                        alsoSupports(succeedingExecutor, ScenarioStepType.QUEUE),
                        alsoSupports(succeedingExecutor, ScenarioStepType.QUEUE_CHECK)),
                Runnable::run, cancellationChecker);

        engine.runScenario(10L, 2L);

        assertThat(stepRunFor(1L).getStatus()).isEqualTo(RunStatus.PENDING);
        assertThat(stepRunFor(2L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(stepRunFor(3L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void runFailsWhenStartStepIdNotFoundInScenario() {
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of());

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(new RecordingExecutor(null)), Runnable::run, cancellationChecker);

        engine.runScenario(10L, 999L);

        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
    }

    private StepRun stepRunFor(Long stepId) {
        return savedStepRunsById.values().stream()
                .filter(sr -> sr.getStepId().equals(stepId))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void errorMessageIncludesRootCauseNotJustWrapperText() {
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of());

        RuntimeException rootCause = new RuntimeException("500 [no body]");
        StepExecutor executorThatWrapsACause = new StepExecutor() {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.JOB;
            }

            @Override
            public void execute(StepRun stepRun, ScenarioStep step) {
                throw new StepExecutionException("Failed to run queue check 'x'", rootCause);
            }
        };

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(executorThatWrapsACause), Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        String errorMessage = savedStepRunsById.values().iterator().next().getErrorMessage();
        assertThat(errorMessage).contains("Failed to run queue check 'x'");
        assertThat(errorMessage).contains("500 [no body]");
    }

    @Test
    void doesNotDeadlockOnLinearChainLongerThanExecutorThreadCount() {
        // Регрессия: до фикса runScenario->executeStepRecursively рекурсивно звал
        // CompletableFuture.runAsync(...).join() на каждом уровне цепочки — каждый
        // уровень навсегда
        // занимал отдельный поток пула, ожидая следующий. На пуле с 2 потоками и
        // цепочкой из 6
        // последовательных шагов (queueIn->queueOut->job->checkInput->checkOutput и
        // т.п.) 3-й
        // уровень уже не находил свободный поток и вис вечно, хотя очередь задач не
        // была заполнена
        // (ThreadPoolExecutor не создаёт новые потоки сверх занятых core, пока очередь
        // не полна).
        List<ScenarioStep> chain = List.of(
                step(1L, ScenarioStepType.QUEUE, "s1"), step(2L, ScenarioStepType.QUEUE, "s2"),
                step(3L, ScenarioStepType.JOB, "s3"), step(4L, ScenarioStepType.QUEUE, "s4"),
                step(5L, ScenarioStepType.QUEUE, "s5"), step(6L, ScenarioStepType.QUEUE, "s6"));
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(chain);
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(
                new ScenarioStepEdge(1L, 2L), new ScenarioStepEdge(2L, 3L), new ScenarioStepEdge(3L, 4L),
                new ScenarioStepEdge(4L, 5L), new ScenarioStepEdge(5L, 6L)));

        StepExecutor succeedingExecutor = new RecordingExecutor(null);
        ExecutorService boundedPool = Executors.newFixedThreadPool(2);
        try {
            ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                    stepRepository, edgeRepository, runRepository, stepRunRepository,
                    List.of(succeedingExecutor, alsoSupports(succeedingExecutor, ScenarioStepType.QUEUE)),
                    boundedPool, cancellationChecker);

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> engine.runScenario(10L));
        } finally {
            boundedPool.shutdownNow();
        }

        assertThat(savedStepRunsById).hasSize(6);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void fanInStepRunsOnceOnlyAfterAllParentsSucceed() {
        // queueA -> join, queueB -> join: join должен подождать ОБОИХ родителей и
        // выполниться один раз
        ScenarioStep queueA = step(1L, ScenarioStepType.QUEUE, "queueA");
        ScenarioStep queueB = step(2L, ScenarioStepType.QUEUE, "queueB");
        ScenarioStep join = step(3L, ScenarioStepType.JOB, "join");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(queueA, queueB, join));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(
                new ScenarioStepEdge(1L, 3L), new ScenarioStepEdge(2L, 3L)));

        StepExecutor succeedingExecutor = new RecordingExecutor(null);
        java.util.concurrent.atomic.AtomicInteger joinExecutions = new java.util.concurrent.atomic.AtomicInteger();
        StepExecutor joinExecutor = new StepExecutor() {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.JOB;
            }

            @Override
            public void execute(StepRun stepRun, ScenarioStep step) {
                joinExecutions.incrementAndGet();
            }
        };

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(joinExecutor, alsoSupports(succeedingExecutor, ScenarioStepType.QUEUE)),
                Executors.newFixedThreadPool(2), cancellationChecker);

        engine.runScenario(10L);

        assertThat(joinExecutions.get()).isEqualTo(1);
        assertThat(stepRunFor(1L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(stepRunFor(2L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(stepRunFor(3L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void fanInStepStaysPendingWhenOneParentFails() {
        ScenarioStep queueA = step(1L, ScenarioStepType.QUEUE, "queueA");
        ScenarioStep queueB = step(2L, ScenarioStepType.QUEUE, "queueB");
        ScenarioStep join = step(3L, ScenarioStepType.JOB, "join");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(queueA, queueB, join));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(
                new ScenarioStepEdge(1L, 3L), new ScenarioStepEdge(2L, 3L)));

        StepExecutor succeedingQueue = new RecordingExecutor(null) {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.QUEUE;
            }
        };
        StepExecutor failingQueueB = new StepExecutor() {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.QUEUE;
            }

            @Override
            public void execute(StepRun stepRun, ScenarioStep step) {
                if (step.getId().equals(2L)) {
                    throw new StepExecutionException("boom");
                }
            }
        };
        StepExecutor joinExecutor = new RecordingExecutor(null) {
            @Override
            public ScenarioStepType supports() {
                return ScenarioStepType.JOB;
            }
        };

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(joinExecutor, failingQueueB), Executors.newFixedThreadPool(2), cancellationChecker);

        engine.runScenario(10L);

        assertThat(stepRunFor(2L).getStatus()).isEqualTo(RunStatus.FAILED);
        assertThat(stepRunFor(3L).getStatus()).isEqualTo(RunStatus.PENDING);
        assertThat(run.getStatus()).isEqualTo(RunStatus.FAILED);
    }

    @Test
    void fanInStepRunsWhenOtherBranchDoesNotExistInThisRunDueToStartStepId() {
        // queueA -> join, queueB -> join; запуск с queueA не должен ждать queueB — той
        // ветки нет в
        // этом прогоне (пользовательский сценарий: запуск с места, где одна из веток
        // fan-in не
        // существует в текущем прогоне)
        ScenarioStep queueA = step(1L, ScenarioStepType.QUEUE, "queueA");
        ScenarioStep queueB = step(2L, ScenarioStepType.QUEUE, "queueB");
        ScenarioStep join = step(3L, ScenarioStepType.JOB, "join");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(queueA, queueB, join));
        when(edgeRepository.findByStepIds(any())).thenReturn(List.of(
                new ScenarioStepEdge(1L, 3L), new ScenarioStepEdge(2L, 3L)));

        StepExecutor succeedingExecutor = new RecordingExecutor(null);
        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(succeedingExecutor, alsoSupports(succeedingExecutor, ScenarioStepType.QUEUE)),
                Runnable::run, cancellationChecker);

        engine.runScenario(10L, 1L);

        assertThat(stepRunFor(1L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(stepRunFor(2L).getStatus()).isEqualTo(RunStatus.PENDING);
        assertThat(stepRunFor(3L).getStatus()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.getStatus()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void doesNotStartTheRunWhenItWasStoppedBeforeTheEnginePickedItUp() {
        run.markRunning();
        run.finish(RunStatus.STOPPED);
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job));

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(new RecordingExecutor(null)), Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        assertThat(savedStepRunsById).isEmpty();
        assertThat(run.getStatus()).isEqualTo(RunStatus.STOPPED);
    }

    @Test
    void doesNotStartStepsAndKeepsThemPendingWhenTheRunWasStopped() {
        run.markRunning();
        when(cancellationChecker.isStopped(10L)).thenReturn(true);
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job));

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(new RecordingExecutor(null)), Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        assertThat(savedStepRunsById.values()).allMatch(sr -> sr.getStatus() == RunStatus.PENDING);
    }

    @Test
    void keepsTheStoppedStatusWhenTheRunWasStoppedWhileStepsWereExecuting() {
        run.markRunning();
        // runStep - прогон не тронут, финальная проверка - уже остановлен
        when(cancellationChecker.isStopped(10L)).thenReturn(false, true);
        ScenarioStep job = step(1L, ScenarioStepType.JOB, "job");
        when(stepRepository.findByScenarioIdOrderByPosition(100L)).thenReturn(List.of(job));

        ScenarioExecutionEngine engine = new ScenarioExecutionEngine(
                stepRepository, edgeRepository, runRepository, stepRunRepository,
                List.of(new RecordingExecutor(null)), Runnable::run, cancellationChecker);

        engine.runScenario(10L);

        // save вызван ровно один раз (markRunning в начале); финальный finish не
        // сохранён - STOPPED не перезаписан
        verify(runRepository, times(1)).save(any());
    }

    private StepExecutor alsoSupports(StepExecutor delegate, ScenarioStepType type) {
        return new StepExecutor() {
            @Override
            public ScenarioStepType supports() {
                return type;
            }

            @Override
            public void execute(StepRun stepRun, ScenarioStep step) {
                delegate.execute(stepRun, step);
            }
        };
    }

    private ScenarioStep step(Long id, ScenarioStepType type, String name) {
        ScenarioStep step = new ScenarioStep(100L, type, name, Map.of(), 0);
        setId(step, id);
        return step;
    }

    private void setId(Object entity, Long id) {
        try {
            Field field = entity.getClass().getDeclaredField("id");
            field.setAccessible(true);
            field.set(entity, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static class RecordingExecutor implements StepExecutor {
        private final String failureMessage;

        RecordingExecutor(String failureMessage) {
            this.failureMessage = failureMessage;
        }

        @Override
        public ScenarioStepType supports() {
            return ScenarioStepType.JOB;
        }

        @Override
        public void execute(StepRun stepRun, ScenarioStep step) {
            if (failureMessage != null) {
                throw new StepExecutionException(failureMessage);
            }
        }
    }
}
