package com.ssafy.lancit.domain.file.service;

import java.util.Locale;
import java.util.Set;

import org.springframework.web.multipart.MultipartFile;

import com.ssafy.lancit.common.exception.CustomException;
import com.ssafy.lancit.common.exception.ErrorCode;
import com.ssafy.lancit.global.enums.FileParentType;

/**
 * 업로드 형식 검사 — GCS에 올리기 전에 확장자와 Content-Type을 확인한다.
 *
 * <p>예전에는 용량 제한(multipart 설정)만 있고, 클라이언트가 보낸 Content-Type을 그대로 GCS에 저장했다.
 * 프로필 자리에 실행 파일이나 SVG(스크립트 포함 가능)를 올려도 막지 못했다.</p>
 *
 * <ul>
 *   <li>이미지 자리(프로필·배너·공고 이미지·서명·임시 이미지) → 이미지 확장자 + {@code image/*}만. SVG 제외</li>
 *   <li>결과물·계약·채팅 첨부 → 형식은 다양하게 허용하되 실행 파일·스크립트 확장자는 거부</li>
 *   <li>빈 파일·파일명 없는 파일 거부</li>
 * </ul>
 *
 * 확장자·헤더 검사라 내용 위조까지 막지는 못한다. 내용 기반 검사(매직 넘버·백신)는 후속 과제.
 */
final class FileUploadPolicy {

    private static final Set<FileParentType> IMAGE_ONLY = Set.of(
            FileParentType.PROFILE,
            FileParentType.PORTFOLIO_PROFILE,
            FileParentType.APPLICATION_PROFILE,
            FileParentType.PORTFOLIO_BANNER,
            FileParentType.RECRUITMENT_IMAGE,
            FileParentType.TEMP,             // 프로필·공고 이미지 임시 업로드
            FileParentType.TEMP_SIGNATURE);  // 서명 이미지

    private static final Set<String> IMAGE_EXTENSIONS =
            Set.of("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif");

    private static final Set<String> BLOCKED_EXTENSIONS = Set.of(
            "exe", "msi", "bat", "cmd", "com", "scr", "pif", "cpl", "dll", "sys",
            "ps1", "psm1", "vbs", "vbe", "wsf", "wsh", "hta", "lnk", "reg",
            "jar", "sh", "bash", "apk", "app", "dmg", "deb", "rpm",
            "svg", "html", "htm", "xhtml", "php", "jsp", "asp", "aspx");

    private FileUploadPolicy() {
    }

    static void validate(MultipartFile file, FileParentType parentType) {
        if (file == null || file.isEmpty()) {
            throw new CustomException(ErrorCode.INVALID_FILE_TYPE);
        }
        String ext = extensionOf(file.getOriginalFilename());
        if (ext == null || BLOCKED_EXTENSIONS.contains(ext)) {
            throw new CustomException(ErrorCode.INVALID_FILE_TYPE);
        }
        if (IMAGE_ONLY.contains(parentType)) {
            String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
            if (!IMAGE_EXTENSIONS.contains(ext) || !contentType.startsWith("image/") || contentType.contains("svg")) {
                throw new CustomException(ErrorCode.INVALID_FILE_TYPE);
            }
        }
    }

    private static String extensionOf(String filename) {
        if (filename == null) {
            return null;
        }
        String name = filename.trim();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return null;
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
