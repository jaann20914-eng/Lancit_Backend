package com.ssafy.lancit.domain.file;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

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

import com.ssafy.lancit.common.exception.CustomException;
import com.ssafy.lancit.common.exception.ErrorCode;
import com.ssafy.lancit.common.util.GcsSignedUrlUtil;
import com.ssafy.lancit.domain.contract.mapper.ContractMapper;
import com.ssafy.lancit.domain.file.dto.FileDTO;
import com.ssafy.lancit.domain.file.mapper.FileDeleteQueueMapper;
import com.ssafy.lancit.domain.file.mapper.FileMapper;
import com.ssafy.lancit.domain.file.service.FileDeleteQueueService;
import com.ssafy.lancit.domain.file.service.FileService;
import com.ssafy.lancit.domain.file.service.GcsService;
import com.ssafy.lancit.domain.portfolio.dto.PortfolioDTO;
import com.ssafy.lancit.domain.portfolio.dto.PortfolioProfileDTO;
import com.ssafy.lancit.domain.portfolio.mapper.PortfolioMapper;
import com.ssafy.lancit.domain.portfolio.mapper.PortfolioProfileMapper;
import com.ssafy.lancit.domain.recruitment.application.mapper.ApplicationPortfolioSnapshotMapper;
import com.ssafy.lancit.domain.recruitment.application.mapper.ApplicationProfileSnapshotMapper;
import com.ssafy.lancit.global.enums.FileParentType;

