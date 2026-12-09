package com.ssafy.lancit.domain.file.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ssafy.lancit.domain.file.mapper.FileDeleteQueueMapper;

import lombok.RequiredArgsConstructor;

/**
 * GCS 삭제에 실패한 경로를 재시도 큐(file_delete_queue)에 남긴다.
 *
 * <p>항상 <b>독립 트랜잭션(REQUIRES_NEW)</b>으로 저장한다. 삭제 실패는 대개 원래 작업이 롤백되는 중이거나
 * 이미 커밋이 끝난 뒤에 일어나는데, 원래 트랜잭션에 섞어 저장하면 그 롤백과 함께 큐 기록도 사라져
 * 아무도 추적할 수 없는 파일이 남기 때문이다.</p>
 */
@Service
@RequiredArgsConstructor
public class FileDeleteQueueService {

    private final FileDeleteQueueMapper fileDeleteQueueMapper;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void enqueue(String uploadPath) {
        fileDeleteQueueMapper.insert(uploadPath);
    }
}
