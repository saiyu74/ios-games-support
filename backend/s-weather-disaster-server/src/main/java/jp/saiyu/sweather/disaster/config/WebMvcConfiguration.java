package jp.saiyu.sweather.disaster.config;

import jp.saiyu.sweather.disaster.api.ClockIntegrityInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfiguration implements WebMvcConfigurer {
    private final ClockIntegrityInterceptor clockIntegrity;

    public WebMvcConfiguration(ClockIntegrityInterceptor clockIntegrity) {
        this.clockIntegrity = clockIntegrity;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(clockIntegrity).addPathPatterns("/v1/**");
    }
}
