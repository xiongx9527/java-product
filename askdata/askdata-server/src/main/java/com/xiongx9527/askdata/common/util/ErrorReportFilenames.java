package com.xiongx9527.askdata.common.util;

import com.xiongx9527.askdata.system.service.CurrentUserService;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 导入失败明细回执（{@code *_error.xlsx}）的 owner-scoped 文件名工具。
 *
 * <p>对齐 SQLBot {@code common/core/file.py#save_error_report/open_error_report}：
 * 回执归属生成它的用户与工作空间。文件名内嵌 {@code _u<uid>_w<oid>_} 标记，
 * 下载时由 {@code /system/download-fail-info} 解析并与当前用户比对，
 * 防止用户猜测文件名越权下载他人回执。随机后缀仍保留，避免枚举。</p>
 */
public final class ErrorReportFilenames {

    /** 兼容旧回执（无 owner 标记）：此类回执不校验归属，保持向后兼容。 */
    private static final Pattern OWNER = Pattern.compile("_u(\\d+)_w(\\d+)_(\\w+)_error\\.xlsx$");

    private ErrorReportFilenames() {
    }

    /** 生成 owner 后缀（如 {@code u1_w2}）。 */
    public static String ownerSuffix(CurrentUserService currentUserService) {
        Map<String, Object> user = currentUserService.currentUser();
        long uid = currentUserService.uid();
        long oid = currentUserService.oidOf(user);
        return "u" + uid + "_w" + oid;
    }

    /**
     * 校验文件名归属：带 owner 标记的必须与当前用户/工作空间一致；
     * 无标记的旧回执放行（兼容历史数据）。
     */
    public static boolean belongsToCurrentUser(String filename, CurrentUserService currentUserService) {
        if (filename == null) {
            return false;
        }
        Matcher m = OWNER.matcher(filename);
        if (!m.find()) {
            return true; // 旧格式回执，无 owner 标记：兼容
        }
        Map<String, Object> user = currentUserService.currentUser();
        long expectedUid = currentUserService.uid();
        long expectedOid = currentUserService.oidOf(user);
        try {
            return Long.parseLong(m.group(1)) == expectedUid && Long.parseLong(m.group(2)) == expectedOid;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
