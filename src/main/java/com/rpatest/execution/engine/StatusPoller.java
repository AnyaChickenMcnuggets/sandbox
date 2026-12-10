package com.rpatest.execution.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.rpatest.config.OrchestratorProperties;
import com.rpatest.execution.domain.StepRun;
import com.rpatest.orchestrator.client.RpaProjectLaunchesPort;
import com.rpatest.orchestrator.dto.RpaProjectLaunchDto;
import com.rpatest.orchestrator.util.OrchestratorNarration;

import lombok.RequiredArgsConstructor;

/**
 * Отслеживает реальное выполнение задания: не по {@code AssignmentStatus} (он
 * лишь отражает, что
 * оркестратор поставил проект в очередь выполнения — {@code RpaProjectQueue}),
 * а по фактическому
 * запуску на роботе ({@code RpaProjectLaunches}). Пока запись о запуске не
 * появилась, задание
 * либо ещё в очереди ожидания, либо ещё не подхвачено ни одним роботом;
 * появление записи с
 * {@code completedAt}/{@code killedAt} — единственный надёжный сигнал реального
 * завершения.
 * На каждой итерации публикует текущее состояние через
 * {@link StepProgressReporter} — иначе
 * долгий (минуты) поллинг снаружи неотличим от зависания.
 */
@Component
@RequiredArgsConstructor
public class StatusPoller {

    private static final Logger log = LoggerFactory.getLogger(StatusPoller.class);

    private final RpaProjectLaunchesPort rpaProjectLaunchesPort;
    private final OrchestratorLookup orchestratorLookup;
    private final StepProgressReporter progressReporter;
    private final OrchestratorProperties properties;
    private final RunCancellationChecker cancellationChecker;

    /**
     * @param timeout  максимальное время ожидания; {@code null} — без ограничения
     *                 (ADR 0005, источник
     *                 значения — только {@code JobStepConfig.timeoutSeconds} шага
     *                 сценария)
     * @param interval интервал опроса; {@code null} —
     *                 {@code orchestrator.polling.interval}
     */
    public RpaProjectLaunchDto pollUntilTerminal(
            StepRun stepRun, int assignmentId, String assignmentLabel, Duration timeout, Duration interval) {
        Duration pollInterval = interval != null ? interval : properties.getPolling().getInterval();
        Instant deadline = timeout == null ? null : Instant.now().plus(timeout);
        int attempt = 0;
        while (true) {
            if (cancellationChecker.isStopped(stepRun.getScenarioRunId())) {
                throw new StepExecutionException(
                        "Waiting for assignment '" + assignmentLabel + "' was cancelled: the run was stopped");
            }
            attempt++;
            List<RpaProjectLaunchDto> launches = rpaProjectLaunchesPort.getByAssignment(assignmentId);
            RpaProjectLaunchDto latest = latestLaunch(launches);
            if (latest != null && latest.isTerminal()) {
                progressReporter.report(stepRun, "Assignment '" + assignmentLabel + "' finished on robot '"
                        + latest.robotName() + "': " + (latest.isSuccess() ? "successfully" : "with an error"));
                return latest;
            }

            String state = describeState(assignmentId, latest);
            log.debug("Poll attempt #{} for assignment '{}' (id={}): {}", attempt, assignmentLabel, assignmentId,
                    state);
            progressReporter.report(stepRun,
                    "Assignment '" + assignmentLabel + "' " + state + " (attempt #" + attempt + ")");

            if (deadline != null && Instant.now().isAfter(deadline)) {
                throw new StepExecutionException(
                        "Timed out waiting for assignment '" + assignmentLabel + "' to finish. Last known state: "
                                + state);
            }
            sleep(pollInterval);
        }
    }

    private String describeState(int assignmentId, RpaProjectLaunchDto latest) {
        if (latest != null) {
            return OrchestratorNarration.describeRunning(latest);
        }
        return OrchestratorNarration.describeQueued(orchestratorLookup.findQueueEntries(assignmentId));
    }

    private RpaProjectLaunchDto latestLaunch(List<RpaProjectLaunchDto> launches) {
        return launches.stream().max(Comparator.comparing(RpaProjectLaunchDto::startedAt)).orElse(null);
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StepExecutionException("Wait for assignment completion was interrupted", e);
        }
    }
}
