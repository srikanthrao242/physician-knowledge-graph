package com.physiciankg.patientkg;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PatientKgApplication {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PatientKgApplication.class);
        // A terminology load is a one-off command: no web server, and the JVM exits when the load finishes.
        if (Arrays.stream(args).anyMatch(arg -> arg.startsWith("--" + TerminologyLoadRunner.OPTION))) {
            application.setWebApplicationType(WebApplicationType.NONE);
        }
        application.run(args);
    }
}
