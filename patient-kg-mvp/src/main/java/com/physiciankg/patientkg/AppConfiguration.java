package com.physiciankg.patientkg;

import java.net.http.HttpClient;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@org.springframework.context.annotation.Configuration
@EnableConfigurationProperties({AppProperties.class, TerminologyProperties.class})
public class AppConfiguration {
    @Bean
    HttpClient httpClient() {
        return HttpClient.newBuilder().build();
    }
}
