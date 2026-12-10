package com.ssafy.lancit.domain.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;

import com.ssafy.lancit.common.exception.CustomException;
import com.ssafy.lancit.common.exception.ErrorCode;
import com.ssafy.lancit.common.util.GcsSignedUrlUtil;
import com.ssafy.lancit.domain.file.dto.FileDTO;
import com.ssafy.lancit.domain.file.mapper.FileMapper;
import com.ssafy.lancit.domain.file.service.FileService;

/**
 * 목록용 Signed URL 일괄 발급 — 캐시 상태별 DB 조회 횟수.
 * 캐시는 실제 동작하는 메모리 캐시(ConcurrentMapCache)로 두고, 단건 @Cacheable과 같은 이름·키를 쓴다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FileServiceBatchSignedUrlTest {

    @InjectMocks private FileService fileService;
    @Mock private FileMapper fileMapper;
    @Mock private GcsSignedUrlUtil gcsSignedUrlUtil;
    @Mock private CacheManager cacheManager;

    private final ConcurrentMapCache cache = new ConcurrentMapCache("signedUrl");

    @BeforeEach
    void setUp() {
        given(cacheManager.getCache("signedUrl")).willReturn(cache);
        given(gcsSignedUrlUtil.generateForImage(anyString())).willAnswer(inv -> "https://signed/" + inv.getArgument(0));
        given(fileMapper.findByIds(anyList())).willAnswer(inv -> {
            List<Integer> ids = inv.getArgument(0);
            return ids.stream().map(FileServiceBatchSignedUrlTest::file).toList();
        });
    }

    @Test
    @DisplayName("캐시가 비어 있으면 N개를 IN 조회 1번으로 읽고, 결과를 캐시에 채운다")
    void allMiss_singleQuery_fillsCache() {
        List<Integer> ids = IntStream.rangeClosed(1, 100).boxed().toList();

        Map<Integer, String> urls = fileService.getSignedUrls(ids);

        verify(fileMapper, times(1)).findByIds(anyList());
        verify(fileMapper, never()).findById(org.mockito.ArgumentMatchers.anyInt());
        assertThat(urls).hasSize(100).containsEntry(7, "https://signed/profile/7.png");
        assertThat(cache.get(7, String.class)).isEqualTo("https://signed/profile/7.png");
    }

    @Test
    @DisplayName("일부가 캐시에 있으면 없는 것만 묶어 1번 조회한다")
    void partialHit_queriesOnlyMisses() {
        cache.put(1, "cached-1");
        cache.put(2, "cached-2");

        Map<Integer, String> urls = fileService.getSignedUrls(List.of(1, 2, 3, 4));

        ArgumentCaptor<List<Integer>> queried = listCaptor();
        verify(fileMapper, times(1)).findByIds(queried.capture());
        assertThat(queried.getValue()).containsExactly(3, 4);
        assertThat(urls).containsEntry(1, "cached-1").containsEntry(2, "cached-2").containsKeys(3, 4);
    }

    @Test
    @DisplayName("전부 캐시에 있으면 DB 조회 0번 — 같은 목록을 다시 열 때")
    void allHit_noQuery() {
        fileService.getSignedUrls(List.of(1, 2, 3));   // 첫 조회로 캐시가 찬다

        Map<Integer, String> again = fileService.getSignedUrls(List.of(1, 2, 3));

        verify(fileMapper, times(1)).findByIds(anyList());   // 첫 조회 1번뿐
        assertThat(again).hasSize(3);
    }

    @Test
    @DisplayName("같은 파일 ID가 여러 번 나와도 조회·서명은 한 번")
    void duplicateIds_signedOnce() {
        Map<Integer, String> urls = fileService.getSignedUrls(List.of(5, 5, 5, 6));

        ArgumentCaptor<List<Integer>> queried = listCaptor();
        verify(fileMapper).findByIds(queried.capture());
        assertThat(queried.getValue()).containsExactly(5, 6);
        verify(gcsSignedUrlUtil, times(2)).generateForImage(anyString());
        assertThat(urls).hasSize(2);
    }

    @Test
    @DisplayName("단건 API와 같은 캐시를 쓴다 — 단건이 채운 값을 일괄 조회가 재사용")
    void sharesCacheWithSingleLookup() {
        cache.put(9, "from-single-api");   // @Cacheable(value = "signedUrl", key = "#fileId")가 남긴 값과 같은 키

        assertThat(fileService.getSignedUrls(List.of(9))).containsEntry(9, "from-single-api");
        verify(fileMapper, never()).findByIds(anyList());
    }

    @Test
    @DisplayName("없는 파일이 섞이면 단건과 같이 FILE_NOT_FOUND")
    void missingFile_failsLikeSingleLookup() {
        given(fileMapper.findByIds(anyList())).willReturn(List.of(file(1)));

        assertThatThrownBy(() -> fileService.getSignedUrls(List.of(1, 999)))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.FILE_NOT_FOUND);
    }

    @Test
    @DisplayName("빈 목록·null ID는 조회하지 않는다")
    void emptyOrNull_noQuery() {
        List<Integer> withNull = new ArrayList<>();
        withNull.add(null);

        assertThat(fileService.getSignedUrls(List.of())).isEmpty();
        assertThat(fileService.getSignedUrls(withNull)).isEmpty();
        verify(fileMapper, never()).findByIds(anyList());
    }

    private static FileDTO file(int id) {
        return FileDTO.builder().fileId(id).uploadPath("profile/" + id + ".png").build();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<List<Integer>> listCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(List.class);
    }
}
