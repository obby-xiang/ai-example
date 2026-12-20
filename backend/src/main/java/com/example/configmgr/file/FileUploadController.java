package com.example.configmgr.file;

import com.example.configmgr.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 通用文件上传：接收单文件并返回不透明字符串 {@code fileId}（存储键），供配置上传 JSON 引用。
 */
@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileUploadController {

    private final FileUploadService fileUploadService;

    @PostMapping
    public ApiResponse<String> upload(@RequestParam("file") MultipartFile file) throws Exception {
        return ApiResponse.ok(this.fileUploadService.uploadGeneral(file));
    }
}
