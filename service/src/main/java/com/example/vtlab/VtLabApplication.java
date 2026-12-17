package com.example.vtlab;

import com.example.vtlab.config.LabProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(LabProperties.class)
public class VtLabApplication {

    public static void main(String[] args) {
        SpringApplication.run(VtLabApplication.class, args);
    }
}
