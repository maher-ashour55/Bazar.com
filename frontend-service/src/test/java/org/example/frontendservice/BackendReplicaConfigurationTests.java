package org.example.frontendservice;

import java.net.URI;
import java.util.Map;

import org.example.frontendservice.Service.FrontendService;
import org.example.frontendservice.Service.BookInfoCache;
import org.example.frontendservice.Service.CacheWriteCoordinator;
import org.example.frontendservice.config.AppConfig;
import org.example.frontendservice.config.BackendReplicas;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class BackendReplicaConfigurationTests {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withInitializer(current -> current.getBeanFactory()
                    .setConversionService(ApplicationConversionService.getSharedInstance()))
            .withInitializer(current -> current.getEnvironment().getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withBean(JsonMapper.class, JsonMapper::new)
            .withUserConfiguration(AppConfig.class, FrontendService.class, BookInfoCache.class, CacheWriteCoordinator.class);

    @Test
    void localhostDefaultsKeepExistingApiPrefixes() {
        context.run(current -> {
            BackendReplicas replicas = current.getBean(BackendReplicas.class);
            assertThat(replicas.catalog()).containsExactly(uri("http://localhost:8081/api/catalog"));
            assertThat(replicas.order()).containsExactly(uri("http://localhost:8082/api/order"));
        });
    }

    @Test
    void legacyEnvironmentKeepsSuppliedPathsAndNormalizesTrailingSlashes() {
        withEnvironment(Map.of("CATALOG_BASE_URL", "http://catalog.test/custom/catalog///",
                "ORDER_BASE_URL", "https://order.test/custom/order/")).run(current -> {
            BackendReplicas replicas = current.getBean(BackendReplicas.class);
            assertThat(replicas.catalog()).containsExactly(uri("http://catalog.test/custom/catalog"));
            assertThat(replicas.order()).containsExactly(uri("https://order.test/custom/order"));
        });
    }

    @Test
    void replicaEnvironmentListsOverrideLegacyAndRetainTheirOwnOrder() {
        withEnvironment(Map.of("CATALOG_REPLICA_URLS", " http://catalog-a:8081/, HTTPS://catalog-b:443 ",
                "ORDER_REPLICA_URLS", "http://order-a:8082,http://order-b:8082/",
                "CATALOG_BASE_URL", "invalid-legacy-catalog", "ORDER_BASE_URL", "invalid-legacy-order"))
                .run(current -> {
                    BackendReplicas replicas = current.getBean(BackendReplicas.class);
                    assertThat(replicas.catalog()).containsExactly(uri("http://catalog-a:8081/api/catalog"),
                            uri("https://catalog-b/api/catalog"));
                    assertThat(replicas.order()).containsExactly(uri("http://order-a:8082/api/order"),
                            uri("http://order-b:8082/api/order"));
                });
    }

    @Test
    void oneGroupCanUseAReplicaListWhileTheOtherUsesItsLegacyProperty() {
        context.withPropertyValues("catalog.replica-urls=http://catalog-a,http://catalog-b",
                "order.base-url=http://legacy-order/gateway/order").run(current -> {
                    BackendReplicas replicas = current.getBean(BackendReplicas.class);
                    assertThat(replicas.catalog()).hasSize(2);
                    assertThat(replicas.order()).containsExactly(uri("http://legacy-order/gateway/order"));
                });
    }

    @Test
    void eachReplicaOriginGetsItsApiPrefixAndSearchParameterIsEncodedAsOneSegment() {
        context.withPropertyValues("catalog.replica-urls=http://catalog-a,http://catalog-b",
                "order.replica-urls=http://order-a,http://order-b").run(current -> {
                    MockRestServiceServer backend = MockRestServiceServer.bindTo(current.getBean(RestTemplate.class)).build();
                    backend.expect(requestTo("http://catalog-a/api/catalog/search/systems%2Fnetwork%20%3F"))
                            .andExpect(method(GET)).andRespond(withSuccess("[]", APPLICATION_JSON));
                    backend.expect(requestTo("http://catalog-b/api/catalog/info/2"))
                            .andExpect(method(GET)).andRespond(withSuccess("{}", APPLICATION_JSON));
                    MockRestServiceServer orderBackend = MockRestServiceServer
                            .bindTo(current.getBean("purchaseRestTemplate", RestTemplate.class)).build();
                    orderBackend.expect(requestTo("http://order-a/api/order/purchase/2"))
                            .andExpect(method(POST)).andRespond(withSuccess("{}", APPLICATION_JSON));

                    FrontendService frontend = current.getBean(FrontendService.class);
                    assertThat(frontend.search("systems/network ?").getStatusCode().value()).isEqualTo(200);
                    assertThat(frontend.info(2).getStatusCode().value()).isEqualTo(200);
                    assertThat(frontend.purchase(2).getStatusCode().value()).isEqualTo(200);
                    backend.verify();
                    orderBackend.verify();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "http://replica,", ",http://replica", "ftp://replica", "http:///no-host",
            "http://bad_host", "http://replica:0", "http://replica:65536", "http://replica?",
            "http://replica/#fragment", "http://user:secret@replica", "http://replica/api/order"})
    void invalidOrEmptyConfiguredListsFailAtStartup(String value) {
        withEnvironment(Map.of("ORDER_REPLICA_URLS", value)).run(current -> {
            Throwable failure = current.getStartupFailure();
            assertThat(failure).hasRootCauseInstanceOf(IllegalArgumentException.class);
            assertThat(NestedExceptionUtils.getMostSpecificCause(failure).getMessage())
                    .contains("order.replica-urls entry").doesNotContain("user:secret");
        });
    }

    @Test
    void normalizedDuplicateFailsAtStartup() {
        context.withPropertyValues("catalog.replica-urls=http://CATALOG:80/,http://catalog")
                .run(current -> assertThat(current.getStartupFailure())
                        .hasRootCauseMessage("catalog.replica-urls entry 2: duplicate replica URL"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cacheIsOffByDefaultAndCanBeEnabledThroughTheDocumentedEnvironmentVariable(boolean enabled) {
        ApplicationContextRunner fixture = enabled ? withEnvironment(Map.of("CACHE_ENABLED", "true")) : context;
        fixture.run(current -> {
            MockRestServiceServer backend = MockRestServiceServer.bindTo(current.getBean(RestTemplate.class)).build();
            backend.expect(ExpectedCount.times(enabled ? 1 : 2), requestTo("http://localhost:8081/api/catalog/info/2"))
                    .andRespond(withSuccess("{\"title\":\"Book\",\"quantity\":1,\"price\":50}", APPLICATION_JSON));
            FrontendService frontend = current.getBean(FrontendService.class);
            assertThat(frontend.info(2).getStatusCode().value()).isEqualTo(200);
            assertThat(frontend.info(2).getStatusCode().value()).isEqualTo(200);
            backend.verify();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "invalid"})
    void invalidCacheCapacityFailsStartup(String capacity) {
        withEnvironment(Map.of("CACHE_MAX_ENTRIES", capacity)).run(current ->
                assertThat(current.getStartupFailure()).hasStackTraceContaining("cache.max-entries"));
    }

    @Test
    void cacheCapacityUsesTheConfiguredEnvironmentValue() {
        withEnvironment(Map.of("CACHE_MAX_ENTRIES", "1", "CACHE_ENABLED", "true")).run(current -> {
            MockRestServiceServer backend = MockRestServiceServer.bindTo(current.getBean(RestTemplate.class)).build();
            backend.expect(requestTo("http://localhost:8081/api/catalog/info/1"))
                    .andRespond(withSuccess("{\"title\":\"One\",\"quantity\":1,\"price\":1}", APPLICATION_JSON));
            backend.expect(requestTo("http://localhost:8081/api/catalog/info/2"))
                    .andRespond(withSuccess("{\"title\":\"Two\",\"quantity\":1,\"price\":1}", APPLICATION_JSON));
            FrontendService frontend = current.getBean(FrontendService.class);
            frontend.info(1);
            frontend.info(2);
            var metrics = current.getBean(BookInfoCache.class).metricsSnapshot();
            assertThat(metrics.entries()).isEqualTo(1);
            assertThat(metrics.evictions()).isEqualTo(1);
            backend.verify();
        });
    }

    private ApplicationContextRunner withEnvironment(Map<String, Object> variables) {
        return context.withInitializer(current -> current.getEnvironment().getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("testEnvironment", variables)));
    }

    private static URI uri(String value) {
        return URI.create(value);
    }
}
