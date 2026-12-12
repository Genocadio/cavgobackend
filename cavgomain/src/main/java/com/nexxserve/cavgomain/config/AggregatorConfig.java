package com.nexxserve.cavgomain.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.client.RestTemplate;

import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;

@Configuration
@EnableAsync
public class AggregatorConfig {

    /**
     * Shared HTTP client for outbound calls (aggregator, ikuriye).
     *
     * Without limits a hung upstream holds the calling thread for as long as the
     * socket stays open. Connect and read are both bounded here, and a timeout
     * surfaces as a ResourceAccessException the caller already handles.
     */
    @Bean
    public RestTemplate restTemplate(
            @Value("${http.connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${http.read-timeout-ms:20000}") int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return new RestTemplate(factory);
    }

    @Bean
    public ScheduledExecutorService scheduledExecutorService() {
        return Executors.newScheduledThreadPool(10);
    }

    @Bean(name = "taskExecutor")
    public Executor taskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(5);
        executor.setMaxPoolSize(10);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("aggregator-sync-");
        executor.initialize();
        return executor;
    }
}


