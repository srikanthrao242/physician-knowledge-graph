package com.physiciankg.patientkg;

import java.util.Arrays;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Runs the terminology load when the app is started with --load-terminology=all or a comma-separated list such as
 * --load-terminology=icd10cm,loinc. The app then starts without the web server and exits when the load is done.
 */
@Component
class TerminologyLoadRunner implements ApplicationRunner {
    static final String OPTION = "load-terminology";

    private final TerminologyLoader loader;

    TerminologyLoadRunner(TerminologyLoader loader) {
        this.loader = loader;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (!args.containsOption(OPTION)) {
            return;
        }
        List<String> keys = args.getOptionValues(OPTION).stream()
                .flatMap(value -> Arrays.stream(value.split(",")))
                .filter(key -> !key.isBlank())
                .toList();
        List<CodeSystem> systems = keys.isEmpty() || keys.stream().anyMatch(key -> key.trim().equalsIgnoreCase("all"))
                ? List.of(CodeSystem.values())
                : keys.stream().map(CodeSystem::fromKey).distinct().toList();
        loader.load(systems);
    }
}
