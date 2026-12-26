package dev.jjs.payment;

import java.util.Map;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

// Apply after profile resolution, before springdoc's conditional auto-configuration.
public final class MockDocsInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    @Override
    public void initialize(ConfigurableApplicationContext context) {
        var env = context.getEnvironment();
        String[] profiles = env.getActiveProfiles();
        if (profiles.length == 0) profiles = env.getDefaultProfiles();
        boolean enabled = profiles.length == 1 && "mock".equals(profiles[0])
                && "127.0.0.1".equals(env.getProperty("server.address"))
                && "true".equalsIgnoreCase(env.getProperty("payments.docs.enabled"));
        // The two springdoc toggles alone must never opt another profile in.
        env.getPropertySources().addFirst(new MapPropertySource("localMockDocs", Map.of(
                "springdoc.api-docs.enabled", enabled,
                "springdoc.swagger-ui.enabled", enabled)));
    }
}
