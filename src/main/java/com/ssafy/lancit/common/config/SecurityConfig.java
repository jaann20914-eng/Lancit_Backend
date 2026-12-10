package com.ssafy.lancit.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import com.ssafy.lancit.common.jwt.JwtAuthenticationFilter;
import com.ssafy.lancit.common.jwt.JwtTokenProvider;

import lombok.RequiredArgsConstructor;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtTokenProvider jwtTokenProvider;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable) // csrf 비활성화
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS)) // 세션 없이 토큰만 사용
            // 인증 기본 거부: 아래 공개 경로만 토큰 없이 허용하고, 나머지는 JWT 인증이 있어야 한다.
            // 예전에는 /** 전체가 permitAll이라 서비스에서 SecurityUtil을 부르지 않는 API가 비로그인으로도 열려 있었다.
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()          // CORS preflight
                .requestMatchers("/api/auth/**").permitAll()                     // 로그인·회원가입·토큰 재발급·비밀번호 찾기
                .requestMatchers("/ws/**", "/ws-native/**").permitAll()          // STOMP 핸드셰이크 (CONNECT 프레임에서 토큰 검증)
                .requestMatchers("/api/files/*/public-url",                      // 공개 포트폴리오 파일만 발급 (FileService.validatePublicAccess)
                                 "/api/portfolios/*/public-url").permitAll()
                .requestMatchers("/swagger-ui/**", "/v3/api-docs/**", "/error").permitAll()
                .anyRequest().authenticated()
            )
            // 토큰이 없거나 만료되면 401 — 프론트 응답 인터셉터가 401을 받아 로그인으로 보낸다
            .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
            .addFilterBefore(
                new JwtAuthenticationFilter(jwtTokenProvider), //요청에서 Authorization: Bearer {token} 헤더 확인, 유효하면 security context에 이메일 +역할을 저장
                UsernamePasswordAuthenticationFilter.class
            );
        return http.build();
    }
}