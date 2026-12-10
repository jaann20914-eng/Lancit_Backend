package com.ssafy.lancit.domain.file.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import com.ssafy.lancit.common.annotation.OwnerCheck;
import com.ssafy.lancit.common.exception.CustomException;
import com.ssafy.lancit.common.exception.ErrorCode;
import com.ssafy.lancit.common.util.GcsSignedUrlUtil;
import com.ssafy.lancit.domain.file.dto.FileDTO;
import com.ssafy.lancit.domain.file.event.FileDeleteEvent;
import com.ssafy.lancit.domain.file.mapper.FileDeleteQueueMapper;
import com.ssafy.lancit.domain.file.mapper.FileMapper;
import com.ssafy.lancit.domain.contract.mapper.ContractMapper;
import com.ssafy.lancit.domain.portfolio.dto.PortfolioDTO;
import com.ssafy.lancit.domain.portfolio.dto.PortfolioProfileDTO;
import com.ssafy.lancit.domain.portfolio.mapper.PortfolioMapper;
import com.ssafy.lancit.domain.portfolio.mapper.PortfolioProfileMapper;
import com.ssafy.lancit.domain.recruitment.application.mapper.ApplicationPortfolioSnapshotMapper;
import com.ssafy.lancit.domain.recruitment.application.mapper.ApplicationProfileSnapshotMapper;
import com.ssafy.lancit.global.enums.FileParentType;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

// 파일 업로드 / 조회 / 삭제
// ★ Redis: @Cacheable(signedUrl, 6일) / @CacheEvict(삭제 시 자동 제거)
// ★ GCS: 업로드/삭제 처리, 삭제는 FileDeleteEvent → 트랜잭션 커밋 후 실행
@Service
@RequiredArgsConstructor
@Slf4j
public class FileService {

    private final FileMapper fileMapper;
    private final GcsService gcsService;
    private final GcsSignedUrlUtil gcsSignedUrlUtil;
    private final ApplicationEventPublisher eventPublisher;
    private final FileDeleteQueueMapper fileDeleteQueueMapper;
    private final FileDeleteQueueService fileDeleteQueueService;
    private final PortfolioMapper portfolioMapper;
    private final ApplicationPortfolioSnapshotMapper applicationPortfolioSnapshotMapper;
    private final ApplicationProfileSnapshotMapper applicationProfileSnapshotMapper;
    private final ContractMapper contractMapper;
    private final PortfolioProfileMapper portfolioProfileMapper;
    
    private final CacheManager cacheManager;
    
