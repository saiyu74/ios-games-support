package jp.saiyu.sweather.disaster.config;

import java.net.http.HttpClient;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Qualifier;

@Configuration
public class RuntimeConfiguration {
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    SecureRandom secureRandom() {
        return new SecureRandom();
    }

    @Bean(destroyMethod = "close")
    Executor collectorExecutor(SWeatherProperties properties) {
        return new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(3), Thread.ofPlatform().name("jma-collector-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean(destroyMethod = "close")
    Executor apnsExecutor(SWeatherProperties properties) {
        return Executors.newFixedThreadPool(Math.max(1, properties.apns().workerCount()),
                Thread.ofPlatform().name("apns-worker-", 0).factory());
    }

    @Bean(destroyMethod = "close")
    Executor jmaHttpExecutor() {
        return Executors.newFixedThreadPool(8, Thread.ofPlatform().name("jma-http-", 0).factory());
    }

    @Bean(destroyMethod = "close")
    Executor apnsHttpExecutor(SWeatherProperties properties) {
        return Executors.newFixedThreadPool(Math.max(4, properties.apns().workerCount() * 2),
                Thread.ofPlatform().name("apns-http-", 0).factory());
    }

    @Bean("jmaHttpClient")
    HttpClient jmaHttpClient(SWeatherProperties properties,
                             @Qualifier("jmaHttpExecutor") Executor httpExecutor) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.collector().connectTimeout())
                .executor(httpExecutor)
                .build();
    }

    @Bean("apnsHttpClient")
    HttpClient apnsHttpClient(SWeatherProperties properties,
                              @Qualifier("apnsHttpExecutor") Executor httpExecutor) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.collector().connectTimeout())
                .executor(httpExecutor)
                .build();
    }
}
