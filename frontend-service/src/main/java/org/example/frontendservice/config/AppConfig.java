package org.example.frontendservice.config;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestTemplate;

@Configuration
@EnableScheduling
public class AppConfig {

    @Bean
    public BackendReplicas backendReplicas(Environment environment) {
        return BackendReplicas.from(environment);
    }

    @Bean
    @Primary
    public RestTemplate restTemplate(
            @Value("${frontend.backend.connect-timeout:1s}") Duration connectTimeout,
            @Value("${frontend.backend.read-timeout:3500ms}") Duration readTimeout) {
        return backendClient(connectTimeout, readTimeout);
    }

    @Bean
    public RestTemplate purchaseRestTemplate(
            @Value("${frontend.backend.connect-timeout:1s}") Duration connectTimeout,
            @Value("${frontend.backend.purchase-timeout:30s}") Duration purchaseTimeout) {
        return backendClient(connectTimeout, purchaseTimeout);
    }

    public static RestTemplate backendClient(Duration connectTimeout, Duration readTimeout) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(readTimeout);
        return new RestTemplate(requests);
    }
}
