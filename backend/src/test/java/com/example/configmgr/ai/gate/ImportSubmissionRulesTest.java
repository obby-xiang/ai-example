package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.task.entity.TaskFile;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ImportSubmissionRules 直接单元测试：成功路径返回非空规范化集合，失败路径按原 detail 拒绝且不产出提交值。
 */
class ImportSubmissionRulesTest {

    private static TaskFile uploadRow(String defCode, String fileName, String uploadFileId, String storageKey) {
        TaskFile row = new TaskFile();
        row.setDefCode(defCode);
        row.setFileType("UPLOAD");
        row.setFileName(fileName);
        row.setOriginalPath(uploadFileId);
        row.setStoragePath(storageKey);
        return row;
    }

    private static ImportPrepareSubmission.ServerFile serverFileOf(TaskFile row) {
        return new ImportPrepareSubmission.ServerFile(row.getDefCode(), row.getFileName(), "UPLOAD",
                row.getStoragePath());
    }

    private static ImportPrecheckFacts.LaunchSnapshot launchOf(List<TaskFile> rows) {
        List<ImportPrecheckFacts.LaunchFact> facts = rows.stream()
                .map(row -> new ImportPrecheckFacts.LaunchFact(row.getDefCode(), row.getStoragePath(), 1L,
                        "sha-" + row.getDefCode(), 10L))
                .toList();
        return new ImportPrecheckFacts.LaunchSnapshot(7L, facts, List.of(), List.of(), List.of());
    }

    private static ImportPrepareSubmission excelSubmission(List<TaskFile> rows) {
        List<ImportPrepareSubmission.File> files = rows.stream()
                .map(row -> new ImportPrepareSubmission.File(row.getOriginalPath(), row.getFileName(), null,
                        "xlsx", List.of(row.getDefCode())))
                .toList();
        return new ImportPrepareSubmission("EXCEL", rows.stream().map(TaskFile::getDefCode).toList(), files,
                rows.stream().map(ImportSubmissionRulesTest::serverFileOf).toList());
    }

    @Test
    void excelSuccessReturnsNonEmptyNormalizedCollections() {
        TaskFile rowA = uploadRow("A", "A.xlsx", "upload-A", "storage-A");
        TaskFile rowB = uploadRow("B", "B.xlsx", "upload-B", "storage-B");
        List<TaskFile> rows = List.of(rowA, rowB);

        ImportSubmissionRules.Result result = ImportSubmissionRules.validate(excelSubmission(rows),
                List.of("B", "A"), rows, launchOf(rows), false);

        assertThat(result.pass()).isTrue();
        assertThat(result.submission()).isNotNull();
        assertThat(result.submission().getDefCodes()).containsExactly("A", "B");
        assertThat(result.submission().getFiles()).isNotEmpty().hasSize(2);
        assertThat(result.submission().getFiles()).extracting(ImportPrepareSubmission.File::getUploadFileId)
                .containsExactly("upload-A", "upload-B");
        assertThat(result.submission().getFiles()).extracting(ImportPrepareSubmission.File::getSize)
                .containsExactly(10L, 10L);
        assertThat(result.submission().getServerFiles()).isNotEmpty().hasSize(2);
    }

    @Test
    void zipSuccessReturnsNonEmptySingleFileCollection() {
        TaskFile rowA = uploadRow("A", "A.xlsx", "zip-upload-1", "storage-A");
        TaskFile rowB = uploadRow("B", "B.xlsx", "zip-upload-1", "storage-B");
        List<TaskFile> rows = List.of(rowA, rowB);
        ImportPrepareSubmission candidate = new ImportPrepareSubmission("ZIP", List.of("A", "B"),
                List.of(new ImportPrepareSubmission.File("zip-upload-1", "bundle.zip", null, "zip",
                        List.of("A", "B"))),
                rows.stream().map(ImportSubmissionRulesTest::serverFileOf).toList());

        ImportSubmissionRules.Result result = ImportSubmissionRules.validate(candidate, List.of("A", "B"), rows,
                launchOf(rows), false);

        assertThat(result.pass()).isTrue();
        assertThat(result.submission()).isNotNull();
        assertThat(result.submission().getFiles()).isNotEmpty().hasSize(1);
        assertThat(result.submission().getFiles().getFirst().getUploadFileId()).isEqualTo("zip-upload-1");
        assertThat(result.submission().getFiles().getFirst().getCoveredDefCodes()).containsExactly("A", "B");
        assertThat(result.submission().getServerFiles()).isNotEmpty().hasSize(2);
    }

