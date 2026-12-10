package com.rpatest.execution.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rpatest.config.OrchestratorProperties;
import com.rpatest.execution.domain.StepRun;
import com.rpatest.execution.engine.config.QueueCheckStepConfig;
import com.rpatest.orchestrator.dto.ExchangeQueueDto;
import com.rpatest.orchestrator.dto.ExchangeQueueValueDto;
import com.rpatest.orchestrator.dto.QueueItemDerivedStatus;
import com.rpatest.orchestrator.exception.OrchestratorApiException;
import com.rpatest.orchestrator.util.OrchestratorNames;
import com.rpatest.orchestrator.util.OrchestratorNarration;
import com.rpatest.scenario.domain.ScenarioStep;
import com.rpatest.scenario.domain.ScenarioStepType;

import lombok.RequiredArgsConstructor;

/**
 * Проверяет фактическое состояние транзакций уже существующей очереди против
 * ожиданий автора
 * сценария (сколько должно получиться Success/Error/BusinessError, сколько
 * всего элементов) —
 * единственный надёжный способ узнать, что задание реально обработало данные:
 * статус Assignment
 * ({@link com.rpatest.orchestrator.dto.AssignmentStatus#COMPLETE}) отражает
 * только то, что
 * оркестратор успешно поставил проект в очередь выполнения, а не то, что робот
 * его отработал.
 */
@Component
@RequiredArgsConstructor
public class QueueCheckStepExecutor implements StepExecutor {

    private static final Logger log = LoggerFactory.getLogger(QueueCheckStepExecutor.class);

    /**
     * Cap for the transaction list stored in the step result (and shown in the run
     * report).
     */
    static final int MAX_REPORTED_TRANSACTIONS = 200;

    private final QueueItemFinder queueItemFinder;
    private final ExchangeQueueProvisioner queueProvisioner;
    private final StepProgressReporter progressReporter;
    private final OrchestratorProperties properties;
    private final ObjectMapper objectMapper;
    private final RunCancellationChecker cancellationChecker;

    @Override
    public ScenarioStepType supports() {
        return ScenarioStepType.QUEUE_CHECK;
    }

    @Override
    public void execute(StepRun stepRun, ScenarioStep step) {
        QueueCheckStepConfig config = objectMapper.convertValue(step.getConfig(), QueueCheckStepConfig.class);
        if (config.queueName() == null || config.queueName().isBlank()) {
            throw new StepExecutionException("No queue name to check in step '" + step.getName() + "'");
        }
        String queueName = OrchestratorNames.sanitize(config.queueName());
        Set<String> naturalKeyFilter = new HashSet<>(config.naturalKeysOrEmpty());
        boolean prefixMatch = config.isNaturalKeyPrefixMatch();
        Map<String, Integer> expected = config.expectedStatusCountsOrEmpty();
        Integer minTotalCount = config.minTotalCount();

        OrchestratorProperties.Polling defaults = properties.getQueueCheckPolling();
        Duration interval = config.pollIntervalSeconds() != null
                ? Duration.ofSeconds(config.pollIntervalSeconds())
                : defaults.getInterval();
        // null — без таймаута: единственный источник ограничения по времени —
        // config.timeoutSeconds шага
        Duration timeout = config.timeoutSeconds() != null ? Duration.ofSeconds(config.timeoutSeconds()) : null;

        log.info("Step '{}' (id={}): checking queue '{}', expected={}, minTotalCount={}, naturalKeys={}"
                + " (prefix={}), timeout={}",
                step.getName(), step.getId(), queueName, expected, minTotalCount, naturalKeyFilter, prefixMatch,
                timeout == null ? "unlimited" : timeout);

        try {
            progressReporter.report(stepRun, "Looking up/creating queue '" + queueName + "' for the check");
            // Get-or-create: если очередь ещё не создана предыдущим шагом (например, DAG
            // собран
            // с QUEUE_CHECK раньше соответствующего QUEUE), проверка не должна падать —
            // просто
            // ждём появления элементов в пустой (только что созданной) очереди до таймаута.
            ExchangeQueueDto queue = queueProvisioner.ensureExists(queueName, null, null, null).queue();
            stepRun.setOrchestratorQueueId(queue.id());
            // QUEUE_CHECK никогда не владеет очередью для целей cleanup — он либо
            // переиспользует,
            // либо (get-or-create) создаёт пустую только чтобы было что поллить, но не
            // "создаёт"
            // её в смысле "это моя очередь, которую можно удалить после прогона".
            progressReporter.report(stepRun, "Queue '" + queueName + "' (id=" + queue.id()
                    + ") found, starting the check. Expected: "
                    + OrchestratorNarration.describeExpectation(expected, minTotalCount));

            pollUntilSatisfied(stepRun, queue.id(), queueName, naturalKeyFilter, prefixMatch, expected, minTotalCount,
                    queue.maxRetrayOrZero(), interval, timeout);
        } catch (OrchestratorApiException e) {
            log.error("Step '{}': orchestrator call failed while checking queue '{}'", step.getName(), queueName, e);
            throw new StepExecutionException("Failed to run queue check '" + step.getName() + "'", e);
        }
    }

