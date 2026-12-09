package com.ssafy.lancit.domain.bookmark;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ssafy.lancit.common.page.dto.PageRequest;
import com.ssafy.lancit.common.page.dto.PageResponse;
import com.ssafy.lancit.domain.bookmark.company.dto.TalentListDTO;
import com.ssafy.lancit.domain.bookmark.company.mapper.CompanyBookmarkMapper;
import com.ssafy.lancit.domain.bookmark.company.service.CompanyBookmarkService;
import com.ssafy.lancit.domain.company.mapper.CompanyMapper;
import com.ssafy.lancit.domain.file.service.FileService;
import com.ssafy.lancit.domain.user.mapper.UserMapper;

/**
 * 인재 목록 프로필 이미지 Signed URL — 행마다 파일을 조회하던 N+1을 일괄 조회 1번으로 바꾼 것을 확인한다.
 */
@ExtendWith(MockitoExtension.class)
class TalentSearchSignedUrlTest {

    private static final String COMPANY = "company@test.com";

    @InjectMocks private CompanyBookmarkService companyBookmarkService;
    @Mock private CompanyBookmarkMapper companyBookmarkMapper;
    @Mock private UserMapper userMapper;
    @Mock private CompanyMapper companyMapper;
    @Mock private FileService fileService;

    @Test
    @DisplayName("인재 100명 중 프로필 사진 있는 사람이 있어도 파일 조회는 1번")
    void searchTalents_signedUrls_singleBatch() {
        List<TalentListDTO> talents = new ArrayList<>();
        Map<Integer, String> urls = new HashMap<>();
        for (int i = 1; i <= 100; i++) {
            Integer fileId = (i % 4 == 0) ? null : 1000 + i;   // 4명 중 1명은 프로필 사진 없음
            talents.add(TalentListDTO.builder().email("f" + i + "@test.com").profileFileId(fileId).build());
            if (fileId != null) {
                urls.put(fileId, "https://signed/" + fileId);
            }
        }
        given(companyBookmarkMapper.searchTalents(any(), any(), anyBoolean(), anyString(), any(), any(), anyInt(), anyInt()))
                .willReturn(talents);
        given(companyBookmarkMapper.countTalents(any(), any(), anyBoolean(), anyString())).willReturn(100L);
        given(fileService.getSignedUrls(any())).willReturn(urls);

        PageResponse<TalentListDTO> result =
                companyBookmarkService.searchTalents(COMPANY, null, null, false, new PageRequest());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Integer>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(fileService, times(1)).getSignedUrls(ids.capture());
        verify(fileService, never()).getSignedUrl(anyInt());
        assertThat(ids.getValue()).hasSize(75).doesNotContainNull();

        assertThat(result.getContent()).hasSize(100);
        assertThat(result.getContent().get(0).getProfileImageUrl()).isEqualTo("https://signed/1001");
        assertThat(result.getContent().get(3).getProfileImageUrl()).isNull();   // 사진 없는 사람
    }

    @Test
    @DisplayName("결과가 비어도 개별 조회로 새지 않음")
    void searchTalents_empty() {
        given(companyBookmarkMapper.searchTalents(any(), any(), anyBoolean(), anyString(), any(), any(), anyInt(), anyInt()))
                .willReturn(List.of());
        given(companyBookmarkMapper.countTalents(any(), any(), anyBoolean(), anyString())).willReturn(0L);
        given(fileService.getSignedUrls(any())).willReturn(Map.of());

        PageResponse<TalentListDTO> result =
                companyBookmarkService.searchTalents(COMPANY, null, null, false, new PageRequest());

        assertThat(result.getContent()).isEmpty();
        verify(fileService, never()).getSignedUrl(anyInt());
    }
}
