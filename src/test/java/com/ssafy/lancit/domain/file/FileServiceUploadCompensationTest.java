package com.ssafy.lancit.domain.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import com.ssafy.lancit.common.exception.CustomException;
import com.ssafy.lancit.common.exception.ErrorCode;
import com.ssafy.lancit.common.util.GcsSignedUrlUtil;
import com.ssafy.lancit.domain.file.dto.FileDTO;
import com.ssafy.lancit.domain.file.event.FileDeleteEvent;
import com.ssafy.lancit.domain.file.event.FileDeleteEventListener;
import com.ssafy.lancit.domain.file.mapper.FileDeleteQueueMapper;
import com.ssafy.lancit.domain.file.mapper.FileMapper;
import com.ssafy.lancit.domain.file.service.FileDeleteQueueService;
import com.ssafy.lancit.domain.file.service.FileService;
import com.ssafy.lancit.domain.file.service.GcsService;
import com.ssafy.lancit.domain.portfolio.mapper.PortfolioMapper;
import com.ssafy.lancit.domain.recruitment.application.mapper.ApplicationPortfolioSnapshotMapper;
import com.ssafy.lancit.domain.recruitment.application.mapper.ApplicationProfileSnapshotMapper;
import com.ssafy.lancit.global.enums.FileParentType;