    @Test
    void uploadRowsFailureRejectsWithOriginalDetailAndNoSubmission() {
        TaskFile rowA = uploadRow("A", "A.xlsx", "upload-A", "storage-A");
        TaskFile rowB = uploadRow("B", "B.xlsx", "upload-B", "storage-B");
        TaskFile blankIdentity = uploadRow("B", "B.xlsx", " ", "storage-B");
        ImportPrepareSubmission candidate = new ImportPrepareSubmission("EXCEL", List.of("A", "B"),
                List.of(new ImportPrepareSubmission.File("upload-A", "A.xlsx", null, "xlsx", List.of("A")),
                        new ImportPrepareSubmission.File("upload-B", "B.xlsx", null, "xlsx", List.of("B"))),
                List.of(serverFileOf(rowA), serverFileOf(rowB)));

        ImportSubmissionRules.Result missing = ImportSubmissionRules.validate(candidate, List.of("A", "B"),
                List.of(rowA), launchOf(List.of(rowA, rowB)), false);
        assertThat(missing.pass()).isFalse();
        assertThat(missing.submission()).isNull();
        assertThat(missing.detail()).isEqualTo("权威上传行不完整或缺少来源文件标识");

        List<TaskFile> rowsWithBlankId = List.of(rowA, blankIdentity);
        ImportSubmissionRules.Result blank = ImportSubmissionRules.validate(excelSubmission(rowsWithBlankId),
                List.of("A", "B"), rowsWithBlankId, launchOf(rowsWithBlankId), false);
        assertThat(blank.pass()).isFalse();
        assertThat(blank.submission()).isNull();
        assertThat(blank.detail()).isEqualTo("权威上传行不完整或缺少来源文件标识");
    }

    @Test
    void candidateFilesFailureRejectsWithOriginalDetailAndNoSubmission() {
        TaskFile rowA = uploadRow("A", "A.xlsx", "upload-A", "storage-A");
        TaskFile rowB = uploadRow("B", "B.xlsx", "upload-B", "storage-B");
        List<TaskFile> rows = List.of(rowA, rowB);
        ImportPrecheckFacts.LaunchSnapshot launch = launchOf(rows);

        ImportPrepareSubmission emptyFiles = new ImportPrepareSubmission("EXCEL", List.of("A", "B"), List.of(),
                rows.stream().map(ImportSubmissionRulesTest::serverFileOf).toList());
        ImportSubmissionRules.Result emptyResult = ImportSubmissionRules.validate(emptyFiles, List.of("A", "B"),
                rows, launch, false);
        assertThat(emptyResult.pass()).isFalse();
        assertThat(emptyResult.submission()).isNull();
        assertThat(emptyResult.detail()).isEqualTo("提交文件与权威上传记录不一致");

        ImportPrepareSubmission wrongName = new ImportPrepareSubmission("EXCEL", List.of("A", "B"),
                List.of(new ImportPrepareSubmission.File("upload-A", "WRONG.xlsx", null, "xlsx", List.of("A")),
                        new ImportPrepareSubmission.File("upload-B", "B.xlsx", null, "xlsx", List.of("B"))),
                rows.stream().map(ImportSubmissionRulesTest::serverFileOf).toList());
        ImportSubmissionRules.Result wrongNameResult = ImportSubmissionRules.validate(wrongName, List.of("A", "B"),
                rows, launch, false);
        assertThat(wrongNameResult.pass()).isFalse();
        assertThat(wrongNameResult.submission()).isNull();
        assertThat(wrongNameResult.detail()).isEqualTo("提交文件与权威上传记录不一致");

        List<TaskFile> zipRows = List.of(uploadRow("A", "A.xlsx", "zip-upload-1", "storage-A"),
                uploadRow("B", "B.xlsx", "zip-upload-1", "storage-B"));
        ImportPrepareSubmission partialZip = new ImportPrepareSubmission("ZIP", List.of("A", "B"),
                List.of(new ImportPrepareSubmission.File("zip-upload-1", "bundle.zip", null, "zip",
                        List.of("A"))),
                zipRows.stream().map(ImportSubmissionRulesTest::serverFileOf).toList());
        ImportSubmissionRules.Result partialResult = ImportSubmissionRules.validate(partialZip, List.of("A", "B"),
                zipRows, launchOf(zipRows), false);
        assertThat(partialResult.pass()).isFalse();
        assertThat(partialResult.submission()).isNull();
        assertThat(partialResult.detail()).isEqualTo("提交文件与权威上传记录不一致");
    }
}
