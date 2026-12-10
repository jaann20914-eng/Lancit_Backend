package com.ssafy.lancit.domain.file.event;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.ssafy.lancit.domain.file.service.FileDeleteQueueService;
import com.ssafy.lancit.domain.file.service.GcsService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * DB 삭제가 커밋된 뒤에 GCS 객체를 지운다.
 *
 * <p>예전에는 예외를 안에서 삼키는 {@code deleteByPath}를 불러, 삭제가 실패해도 아래 catch에 닿지 못하고
 * 재시도 큐에 아무것도 남지 않았다. 이제 실패를 던지는 {@code deleteByPathOrThrow}를 쓰고,
 * 실패 경로는 독립 트랜잭션으로 큐에 저장한다(커밋이 끝난 뒤라 원래 트랜잭션에는 쓸 수 없다).</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FileDeleteEventListener {

    private final GcsService gcsService;
    private final FileDeleteQueueService fileDeleteQueueService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleFileDelete(FileDeleteEvent event) {
        try {
            gcsService.deleteByPathOrThrow(event.getUploadPath());
        } catch (Exception e) {
            log.error("GCS 파일 삭제 실패 — 재시도 큐에 기록 : {}", event.getUploadPath(), e);
            try {
                fileDeleteQueueService.enqueue(event.getUploadPath());
            } catch (Exception queueFailure) {
                log.error("GCS 삭제·큐 기록 모두 실패 — 수동 정리 필요 : {}", event.getUploadPath(), queueFailure);
            }
        }
    }
}
