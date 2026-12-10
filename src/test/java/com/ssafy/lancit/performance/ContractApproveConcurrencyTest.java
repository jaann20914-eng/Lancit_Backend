package com.ssafy.lancit.performance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 계약 최종 승인 동시 요청 재현 — 실제 MySQL(InnoDB)에서 연결·트랜잭션을 요청마다 따로 연다.
 *
 * <p>개선 전: 상태를 SELECT로 확인한 뒤 조건 없는 UPDATE → 모두 검증을 통과해 PDF가 N개 생성될 수 있다.<br>
 * 개선 후: {@code UPDATE ... WHERE status = 'NEGOTIATING_C'} 한 번으로 확인과 변경을 묶는다 → 영향 행 1인 요청만 PDF 생성.</p>
 *
 * <p>DB 연결 정보가 있을 때만 실행한다. 임시 테이블만 만들고 지운다.</p>
 * <pre>
 * docker run -d --name lancit-mysql -e MYSQL_ROOT_PASSWORD=pw -e MYSQL_DATABASE=lancit_perf -p 3307:3306 mysql:8.4
 * LANCIT_PERF_DB_URL=jdbc:mysql://127.0.0.1:3307/lancit_perf?allowPublicKeyRetrieval=true&useSSL=false LANCIT_PERF_DB_USER=root LANCIT_PERF_DB_PASSWORD=pw \
 *   ./mvnw test -Dtest=ContractApproveConcurrencyTest
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "LANCIT_PERF_DB_URL", matches = ".+")
class ContractApproveConcurrencyTest {

    private static final String TABLE = "perf_contract_concurrency";
    private static final int CONTRACT_ID = 1;

    private final String url = System.getenv("LANCIT_PERF_DB_URL");
    private final String user = envOr("LANCIT_PERF_DB_USER", "root");
    private final String password = envOr("LANCIT_PERF_DB_PASSWORD", "");

    @BeforeEach
    void createTable() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (contract_id INT PRIMARY KEY, status VARCHAR(30) NOT NULL) ENGINE=InnoDB");
            st.execute("CREATE TABLE IF NOT EXISTS " + TABLE + "_pdf (id INT AUTO_INCREMENT PRIMARY KEY, contract_id INT NOT NULL)");
            st.execute("TRUNCATE TABLE " + TABLE + "_pdf");
        }
    }

    @AfterEach
    void dropTable() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("DROP TABLE IF EXISTS " + TABLE + "_pdf");
        }
    }

    @ParameterizedTest(name = "동시 요청 {0}건")
    @ValueSource(ints = {2, 10, 50})
    @DisplayName("개선 전 · 확인 후 조건 없는 UPDATE — 모든 요청이 PDF를 만든다")
    void before_checkThenUpdate(int requests) throws Exception {
        resetContract();
        int pdfs = race(requests, c -> {
            // 1) 상태 확인 (모두 NEGOTIATING_C를 본다)
            String status;
            try (PreparedStatement ps = c.prepareStatement("SELECT status FROM " + TABLE + " WHERE contract_id = ?")) {
                ps.setInt(1, CONTRACT_ID);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    status = rs.getString(1);
                }
            }
            if (!"NEGOTIATING_C".equals(status)) {
                return false;
            }
            // 2) 조건 없는 UPDATE
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + TABLE + " SET status = 'IN_PROGRESS' WHERE contract_id = ?")) {
                ps.setInt(1, CONTRACT_ID);
                ps.executeUpdate();
            }
            return true;
        });
        System.out.printf("[before] requests=%d pdf=%d%n", requests, pdfs);
        assertThat(pdfs).isEqualTo(requests);
    }

    @ParameterizedTest(name = "동시 요청 {0}건")
    @ValueSource(ints = {2, 10, 50})
    @DisplayName("개선 후 · 조건부 UPDATE — 한 요청만 PDF를 만들고 나머지는 차단된다")
    void after_conditionalUpdate(int requests) throws Exception {
        resetContract();
        int pdfs = race(requests, c -> {
            // ContractMapper.xml#transitionStatus 와 같은 SQL
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE " + TABLE + " SET status = 'IN_PROGRESS' WHERE contract_id = ? AND status = 'NEGOTIATING_C'")) {
                ps.setInt(1, CONTRACT_ID);
                return ps.executeUpdate() == 1;
            }
        });
        System.out.printf("[after] requests=%d pdf=%d blocked=%d%n", requests, pdfs, requests - pdfs);
        assertThat(pdfs).isEqualTo(1);
        assertThat(currentStatus()).isEqualTo("IN_PROGRESS");
    }

    @FunctionalInterface
    private interface Claim {
        boolean tryClaim(Connection c) throws Exception;
    }

    /** 요청마다 별도 연결·트랜잭션. 모두 출발선에 세운 뒤 동시에 시작한다. 선점에 성공하면 PDF 1건을 기록한다. */
    private int race(int requests, Claim claim) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger pdfs = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    try (Connection c = connect()) {
                        c.setAutoCommit(false);
                        ready.countDown();
                        go.await();
                        boolean won = claim.tryClaim(c);
                        if (won) {
                            // PDF 생성·저장을 흉내 내는 시간
                            Thread.sleep(20);
                            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + TABLE + "_pdf (contract_id) VALUES (?)")) {
                                ps.setInt(1, CONTRACT_ID);
                                ps.executeUpdate();
                            }
                        }
                        c.commit();
                        if (won) {
                            pdfs.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(pdfRows()).isEqualTo(pdfs.get());
        return pdfs.get();
    }

    private void resetContract() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DELETE FROM " + TABLE);
            st.execute("TRUNCATE TABLE " + TABLE + "_pdf");
            st.execute("INSERT INTO " + TABLE + " VALUES (" + CONTRACT_ID + ", 'NEGOTIATING_C')");
        }
    }

    private String currentStatus() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT status FROM " + TABLE + " WHERE contract_id = " + CONTRACT_ID)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private int pdfRows() throws Exception {
        try (Connection c = connect(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TABLE + "_pdf")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection(url, user, password);
    }

    private static String envOr(String name, String fallback) {
        String v = System.getenv(name);
        return v == null ? fallback : v;
    }
}
