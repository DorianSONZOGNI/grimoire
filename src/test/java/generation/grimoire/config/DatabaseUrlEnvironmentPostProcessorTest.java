package generation.grimoire.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseUrlEnvironmentPostProcessorTest {

    private final DatabaseUrlEnvironmentPostProcessor processor = new DatabaseUrlEnvironmentPostProcessor();

    @Test
    void isRegisteredInSpringFactoriesForSpringBoot3() {
        List<EnvironmentPostProcessor> processors = SpringFactoriesLoader
                .forDefaultResourceLocation(getClass().getClassLoader())
                .load(EnvironmentPostProcessor.class);

        assertThat(processors)
                .anyMatch(p -> p instanceof DatabaseUrlEnvironmentPostProcessor);
    }

    @Test
    void convertsRenderInternalDatabaseUrlWithoutPort() {
        MockEnvironment env = new MockEnvironment();
        env.getPropertySources().addLast(new MapPropertySource(
                "Config resource 'class path resource [application.properties]'",
                Map.of(
                        "spring.datasource.url", "jdbc:postgresql://localhost:5432/grimoire",
                        "spring.datasource.username", "postgres",
                        "spring.datasource.password", "postgres"
                )
        ));
        env.setProperty("DATABASE_URL", "postgresql://grimoire_user:p%40ss%3Aword@dpg-cxyz123-a/grimoire_prod");

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://dpg-cxyz123-a:5432/grimoire_prod");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("grimoire_user");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("p@ss:word");
    }

    @Test
    void addsSslModeRequireForExternalRenderUrl() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("DATABASE_URL", "postgres://user1:secret@dpg-cxyz123-a.frankfurt-postgres.render.com/grimoire_prod");

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://dpg-cxyz123-a.frankfurt-postgres.render.com:5432/grimoire_prod?sslmode=require");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("user1");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("secret");
    }

    @Test
    void normalizesRawPostgresUrlInSpringDatasourceUrlAndFixesStaleMysqlDialect() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("SPRING_DATASOURCE_URL", "postgresql://u:pw@db.internal:5433/rpg");
        env.setProperty("spring.jpa.database-platform", "org.hibernate.dialect.MySQL8Dialect");

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://db.internal:5433/rpg");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("u");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("pw");
        assertThat(env.getProperty("spring.jpa.database-platform"))
                .isEqualTo("org.hibernate.dialect.PostgreSQLDialect");
    }

    @Test
    void preservesAivenMysqlUrlDuringTransitionWindow() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("SPRING_DATASOURCE_URL", "jdbc:mysql://mysql-aiven.aivencloud.com:12345/defaultdb?sslMode=REQUIRED");
        env.setProperty("spring.jpa.database-platform", "org.hibernate.dialect.MySQL8Dialect");

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("SPRING_DATASOURCE_URL"))
                .isEqualTo("jdbc:mysql://mysql-aiven.aivencloud.com:12345/defaultdb?sslMode=REQUIRED");
        assertThat(env.getProperty("spring.jpa.database-platform"))
                .isEqualTo("org.hibernate.dialect.MySQL8Dialect");
    }

    @Test
    void handlesAivenPostgresServiceUriAndJdbcSslTrueWithoutPkixError() {
        MockEnvironment envServiceUri = new MockEnvironment();
        envServiceUri.setProperty("DATABASE_URL", "postgres://avnadmin:AVNS_secret@pg-grimoire.a.aivencloud.com:25060/defaultdb?sslmode=require");
        processor.postProcessEnvironment(envServiceUri, new SpringApplication());

        assertThat(envServiceUri.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://pg-grimoire.a.aivencloud.com:25060/defaultdb?sslmode=require");
        assertThat(envServiceUri.getProperty("spring.datasource.username")).isEqualTo("avnadmin");
        assertThat(envServiceUri.getProperty("spring.datasource.password")).isEqualTo("AVNS_secret");

        MockEnvironment envJdbcSslTrue = new MockEnvironment();
        envJdbcSslTrue.setProperty("SPRING_DATASOURCE_URL", "jdbc:postgresql://pg-grimoire.a.aivencloud.com:25060/defaultdb?ssl=true");
        processor.postProcessEnvironment(envJdbcSslTrue, new SpringApplication());

        assertThat(envJdbcSslTrue.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://pg-grimoire.a.aivencloud.com:25060/defaultdb?ssl=true&sslmode=require");
    }

    @Test
    void overridesApplicationPropertiesEvenWhenConfigurationPropertiesSourceIsAttached() {
        MockEnvironment env = new MockEnvironment();
        env.getPropertySources().addLast(new MapPropertySource(
                "Config resource 'class path resource [application.properties]' via location 'optional:classpath:/'",
                Map.of(
                        "spring.datasource.url", "jdbc:postgresql://localhost:5432/grimoire",
                        "spring.datasource.username", "postgres",
                        "spring.datasource.password", "postgres"
                )
        ));
        env.setProperty("DATABASE_URL", "postgres://avnadmin:AVNS_secret@pg-3dfa2581-grimoire.d.aivencloud.com:12685/defaultdb?sslmode=require");
        ConfigurationPropertySources.attach(env);

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://pg-3dfa2581-grimoire.d.aivencloud.com:12685/defaultdb?sslmode=require");
        assertThat(env.getProperty("spring.datasource.username")).isEqualTo("avnadmin");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("AVNS_secret");
    }
}
