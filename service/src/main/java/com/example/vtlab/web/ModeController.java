package com.example.vtlab.web;

import com.example.vtlab.config.LabProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ModeController {

    private final ModeReporter reporter;

    ModeController(ModeReporter reporter) {
        this.reporter = reporter;
    }

    @GetMapping("/lab/mode")
    ModeResponse mode() {
        return reporter.currentRequest();
    }
}

@Component
class ModeReporter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ModeReporter.class);

    private final Environment environment;
    private final DataSource dataSource;
    private final LabProperties properties;
    private final int tomcatMaxThreads;

    ModeReporter(
            Environment environment,
            DataSource dataSource,
            LabProperties properties,
            @Value("${server.tomcat.threads.max:0}") int tomcatMaxThreads) {
        this.environment = environment;
        this.dataSource = dataSource;
        this.properties = properties;
        this.tomcatMaxThreads = tomcatMaxThreads;
    }

    @Override
    public void run(ApplicationArguments args) {
        ModeResponse mode = currentRequest();
        log.info(
                "VT lab ready: virtualThreads={}, tomcatMaxThreads={} (not a request cap when virtual threads are on), hikariMaxPoolSize={}, hikariMinIdle={}, hikariConnectionTimeoutMs={}, pinningMode={}, fanoutPlatformPoolSize={}, downstream={}",
                mode.virtualThreadsEnabled(),
                mode.tomcatMaxThreads(),
                mode.hikariMaximumPoolSize(),
                mode.hikariMinimumIdle(),
                mode.hikariConnectionTimeoutMs(),
                mode.pinningMode(),
                mode.fanoutPlatformPoolSize(),
                mode.downstreamBaseUrl());
    }

    ModeResponse currentRequest() {
        HikariDataSource hikari;
        try {
            hikari = dataSource.unwrap(HikariDataSource.class);
        } catch (SQLException ex) {
            throw new IllegalStateException("Expected a Hikari pool", ex);
        }
        boolean virtual = environment.getProperty("spring.threads.virtual.enabled", Boolean.class, false);
        return new ModeResponse(
                virtual,
                tomcatMaxThreads,
                hikari.getMaximumPoolSize(),
                hikari.getMinimumIdle(),
                hikari.getConnectionTimeout(),
                properties.pinning().mode().wireName(),
                properties.fanout().platformPoolSize(),
                properties.downstream().baseUrl().toString(),
                ThreadInfo.current());
    }
}
