package dos.catalogserver.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
public class InternalServiceAuth implements WebMvcConfigurer {
    public static final String HEADER = "X-Internal-Service-Token";

    private final String token;
    private final byte[] expected;

    public InternalServiceAuth(@Value("${INTERNAL_SERVICE_TOKEN:}") String token, CatalogSettings settings) {
        if ((settings.peer() != null || settings.frontend() != null) && token.isBlank()) {
            throw new IllegalArgumentException("INTERNAL_SERVICE_TOKEN is required for the internal service protocol");
        }
        this.token = token;
        this.expected = token.getBytes(StandardCharsets.UTF_8);
    }

    public void authenticate(org.springframework.http.HttpHeaders headers) {
        if (!token.isBlank()) {
            headers.set(HEADER, token);
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
                    throws java.io.IOException {
                Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                String route = mapping == null ? "" : mapping.toString();
                boolean internal = (route.startsWith("/internal/") && !route.startsWith("/internal/health/")) || request.getHeader("X-Catalog-Forwarded") != null;
                if (!internal) {
                    return true;
                }
                var credentials = request.getHeaders(HEADER);
                String supplied = credentials.hasMoreElements() ? credentials.nextElement() : "";
                if (!token.isBlank() && !credentials.hasMoreElements()
                        && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                    return true;
                }
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                response.setContentType("application/json");
                response.getWriter().write("{\"error\":\"Internal service authentication required\"}");
                return false;
            }
        });
    }
}
