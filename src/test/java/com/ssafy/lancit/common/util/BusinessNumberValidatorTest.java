package com.ssafy.lancit.common.util;

import org.junit.jupiter.api.condition.EnabledIf;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

// 비밀 설정·GCS 키·개발 DB가 있는 PC에서만 실행 (없으면 건너뜀 — LocalEnvironment 참고)
@EnabledIf("com.ssafy.lancit.support.LocalEnvironment#hasSecrets")
@SpringBootTest
public class BusinessNumberValidatorTest {
	@Autowired
	BusinessNumberValidator businessNumberValidator;
	
	@Test
    @DisplayName("유효한 사업자번호 검증")
    void validBusinessNumber() {
        boolean result = businessNumberValidator.validate("6888801923");
        System.out.println("[유효한 사업자번호 검증 결과] " + result);
        assertThat(result).isTrue();
    }
 
    @Test
    @DisplayName("유효하지 않은 사업자번호 검증")
    void invalidBusinessNumber() {
        boolean result = businessNumberValidator.validate("0000000000");
        System.out.println("[유효하지 않은 사업자번호 검증 결과] " + result);
        assertThat(result).isFalse();
    }
	
}
