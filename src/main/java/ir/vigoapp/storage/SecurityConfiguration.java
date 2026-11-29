package ir.vigoapp.storage;

import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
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
    @Bean
    SecurityFilterChain managementSecurity(HttpSecurity http,
                                           @Value("${management.server.port:9082}") int managementPort) throws Exception {
        http.securityMatcher(request -> request.getLocalPort() == managementPort)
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
    @org.springframework.core.annotation.Order(2)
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

    static void writeError(HttpServletResponse res, int status, String code) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        if (status == 401) res.setHeader("WWW-Authenticate", "Bearer");
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(res.getOutputStream(), Api.envelope(false, code, null));
    }
}
