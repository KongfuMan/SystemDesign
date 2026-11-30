package com.webapps.virtualization;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class VirtualizationApplication {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(VirtualizationApplication.class);
        // Keep local development runnable when an IDE fails to copy application.yml to the classpath.
        application.setDefaultProperties(Map.of("server.port", "8092"));
        application.run(args);
    }
}
