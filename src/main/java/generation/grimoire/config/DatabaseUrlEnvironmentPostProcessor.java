package generation.grimoire.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Normalise automatiquement les URLs PostgreSQL fournies par Render (DATABASE_URL ou
 * SPRING_DATASOURCE_URL au format libpq postgres://user:pass@host/db sans préfixe jdbc: ni port)
 * vers les propriétés JDBC attendues par Spring Boot / HikariCP.
 */
public class DatabaseUrlEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY_SOURCE_NAME = "renderDatabaseUrlOverrides";

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();

        String explicitSpringUrl = findExplicitOverride(environment, "spring.datasource.url", "SPRING_DATASOURCE_URL");
        String databaseUrl = environment.getProperty("DATABASE_URL");
        String rawCandidate = null;

        if (explicitSpringUrl != null && !explicitSpringUrl.isBlank()) {
            rawCandidate = explicitSpringUrl.trim();
        } else if (databaseUrl != null && !databaseUrl.isBlank()) {
            rawCandidate = databaseUrl.trim();
        } else {
            String configuredUrl = environment.getProperty("spring.datasource.url");
            if (configuredUrl != null && isRawPostgresUri(configuredUrl.trim())) {
                rawCandidate = configuredUrl.trim();
            }
        }

        String effectiveJdbcUrl = environment.getProperty("spring.datasource.url");

        if (rawCandidate != null) {
            if (isRawPostgresUri(rawCandidate)) {
                ParsedJdbc parsed = parsePostgresUri(rawCandidate);
                overrides.put("spring.datasource.url", parsed.jdbcUrl());
                effectiveJdbcUrl = parsed.jdbcUrl();

                if (parsed.username() != null && !hasExplicitCredentials(environment, "spring.datasource.username", "SPRING_DATASOURCE_USERNAME")) {
                    overrides.put("spring.datasource.username", parsed.username());
                }
                if (parsed.password() != null && !hasExplicitCredentials(environment, "spring.datasource.password", "SPRING_DATASOURCE_PASSWORD")) {
                    overrides.put("spring.datasource.password", parsed.password());
                }
            } else if (rawCandidate.startsWith("jdbc:")) {
                String normalizedJdbc = ensureAivenPostgresSslMode(rawCandidate);
                if (explicitSpringUrl == null || !normalizedJdbc.equals(rawCandidate)) {
                    overrides.put("spring.datasource.url", normalizedJdbc);
                }
                effectiveJdbcUrl = normalizedJdbc;
            }
        }

        // Protection anti-erreur de migration : si l'URL active est PostgreSQL mais qu'une ancienne
        // variable d'environnement SPRING_JPA_DATABASE_PLATFORM pointe encore sur MySQL, neutraliser celle-ci.
        String platform = environment.getProperty("spring.jpa.database-platform");
        if (effectiveJdbcUrl != null
                && effectiveJdbcUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql:")
                && platform != null
                && platform.toLowerCase(Locale.ROOT).contains("mysql")) {
            overrides.put("spring.jpa.database-platform", "org.hibernate.dialect.PostgreSQLDialect");
        }

        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, overrides));
            ConfigurationPropertySources.attach(environment);
        }
    }

    private static boolean isRawPostgresUri(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.startsWith("postgres://") || lower.startsWith("postgresql://");
    }

    static ParsedJdbc parsePostgresUri(String rawUri) {
        String normalizedScheme = rawUri.replaceFirst("(?i)^postgres://", "postgresql://");
        URI uri = URI.create(normalizedScheme);

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Hôte manquant dans l'URL PostgreSQL : " + rawUri);
        }

        int port = uri.getPort() > 0 ? uri.getPort() : 5432;
        String path = uri.getRawPath() != null ? uri.getRawPath() : "";
        String query = uri.getRawQuery();
        if (query != null) {
            query = query.replaceAll("(?i)ssl-mode=REQUIRED", "sslmode=require");
        }

        // Les URLs externes Render (*.render.com) et Aiven (*.aivencloud.com) exigent TLS.
        // Sur Aiven (CA privée), sslmode=require chiffre sans exiger de truststore ca.pem.
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ((lowerHost.endsWith(".render.com") || lowerHost.endsWith(".aivencloud.com"))
                && (query == null || !query.toLowerCase(Locale.ROOT).contains("sslmode="))) {
            query = (query == null || query.isBlank()) ? "sslmode=require" : query + "&sslmode=require";
        }

        StringBuilder jdbc = new StringBuilder("jdbc:postgresql://")
                .append(host)
                .append(':')
                .append(port)
                .append(path);
        if (query != null && !query.isBlank()) {
            jdbc.append('?').append(query);
        }

        String username = null;
        String password = null;
        String rawUserInfo = uri.getRawUserInfo();
        if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
            int colonIdx = rawUserInfo.indexOf(':');
            if (colonIdx >= 0) {
                username = decodeComponent(rawUserInfo.substring(0, colonIdx));
                password = decodeComponent(rawUserInfo.substring(colonIdx + 1));
            } else {
                username = decodeComponent(rawUserInfo);
            }
        }

        return new ParsedJdbc(jdbc.toString(), username, password);
    }

    private static String ensureAivenPostgresSslMode(String jdbcUrl) {
        String lower = jdbcUrl.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:postgresql:")
                && lower.contains(".aivencloud.com")
                && !lower.contains("sslmode=")
                && !lower.contains("sslrootcert=")) {
            return jdbcUrl.contains("?") ? jdbcUrl + "&sslmode=require" : jdbcUrl + "?sslmode=require";
        }
        return jdbcUrl;
    }

    private static String decodeComponent(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static boolean hasExplicitCredentials(ConfigurableEnvironment env, String propKey, String envKey) {
        String val = findExplicitOverride(env, propKey, envKey);
        return val != null && !val.isBlank();
    }

    private static String findExplicitOverride(ConfigurableEnvironment env, String propKey, String envKey) {
        for (PropertySource<?> ps : env.getPropertySources()) {
            String sourceName = ps.getName();
            if (sourceName != null && (sourceName.startsWith("Config resource") || "configurationProperties".equals(sourceName))) {
                continue;
            }
            Object v = ps.getProperty(propKey);
            if (v != null) {
                return v.toString();
            }
            Object envV = ps.getProperty(envKey);
            if (envV != null) {
                return envV.toString();
            }
        }
        return null;
    }

    record ParsedJdbc(String jdbcUrl, String username, String password) {}
}
