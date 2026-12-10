package com.rpatest.orchestrator.dto;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class RpaProjectLaunchDtoTest {

    @Test
    void successIsTrueOnlyWhenExplicitlyTrue() {
        LocalDateTime now = LocalDateTime.now();
        assertThat(launch(now, true, null).isSuccess()).isTrue();
        assertThat(launch(now, false, null).isSuccess()).isFalse();
    }

    @Test
    void killedLaunchWithNullSuccessIsNotASuccess() {
        // оркестратор, убитый запуск: success не выставлен (null), но killedAt заполнен —
        // такой запуск не должен считаться успешно отработавшим
        LocalDateTime now = LocalDateTime.now();
        RpaProjectLaunchDto killed = launch(now, null, now);

        assertThat(killed.isTerminal()).isTrue();
        assertThat(killed.isSuccess()).isFalse();
    }

    private RpaProjectLaunchDto launch(LocalDateTime now, Boolean success, LocalDateTime killedAt) {
        return new RpaProjectLaunchDto(1, 7, 5, "robot-1", 1, now, now, success, killedAt, now);
    }
}