package com.github.obhen233.type.errorcode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 错误码查表工具（P29）：按数值码 / SQLSTATE 反查 {@link ErrorCode}，校验数值码唯一。
 */
public final class ErrorCodes {

    private static final Map<Integer, ErrorCode> BY_CODE;
    private static final Map<String, ErrorCode> BY_SQLSTATE;

    static {
        Map<Integer, ErrorCode> byCode = new LinkedHashMap<>();
        Map<String, ErrorCode> byState = new LinkedHashMap<>();
        for (ErrorCode e : ErrorCode.values()) {
            if (byCode.put(e.code(), e) != null) {
                throw new IllegalStateException("duplicate error code: " + e.code());
            }
            // 同一 SQLSTATE 可能有多个码（如 42000），取首个（声明序）为规范映射
            byState.putIfAbsent(e.sqlstate().toUpperCase(Locale.ROOT), e);
        }
        BY_CODE = Collections.unmodifiableMap(byCode);
        BY_SQLSTATE = Collections.unmodifiableMap(byState);
    }

    private ErrorCodes() {
    }

    /** 按数值码反查；未找到返回 null。 */
    public static ErrorCode byCode(int code) {
        return BY_CODE.get(code);
    }

    /** 按 SQLSTATE 反查（大小写不敏感）；未找到返回 null。 */
    public static ErrorCode bySqlstate(String sqlstate) {
        return sqlstate == null ? null : BY_SQLSTATE.get(sqlstate.toUpperCase(Locale.ROOT));
    }

    /** 全部枚举（按声明序，即 code 升序）。 */
    public static Iterable<ErrorCode> values() {
        return java.util.Arrays.asList(ErrorCode.values());
    }

    /**
     * 由抛出的异常解析数值错误码（P29）：解析异常/执行异常携带自身码；锁超时/提交冲突
     * 映射专码；其余运行时异常 → {@link ErrorCode#INTERNAL_ERROR}。各出口统一调用。
     */
    public static int resolve(Throwable t) {
        if (t instanceof com.github.obhen233.sql.SqlParseException) {
            return ((com.github.obhen233.sql.SqlParseException) t).getErrorCode();
        }
        if (t instanceof com.github.obhen233.exec.SqlExecException) {
            return ((com.github.obhen233.exec.SqlExecException) t).getErrorCode();
        }
        if (t instanceof com.github.obhen233.txn.LockTimeoutException) {
            return ErrorCode.LOCK_TIMEOUT.code();
        }
        if (t instanceof com.github.obhen233.txn.CommitConflictException) {
            return ErrorCode.COMMIT_CONFLICT.code();
        }
        return ErrorCode.INTERNAL_ERROR.code();
    }
}
