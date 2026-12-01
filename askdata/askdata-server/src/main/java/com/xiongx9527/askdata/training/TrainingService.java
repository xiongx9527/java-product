package com.xiongx9527.askdata.training;

import com.xiongx9527.askdata.common.web.PageArgs;
import com.xiongx9527.askdata.common.util.Maps;
import com.xiongx9527.askdata.common.util.ErrorReportFilenames;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiongx9527.askdata.common.audit.AuditModule;
import com.xiongx9527.askdata.common.audit.AuditLog;
import com.xiongx9527.askdata.common.audit.AuditOperationType;
import com.xiongx9527.askdata.common.datasource.DatasourceNameLookup;
import com.xiongx9527.askdata.common.i18n.MessageResolver;
import com.xiongx9527.askdata.common.util.ExcelUtils;
import com.xiongx9527.askdata.common.util.IdGenerator;
import com.xiongx9527.askdata.common.util.Rows;
import com.xiongx9527.askdata.common.web.BadRequestException;
import com.xiongx9527.askdata.common.web.PagerResult;
import com.xiongx9527.askdata.system.audit.AuditRecorder;
import com.xiongx9527.askdata.system.service.CurrentUserService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * SQL 示例训练（对齐 SQLBot apps/data_training：api/data_training.py + curd/data_training.py）：
 * 分页/增删改/启停/导出/模板/Excel 导入。
 *
 * <p>向量化存储（D5）的 embedding 列已随表落库；问数链路的检索生效由 chat-core 消费，
 * 本模块仅负责管理面与数据落库。</p>
 */
@Service
public class TrainingService {

    private static final Logger log = LoggerFactory.getLogger(TrainingService.class);

    /** 导入允许的扩展名（对齐 SQLBot ALLOWED_EXTENSIONS）。 */
    private static final String[] ALLOWED_EXTENSIONS = {"xlsx", "xls"};

    private final TrainingRepository trainingRepository;

    private final CurrentUserService currentUserService;

    private final DatasourceNameLookup datasourceNameLookup;

    private final AuditRecorder auditRecorder;

    private final ObjectMapper objectMapper;

    private final TrainingRecallService trainingRecallService;

    /** 错误文案统一走消息包（A4 / F-15）。 */
    @Autowired
    private MessageResolver messageResolver;

    /** Excel 文件目录（对齐 SQLBot settings.EXCEL_PATH，用于失败明细回执）。 */
    @Value("${askdata.excel.path:./data/excel}")
    private String excelPath;