/**
 * GCS 업로드 성공 · DB 작업 실패 시 보상 삭제와 재시도 큐 기록.
 *
 * <p>트랜잭션 동기화를 직접 열고 afterCompletion(ROLLED_BACK/COMMITTED)을 흘려 실제 롤백 신호를 재현한다.</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FileServiceUploadCompensationTest {

    private static final String EMAIL = "company@test.com";

    @InjectMocks private FileService fileService;
    @Mock private FileMapper fileMapper;
    @Mock private GcsService gcsService;
    @Mock private GcsSignedUrlUtil gcsSignedUrlUtil;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private FileDeleteQueueMapper fileDeleteQueueMapper;
    @Mock private FileDeleteQueueService fileDeleteQueueService;
    @Mock private PortfolioMapper portfolioMapper;
    @Mock private ApplicationPortfolioSnapshotMapper applicationPortfolioSnapshotMapper;
    @Mock private ApplicationProfileSnapshotMapper applicationProfileSnapshotMapper;
    @Mock private CacheManager cacheManager;

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("장애 주입 · 50개를 올린 뒤 상위 트랜잭션 롤백, 5번째 삭제마다 실패 → 40개 즉시 삭제, 10개 큐 기록, 미추적 0개")
    void rollbackOf50_everyFifthDeleteFails_noUntrackedFile() throws Exception {
        List<MultipartFile> files = files(50);
        stubUploadsAsSequentialPaths();
        Set<String> deleted = ConcurrentHashMap.newKeySet();
        AtomicInteger deleteCalls = new AtomicInteger();
        willAnswer(inv -> {
            if (deleteCalls.incrementAndGet() % 5 == 0) {
                throw new RuntimeException("injected GCS delete failure");
            }
            deleted.add(inv.getArgument(0));
            return null;
        }).given(gcsService).deleteByPathOrThrow(anyString());
        Set<String> queued = ConcurrentHashMap.newKeySet();
        willAnswer(inv -> queued.add(inv.getArgument(0))).given(fileDeleteQueueService).enqueue(anyString());

        TransactionSynchronizationManager.initSynchronization();
        List<FileDTO> uploaded = fileService.upload(files, FileParentType.CONTRACT, 1, EMAIL, "COMPANY");
        // 상위 작업(계약 승인 등)이 뒤에서 실패해 트랜잭션 전체가 롤백된 상황
        completeWith(TransactionSynchronization.STATUS_ROLLED_BACK);

        assertThat(uploaded).hasSize(50);
        assertThat(deleted).hasSize(40);
        assertThat(queued).hasSize(10);
        // 미추적 = 올린 객체 중 삭제도 큐 기록도 안 된 것
        long untracked = uploaded.stream()
                .map(FileDTO::getSysName)
                .filter(p -> !deleted.contains(p) && !queued.contains(p))
                .count();
        assertThat(untracked).isZero();
    }

    @Test
    @DisplayName("커밋되면 올린 객체를 지우지 않는다")
    void commit_keepsUploadedObjects() throws Exception {
        stubUploadsAsSequentialPaths();

        TransactionSynchronizationManager.initSynchronization();
        fileService.upload(files(3), FileParentType.CONTRACT, 1, EMAIL, "COMPANY");
        completeWith(TransactionSynchronization.STATUS_COMMITTED);

        verify(gcsService, never()).deleteByPathOrThrow(anyString());
        verify(fileDeleteQueueService, never()).enqueue(anyString());
    }

    @Test
    @DisplayName("이 메서드 안에서 DB INSERT가 실패해도, 이미 올린 객체와 실패한 객체 모두 롤백 시 정리된다")
    void insertFailure_cleansEveryUploadedObjectOnRollback() throws Exception {
        stubUploadsAsSequentialPaths();
        AtomicInteger inserts = new AtomicInteger();
        willAnswer(inv -> {
            if (inserts.incrementAndGet() == 3) {
                throw new RuntimeException("injected insert failure");
            }
            return null;
        }).given(fileMapper).insert(any());

        TransactionSynchronizationManager.initSynchronization();
        assertThatThrownBy(() -> fileService.upload(files(5), FileParentType.CONTRACT, 1, EMAIL, "COMPANY"))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.FILE_UPLOAD_FAILED);
        completeWith(TransactionSynchronization.STATUS_ROLLED_BACK);

        // 1·2번째(INSERT 성공)와 3번째(INSERT 실패) 객체 — 네 번째부터는 올라가지 않았다
        verify(gcsService).deleteByPathOrThrow("contract/file-1");
        verify(gcsService).deleteByPathOrThrow("contract/file-2");
        verify(gcsService).deleteByPathOrThrow("contract/file-3");
        verify(gcsService, never()).deleteByPathOrThrow("contract/file-4");
    }

    @Test
    @DisplayName("트랜잭션 밖에서 실패하면 롤백 신호가 없으므로 즉시 정리한다")
    void noTransaction_cleansImmediately() throws Exception {
        stubUploadsAsSequentialPaths();
        AtomicInteger inserts = new AtomicInteger();
        willAnswer(inv -> {
            if (inserts.incrementAndGet() == 2) {
                throw new RuntimeException("injected insert failure");
            }
            return null;
        }).given(fileMapper).insert(any());

        assertThatThrownBy(() -> fileService.upload(files(3), FileParentType.CONTRACT, 1, EMAIL, "COMPANY"))
                .isInstanceOf(CustomException.class);

        verify(gcsService).deleteByPathOrThrow("contract/file-1");
        verify(gcsService).deleteByPathOrThrow("contract/file-2");
    }

    @Test
    @DisplayName("보상 삭제가 실패하면 원래 트랜잭션과 별개인 큐 서비스(REQUIRES_NEW)로 기록한다")
    void compensationFailure_goesToIndependentQueue() throws Exception {
        stubUploadsAsSequentialPaths();
        willThrow(new RuntimeException("gcs down")).given(gcsService).deleteByPathOrThrow(anyString());

        TransactionSynchronizationManager.initSynchronization();
        fileService.upload(files(1), FileParentType.CONTRACT, 1, EMAIL, "COMPANY");
        completeWith(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(fileDeleteQueueService).enqueue("contract/file-1");
        // 원래 트랜잭션에 묶인 매퍼로 직접 쓰지 않는다 (롤백과 함께 사라지므로)
        verify(fileDeleteQueueMapper, never()).insert(anyString());
    }

    @Test
    @DisplayName("보상 삭제와 큐 기록이 모두 실패해도 예외를 밖으로 던지지 않는다 (다른 객체 정리는 계속)")
    void compensationAndQueueFailure_doesNotStopOthers() throws Exception {
        stubUploadsAsSequentialPaths();
        willThrow(new RuntimeException("gcs down")).given(gcsService).deleteByPathOrThrow("contract/file-1");
        willThrow(new RuntimeException("db down")).given(fileDeleteQueueService).enqueue("contract/file-1");

        TransactionSynchronizationManager.initSynchronization();
        fileService.upload(files(2), FileParentType.CONTRACT, 1, EMAIL, "COMPANY");
        completeWith(TransactionSynchronization.STATUS_ROLLED_BACK);

        verify(gcsService).deleteByPathOrThrow("contract/file-2");
    }

    @Test
    @DisplayName("커밋 후 삭제 리스너 · GCS 삭제가 실패하면 예외를 삼키지 않고 재시도 큐에 기록한다")
    void deleteListener_failure_isQueued() throws Exception {
        FileDeleteEventListener listener = new FileDeleteEventListener(gcsService, fileDeleteQueueService);
        willThrow(new RuntimeException("gcs down")).given(gcsService).deleteByPathOrThrow("profile/a.png");

        listener.handleFileDelete(new FileDeleteEvent("profile/a.png"));

        verify(fileDeleteQueueService).enqueue("profile/a.png");
    }

    @Test
    @DisplayName("커밋 후 삭제 리스너 · 삭제에 성공하면 큐에 기록하지 않는다")
    void deleteListener_success_notQueued() throws Exception {
        FileDeleteEventListener listener = new FileDeleteEventListener(gcsService, fileDeleteQueueService);

        listener.handleFileDelete(new FileDeleteEvent("profile/a.png"));

        verify(gcsService).deleteByPathOrThrow("profile/a.png");
        verify(fileDeleteQueueService, never()).enqueue(anyString());
    }

    // ───────── helpers ─────────

    private void stubUploadsAsSequentialPaths() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        given(gcsService.upload(any(), any())).willAnswer(inv -> "contract/file-" + seq.incrementAndGet());
    }

    @Test
    @DisplayName("형식이 맞지 않는 파일이 하나라도 섞이면 아무것도 GCS에 올리지 않는다")
    void invalidFileType_rejectedBeforeAnyUpload() throws Exception {
        List<MultipartFile> mixed = new ArrayList<>(files(2));
        mixed.add(new MockMultipartFile("files", "setup.exe", "application/octet-stream", new byte[]{1}));

        assertThatThrownBy(() -> fileService.upload(mixed, FileParentType.CONTRACT, 1, EMAIL, "COMPANY"))
                .isInstanceOf(CustomException.class);
        verify(gcsService, never()).upload(any(), any());
    }

    private static List<MultipartFile> files(int n) {
        List<MultipartFile> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            list.add(new MockMultipartFile("files", "f" + i + ".pdf", "application/pdf", new byte[]{1}));
        }
        return list;
    }

    private static void completeWith(int status) {
        List<TransactionSynchronization> syncs = new ArrayList<>(TransactionSynchronizationManager.getSynchronizations());
        TransactionSynchronizationManager.clearSynchronization();
        syncs.forEach(s -> s.afterCompletion(status));
    }
}
