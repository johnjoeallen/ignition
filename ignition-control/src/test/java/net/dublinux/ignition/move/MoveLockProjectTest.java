package net.dublinux.ignition.move;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class MoveLockProjectTest {

    @Test
    void anAppBeingMovedIsFrozenAndSoAreItsPreviews() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq(String.class), eq("shop"), eq("red"), eq("red"))).thenReturn(List.of("blue"));
        MoveLock lock = new MoveLock(jdbc);

        assertThatThrownBy(() -> lock.requireNotMoving("red", "shop"))
                .isInstanceOf(MoveLock.ProjectIsMoving.class).hasMessageContaining("shop is being moved to blue");
        assertThatThrownBy(() -> lock.requireNotMoving("red", "shop-pr-12")).isInstanceOf(MoveLock.ProjectIsMoving.class);
        assertThatCode(() -> lock.requireNotMoving("red", "other")).doesNotThrowAnyException();
    }
}
