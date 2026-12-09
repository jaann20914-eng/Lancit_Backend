# 업로드 후 DB 롤백 시 GCS 고아 파일 — 롤백 보상 삭제 + 실패 큐

## 문제
파일 업로드는 GCS에 먼저 올리고 file 테이블에 INSERT한다. 같은 트랜잭션의 뒤쪽 작업이 실패해 롤백되면 DB 행은 사라지지만 **GCS 객체는 남는다**.
삭제 이벤트 리스너도 GCS 삭제가 실패하면 로그만 남겨 추적할 수 없었다.

## 해결
- 업로드 직후 `TransactionSynchronization.afterCompletion`을 등록 → `STATUS_ROLLED_BACK`이면 방금 올린 객체 삭제
- 트랜잭션 밖 호출(동기화 비활성)은 INSERT 실패 시 즉시 삭제
- GCS 삭제가 실패하면 `FileDeleteQueueService.enqueue` — `REQUIRES_NEW`로 별도 커밋해 바깥 롤백과 무관하게 큐에 남김 → 기존 `OrphanFileCleanupScheduler`가 재시도
- `FileDeleteEventListener`(AFTER_COMMIT)도 실패 시 같은 큐로

## 검증 (`FileServiceUploadCompensationTest`, 8건)
- 50개 업로드 롤백 + 5번째마다 GCS 삭제 실패 → 삭제 40 / 큐 10 / 추적 불가 0
- 커밋 시 객체 유지, INSERT 실패 시 정리, 큐 적재 실패가 다른 삭제를 막지 않음 등
