package com.relay;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
/**
 * Fail fast under the {@code prod} profile when no database is configured. Spring Boot's binder
 * leaves an unresolvable {@code ${PGHOST}} as literal text, which would surface later as a
 * confusing connection error. Resolving the datasource properties strictly, before any bean is
 * created, names the missing variable instead.
 */
@Configuration(proxyBeanMethods = false)
@Profile("prod")
class ProdDatabaseConfigGuard {
    @Bean
    static BeanFactoryPostProcessor databaseConfigGuard(ConfigurableEnvironment environment) {
        return beanFactory -> {
            environment.getRequiredProperty("spring.datasource.url");
            environment.getRequiredProperty("spring.datasource.username");
            environment.getRequiredProperty("spring.datasource.password");
        };
    }
}
