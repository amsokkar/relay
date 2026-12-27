package com.relay;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Loads the application context without a live database by excluding the datasource, Flyway, and
 * Hibernate auto-configurations. Proves the scaffold's bean wiring boots; schema and database
 * connectivity are verified against PostgreSQL through Flyway at runtime and in integration tests
 * of later increments.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration"
})
class RelayApplicationTests {

    @Test
    void contextLoads() {
    }

    @Test
    void relayApplicationIsTheSpringBootApplicationEntryPoint() {
        assertTrue(RelayApplication.class.isAnnotationPresent(SpringBootApplication.class));
    }
}
