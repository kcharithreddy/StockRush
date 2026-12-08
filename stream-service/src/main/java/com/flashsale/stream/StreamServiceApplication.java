package com.flashsale.stream;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Live stock for shop pages over Server-Sent Events (ARCHITECTURE.md §24). A separate service on purpose: a crowd of
 * viewers must never be able to take memory or threads from sale-service, which sells the units.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class StreamServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(StreamServiceApplication.class, args);
    }
}