/**
 * 파일 유형별 접근권한 — 소유자·계약 당사자·채팅 참여자·타인·공개/비공개 조합.
 * Signed URL을 발급하기 전에 이 검사를 통과해야 한다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FileServiceAccessPolicyTest {

    private static final String OWNER = "owner@test.com";
    private static final String COMPANY = "company@test.com";
    private static final String STRANGER = "stranger@test.com";
    private static final int CONTRACT_ID = 7;
    private static final int PORTFOLIO_ID = 3;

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
    @Mock private ContractMapper contractMapper;
    @Mock private PortfolioProfileMapper portfolioProfileMapper;

    // ───────── 개인 파일 ─────────

    @Test
    @DisplayName("프로필 사진 · 소유자는 열람 가능")
    void profile_owner_allowed() {
        file(1, FileParentType.PROFILE, null);
        assertAllowed(() -> fileService.validateReadAccess(1, OWNER));
    }

    @Test
    @DisplayName("프로필 사진 · 타인은 차단")
    void profile_stranger_forbidden() {
        file(1, FileParentType.PROFILE, null);
        assertForbidden(() -> fileService.validateReadAccess(1, STRANGER));
    }

    @Test
    @DisplayName("임시 파일·서명 임시 파일 · 타인은 차단 (예전에는 검사 없이 통과)")
    void temp_stranger_forbidden() {
        file(2, FileParentType.TEMP, null);
        file(3, FileParentType.TEMP_SIGNATURE, null);
        assertForbidden(() -> fileService.validateReadAccess(2, STRANGER));
        assertForbidden(() -> fileService.validateReadAccess(3, STRANGER));
    }

    // ───────── 계약 파일 ─────────

    @Test
    @DisplayName("계약서 · 계약 당사자는 열람 가능")
    void contract_participant_allowed() {
        file(10, FileParentType.CONTRACT, CONTRACT_ID);
        given(contractMapper.isParticipant(CONTRACT_ID, COMPANY)).willReturn(true);
        assertAllowed(() -> fileService.validateReadAccess(10, COMPANY));
    }

    @Test
    @DisplayName("계약서 · 계약과 무관한 로그인 사용자는 차단 (예전에는 검사 없이 통과)")
    void contract_stranger_forbidden() {
        file(10, FileParentType.CONTRACT, CONTRACT_ID);
        given(contractMapper.isParticipant(CONTRACT_ID, STRANGER)).willReturn(false);
        assertForbidden(() -> fileService.validateReadAccess(10, STRANGER));
    }

    @Test
    @DisplayName("계약서 · 연결된 계약이 없는 파일은 차단")
    void contract_withoutParent_forbidden() {
        file(11, FileParentType.CONTRACT, null);
        assertForbidden(() -> fileService.validateReadAccess(11, COMPANY));
    }

    // ───────── 채팅 파일 ─────────

    @Test
    @DisplayName("채팅 첨부 · 채팅방 참여자는 열람 가능")
    void chat_participant_allowed() {
        file(20, FileParentType.CHAT, null);
        given(fileMapper.isChatFileParticipant(20, COMPANY)).willReturn(true);
        assertAllowed(() -> fileService.validateReadAccess(20, COMPANY));
    }

    @Test
    @DisplayName("채팅 첨부 · 참여자가 아니면 차단 (예전에는 검사 없이 통과)")
    void chat_stranger_forbidden() {
        file(20, FileParentType.CHAT, null);
        given(fileMapper.isChatFileParticipant(20, STRANGER)).willReturn(false);
        assertForbidden(() -> fileService.validateReadAccess(20, STRANGER));
    }

    // ───────── 포트폴리오 파일 ─────────

    @Test
    @DisplayName("포트폴리오 결과물 · 공개 포트폴리오는 타인도 열람 가능")
    void portfolio_public_stranger_allowed() {
        file(30, FileParentType.PORTFOLIO_FILE, PORTFOLIO_ID);
        portfolio(true);
        assertAllowed(() -> fileService.validateReadAccess(30, STRANGER));
    }

    @Test
    @DisplayName("포트폴리오 결과물 · 비공개 포트폴리오는 소유자만")
    void portfolio_private_ownerOnly() {
        file(30, FileParentType.PORTFOLIO_FILE, PORTFOLIO_ID);
        portfolio(false);
        assertAllowed(() -> fileService.validateReadAccess(30, OWNER));
        assertForbidden(() -> fileService.validateReadAccess(30, STRANGER));
    }

    // ───────── 토큰 없이 열린 public-url ─────────

    @Test
    @DisplayName("public-url · 공개 포트폴리오 배너는 발급")
    void publicUrl_publicBanner_allowed() {
        file(40, FileParentType.PORTFOLIO_BANNER, PORTFOLIO_ID);
        portfolio(true);
        assertAllowed(() -> fileService.validatePublicAccess(40));
    }

    @Test
    @DisplayName("public-url · 비공개 포트폴리오 배너는 차단")
    void publicUrl_privateBanner_forbidden() {
        file(40, FileParentType.PORTFOLIO_BANNER, PORTFOLIO_ID);
        portfolio(false);
        assertForbidden(() -> fileService.validatePublicAccess(40));
    }

    @Test
    @DisplayName("public-url · 계약서·채팅 파일은 fileId를 알아도 차단 (예전에는 모든 유형 발급)")
    void publicUrl_contractOrChat_forbidden() {
        file(10, FileParentType.CONTRACT, CONTRACT_ID);
        file(20, FileParentType.CHAT, null);
        assertForbidden(() -> fileService.validatePublicAccess(10));
        assertForbidden(() -> fileService.validatePublicAccess(20));
    }

    @Test
    @DisplayName("public-url · 포트폴리오 프로필 사진은 프로필이 공개일 때만")
    void publicUrl_portfolioProfile_followsProfileVisibility() {
        file(50, FileParentType.PORTFOLIO_PROFILE, null);
        PortfolioProfileDTO open = new PortfolioProfileDTO();
        open.setIsPortfolioPublic(true);
        given(portfolioProfileMapper.findByFreelancerEmail(OWNER)).willReturn(open);
        assertAllowed(() -> fileService.validatePublicAccess(50));

        PortfolioProfileDTO closed = new PortfolioProfileDTO();
        closed.setIsPortfolioPublic(false);
        given(portfolioProfileMapper.findByFreelancerEmail(OWNER)).willReturn(closed);
        assertForbidden(() -> fileService.validatePublicAccess(50));
    }

    // ───────── helpers ─────────

    private void file(int fileId, FileParentType type, Integer parentId) {
        given(fileMapper.findById(fileId)).willReturn(FileDTO.builder()
                .fileId(fileId)
                .userEmail(OWNER)
                .parentType(type)
                .parentId(parentId)
                .build());
    }

    private void portfolio(boolean isPublic) {
        PortfolioDTO p = new PortfolioDTO();
        p.setPortfolioId(PORTFOLIO_ID);
        p.setEmail(OWNER);
        p.setIsPublic(isPublic);
        given(portfolioMapper.findById(PORTFOLIO_ID)).willReturn(p);
    }

    private static void assertAllowed(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatCode(call).doesNotThrowAnyException();
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.FORBIDDEN);
    }
}
