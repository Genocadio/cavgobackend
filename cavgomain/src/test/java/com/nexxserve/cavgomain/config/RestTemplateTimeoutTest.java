package com.nexxserve.cavgomain.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestTemplateTimeoutTest {

    @Test
    void restTemplateGivesUpOnAHungServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hang", exchange -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();

        try {
            RestTemplate restTemplate = new AggregatorConfig().restTemplate(1000, 1000);
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hang";

            long start = System.nanoTime();
            assertThrows(ResourceAccessException.class, () -> restTemplate.getForObject(url, String.class));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertTrue(elapsedMs < 4000, "call should stop near the 1 s read timeout, took " + elapsedMs + " ms");
        } finally {
            server.stop(0);
        }
    }
}
