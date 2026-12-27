package com.relay.demo;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/**
 * Wiring for the demo session lifecycle. The JDBC and transaction dependencies are injected
 * lazily, so the datasource-free application-context smoke test still loads (no request ever
 * reaches the session endpoint there) while the running application resolves the real beans on
 * first use.
 */
@Configuration(proxyBeanMethods = false)
public class DemoSessionConfig {

    @Bean
    DemoSessionService demoSessionService(@Lazy JdbcTemplate jdbcTemplate,
                                          @Lazy PlatformTransactionManager transactionManager,
                                          Clock businessClock) {
        return new DemoSessionService(jdbcTemplate, transactionManager, businessClock);
    }

    @Bean
    SessionResolver sessionResolver(DemoSessionService demoSessionService) {
        return new SessionResolver(demoSessionService);
    }
}