    private void pollUntilSatisfied(
            StepRun stepRun,
            UUID queueId,
            String queueName,
            Set<String> naturalKeyFilter,
            boolean prefixMatch,
            Map<String, Integer> expected,
            Integer minTotalCount,
            int maxRetray,
            Duration interval,
            Duration timeout) {
        Instant deadline = timeout == null ? null : Instant.now().plus(timeout);
        Map<String, Long> actualCounts;
        int actualTotal;
        int attempt = 0;
        // Если все транзакции, отслеживаемые по naturalKeyFilter, уже застыли в
        // конечном статусе
        // (не NEW/IN_PROGRESS) и этого всё ещё недостаточно — дальше ждать нечего,
        // статус сам по
        // себе больше не поменяется (см. stableUnsatisfiedTerminalCount ниже). Не рубим
        // по первому
        // же такому снимку — реально ещё один опрос (на случай, если список вот-вот
        // пополнится
        // новой транзакцией с тем же префиксом/роботом) и только если СЛЕДУЮЩИЙ снимок
        // повторяет ту
        // же картину (тот же набор, всё так же конечное и всё так же недостаточно) —
        // fail fast
        // вместо ожидания оставшегося timeout впустую.
        boolean previousAttemptWasStableTerminalAndUnsatisfied = false;
        int previousMatchedTotal = -1;
        while (true) {
            if (cancellationChecker.isStopped(stepRun.getScenarioRunId())) {
                throw new StepExecutionException(
                        "Queue check '" + queueName + "' was cancelled: the run was stopped");
            }
            attempt++;
            List<ExchangeQueueValueDto> matching = queueItemFinder.find(queueId, naturalKeyFilter, prefixMatch);
            actualCounts = countByStatus(matching, maxRetray);
            actualTotal = matching.size();

            String actualDescription = OrchestratorNarration.describeActual(actualCounts, actualTotal);
            log.debug("Queue check attempt #{} for queue '{}': {}", attempt, queueName, actualDescription);
            boolean satisfied = satisfies(expected, minTotalCount, actualCounts, actualTotal);
            // Before report(): it saves the step run, and the last snapshot of the check
            // (also the
            // failing one - the step throws below) is what the run report shows.
            stepRun.setResult(describeResult(queueName, expected, minTotalCount, actualCounts, matching, maxRetray,
                    satisfied));
            progressReporter.report(stepRun, "Checking queue '" + queueName + "' (attempt #" + attempt + "): "
                    + actualDescription);

            if (satisfied) {
                progressReporter.report(stepRun, "Queue check '" + queueName + "' passed: " + actualDescription);
                return;
            }

            boolean allTerminalNow = !naturalKeyFilter.isEmpty() && isAllTerminal(matching, maxRetray);
            if (allTerminalNow && previousAttemptWasStableTerminalAndUnsatisfied
                    && actualTotal == previousMatchedTotal) {
                markFailureReason(stepRun, "ALL_FINAL");
                progressReporter.report(stepRun, "Queue check '" + queueName
                        + "' stopped early: all tracked transactions (" + actualTotal
                        + ") already have a final status, further waiting is pointless");
                throw new StepExecutionException("Queue check '" + queueName
                        + "' failed: all tracked transactions already have a final status "
                        + "that will not change. " + OrchestratorNarration.describeCheckResult(
                                expected, minTotalCount, actualCounts, actualTotal));
            }
            previousAttemptWasStableTerminalAndUnsatisfied = allTerminalNow;
            previousMatchedTotal = actualTotal;

            if (deadline != null && Instant.now().isAfter(deadline)) {
                markFailureReason(stepRun, "TIMEOUT");
                throw new StepExecutionException("Queue check '" + queueName
                        + "' did not pass within the allotted time. "
                        + OrchestratorNarration.describeCheckResult(expected, minTotalCount, actualCounts,
                                actualTotal));
            }
            sleep(interval);
        }
    }

