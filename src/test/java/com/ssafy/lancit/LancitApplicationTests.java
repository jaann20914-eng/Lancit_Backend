package com.ssafy.lancit;

import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// 비밀 설정·GCS 키·개발 DB가 있는 PC에서만 실행 (없으면 건너뜀 — LocalEnvironment 참고)
@EnabledIf("com.ssafy.lancit.support.LocalEnvironment#hasSecrets")
@SpringBootTest
class LancitApplicationTests {

	@Test
	void contextLoads() {
	}

}
