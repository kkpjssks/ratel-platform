package dev.ratel;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class RatelPlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(RatelPlatformApplication.class, args);
    }
}
