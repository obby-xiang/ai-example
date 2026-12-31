package com.example.configmgr.ai.form;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 导入准备卡提交值（{@code start_precheck} 批准时随同一 {@code /api/ai/confirm} 携带的白名单元数据）。
 *
 * <p><b>无存储职责</b>：只承载"用户确认了什么"的值形态，不读写任何存储；落库由既有
 * {@code PendingToolCall.preflight.submission} 随批准原子写入承担。文件本体仍属服务端文件域，
 * 本对象只保存白名单元数据，不保存 File、base64、本地路径、上传中/失败状态或错误。
 *
 * <p>白名单之外（{@code contentBase64}、{@code File}、状态/错误、{@code localId}/{@code order}、
 * {@code unmatchedFiles} 等）一律由 {@link JsonAnySetter} 捕获并可由校验方拒绝，不静默丢弃。
 */
public final class ImportPrepareSubmission {

    @JsonProperty("mode")
    private String mode;

    /**
     * 临时上传候选的调用方幂等/替换标识（仅技术候选使用，不写入提交值快照）。
     */
    @JsonProperty("attempt")
    private String attempt;

    @JsonProperty("defCodes")
    private List<String> defCodes = List.of();

    @JsonProperty("files")
    private List<File> files = List.of();

    @JsonProperty("serverFiles")
    private List<ServerFile> serverFiles = List.of();

    @JsonIgnore
    private final Set<String> unknownFields = new LinkedHashSet<>();

    public ImportPrepareSubmission() {
    }

    public ImportPrepareSubmission(String mode, List<String> defCodes, List<File> files,
                                   List<ServerFile> serverFiles) {
        this(null, mode, defCodes, files, serverFiles);
    }

    public ImportPrepareSubmission(String attempt, String mode, List<String> defCodes, List<File> files,
                                   List<ServerFile> serverFiles) {
        this.attempt = attempt;
        this.mode = mode;
        this.defCodes = List.copyOf(ListUtils.emptyIfNull(defCodes));
        this.files = List.copyOf(ListUtils.emptyIfNull(files));
        this.serverFiles = List.copyOf(ListUtils.emptyIfNull(serverFiles));
    }

    @JsonProperty("mode")
    public String getMode() {
        return this.mode;
    }

    @JsonProperty("mode")
    public void setMode(String mode) {
        this.mode = mode;
    }

    @JsonProperty("attempt")
    public String getAttempt() {
        return this.attempt;
    }

    @JsonProperty("attempt")
    public void setAttempt(String attempt) {
        this.attempt = attempt;
    }

    @JsonProperty("defCodes")
    public List<String> getDefCodes() {
        return ListUtils.emptyIfNull(this.defCodes);
    }

    @JsonProperty("defCodes")
    public void setDefCodes(List<String> defCodes) {
        this.defCodes = ListUtils.emptyIfNull(defCodes);
    }

    @JsonProperty("files")
    public List<File> getFiles() {
        return ListUtils.emptyIfNull(this.files);
    }

    @JsonProperty("files")
    public void setFiles(List<File> files) {
        this.files = ListUtils.emptyIfNull(files);
    }

    @JsonProperty("serverFiles")
    public List<ServerFile> getServerFiles() {
        return ListUtils.emptyIfNull(this.serverFiles);
    }

    @JsonProperty("serverFiles")
    public void setServerFiles(List<ServerFile> serverFiles) {
        this.serverFiles = ListUtils.emptyIfNull(serverFiles);
    }

    /**
     * 捕获白名单之外的输入字段名（用于拒绝禁止字段）。
     */
    @JsonAnySetter
    public void captureUnknownField(String name, Object value) {
        this.unknownFields.add(name);
    }

