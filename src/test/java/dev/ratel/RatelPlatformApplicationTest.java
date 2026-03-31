package dev.ratel;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/**
 * Verifies the Spring application context loads without errors.
 *
 * <p>Uses the {@code test} profile which disables Redis beans
 * and uses in-memory stubs instead.
 */
@SpringBootTest
@ActiveProfiles("test")
class RatelPlatformApplicationTest {

    @Test
    void contextLoads() {
        // Passes if the application context starts without throwing
    }

    @Test
    void main_delegatesToSpringApplication() {
        try (MockedStatic<SpringApplication> sa = mockStatic(SpringApplication.class)) {
            sa.when(() -> SpringApplication.run(RatelPlatformApplication.class, new String[]{}))
              .thenReturn(mock(ConfigurableApplicationContext.class));

            RatelPlatformApplication.main(new String[]{});

            sa.verify(() -> SpringApplication.run(RatelPlatformApplication.class, new String[]{}));
        }
    }
}
