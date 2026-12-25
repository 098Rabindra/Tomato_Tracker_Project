package com.tomato.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public JwtDecoder jwtDecoder(@Value("${app.jwt.secret}") String secret) {
        SecretKeySpec key = new SecretKeySpec(
                secret.getBytes(StandardCharsets.UTF_8),
                "HmacSHA512"
        );
        return NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS512)
                .build();
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authoritiesConverter = new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthoritiesClaimName("role");
        authoritiesConverter.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);
        return converter;
    }

    @Bean
    public BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver defaultResolver = new DefaultBearerTokenResolver();
        return (HttpServletRequest request) -> {
            String token = defaultResolver.resolve(request);
            if (token != null) {
                return token;
            }
            // Allow EventSource SSE clients to pass token via query param on /track
            String uri = request.getRequestURI();
            if (uri != null && uri.matches("^/api/orders/[^/]+/track$")) {
                String queryToken = request.getParameter("token");
                if (queryToken != null && !queryToken.isBlank()) {
                    return queryToken;
                }
            }
            return null;
        };
    }

    private void writeJsonError(HttpServletResponse response, HttpStatus status, String code, String message)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        String safeMsg = message.replace("\\", "\\\\").replace("\"", "\\\"");
        String body = "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + safeMsg
                + "\"},\"status\":" + status.value()
                + ",\"message\":\"" + safeMsg
                + "\",\"timestamp\":\"" + Instant.now() + "\"}";
        response.getWriter().write(body);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtAuthenticationConverter jwtAuthenticationConverter,
            BearerTokenResolver bearerTokenResolver) throws Exception {

        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/api/auth/**",
                                "/api/payments/webhook",
                                "/api/eval/**",
                                "/uploads/**",
                                "/api/dishes/images/**",
                                "/actuator/health",
                                "/docs",
                                "/docs/**",
                                "/openapi.json",
                                "/v3/api-docs",
                                "/v3/api-docs/**",
                                "/swagger-ui/**"
                        ).permitAll()

                        // Orders: fine-grained ownership enforced inside OrderController / OrderService
                        .requestMatchers(HttpMethod.POST, "/api/orders").hasAnyRole("CUSTOMER", "ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/orders/*/status")
                        .hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")
                        .requestMatchers("/api/orders/**").authenticated()

                        // Riders
                        .requestMatchers(HttpMethod.GET, "/api/riders/nearby").hasAnyRole("RESTAURANT", "RIDER", "ADMIN")
                        .requestMatchers("/api/riders/**").hasAnyRole("RIDER", "ADMIN")

                        // Support & AI
                        .requestMatchers("/api/support/delays").hasRole("ADMIN")
                        .requestMatchers("/api/support/**").authenticated()

                        // Admin & ops
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")

                        // Restaurants
                        .requestMatchers(HttpMethod.GET, "/api/restaurants/**").authenticated()
                        .requestMatchers("/api/restaurants/**").hasAnyRole("RESTAURANT", "ADMIN")

                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, authEx) ->
                                writeJsonError(res, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                                        "Authentication required or token is invalid"))
                        .accessDeniedHandler((req, res, deniedEx) ->
                                writeJsonError(res, HttpStatus.FORBIDDEN, "FORBIDDEN",
                                        "You do not have permission to access this resource"))
                )
                .oauth2ResourceServer(oauth -> oauth
                        .bearerTokenResolver(bearerTokenResolver)
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter))
                        .authenticationEntryPoint((req, res, authEx) ->
                                writeJsonError(res, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                                        "Invalid or expired JWT token"))
                );

        return http.build();
    }
}
