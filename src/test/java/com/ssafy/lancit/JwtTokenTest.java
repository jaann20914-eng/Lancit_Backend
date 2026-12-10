package com.ssafy.lancit;

import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.ssafy.lancit.common.jwt.JwtTokenProvider;

// 비밀 설정·GCS 키·개발 DB가 있는 PC에서만 실행 (없으면 건너뜀 — LocalEnvironment 참고)
@EnabledIf("com.ssafy.lancit.support.LocalEnvironment#hasSecrets")
@SpringBootTest
public class JwtTokenTest {

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Test
    void generateTestToken() {
        String token = jwtTokenProvider.createAccessToken("test4@lancit.com", "USER");
        System.out.println("===== 테스트용 JWT =====");
        System.out.println("Bearer " + token);
        System.out.println("=======================");
    }
    
    @Test
    void password() {
    	org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder encoder =
            new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();
            System.out.println(encoder.encode("test1234"));
    }
    
}