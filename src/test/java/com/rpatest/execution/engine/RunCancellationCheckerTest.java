package com.rpatest.execution.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.Test;
import org.junit.jupiter.api.BeforeEach;

import com.rpatest.execution.domain.RunStatus;
import com.rpatest.execution.domain.ScenarioRun;
import com.rpatest.execution.repository.ScenarioRunRepository;

class RunCancellationCheckerTest {

    private ScenarioRunRepository runRepository;
    private RunCancellationChecker checker;

    @BeforeEach
    void setup() {
        runRepository = mock(ScenarioRunRepository.class);
        checker = new RunCancellationChecker(runRepository);
    }

    @Test
    void notStoppedWhileRunIsRunning() {
        ScenarioRun run = new ScenarioRun(1L, "tester");
        run.markRunning();
        when(runRepository.findById(10L)).thenReturn(Optional.of(run));
        assertThat(checker.isStopped(10L)).isFalse();
    }

    @Test
    void stoppedWhenRunWasStoppedManually() {
        ScenarioRun run = new ScenarioRun(1L, "tester");
        run.markRunning();
        run.finish(RunStatus.STOPPED);
        when(runRepository.findById(10L)).thenReturn(Optional.of(run));
        assertThat(checker.isStopped(10L)).isTrue();
    }
    @Test
    void stoppedWhenRunRowIsGone() {
       
        when(runRepository.findById(10L)).thenReturn(Optional.empty());
        assertThat(checker.isStopped(10L)).isTrue();
    }

}
