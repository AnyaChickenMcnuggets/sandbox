package com.rpatest.execution.engine;

import org.springframework.stereotype.Component;

import com.rpatest.execution.repository.ScenarioRunRepository;

import lombok.RequiredArgsConstructor;

/**
 * RunCancellationChecker
 * Единая точка проверки для долгих операций движка
 */
@Component
@RequiredArgsConstructor
public class RunCancellationChecker {
    private final ScenarioRunRepository runRepository;

    public boolean isStopped(Long scenarioRunId) {
        return runRepository.findById(scenarioRunId).map(run -> run.getStatus().isTerminal()).orElse(true);
    }
}