    /**
     * 是否出现白名单之外的字段（含 {@code files}/{@code serverFiles} 元素内部）。
     */
    @JsonIgnore
    public boolean hasUnknownFields() {
        if (CollectionUtils.isNotEmpty(this.unknownFields)) {
            return true;
        }
        for (File file : getFiles()) {
            if (file != null && file.hasUnknownFields()) {
                return true;
            }
        }
        for (ServerFile serverFile : getServerFiles()) {
            if (serverFile != null && serverFile.hasUnknownFields()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 白名单序列化形态（历史提交值投影与 {@code pending.preflight.submission} 存储共用）：
     * 只输出 {@code mode/defCodes/files(identity,fileName,size,type,coveredDefCodes)/serverFiles}。
     */
    public Map<String, Object> toWhitelistMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", this.mode);
        List<String> codes = new ArrayList<>(getDefCodes());
        out.put("defCodes", codes);
        List<Map<String, Object>> renderedFiles = new ArrayList<>();
        for (File file : getFiles()) {
            renderedFiles.add(file.toWhitelistMap());
        }
        out.put("files", renderedFiles);
        List<Map<String, Object>> renderedServerFiles = new ArrayList<>();
        for (ServerFile serverFile : getServerFiles()) {
            renderedServerFiles.add(serverFile.toWhitelistMap());
        }
        out.put("serverFiles", renderedServerFiles);
        return out;
    }

    /**
     * 单个已上传文件（来源文件身份 + 覆盖配置项）。
     */
    public static final class File {

        @JsonProperty("fileId")
        private String fileId;

        @JsonProperty("uploadFileId")
        private String uploadFileId;

        @JsonProperty("fileName")
        private String fileName;

        @JsonProperty("size")
        private Long size;

        @JsonProperty("type")
        private String type;

        @JsonProperty("coveredDefCodes")
        private List<String> coveredDefCodes = List.of();

        @JsonIgnore
        private final Set<String> unknownFields = new LinkedHashSet<>();

        public File() {
        }

        public File(String uploadFileId, String fileName, Long size, String type, List<String> coveredDefCodes) {
            this.uploadFileId = uploadFileId;
            this.fileName = fileName;
            this.size = size;
            this.type = type;
            this.coveredDefCodes = List.copyOf(ListUtils.emptyIfNull(coveredDefCodes));
        }

        @JsonProperty("fileId")
        public String getFileId() {
            return this.fileId;
        }

        @JsonProperty("fileId")
        public void setFileId(String fileId) {
            this.fileId = fileId;
        }

        @JsonProperty("uploadFileId")
        public String getUploadFileId() {
            return this.uploadFileId;
        }

        @JsonProperty("uploadFileId")
        public void setUploadFileId(String uploadFileId) {
            this.uploadFileId = uploadFileId;
        }

        @JsonProperty("fileName")
        public String getFileName() {
            return this.fileName;
        }

        @JsonProperty("fileName")
        public void setFileName(String fileName) {
            this.fileName = fileName;
        }

        @JsonProperty("size")
        public Long getSize() {
            return this.size;
        }

        @JsonProperty("size")
        public void setSize(Long size) {
            this.size = size;
        }

        @JsonProperty("type")
        public String getType() {
            return this.type;
        }

        @JsonProperty("type")
        public void setType(String type) {
            this.type = type;
        }

        @JsonProperty("coveredDefCodes")
        public List<String> getCoveredDefCodes() {
            return ListUtils.emptyIfNull(this.coveredDefCodes);
        }

        @JsonProperty("coveredDefCodes")
        public void setCoveredDefCodes(List<String> coveredDefCodes) {
            this.coveredDefCodes = ListUtils.emptyIfNull(coveredDefCodes);
        }

        @JsonAnySetter
        public void captureUnknownField(String name, Object value) {
            this.unknownFields.add(name);
        }

        @JsonIgnore
        public boolean hasUnknownFields() {
            return CollectionUtils.isNotEmpty(this.unknownFields);
        }

        Map<String, Object> toWhitelistMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("uploadFileId", StringUtils.trimToNull(this.uploadFileId));
            out.put("fileName", this.fileName);
            Integer size = boundedSize();
            if (size != null) {
                out.put("size", size);
            }
            out.put("type", this.type);
            out.put("coveredDefCodes", new ArrayList<>(getCoveredDefCodes()));
            return out;
        }

        /**
         * 展示型大小：以 {@link Integer} 输出（{@code Long} 会被项目 JSON 定制序列化为字符串，
         * 前端展示字段需保持数值类型）；缺省或越界一律不输出（不得以 0 伪造缺省大小）。
         */
        private Integer boundedSize() {
            if (this.size == null || this.size < 0L || this.size > Integer.MAX_VALUE) {
                return null;
            }
            return Integer.valueOf(this.size.intValue());
        }
    }

    /**
     * 服务端 UPLOAD 行（权威）的只读元数据：配置项、文件名、文件类型与存储键。
     */
    public static final class ServerFile {

        @JsonProperty("defCode")
        private String defCode;

        @JsonProperty("fileName")
        private String fileName;

        @JsonProperty("fileType")
        private String fileType;

        @JsonProperty("storageKey")
        private String storageKey;

        @JsonIgnore
        private final Set<String> unknownFields = new LinkedHashSet<>();

        public ServerFile() {
        }

        public ServerFile(String defCode, String fileName, String fileType, String storageKey) {
            this.defCode = defCode;
            this.fileName = fileName;
            this.fileType = fileType;
            this.storageKey = storageKey;
        }

        @JsonProperty("defCode")
        public String getDefCode() {
            return this.defCode;
        }

        @JsonProperty("defCode")
        public void setDefCode(String defCode) {
            this.defCode = defCode;
        }

        @JsonProperty("fileName")
        public String getFileName() {
            return this.fileName;
        }

        @JsonProperty("fileName")
        public void setFileName(String fileName) {
            this.fileName = fileName;
        }

        @JsonProperty("fileType")
        public String getFileType() {
            return this.fileType;
        }

        @JsonProperty("fileType")
        public void setFileType(String fileType) {
            this.fileType = fileType;
        }

        @JsonProperty("storageKey")
        public String getStorageKey() {
            return this.storageKey;
        }

        @JsonProperty("storageKey")
        public void setStorageKey(String storageKey) {
            this.storageKey = storageKey;
        }

        @JsonAnySetter
        public void captureUnknownField(String name, Object value) {
            this.unknownFields.add(name);
        }

        @JsonIgnore
        public boolean hasUnknownFields() {
            return CollectionUtils.isNotEmpty(this.unknownFields);
        }

        Map<String, Object> toWhitelistMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("defCode", this.defCode);
            out.put("fileName", this.fileName);
            out.put("fileType", this.fileType);
            out.put("storageKey", this.storageKey);
            return out;
        }
    }
}
