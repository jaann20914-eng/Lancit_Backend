package com.ssafy.lancit.domain.file.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockMultipartFile;

import com.ssafy.lancit.common.exception.CustomException;
import com.ssafy.lancit.common.exception.ErrorCode;
import com.ssafy.lancit.global.enums.FileParentType;

class FileUploadPolicyTest {

    @ParameterizedTest(name = "{0} {1} {2} → 허용")
    @CsvSource({
            "PROFILE, me.png, image/png",
            "PORTFOLIO_BANNER, banner.JPG, image/jpeg",
            "TEMP_SIGNATURE, signature-1.png, image/png",
            "TEMP, photo.webp, image/webp",
            "PORTFOLIO_FILE, result.pdf, application/pdf",
            "PORTFOLIO_FILE, source.zip, application/zip",
            "CONTRACT, contract.pdf, application/pdf",
            "CHAT, notes.docx, application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    })
    void allowed(FileParentType type, String name, String contentType) {
        assertThatCode(() -> FileUploadPolicy.validate(file(name, contentType), type)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "{0} {1} {2} → 거부")
    @CsvSource({
            "PROFILE, me.pdf, application/pdf",          // 이미지 자리에 문서
            "PROFILE, me.png, application/octet-stream", // 확장자만 이미지
            "PROFILE, logo.svg, image/svg+xml",          // SVG는 스크립트를 담을 수 있다
            "RECRUITMENT_IMAGE, ad.gif.exe, image/gif",  // 이중 확장자
            "PORTFOLIO_FILE, setup.exe, application/octet-stream",
            "CHAT, run.bat, text/plain",
            "CONTRACT, page.html, text/html",
            "CHAT, noext, text/plain"
    })
    void rejected(FileParentType type, String name, String contentType) {
        assertThatThrownBy(() -> FileUploadPolicy.validate(file(name, contentType), type))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INVALID_FILE_TYPE);
    }

    @Test
    @DisplayName("빈 파일은 거부")
    void emptyFile() {
        MockMultipartFile empty = new MockMultipartFile("files", "a.png", "image/png", new byte[0]);
        assertThatThrownBy(() -> FileUploadPolicy.validate(empty, FileParentType.PROFILE))
                .isInstanceOf(CustomException.class);
    }

    private static MockMultipartFile file(String name, String contentType) {
        return new MockMultipartFile("files", name, contentType, new byte[] {1});
    }
}
