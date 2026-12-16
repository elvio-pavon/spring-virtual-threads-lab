package com.example.vtlab.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class LabConfig {

    /**
     * HttpURLConnection blocks the calling thread on the socket read.
     * That is the I/O this lab is comparing. The JDK HttpClient would hide
     * part of the wait on its own executor.
     */
    @Bean
    RestClient downstreamRestClient(LabProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.downstream().connectTimeout());
        factory.setReadTimeout(properties.downstream().readTimeout());
        return RestClient.builder()
                .baseUrl(properties.downstream().baseUrl().toString())
                .requestFactory(factory)
                .build();
    }

    /**
     * Executor fan-out follows the active thread mode.
     * StructuredTaskScope does not: its forks are virtual threads either way.
     */
    @Bean(destroyMethod = "shutdown")
    ExecutorService fanOutExecutor(Environment environment, LabProperties properties) {
        boolean virtual = environment.getProperty("spring.threads.virtual.enabled", Boolean.class, false);
        if (virtual) {
            return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("fanout-vt-", 0).factory());
        }
        int poolSize = properties.fanout().platformPoolSize();
        if (poolSize < 1) {
            throw new IllegalStateException("lab.fanout.platform-pool-size must be >= 1");
        }
        return Executors.newFixedThreadPool(poolSize, Thread.ofPlatform().name("fanout-", 0).factory());
    }
}