    /**
     * Why the check gave up (ALL_FINAL, TIMEOUT); the report turns it into a
     * sentence. A copy is stored
     * so the JSON column is surely seen as changed.
     */
    private void markFailureReason(StepRun stepRun, String reason) {
        Map<String, Object> result = new LinkedHashMap<>(stepRun.getResult());
        result.put("failureReason", reason);
        stepRun.setResult(result);
    }

    private Map<String, Object> describeResult(
            String queueName,
            Map<String, Integer> expected,
            Integer minTotalCount,
            Map<String, Long> actualCounts,
            List<ExchangeQueueValueDto> matching,
            int maxRetray,
            boolean passed) {
        List<Map<String, Object>> transactions = new ArrayList<>();
        for (ExchangeQueueValueDto item : matching.stream().limit(MAX_REPORTED_TRANSACTIONS).toList()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("naturalKey", item.naturalKey());
            row.put("status", effectiveStatus(item, maxRetray).name());
            row.put("retray", item.retrayOrZero());
            transactions.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("queueName", queueName);
        result.put("expected", new LinkedHashMap<>(expected));
        result.put("minTotalCount", minTotalCount);
        result.put("actual", new LinkedHashMap<>(actualCounts));
        result.put("actualTotal", matching.size());
        result.put("passed", passed);
        result.put("transactions", transactions);
        result.put("transactionsTotal", matching.size());
        return result;
    }

    private Map<String, Long> countByStatus(List<ExchangeQueueValueDto> items, int maxRetray) {
        return items.stream()
                .collect(Collectors.groupingBy(i -> effectiveStatus(i, maxRetray).name(), Collectors.counting()));
    }

    /**
     * Оркестратор при статусе Error автоматически перекладывает транзакцию обратно
     * в очередь для
     * повторной попытки, пока не исчерпан лимит повторов очереди
     * ({@code ExchangeQueueDto.maxRetray}).
     * Пока item.retray() < maxRetray, текущий Error — ещё не финальный результат:
     * транзакцию
     * возьмут в обработку снова, и статус может ещё смениться на Success. Считаем
     * такую транзакцию
     * как IN_PROGRESS (ожидает повтора), а не как ERROR — иначе QUEUE_CHECK может
     * зафиксировать
     * "ошибку", которую оркестратор через секунду сам исправит повторной попыткой.
     */
    private QueueItemDerivedStatus effectiveStatus(ExchangeQueueValueDto item, int maxRetray) {
        QueueItemDerivedStatus status = item.derivedStatus();
        if (status == QueueItemDerivedStatus.ERROR && item.retrayOrZero() < maxRetray) {
            return QueueItemDerivedStatus.IN_PROGRESS;
        }
        return status;
    }

    /**
     * {@code true}, если ни одна из переданных транзакций не может ещё сменить
     * статус сама по
     * себе (нет ни {@code NEW}, ни {@code IN_PROGRESS}/недоисчерпанного
     * {@code ERROR}) — пустой
     * список НЕ считается "всё готово": транзакции могли просто ещё не появиться в
     * очереди.
     */
    private boolean isAllTerminal(List<ExchangeQueueValueDto> items, int maxRetray) {
        if (items.isEmpty()) {
            return false;
        }
        return items.stream().allMatch(item -> {
            QueueItemDerivedStatus status = effectiveStatus(item, maxRetray);
            return status != QueueItemDerivedStatus.NEW && status != QueueItemDerivedStatus.IN_PROGRESS;
        });
    }

    /**
     * {@code expectedStatusCounts} — это минимум по каждому статусу, а не точное
     * совпадение:
     * проверка проходит, когда фактическое количество **не меньше** ожидаемого.
     * Оркестратор может
     * дообработать транзакции уже после того, как ожидание было достигнуто
     * (например, довыполнить
     * ещё несколько запусков из связанного `RunStatuses` фильтра или досчитать
     * повторы), и жёсткое
     * равенство заставляло бы шаг падать по гонке между моментом опроса и моментом
     * достижения
     * искомого количества — хотя сценарий автора уже выполнился так, как ожидалось.
     */
    private boolean satisfies(
            Map<String, Integer> expected, Integer minTotalCount, Map<String, Long> actualCounts, int actualTotal) {
        if (minTotalCount != null && actualTotal < minTotalCount) {
            return false;
        }
        for (Map.Entry<String, Integer> entry : expected.entrySet()) {
            long actual = actualCounts.getOrDefault(entry.getKey(), 0L);
            if (actual < entry.getValue()) {
                return false;
            }
        }
        return true;
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StepExecutionException("Queue check wait was interrupted", e);
        }
    }
}