    /** 共享文件存储（可选）：错误明细等导出文件的跨实例访问入口。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.xiongx9527.askdata.common.storage.AskdataFileStorage fileStorage;

    @Autowired
    public TrainingService(TrainingRepository trainingRepository, CurrentUserService currentUserService,
                           DatasourceNameLookup datasourceNameLookup, AuditRecorder auditRecorder,
                           ObjectMapper objectMapper, TrainingRecallService trainingRecallService) {
        this.trainingRepository = trainingRepository;
        this.currentUserService = currentUserService;
        this.datasourceNameLookup = datasourceNameLookup;
        this.auditRecorder = auditRecorder;
        this.objectMapper = objectMapper;
        this.trainingRecallService = trainingRecallService;
    }

    /** 构造（保留旧签名；未注入向量写入服务时向量写入被跳过，词法召回不受影响）。 */
    public TrainingService(TrainingRepository trainingRepository, CurrentUserService currentUserService,
                           DatasourceNameLookup datasourceNameLookup, AuditRecorder auditRecorder,
                           ObjectMapper objectMapper) {
        this(trainingRepository, currentUserService, datasourceNameLookup, auditRecorder, objectMapper, null);
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /** GET /system/data-training/page/{current_page}/{page_size}。 */
    public PagerResult<Map<String, Object>> pager(int currentPage, int pageSize, String question,
                                                  List<Long> dsList, List<Long> advList) {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        int size = PageArgs.normalizeSize(pageSize);
        int page = PageArgs.normalizePage(currentPage);
        List<Map<String, Object>> rows = trainingRepository.page(oid, question, dsList, advList, page, size);
        long total = trainingRepository.count(oid, question, dsList, advList);
        return new PagerResult<>(toResults(rows), total, page, size);
    }

    /** GET /system/data-training/{id}（编辑器数据）。 */
    public Map<String, Object> editor(long id) {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        Map<String, Object> row = trainingRepository.findById(id)
                .orElseThrow(() -> new BadRequestException(messageResolver.get("i18n_data_training.data_training_not_exists")));
        if (Rows.lng(row, "oid", 0L) != oid) {
            throw new BadRequestException(messageResolver.get("i18n_data_training.data_training_not_exists"));
        }
        Map<String, Object> editor = new LinkedHashMap<>();
        editor.put("id", Rows.lng(row, "id", 0L));
        editor.put("question", Rows.str(row, "question"));
        editor.put("description", Rows.str(row, "description"));
        editor.put("datasource", Rows.lngOrNull(row, "datasource"));
        editor.put("advanced_application", Rows.str(row, "advanced_application"));
        editor.put("enabled", Rows.bool(row, "enabled", true));
        return editor;
    }

    private List<Map<String, Object>> toResults(List<Map<String, Object>> rows) {
        List<Long> dsIds = new ArrayList<>();
        List<Long> advIds = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Long ds = Rows.lngOrNull(row, "datasource");
            if (ds != null) {
                dsIds.add(ds);
            }
            Long adv = Rows.lngOrNull(row, "advanced_application");
            if (adv != null) {
                advIds.add(adv);
            }
        }
        Map<Long, String> dsNames = datasourceNameLookup.namesOf(dsIds);
        Map<Long, String> advNames = trainingRepository.assistantNames(advIds);
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Long ds = Rows.lngOrNull(row, "datasource");
            Long adv = Rows.lngOrNull(row, "advanced_application");
            result.add(Rows.of(
                    "id", String.valueOf(Rows.lng(row, "id", 0L)),
                    "oid", String.valueOf(Rows.lng(row, "oid", 0L)),
                    "datasource", ds,
                    "datasource_name", ds == null ? null : dsNames.get(ds),
                    "question", Rows.str(row, "question"),
                    "create_time", Rows.lng(row, "create_time", 0L),
                    "description", Rows.str(row, "description"),
                    "enabled", Rows.bool(row, "enabled", true),
                    "advanced_application", adv == null ? null : String.valueOf(adv),
                    "advanced_application_name", adv == null ? null : advNames.get(adv)));
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 写操作
    // ------------------------------------------------------------------

    /** PUT /system/data-training（create_or_update，对齐 SQLBot create_or_update）。 */
    @Transactional
    @AuditLog(module = AuditModule.DATA_TRAINING, operation = AuditOperationType.CREATE_OR_UPDATE)
    public long createOrUpdate(Map<String, Object> body) {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        String question = requiredText(body, "question");
        String description = requiredText(body, "description");
        Long datasource = Rows.lngOrNull(body, "datasource");
        Long advancedApplication = Rows.lngOrNull(body, "advanced_application");
        boolean enabled = Rows.get(body, "enabled") == null ? true : Rows.bool(body, "enabled", true);
        if (datasource == null && advancedApplication == null) {
            throw new BadRequestException(messageResolver.get("i18n_data_training.datasource_cannot_be_none"));
        }
        requireDatasourceInWorkspace(oid, datasource);
        Long id = Rows.lngOrNull(body, "id");
        if (id != null) {
            return update(oid, id, question, description, datasource, advancedApplication, enabled);
        }
        if (trainingRepository.duplicateExists(oid, question, datasource, advancedApplication, null)) {
            throw new BadRequestException(messageResolver.get("i18n_data_training.exists_in_db"));
        }
        long newId = trainingRepository.insert(oid, datasource, question, description, enabled,
                advancedApplication, System.currentTimeMillis());
        if (trainingRecallService != null) {
            trainingRecallService.saveEmbeddings(java.util.Collections.singletonList(newId));
        }
        return newId;
    }

    private long update(long oid, long id, String question, String description, Long datasource,
                        Long advancedApplication, boolean enabled) {
        if (!trainingRepository.exists(oid, id)) {
            throw new BadRequestException(messageResolver.get("i18n_data_training.data_training_not_exists"));
        }
        if (trainingRepository.duplicateExists(oid, question, datasource, advancedApplication, id)) {
            throw new BadRequestException(messageResolver.get("i18n_data_training.exists_in_db"));
        }
        trainingRepository.update(id, datasource, question, description, enabled, advancedApplication);
        if (trainingRecallService != null) {
            trainingRecallService.saveEmbeddings(java.util.Collections.singletonList(id));
        }
        return id;
    }

    /** DELETE /system/data-training（body 为 id 数组）。 */
    @Transactional
    @AuditLog(module = AuditModule.DATA_TRAINING, operation = AuditOperationType.DELETE)
    public void delete(List<Long> ids) {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        trainingRepository.deleteByIds(oid, ids);
        // 业务行删除后同步清理在线向量，避免 Qdrant 里留下孤儿 point
        trainingRecallService.deleteEmbeddings(ids);
    }

    /** GET /system/data-training/{id}/enable/{enabled}。 */
    @Transactional
    @AuditLog(module = AuditModule.DATA_TRAINING, operation = AuditOperationType.UPDATE)
    public void enable(long id, boolean enabled) {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        if (!trainingRepository.exists(oid, id)) {
            throw new BadRequestException(messageResolver.get("i18n_data_training.data_training_not_exists"));
        }
        trainingRepository.updateEnabled(id, enabled);
    }

    // ------------------------------------------------------------------
    // 导出 / 模板 / 导入
    // ------------------------------------------------------------------

    /** GET /system/data-training/export（xlsx 流）。 */
    @AuditLog(module = AuditModule.DATA_TRAINING, operation = AuditOperationType.EXPORT)
    public void export(HttpServletResponse response, String question, List<Long> dsList, List<Long> advList)
            throws IOException {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        List<Map<String, Object>> rows = trainingRepository.all(oid, question, dsList, advList);
        List<Map<String, Object>> results = toResults(rows);
        List<ExcelUtils.Column> columns = trainingExportColumns();
        writeExcel(response, "data_training.xlsx", columns, results);
    }

    /** GET /system/data-training/template（含示例行的导入模板）。 */
    public void template(HttpServletResponse response) throws IOException {
        List<ExcelUtils.Column> columns = trainingExportColumns();
        List<Map<String, Object>> example = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("question", messageResolver.get("export.training.question.example"));
        row.put("description", "SELECT id FROM TEST");
        row.put("datasource_name", messageResolver.get("export.datasource.example"));
        row.put("advanced_application_name", messageResolver.get("export.advanced.application.example"));
        example.add(row);
        writeExcel(response, "data_training_template.xlsx", columns, example);
    }

    /** A6: 导出/模板列头走 i18n（此前硬编码中文）。 */
    private List<ExcelUtils.Column> trainingExportColumns() {
        List<ExcelUtils.Column> columns = new ArrayList<>();
        columns.add(new ExcelUtils.Column(messageResolver.get("export.training.question"), "question"));
        columns.add(new ExcelUtils.Column(messageResolver.get("export.training.sql"), "description"));
        columns.add(new ExcelUtils.Column(messageResolver.get("export.datasource.names"), "datasource_name"));
        columns.add(new ExcelUtils.Column(messageResolver.get("export.advanced.application"), "advanced_application_name"));
        return columns;
    }

    /**
     * POST /system/data-training/uploadExcel（对齐 SQLBot upload_excel）：
     * 读取 问题/描述/数据源名称/高级应用名称 四列，逐行校验后批量入库；
     * 失败行生成 _error.xlsx 回执（经 /system/download-fail-info 下载）。
     */
    @Transactional
    @AuditLog(module = AuditModule.DATA_TRAINING, operation = AuditOperationType.IMPORT)
    public Map<String, Object> uploadExcel(byte[] content, String filename) throws IOException {
        currentUserService.requireWsAdmin();
        long oid = currentUserService.oidOf(currentUserService.currentUser());
        String lower = filename == null ? "" : filename.toLowerCase();
        boolean allowed = false;
        for (String ext : ALLOWED_EXTENSIONS) {
            if (lower.endsWith("." + ext)) {
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            throw new BadRequestException(messageResolver.get("ds.only.xlsx"));
        }
        List<String[]> rows = ExcelUtils.readRows(new ByteArrayInputStream(content));
        // 首行为表头；数据行取 问题/描述/数据源名称/高级应用名称 四列（对齐 SQLBot use_cols = [0,1,2,3]）
        List<Map<String, Object>> failed = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        int successCount = 0;
        int duplicateCount = 0;
        int originalCount = 0;
        // §2.6：批量导入末尾统一补算向量（对齐 SQLBot data_training.py:407-409 的批量 embedding）。
        // 此前逐行只 insert 不写向量，导入的示例在下次启动 backfill 前对向量召回不可见。
        List<Long> importedIds = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            String[] values = rows.get(i);
            originalCount++;
            List<String> errors = new ArrayList<>();
            String question = cell(values, 0);
            String description = cell(values, 1);
            String datasourceName = cell(values, 2);
            String advancedApplicationName = cell(values, 3);
            String uniqueKey = (question + "|" + datasourceName + "|" + advancedApplicationName).toLowerCase();
            if (seen.contains(uniqueKey)) {
                duplicateCount++;
                continue;
            }
            seen.add(uniqueKey);
            if (question.isEmpty()) {
                errors.add(messageResolver.get("i18n_data_training.question_cannot_be_empty"));
            }
            if (description.isEmpty()) {
                errors.add(messageResolver.get("i18n_data_training.description_cannot_be_empty"));
            }
            Long datasource = null;
            Long advancedApplication = null;
            if (!datasourceName.isEmpty()) {
                datasource = datasourceNameLookup.idByName(datasourceName, oid);
                if (datasource == null) {
                    errors.add(messageResolver.get("i18n_data_training.datasource_name_not_found",
                            Maps.of("name", datasourceName)));
                }
            }
            if (!advancedApplicationName.isEmpty()) {
                advancedApplication = resolveAssistantByName(oid, advancedApplicationName);
                if (advancedApplication == null) {
                    errors.add(messageResolver.get("i18n_data_training.advanced_application_name_not_found",
                            Maps.of("name", advancedApplicationName)));
                }
            }
            if (datasource == null && advancedApplication == null) {
                errors.add(messageResolver.get("i18n_data_training.datasource_assistant_cannot_be_none"));
            }
            if (!errors.isEmpty()) {
                failed.add(importFailed(question, description, datasourceName, advancedApplicationName, errors));
                continue;
            }
            try {
                if (trainingRepository.duplicateExists(oid, question, datasource, advancedApplication, null)) {
                    throw new BadRequestException(messageResolver.get("i18n_data_training.exists_in_db"));
                }
                long newId = trainingRepository.insert(oid, datasource, question, description, true,
                        advancedApplication, System.currentTimeMillis());
                importedIds.add(newId);
                successCount++;
            } catch (Exception e) {
                List<String> single = new ArrayList<>();
                single.add(e.getMessage() == null ? e.toString() : e.getMessage());
                failed.add(importFailed(question, description, datasourceName, advancedApplicationName, single));
            }
        }
        // §2.6：导入成功后统一补算向量，使导入的示例立刻可被向量召回（而非等下次启动 backfill）
        if (trainingRecallService != null && !importedIds.isEmpty()) {
            try {
                trainingRecallService.saveEmbeddings(importedIds);
            } catch (Exception e) {
                log.warn("导入后向量补算失败（存量为空，可等待启动回填）: {}", e.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success_count", successCount);
        result.put("failed_count", failed.size());
        result.put("duplicate_count", duplicateCount);
        result.put("original_count", originalCount);
        result.put("error_excel_filename", failed.isEmpty() ? null
                : writeErrorExcel(filename, failed));
        return result;
    }

    /**
     * A21：训练示例的数据源必须属于当前工作空间；跨空间数据源直接拒绝，
     * 避免示例 SQL 在其他空间的数据源上被召回执行。
     */
    private void requireDatasourceInWorkspace(long oid, Long datasource) {
        if (datasource == null) {
            return;
        }
        List<Long> invalid = datasourceNameLookup.idsNotInWorkspace(
                java.util.Collections.singletonList(datasource), oid);
        if (invalid.isEmpty()) {
            return;
        }
        String name = datasourceNameLookup.namesOf(invalid).get(datasource);
        throw new BadRequestException(messageResolver.get("i18n_datasource.not_in_workspace",
                Maps.of("name", name == null ? String.valueOf(datasource) : name)));
    }

    private Long resolveAssistantByName(long oid, String name) {
        List<Map<String, Object>> rows = trainingRepository.findAssistantsByName(oid, name);
        if (rows.isEmpty()) {
            return null;
        }
        return Rows.lngOrNull(rows.get(0), "id");
    }

    private Map<String, Object> importFailed(String question, String description, String datasourceName,
                                             String advancedApplicationName, List<String> errors) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("question", question);
        row.put("description", description);
        row.put("datasource_name", datasourceName);
        row.put("advanced_application_name", advancedApplicationName);
        row.put("errors", String.join("; ", errors));
        return row;
    }

    /** 失败明细回执：<原文件名>_<随机后缀>_error.xlsx（对齐 SQLBot 命名约定）。 */
    private String writeErrorExcel(String originalFilename, List<Map<String, Object>> failed) throws IOException {
        String safeName = new File(originalFilename == null ? "import.xlsx" : originalFilename).getName();
        int dot = safeName.lastIndexOf('.');
        String root = dot > 0 ? safeName.substring(0, dot) : safeName;
        // owner-scoped 命名（对齐 SQLBot save_error_report：报告归属 user+workspace）：
        // 下载接口据此校验归属，防止用户猜测文件名越权下载他人回执。
        String owner = ErrorReportFilenames.ownerSuffix(currentUserService);
        String base = root + "_" + owner + "_" + UUID.randomUUID().toString().substring(0, 10);
        String errorFilename = base + "_error.xlsx";
        List<ExcelUtils.Column> columns = new ArrayList<>();
        columns.add(new ExcelUtils.Column("问题描述", "question"));
        columns.add(new ExcelUtils.Column("示例 SQL", "description"));
        columns.add(new ExcelUtils.Column("生效数据源", "datasource_name"));
        columns.add(new ExcelUtils.Column("高级应用", "advanced_application_name"));
        columns.add(new ExcelUtils.Column("错误信息", "errors"));
        byte[] bytes = excelBytes(columns, failed);
        // 集群：错误明细落共享文件存储，使下载请求落到任意实例都能取到
        if (fileStorage != null && fileStorage.enabled()) {
            fileStorage.save(bytes, errorFilename, "excel",
                    com.xiongx9527.askdata.common.storage.AskdataFileStorage.contentTypeOf(errorFilename));
            return errorFilename;
        }
        writeExcelFile(new File(excelPath, errorFilename), columns, failed);
        return errorFilename;
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private static String cell(String[] values, int index) {
        if (index >= values.length || values[index] == null) {
            return "";
        }
        return values[index].trim();
    }

    private String requiredText(Map<String, Object> body, String key) {
        String value = Rows.str(body, key);
        if (value == null || value.trim().isEmpty()) {
            throw new BadRequestException(messageResolver.get("i18n_miss_args", Maps.of("key", key)));
        }
        return value.trim();
    }

    private static List<String> strIds(List<Long> ids) {
        List<String> result = new ArrayList<>();
        if (ids != null) {
            for (Long id : ids) {
                result.add(String.valueOf(id));
            }
        }
        return result;
    }

    private void writeExcel(HttpServletResponse response, String filename, List<ExcelUtils.Column> columns,
                            List<Map<String, Object>> rows) throws IOException {
        byte[] bytes = excelBytes(columns, rows);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        try (OutputStream out = response.getOutputStream()) {
            out.write(bytes);
            out.flush();
        }
    }

    private void writeExcelFile(File target, List<ExcelUtils.Column> columns, List<Map<String, Object>> rows)
            throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create excel directory: " + parent);
        }
        byte[] bytes = excelBytes(columns, rows);
        try (OutputStream out = new java.io.FileOutputStream(target)) {
            out.write(bytes);
            out.flush();
        }
    }

    private byte[] excelBytes(List<ExcelUtils.Column> columns, List<Map<String, Object>> rows) throws IOException {
        List<ExcelUtils.MapStringArray> adapted = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            adapted.add(key -> {
                Object value = row.get(key);
                return value == null ? null : String.valueOf(value);
            });
        }
        return ExcelUtils.writeXlsx(columns, adapted);
    }
}
