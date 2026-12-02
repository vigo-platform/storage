package ir.vigoapp.storage;

import java.io.IOException;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Storage has no public API.
 *
 * <p>Only the management surface (health and metrics) is served over HTTP, and
 * that port is not published to the host. Every file operation happens over the
 * internal gRPC contract, which authenticates the calling service rather than an
 * end user. There is deliberately no JWT resource-server chain and no
 * {@code /api/**} route.
 */
@Configuration
class SecurityConfiguration {
    /**
     * Registered first on purpose. Spring Security publishes chains in {@code @Order}
     * order and requires the chain that matches any request to come last; without an
     * explicit order here this chain sorted after {@code noPublicApi} and was reported
     * as unreachable at startup.
     */
    @Bean
    @Order(1)
    SecurityFilterChain managementSecurity(HttpSecurity http, Environment environment) throws Exception {
        http.securityMatcher(request -> isManagementRequest(request, environment))
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .formLogin(c -> c.disable())
                .httpBasic(c -> c.disable())
                .logout(c -> c.disable())
                .authorizeHttpRequests(a -> a.requestMatchers(org.springframework.http.HttpMethod.GET,
                                "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness",
                                "/actuator/prometheus").permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint((req, res, x) -> writeError(res, 401, "UNAUTHORIZED"))
                        .accessDeniedHandler((req, res, x) -> writeError(res, 403, "FORBIDDEN")));
        return http.build();
    }

    /** Everything outside the management port is denied: no public file API exists. */
    @Bean
    @Order(2)
    SecurityFilterChain noPublicApi(HttpSecurity http) throws Exception {
        http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .formLogin(c -> c.disable())
                .httpBasic(c -> c.disable())
                .logout(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint((req, res, x) -> writeError(res, 401, "UNAUTHORIZED"))
                        .accessDeniedHandler((req, res, x) -> writeError(res, 403, "FORBIDDEN")));
        return http.build();
    }

    /**
     * True only for requests that arrived on the management server.
     *
     * <p>The actual port is read from {@code local.management.port}, which Spring Boot
     * sets once the management server is listening. Falling back to the configured
     * {@code management.server.port} keeps fixed-port deployments working, and using
     * the runtime value keeps the matcher correct when the port is assigned randomly.
     */
    static boolean isManagementRequest(jakarta.servlet.http.HttpServletRequest request, Environment environment) {
        Integer actual = environment.getProperty("local.management.port", Integer.class);
        if (actual != null && actual > 0) return request.getLocalPort() == actual;
        Integer configured = environment.getProperty("management.server.port", Integer.class);
        return configured != null && configured > 0 && request.getLocalPort() == configured;
    }

    static void writeError(HttpServletResponse res, int status, String code) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        if (status == 401) res.setHeader("WWW-Authenticate", "Bearer");
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(res.getOutputStream(), Api.envelope(false, code, null));
    }
}
