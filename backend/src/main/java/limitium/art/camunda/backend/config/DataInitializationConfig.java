package limitium.art.camunda.backend.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;

/** The flat data directories exist before anything reads them. */
@Component
public class DataInitializationConfig implements CommandLineRunner {

    private final Path dmnDir;
    private final Path yamlDir;
    private final Path runsDir;

    public DataInitializationConfig(@Qualifier("dmnDir") Path dmnDir,
                                    @Qualifier("yamlDir") Path yamlDir,
                                    @Qualifier("runsDir") Path runsDir) {
        this.dmnDir = dmnDir;
        this.yamlDir = yamlDir;
        this.runsDir = runsDir;
    }

    @Override
    public void run(String... args) throws Exception {
        Files.createDirectories(dmnDir);
        Files.createDirectories(yamlDir);
        Files.createDirectories(runsDir);
    }
}
