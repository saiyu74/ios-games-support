package jp.saiyu.sweather.disaster;

import jp.saiyu.sweather.disaster.config.SWeatherProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(SWeatherProperties.class)
public class SWeatherDisasterApplication {
    public static void main(String[] args) {
        SpringApplication.run(SWeatherDisasterApplication.class, args);
    }
}
