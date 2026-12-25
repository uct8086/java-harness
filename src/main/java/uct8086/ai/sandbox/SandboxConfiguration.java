package uct8086.ai.sandbox;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import uct8086.ai.common.enums.SandboxMode;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Selects the {@link SandboxCommandRunner} bean from {@code uct8086.ai.sandbox.mode}
 * (default {@code process}). Docker mode fails closed when Docker is unavailable unless
 * {@code fallback-to-process=true} is explicitly configured.
 */
@Configuration
public class SandboxConfiguration {

    @Bean
    public SandboxCommandRunner sandboxCommandRunner(HarnessProperties properties) {
        HarnessProperties.Sandbox sandbox = properties.getSandbox();
        if (sandbox.getMode() == SandboxMode.DOCKER) {
            return new DockerSandboxRunner(sandbox);
        }
        return new ProcessSandboxRunner(sandbox);
    }
}
