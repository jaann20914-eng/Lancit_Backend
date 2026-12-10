package com.ssafy.lancit.support;

/**
 * 앱 전체를 띄우거나 개발 DB에 붙는 테스트가 돌 수 있는 환경인지.
 *
 * <p>비밀 설정({@code application-secret.properties}: API 키·DB 계정)과 GCS 키({@code gcs-key.json})는
 * 저장소에 없다(.gitignore). 이 둘이 없는 PC·CI에서 해당 테스트는 실패가 아니라 "건너뜀"으로 표시해,
 * 전체 테스트 결과가 실제 코드 문제만 드러내게 한다. 파일이 있는 개발 PC에서는 예전처럼 실행된다.</p>
 *
 * <pre>@EnabledIf("com.ssafy.lancit.support.LocalEnvironment#hasSecrets")</pre>
 */
public final class LocalEnvironment {

    private LocalEnvironment() {
    }

    public static boolean hasSecrets() {
        ClassLoader cl = LocalEnvironment.class.getClassLoader();
        return cl.getResource("application-secret.properties") != null
                && cl.getResource("gcs-key.json") != null;
    }
}