    // 파일 업로드 - GCS 먼저 업로드 후 DB 저장
    // GCS는 DB 트랜잭션에 묶이지 않으므로, 업로드에 성공한 객체마다 트랜잭션 종료 결과를 지켜본다.
    // 이 메서드 안에서 실패하든, 이 메서드를 부른 상위 작업(예: 계약 최종 승인)이 나중에 실패하든
    // 트랜잭션이 롤백되면 올린 객체를 지우고, 지우지 못하면 독립 트랜잭션으로 재시도 큐에 남긴다.
    @Transactional
    public List<FileDTO> upload(List<MultipartFile> files, FileParentType parentType,
                          Integer parentId, String email, String role) {

        validatePortfolioUpload(parentType, parentId, email, role);
        // 형식 검사는 GCS에 올리기 전에 전부 끝낸다 — 하나라도 거부되면 아무것도 올리지 않는다
        files.forEach(file -> FileUploadPolicy.validate(file, parentType));
    	
    	// TEMP 업로드 시 기존 TEMP 파일 삭제 큐에 추가
        // (여러 번 바꿨을 때 이전 TEMP 파일 정리)
        if (FileParentType.TEMP.equals(parentType)) {
            List<FileDTO> existingTemps = fileMapper.findTempByEmail(email);
            for (FileDTO old : existingTemps) {
                fileDeleteQueueMapper.insert(old.getUploadPath());
                fileMapper.delete(old.getFileId());
                cacheManager.getCache("signedUrl").evict(old.getFileId());
            }
        }
    	
     //TEMP_SIGNATURE도 동일하게 정리
//        if (FileParentType.TEMP_SIGNATURE.equals(parentType)) {
//            List<FileDTO> existingTempSigs = fileMapper.findTempSignatureByEmail(email);
//            for (FileDTO old : existingTempSigs) {
//                fileDeleteQueueMapper.insert(old.getUploadPath());
//                fileMapper.delete(old.getFileId());
//                cacheManager.getCache("signedUrl").evict(old.getFileId());
//            }
//        }
    	
    	List<FileDTO> result = new ArrayList<>();
    	
    	for(MultipartFile file : files) {
    		String sysName=null;
			try {
				sysName = gcsService.upload(file, parentType);
				// DB INSERT보다 먼저 등록한다. INSERT가 실패해도 이 객체가 정리 대상에 들어간다.
				registerUploadCompensation(sysName);
				FileDTO dto = FileDTO.builder()
						.userEmail("user".equalsIgnoreCase(role) ? email : null) // 유저면 유저로 
						.companyEmail("user".equalsIgnoreCase(role) ? null : email)// 회사면 회사로
	    		        .sysName(sysName)
	    		        .oriName(file.getOriginalFilename())
	    		        .parentType(parentType)
	    		        .parentId(parentId)
	    		        .uploadPath(sysName)
	    		        .fileSize((int) file.getSize())
	    		        .build();
				fileMapper.insert(dto);
				result.add(dto);
				
				
			} catch (Exception e) {
			    log.error("[File] 업로드 실패 — 트랜잭션 롤백 시 이번 요청에서 올린 GCS 객체를 정리한다", e);
			    // 트랜잭션 밖에서 불린 경우에는 롤백 신호가 오지 않으므로 지금 바로 정리한다.
			    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			        result.forEach(uploaded -> compensateUpload(uploaded.getSysName()));
			        final String failedPath = sysName;
			        if (failedPath != null && result.stream().noneMatch(u -> failedPath.equals(u.getSysName()))) {
			            compensateUpload(failedPath);
			        }
			    }
			    throw new CustomException(ErrorCode.FILE_UPLOAD_FAILED);
			}
    	}
        return result;
    }

    /**
     * 업로드한 GCS 객체를 트랜잭션 결과에 묶는다.
     * 커밋되면 그대로 두고, 롤백되면 보상 삭제한다.
     */
    private void registerUploadCompensation(String uploadedPath) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                    compensateUpload(uploadedPath);
                }
            }
        });
    }

    /**
     * 보상 삭제. 삭제 실패를 삼키지 않고 받아서, 독립 트랜잭션으로 재시도 큐에 남긴다.
     * 큐 저장까지 실패하면 외부 기록이 남지 않으므로 경로를 error 로그로 남긴다.
     */
    private void compensateUpload(String uploadedPath) {
        try {
            gcsService.deleteByPathOrThrow(uploadedPath);
        } catch (Exception deleteFailure) {
            log.warn("[GCS] 보상 삭제 실패 — 재시도 큐에 기록: {}", uploadedPath, deleteFailure);
            try {
                fileDeleteQueueService.enqueue(uploadedPath);
            } catch (Exception queueFailure) {
                log.error("[GCS] 보상 삭제·큐 기록 모두 실패 — 수동 정리 필요: {}", uploadedPath, queueFailure);
            }
        }
    }

    private void validatePortfolioUpload(FileParentType parentType, Integer parentId,
                                         String email, String role) {
        if (!FileParentType.PORTFOLIO_FILE.equals(parentType)
                && !FileParentType.PORTFOLIO_BANNER.equals(parentType)) {
            return;
        }
        if (!"USER".equalsIgnoreCase(role)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }
        if (parentId == null) {
            throw new CustomException(ErrorCode.INVALID_INPUT);
        }

        PortfolioDTO portfolio = portfolioMapper.findById(parentId);
        if (portfolio == null) {
            throw new CustomException(ErrorCode.PORTFOLIO_NOT_FOUND);
        }
        if (!email.equals(portfolio.getEmail())) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }
    }

    
    //계약서 파일 업로드 (계약서만 사용 다른건 사용xxxxxx)
    @Transactional
    public FileDTO uploadContractPdf(
            MultipartFile file,
            Integer contractId,
            String companyEmail
    ) {

        List<FileDTO> result = upload(
                List.of(file),
                FileParentType.CONTRACT,
                contractId,
                companyEmail,
                "COMPANY"
        );

        return result.get(0);
    }
    
    
    
    // 파일 단건 조회
    public FileDTO findById(int fileId) {
        FileDTO dto = fileMapper.findById(fileId);
        if (dto == null) throw new CustomException(ErrorCode.FILE_NOT_FOUND);
        return dto;
    }

    
    
    // Signed URL 조회
    // Redis "signedUrl:{fileId}" 캐싱 TTL 6일
    // 최초 조회 시 GCS 발급 후 Redis 저장, 이후 Redis 에서 즉시 반환
    @Cacheable(value = "signedUrl", key = "#fileId")
    public String getSignedUrl(int fileId) {
        FileDTO dto = findById(fileId);
        return gcsSignedUrlUtil.generateForImage(dto.getUploadPath());
    }

    /**
     * 목록 화면용 일괄 발급 — 단건 {@link #getSignedUrl}과 같은 Redis 캐시("signedUrl", 6일)를 쓴다.
     *
     * <ol>
     *   <li>중복 ID를 지운다 (같은 파일은 조회·서명 1번)</li>
     *   <li>캐시에 있는 URL은 그대로 쓴다</li>
     *   <li>캐시에 없는 ID만 묶어 {@code WHERE file_id IN (...)} 1번 조회 → 서명 → 같은 캐시에 저장</li>
     * </ol>
     *
     * 예전 방식은 목록을 돌며 단건을 불러, 캐시가 비어 있으면 항목마다 DB를 조회했다(N+1).
     * 캐시 키·TTL은 단건과 같아 두 경로가 서로의 캐시를 그대로 재사용한다.
     * 서명은 GCS 호출이 아니라 로컬 연산이라 DB 왕복만 묶으면 된다.
     * 없는 파일이 섞여 있으면 단건과 같이 FILE_NOT_FOUND.
     */
    public Map<Integer, String> getSignedUrls(Collection<Integer> fileIds) {
        Map<Integer, String> urls = new LinkedHashMap<>();
        if (fileIds == null || fileIds.isEmpty()) {
            return urls;
        }
        Set<Integer> ids = new LinkedHashSet<>();
        for (Integer id : fileIds) {
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return urls;
        }

        Cache cache = cacheManager.getCache("signedUrl");
        List<Integer> misses = new ArrayList<>();
        for (Integer id : ids) {
            String cached = cache == null ? null : cache.get(id, String.class);
            if (cached != null) {
                urls.put(id, cached);
            } else {
                misses.add(id);
            }
        }
        if (misses.isEmpty()) {
            return urls;    // 전부 캐시 적중 — DB 조회 0번
        }

        List<FileDTO> files = fileMapper.findByIds(misses);
        if (files.size() != misses.size()) {
            throw new CustomException(ErrorCode.FILE_NOT_FOUND);
        }
        for (FileDTO file : files) {
            String url = gcsSignedUrlUtil.generateForImage(file.getUploadPath());
            urls.put(file.getFileId(), url);
            if (cache != null) {
                cache.put(file.getFileId(), url);
            }
        }
        return urls;
    }

    /**
     * 파일 읽기 권한 — Signed URL·다운로드를 내주기 전에 파일 유형(parent type)별로 업무 관계를 확인한다.
     *
     * <p><b>기본 거부.</b> 예전에는 프로필·포트폴리오만 검사하고 나머지 유형(계약서·채팅·임시 파일 등)은
     * 그대로 통과시켜, 로그인한 아무 사용자나 fileId만 바꿔 남의 계약서 주소를 받을 수 있었다.
     * 새 유형을 추가하면 여기에 규칙을 넣기 전까지 거부된다.</p>
     *
     * <ul>
     *   <li>개인 파일(PROFILE·PORTFOLIO_PROFILE·APPLICATION_PROFILE·TEMP·TEMP_SIGNATURE) → 소유자</li>
     *   <li>계약 파일(CONTRACT) → 그 계약의 당사자(회사·프리랜서)</li>
     *   <li>채팅 파일(CHAT) → 그 채팅방 참여자</li>
     *   <li>포트폴리오 파일(PORTFOLIO_BANNER·PORTFOLIO_FILE) → 소유자 또는 공개 포트폴리오</li>
     *   <li>공고 이미지(RECRUITMENT_IMAGE) → 로그인 사용자 누구나 (공고 자체가 공개 정보)</li>
     * </ul>
     */
    public void validateReadAccess(int fileId, String viewerEmail) {
        FileDTO file = findById(fileId);
        FileParentType type = file.getParentType();
        if (type == null) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }
        switch (type) {
            case PROFILE, PORTFOLIO_PROFILE, APPLICATION_PROFILE, TEMP, TEMP_SIGNATURE -> requireFileOwner(file, viewerEmail);
            case CONTRACT -> {
                if (file.getParentId() == null || !contractMapper.isParticipant(file.getParentId(), viewerEmail)) {
                    throw new CustomException(ErrorCode.FORBIDDEN);
                }
            }
            case CHAT -> {
                if (!fileMapper.isChatFileParticipant(fileId, viewerEmail)) {
                    throw new CustomException(ErrorCode.FORBIDDEN);
                }
            }
            case PORTFOLIO_BANNER, PORTFOLIO_FILE -> {
                PortfolioDTO portfolio = portfolioOf(file);
                if (!viewerEmail.equals(portfolio.getEmail()) && !Boolean.TRUE.equals(portfolio.getIsPublic())) {
                    throw new CustomException(ErrorCode.FORBIDDEN);
                }
            }
            case RECRUITMENT_IMAGE -> {
                // 공고 이미지는 로그인 사용자에게 공개
            }
            default -> throw new CustomException(ErrorCode.FORBIDDEN);
        }
    }

    /**
     * 토큰 없이 부를 수 있는 public-url 전용 검사. 공개로 설정된 포트폴리오 자료만 허용한다.
     * 예전에는 권한 검사 없이 모든 유형의 Signed URL을 발급해, fileId만 알면 계약서까지 받을 수 있었다.
     */
    public void validatePublicAccess(int fileId) {
        FileDTO file = findById(fileId);
        FileParentType type = file.getParentType();
        if (FileParentType.PORTFOLIO_BANNER.equals(type) || FileParentType.PORTFOLIO_FILE.equals(type)) {
            if (Boolean.TRUE.equals(portfolioOf(file).getIsPublic())) {
                return;
            }
        } else if (FileParentType.PORTFOLIO_PROFILE.equals(type) && file.getUserEmail() != null) {
            PortfolioProfileDTO profile = portfolioProfileMapper.findByFreelancerEmail(file.getUserEmail());
            if (profile != null && Boolean.TRUE.equals(profile.getIsPortfolioPublic())) {
                return;
            }
        }
        throw new CustomException(ErrorCode.FORBIDDEN);
    }

    private PortfolioDTO portfolioOf(FileDTO file) {
        if (file.getParentId() == null) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }
        PortfolioDTO portfolio = portfolioMapper.findById(file.getParentId());
        if (portfolio == null) {
            throw new CustomException(ErrorCode.PORTFOLIO_NOT_FOUND);
        }
        return portfolio;
    }

    private void requireFileOwner(FileDTO file, String viewerEmail) {
        String ownerEmail = file.getUserEmail() != null ? file.getUserEmail() : file.getCompanyEmail();
        if (!viewerEmail.equals(ownerEmail)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }
    }

    
    // 다운로드 링크 
    // FileService 에 추가
    public String getDownloadUrl(int fileId) {
        FileDTO dto = findById(fileId);
        // Redis 캐싱 안 함 (짧은 TTL 이라 의미없음)
        return gcsSignedUrlUtil.getDownloadUrl(dto.getUploadPath(), dto.getOriName());
    }
    
    
    
    // 파일 단건 삭제 : 파일 소유자만삭제 가능
    @OwnerCheck(resourceType = "FILE") // 1.오너 체크먼저 AOP로 진행 : (현재 로그인한 이메일 + 파일 소유자 조회 + 같으면 통과 + 다르면 예외)
    @Transactional // file_db--portfolio_db 등 트랜잭션 처리
    public void delete(int fileId) {
        
        FileDTO dto = fileMapper.findById(fileId);
        if(dto == null) return;
        deleteOrDetachSnapshotFile(dto);
        // 트랜잭션이 정상적으로 COMMIT 된 후 실행됨
        // 단, gcs까지는 삭제를 보장하지 않고 트랜잭션 처리가 안됨. 삭제 실패한 파일 목록들 저장해서 배치로 재시도
    }
    
    
	 // 시스템(도메인 서비스) 주도 삭제 - OwnerCheck 미적용 : 개인것만 지워야하는 상화에서는 사용 금지
	 // 계약 파기/완료 등 계약 도메인이 자신의 PDF/첨부파일을 정리할 때 사용
	 @Transactional
    public void deleteBySystem(int fileId) {
	
	     FileDTO dto = fileMapper.findById(fileId);
	     if (dto == null) return;
	
         deleteOrDetachSnapshotFile(dto);
	 }
    


    // parentId 기준 파일 목록 조회
    public List<FileDTO> findByParent(FileParentType parentType, int parentId) {
        return fileMapper.findByParent(parentType, parentId);
    }

    
    
    // parentId 기준 파일 목록 전부 삭제
    // 캐시/GCS 처리 완료
    @Transactional
    public void deleteByParent(FileParentType parentType, int parentId) {
        List<FileDTO> files = findByParent(parentType, parentId);
        if (files == null || files.isEmpty()) return;
        
        for (FileDTO dto : files) {
            deleteOrDetachSnapshotFile(dto);
        }
    }

    @Transactional
    public void deleteProfileIfUnreferenced(int fileId) {
        if (fileMapper.isCurrentProfileFileReferenced(fileId)) {
            return;
        }
        deleteBySystem(fileId);
    }

    @Transactional
    public void deletePortfolioFileIfUnreferenced(int fileId) {
        if (fileMapper.isCurrentPortfolioFileReferenced(fileId)
                || applicationPortfolioSnapshotMapper.isFileReferenced(fileId)) {
            return;
        }
        deleteBySystem(fileId);
    }

    @Transactional
    public void deleteRecruitmentImageIfUnreferenced(int fileId) {
        if (fileMapper.isCurrentRecruitmentImageReferenced(fileId)) {
            return;
        }
        FileDTO dto = fileMapper.findById(fileId);
        if (dto == null) {
            return;
        }
        deleteFile(dto);
    }

    private void deleteOrDetachSnapshotFile(FileDTO dto) {
        boolean snapshotReferenced = applicationProfileSnapshotMapper.isProfileFileReferenced(dto.getFileId())
                || applicationPortfolioSnapshotMapper.isFileReferenced(dto.getFileId());
        if (snapshotReferenced) {
            fileMapper.detach(dto.getFileId());
            return;
        }

        deleteFile(dto);
    }

    private void deleteFile(FileDTO dto) {
        eventPublisher.publishEvent(new FileDeleteEvent(dto.getUploadPath()));
        fileMapper.delete(dto.getFileId());
        if (cacheManager.getCache("signedUrl") != null) {
            cacheManager.getCache("signedUrl").evict(dto.getFileId());
        }
    }
    
    @Transactional
    public void promote(Integer fileId, FileParentType targetType) {

        FileDTO file = fileMapper.findById(fileId);

        if (file == null) {
            throw new CustomException(ErrorCode.NOT_FOUND);
        }

        String newPath = gcsService.move(
                file.getSysName(),
                targetType);

        fileMapper.updatePath(fileId, newPath);
        fileMapper.updateParentType(fileId, targetType);
        
        // ✅ 추가: 경로가 바뀌었으므로 캐시 무효화
        if (cacheManager.getCache("signedUrl") != null) {
            cacheManager.getCache("signedUrl").evict(fileId);
        }
    }

    @Transactional
    public void promoteOwned(Integer fileId, FileParentType targetType, String ownerEmail) {
        FileDTO file = findById(fileId);
        String fileOwnerEmail = file.getUserEmail() != null ? file.getUserEmail() : file.getCompanyEmail();
        if (!ownerEmail.equals(fileOwnerEmail)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }
        if (targetType.equals(file.getParentType())) {
            return;
        }
//        if (!FileParentType.TEMP.equals(file.getParentType())) {
//            throw new CustomException(ErrorCode.INVALID_INPUT);
//        }
        if (!FileParentType.TEMP.equals(file.getParentType())
        	    && !FileParentType.TEMP_SIGNATURE.equals(file.getParentType())) {
        	    throw new CustomException(ErrorCode.INVALID_INPUT);
        	}

        String newPath = gcsService.move(file.getSysName(), targetType);
        fileMapper.updatePath(fileId, newPath);
        fileMapper.updateParentType(fileId, targetType);
        
        if (cacheManager.getCache("signedUrl") != null) {
            cacheManager.getCache("signedUrl").evict(fileId);
        }
    }
    
    
    
    @Transactional
    public void attachToParent(Integer fileId, FileParentType targetType, int parentId, String ownerEmail) {
        if (fileId == null) { return; }

        FileDTO file = findById(fileId);

        String fileOwnerEmail = file.getUserEmail() != null ? file.getUserEmail() : file.getCompanyEmail();
        if (!ownerEmail.equals(fileOwnerEmail)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }

        if (file.getParentId() != null && !file.getParentId().equals(parentId)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }

        // TEMP 또는 TEMP_SIGNATURE 에서만 승격 가능
        // 이미 targetType 이면 재호출 허용
        if (!FileParentType.TEMP.equals(file.getParentType())
                && !FileParentType.TEMP_SIGNATURE.equals(file.getParentType())
                && !targetType.equals(file.getParentType())) {
            throw new CustomException(ErrorCode.INVALID_INPUT);
        }

        // TEMP 계열이면 GCS 경로도 이동
        if (FileParentType.TEMP.equals(file.getParentType())
                || FileParentType.TEMP_SIGNATURE.equals(file.getParentType())) {
            String newPath = gcsService.move(file.getSysName(), targetType);
            try {
                fileMapper.updatePath(fileId, newPath);
                fileMapper.updateParent(fileId, targetType, parentId);
            } catch (RuntimeException e) {
                restoreTempPath(newPath);
                throw e;
            }
            registerMoveRollback(newPath);
            // ✅ 추가
            if (cacheManager.getCache("signedUrl") != null) {
                cacheManager.getCache("signedUrl").evict(fileId);
            }
            
            return;
        }

        fileMapper.updateParent(fileId, targetType, parentId);
        
     
    }

    
    

    private void registerMoveRollback(String promotedPath) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                    restoreTempPath(promotedPath);
                }
            }
        });
    }

    private void restoreTempPath(String promotedPath) {
        try {
            gcsService.move(promotedPath, FileParentType.TEMP);
        } catch (RuntimeException rollbackException) {
            log.error("[GCS] TEMP 파일 승격 롤백 실패: {}", promotedPath, rollbackException);
        }
    }

    @Transactional
    public void detachByParent(FileParentType parentType, int parentId) {
        fileMapper.detachByParent(parentType, parentId);
    }

    @Transactional
    public void detach(int fileId) {
        fileMapper.detach(fileId);
    }
    
    
}
