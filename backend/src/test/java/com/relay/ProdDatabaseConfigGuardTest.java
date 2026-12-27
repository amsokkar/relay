package com.relay;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
/** The prod profile refuses to start without database settings; the default profile keeps local defaults. */
class ProdDatabaseConfigGuardTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(ProdDatabaseConfigGuard.class);
    @Test
    void prodWithoutDatabaseSettingsFailsNamingTheMissingVariable() {
        runner.withPropertyValues("spring.profiles.active=prod").run(context -> {
            Throwable failure = context.getStartupFailure();
            assertTrue(failure != null && rootMessage(failure).contains("PGHOST"), String.valueOf(failure));
        });
    }
    @Test
    void prodWithRailwayPostgresVariablesStarts() {
        runner.withPropertyValues("spring.profiles.active=prod", "PGHOST=db.internal", "PGUSER=u", "PGPASSWORD=p")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getEnvironment().getProperty("spring.datasource.url")
                            .equals("jdbc:postgresql://db.internal:5432/relay"));
                    assertTrue(context.getEnvironment().getProperty("relay.session.cookie-secure").equals("true"));
                });
    }
    @Test
    void defaultProfileKeepsLocalDefaults() {
        runner.run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getEnvironment().getProperty("spring.datasource.url")
                    .equals("jdbc:postgresql://localhost:5432/relay"));
        });
    }
    private static String rootMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (; t != null; t = t.getCause()) {
            sb.append(t.getMessage()).append('\n');
        }
        return sb.toString();
    }
}
