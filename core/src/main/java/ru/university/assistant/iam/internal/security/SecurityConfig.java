package ru.university.assistant.iam.internal.security;

import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import ru.university.assistant.shared.api.OriginList;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
class SecurityConfig {
    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtAuthenticationFilter jwtAuthenticationFilter,
            RateLimitFilter rateLimitFilter,
            JsonBodyBudgetFilter jsonBodyBudgetFilter,
            UploadAdmissionFilter uploadAdmissionFilter,
            CorsConfigurationSource corsConfigurationSource)
            throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .exceptionHandling(
                        errors ->
                                errors.authenticationEntryPoint(
                                        (request, response, exception) -> {
                                            response.setStatus(401);
                                            response.setContentType(
                                                    "application/json;charset=UTF-8");
                                            response.getWriter()
                                                    .write(
                                                            "{\"error\":\"Authentication required\"}");
                                        }))
                .sessionManagement(
                        session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(
                        requests ->
                                requests.requestMatchers(
                                                HttpMethod.GET,
                                                "/api/v1/system/info",
                                                "/api/v1/media/capabilities")
                                        .permitAll()
                                        .requestMatchers(
                                                HttpMethod.GET,
                                                "/actuator/health",
                                                "/actuator/info")
                                        .permitAll()
                                        .requestMatchers(
                                                HttpMethod.GET,
                                                "/api/v1/courses/*/decks/*/slides/*/image",
                                                "/api/v1/courses/*/decks/*/slides/*/text")
                                        .permitAll()
                                        .requestMatchers("/api/v1/student/**")
                                        .permitAll()
                                        // Separate, opaque helper credential is checked by
                                        // ProjectionAgentController.
                                        .requestMatchers("/api/v1/projection/agent/**")
                                        .permitAll()
                                        // The external updater authenticates with its own opaque
                                        // service credential.
                                        .requestMatchers("/api/v1/installation-operator/**")
                                        .permitAll()
                                        .requestMatchers(
                                                HttpMethod.POST,
                                                "/api/v1/auth/bootstrap-admin",
                                                "/api/v1/auth/register",
                                                "/api/v1/auth/login",
                                                "/api/v1/auth/max",
                                                "/api/v1/auth/max/link-preview",
                                                "/api/v1/auth/max/link-confirm",
                                                "/api/v1/auth/refresh",
                                                "/api/v1/identity/link")
                                        .permitAll()
                                        .requestMatchers("/api/v1/admin/**")
                                        .hasRole("ADMIN")
                                        .requestMatchers("/api/v1/**")
                                        .authenticated()
                                        .requestMatchers("/internal/v1/channels/**")
                                        .permitAll()
                                        .requestMatchers("/ws/**")
                                        .permitAll()
                                        .anyRequest()
                                        .permitAll())
                // Ограничитель частоты — до разбора JWT: незачем тратить его на запросы,
                // которые всё равно будут отклонены.
                .addFilterBefore(rateLimitFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(
                        jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(jsonBodyBudgetFilter, JwtAuthenticationFilter.class)
                .addFilterAfter(uploadAdmissionFilter, JwtAuthenticationFilter.class)
                .build();
    }

    // B-13: раньше CORS не был настроен вовсе (браузер блокировал кросс-origin по умолчанию,
    // включая локальную разработку — web на 3000/5173, core на 8080), а вебсокет-эндпоинт
    // принимал вообще любой origin (setAllowedOriginPatterns("*"), см. LiveWebSocketConfig).
    // Список origin теперь один на оба места — app.security.cors-allowed-origins.
    @Bean
    CorsConfigurationSource corsConfigurationSource(
            @Value("${app.security.cors-allowed-origins}") String allowedOrigins) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(OriginList.parse(allowedOrigins));
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(
                List.of(
                        "Authorization",
                        "Content-Type",
                        "X-Participant-Token",
                        "X-Projection-View-Token",
                        "X-Lecture-Control-Token",
                        "X-Auth-Channel",
                        "X-Expected-Account"));
        configuration.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
