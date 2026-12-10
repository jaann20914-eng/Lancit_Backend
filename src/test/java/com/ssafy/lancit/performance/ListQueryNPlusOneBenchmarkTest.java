package com.ssafy.lancit.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 목록 화면 N+1 측정 — 실제 MySQL에서 "행마다 1쿼리"와 "IN 1쿼리"의 응답 시간(p95)을 비교한다.
 *
 * <ul>
 *   <li>인재 목록 프로필 Signed URL: 인재 100명 → file 조회 100번 vs {@code WHERE file_id IN (...)} 1번</li>
 *   <li>내 공고 목록 제안 가능 여부: 공고 100건 → contract 조회 100번 vs {@code WHERE recruitment_id IN (...)} 1번</li>
 * </ul>
 *
 * <p>목록 크기 10·50·100건마다 쿼리 수와 p50·p95를 표준 출력으로 남긴다.
 * {@code [N+1-CSV]}로 시작하는 줄을 모으면 그대로 results.csv가 된다. 임시 테이블만 만들고 지운다.</p>
 * <pre>
 * docker run -d --name lancit-mysql -e MYSQL_ROOT_PASSWORD=pw -e MYSQL_DATABASE=lancit_perf -p 3307:3306 mysql:8.4
 * LANCIT_PERF_DB_URL=jdbc:mysql://127.0.0.1:3307/lancit_perf?allowPublicKeyRetrieval=true&useSSL=false LANCIT_PERF_DB_USER=root LANCIT_PERF_DB_PASSWORD=pw \
 *   ./mvnw test -Dtest=ListQueryNPlusOneBenchmarkTest
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "LANCIT_PERF_DB_URL", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ListQueryNPlusOneBenchmarkTest {

    private static final String FILE = "perf_n1_file";
    private static final String CONTRACT = "perf_n1_contract";
    private static final int ROWS = 100;
    private static final int[] SIZES = {10, 50, 100};
    private static final int WARMUP = 20;
    private static final int RUNS = 100;
    private static final String FREELANCER = "f@test.com";

    private final String url = System.getenv("LANCIT_PERF_DB_URL");
    private final String user = envOr("LANCIT_PERF_DB_USER", "root");
    private final String password = envOr("LANCIT_PERF_DB_PASSWORD", "");

    private final List<Integer> all = IntStream.rangeClosed(1, ROWS).boxed().toList();
    private List<Integer> ids = all;   // 측정 중인 목록 크기만큼

    @BeforeAll
    void seed() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + FILE);
            st.execute("DROP TABLE IF EXISTS " + CONTRACT);
            st.execute("CREATE TABLE " + FILE + " (file_id INT PRIMARY KEY, upload_path VARCHAR(255) NOT NULL) ENGINE=InnoDB");
            st.execute("CREATE TABLE " + CONTRACT + " (contract_id INT AUTO_INCREMENT PRIMARY KEY, recruitment_id INT NOT NULL, "
                    + "freelancer_email VARCHAR(255) NOT NULL, status VARCHAR(30) NOT NULL, KEY idx_recruitment (recruitment_id)) ENGINE=InnoDB");
            for (int id : all) {
                st.execute("INSERT INTO " + FILE + " VALUES (" + id + ", 'profile/" + id + ".png')");
                // 공고마다 계약 3건 (대기·취소·진행 섞음)
                st.execute("INSERT INTO " + CONTRACT + " (recruitment_id, freelancer_email, status) VALUES "
                        + "(" + id + ", 'a" + id + "@test.com', 'WAITING'),"
                        + "(" + id + ", 'b" + id + "@test.com', 'CANCELLED'),"
                        + "(" + id + ", 'c" + id + "@test.com', '" + (id % 10 == 0 ? "IN_PROGRESS" : "WAITING") + "')");
            }
        }
    }

    @AfterAll
    void drop() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + FILE);
            st.execute("DROP TABLE IF EXISTS " + CONTRACT);
        }
    }

    @Test
    @DisplayName("인재 목록 프로필 Signed URL · N쿼리 → 1쿼리 (10·50·100건)")
    void talentProfileFiles() throws Exception {
        System.out.println("[N+1-CSV] case,size,before_queries,after_queries,before_p50_ms,before_p95_ms,after_p50_ms,after_p95_ms");
        try (Connection c = connect()) {
            for (int size : SIZES) {
                ids = all.subList(0, size);
                int[] queries = new int[1];
                double[] before = measure(() -> {
                    queries[0] = 0;
                    try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + FILE + " WHERE file_id = ?")) {
                        for (int id : ids) {
                            ps.setInt(1, id);
                            try (ResultSet rs = ps.executeQuery()) { rs.next(); }
                            queries[0]++;
                        }
                    }
                });
                int beforeQueries = queries[0];

                double[] after = measure(() -> {
                    queries[0] = 0;
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery("SELECT * FROM " + FILE + " WHERE file_id IN (" + inList() + ")")) {
                        int n = 0;
                        while (rs.next()) n++;
                        assertThat(n).isEqualTo(size);
                    }
                    queries[0]++;
                });

                report("talent_signed_url", size, beforeQueries, before, queries[0], after);
                assertThat(beforeQueries).isEqualTo(size);
                assertThat(queries[0]).isEqualTo(1);
            }
        }
    }

    @Test
    @DisplayName("내 공고 목록 제안 가능 여부 · N쿼리 → 1쿼리, 판정 결과 동일 (10·50·100건)")
    void recruitmentProposable() throws Exception {
        String cond = " AND (freelancer_email = ? OR status NOT IN ('WAITING', 'CANCELLED'))";
        try (Connection c = connect()) {
            for (int size : SIZES) {
                ids = all.subList(0, size);
                int[] queries = new int[1];
                List<Integer> perRow = new ArrayList<>();
                double[] before = measure(() -> {
                    queries[0] = 0;
                    perRow.clear();
                    try (PreparedStatement ps = c.prepareStatement(
                            "SELECT COUNT(*) = 0 FROM " + CONTRACT + " WHERE recruitment_id = ?" + cond)) {
                        for (int id : ids) {
                            ps.setInt(1, id);
                            ps.setString(2, FREELANCER);
                            try (ResultSet rs = ps.executeQuery()) {
                                rs.next();
                                if (!rs.getBoolean(1)) perRow.add(id);
                            }
                            queries[0]++;
                        }
                    }
                });
                int beforeQueries = queries[0];

                List<Integer> batched = new ArrayList<>();
                double[] after = measure(() -> {
                    queries[0] = 0;
                    batched.clear();
                    try (PreparedStatement ps = c.prepareStatement(
                            "SELECT DISTINCT recruitment_id FROM " + CONTRACT + " WHERE recruitment_id IN (" + inList() + ")" + cond)) {
                        ps.setString(1, FREELANCER);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) batched.add(rs.getInt(1));
                        }
                    }
                    queries[0]++;
                });

                report("recruitment_proposable", size, beforeQueries, before, queries[0], after);
                assertThat(beforeQueries).isEqualTo(size);
                assertThat(queries[0]).isEqualTo(1);
                Collections.sort(batched);
                assertThat(batched).isEqualTo(perRow);           // 판정은 그대로
                assertThat(batched).hasSize(size / 10);          // 10건마다 1건이 진행 중 계약 → 제안 불가
            }
        }
    }

    // ───────── helpers ─────────

    private interface Body { void run() throws Exception; }

    /** 워밍업 뒤 RUNS번 재서 {p50, p95}(ms)를 돌려준다. */
    private double[] measure(Body body) throws Exception {
        for (int i = 0; i < WARMUP; i++) body.run();
        List<Double> ms = new ArrayList<>(RUNS);
        for (int i = 0; i < RUNS; i++) {
            long t = System.nanoTime();
            body.run();
            ms.add((System.nanoTime() - t) / 1_000_000.0);
        }
        Collections.sort(ms);
        return new double[] {percentile(ms, 0.50), percentile(ms, 0.95)};
    }

    private static double percentile(List<Double> sorted, double p) {
        return sorted.get((int) Math.ceil(sorted.size() * p) - 1);
    }

    private String inList() {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    private static void report(String name, int size, int beforeQ, double[] before, int afterQ, double[] after) {
        System.out.printf("[N+1] %s size=%d : before %d queries p50 %.3fms p95 %.3fms → after %d query p50 %.3fms p95 %.3fms%n",
                name, size, beforeQ, before[0], before[1], afterQ, after[0], after[1]);
        System.out.printf(java.util.Locale.ROOT, "[N+1-CSV] %s,%d,%d,%d,%.3f,%.3f,%.3f,%.3f%n",
                name, size, beforeQ, afterQ, before[0], before[1], after[0], after[1]);
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection(url, user, password);
    }

    private static String envOr(String key, String fallback) {
        String v = System.getenv(key);
        return v == null ? fallback : v;
    }
}
