package com.github.obhen233.exec;

import com.github.obhen233.auth.system.User;
import com.github.obhen233.sql.ast.Expression;
import com.github.obhen233.sql.ast.FuncCallExpr;
import com.github.obhen233.sql.ast.StarExpr;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 标量函数注册表（P31，以 MySQL 为基扩展）：{@code String → 实现} 映射，
 * 支持运行期 {@link #register}（为 P21 UDF 打地基）。
 * <p>
 * 函数族：
 * <ul>
 *   <li>字符串：LENGTH/CHAR_LENGTH/CONCAT/CONCAT_WS/SUBSTRING/LOWER/UPPER/TRIM/LTRIM/RTRIM/
 *       LPAD/RPAD/REPLACE/REVERSE/REPEAT/LOCATE/LEFT/RIGHT/ASCII/CHAR</li>
 *   <li>数值：ABS/CEIL/FLOOR/ROUND/TRUNCATE/MOD/POWER/SQRT/RAND/SIGN/GREATEST/LEAST</li>
 *   <li>日期时间（VARCHAR 时间表示）：NOW/CURDATE/CURTIME/YEAR/MONTH/DAY/HOUR/MINUTE/SECOND/
 *       DATEDIFF/DATE_FORMAT/STR_TO_DATE</li>
 *   <li>逻辑/流程：IF/IFNULL/NULLIF/COALESCE</li>
 *   <li>会话/序列：NEXTVAL/CURRVAL/LAST_INSERT_ID（经 {@link ExecContext}）</li>
 * </ul>
 * 未知函数抛 {@link SqlExecException}。聚合函数（COUNT/SUM/AVG/MIN/MAX）不在此处。
 */
public final class FunctionRegistry {

    /** 标量函数接口：给定函数调用与求值元组，返回规范化值。 */
    public interface ScalarFunction {
        Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases);
    }

    private static final Map<String, ScalarFunction> FUNCTIONS = new HashMap<>();

    private FunctionRegistry() {
    }

    static {
        // ==================== 字符串 ====================
        register1("LENGTH", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : (long) lengthOf(v);
            }
        });
        register1("CHAR_LENGTH", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : (long) String.valueOf(v).length();
            }
        });
        register("CONCAT", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                StringBuilder sb = new StringBuilder();
                for (Expression a : args) {
                    Object v = ExprEvaluator.eval(a, tuple, aliases);
                    if (v == null) {
                        return null; // MySQL：CONCAT 遇 NULL → NULL
                    }
                    sb.append(Values.display(v));
                }
                return sb.toString();
            }
        });
        register("CONCAT_WS", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                if (args.isEmpty()) {
                    throw new SqlExecException("CONCAT_WS requires a separator");
                }
                Object sep = ExprEvaluator.eval(args.get(0), tuple, aliases);
                if (sep == null) {
                    return null;
                }
                StringBuilder sb = new StringBuilder();
                boolean first = true;
                for (int i = 1; i < args.size(); i++) {
                    Object v = ExprEvaluator.eval(args.get(i), tuple, aliases);
                    if (v == null) {
                        continue; // MySQL：CONCAT_WS 跳过 NULL
                    }
                    if (!first) {
                        sb.append(Values.display(sep));
                    }
                    sb.append(Values.display(v));
                    first = false;
                }
                return sb.toString();
            }
        });
        register("SUBSTRING", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                if (args.size() < 2 || args.size() > 3) {
                    throw new SqlExecException("SUBSTRING expects 2 or 3 arguments");
                }
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                if (s == null) {
                    return null;
                }
                String str = String.valueOf(s);
                long pos = toLong(arg(args, 1, tuple, aliases), "SUBSTRING position");
                int start = (int) (pos > 0 ? pos - 1 : str.length() + pos); // 1 基；负从尾部
                if (start < 0) {
                    start = 0;
                }
                if (args.size() == 3) {
                    long len = toLong(arg(args, 2, tuple, aliases), "SUBSTRING length");
                    int end = (int) Math.min(str.length(), (long) start + Math.max(0, len));
                    return start >= str.length() ? "" : str.substring(start, end);
                }
                return start >= str.length() ? "" : str.substring(start);
            }
        });
        register1("UPPER", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : String.valueOf(v).toUpperCase(Locale.ROOT);
            }
        });
        register1("LOWER", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : String.valueOf(v).toLowerCase(Locale.ROOT);
            }
        });
        register1("TRIM", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : String.valueOf(v).trim();
            }
        });
        register1("LTRIM", new ArgFn() {
            @Override
            public Object apply(Object v) {
                if (v == null) {
                    return null;
                }
                String s = String.valueOf(v);
                int i = 0;
                while (i < s.length() && s.charAt(i) == ' ') {
                    i++;
                }
                return s.substring(i);
            }
        });
        register1("RTRIM", new ArgFn() {
            @Override
            public Object apply(Object v) {
                if (v == null) {
                    return null;
                }
                String s = String.valueOf(v);
                int i = s.length();
                while (i > 0 && s.charAt(i - 1) == ' ') {
                    i--;
                }
                return s.substring(0, i);
            }
        });
        register("LPAD", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "LPAD", 3);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object n = ExprEvaluator.eval(args.get(1), tuple, aliases);
                Object p = ExprEvaluator.eval(args.get(2), tuple, aliases);
                if (s == null || n == null || p == null) {
                    return null;
                }
                return pad(String.valueOf(s), toLong(n, "LPAD length"), String.valueOf(p), true);
            }
        });
        register("RPAD", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "RPAD", 3);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object n = ExprEvaluator.eval(args.get(1), tuple, aliases);
                Object p = ExprEvaluator.eval(args.get(2), tuple, aliases);
                if (s == null || n == null || p == null) {
                    return null;
                }
                return pad(String.valueOf(s), toLong(n, "RPAD length"), String.valueOf(p), false);
            }
        });
        register("REPLACE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "REPLACE", 3);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object f = ExprEvaluator.eval(args.get(1), tuple, aliases);
                Object r = ExprEvaluator.eval(args.get(2), tuple, aliases);
                if (s == null || f == null || r == null) {
                    return null;
                }
                return String.valueOf(s).replace(String.valueOf(f), String.valueOf(r));
            }
        });
        register1("REVERSE", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : new StringBuilder(String.valueOf(v)).reverse().toString();
            }
        });
        register("REPEAT", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "REPEAT", 2);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object n = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (s == null || n == null) {
                    return null;
                }
                long count = toLong(n, "REPEAT count");
                if (count <= 0) {
                    return "";
                }
                StringBuilder sb = new StringBuilder();
                for (long i = 0; i < count && sb.length() + String.valueOf(s).length() <= Integer.MAX_VALUE; i++) {
                    sb.append(s);
                }
                return sb.toString();
            }
        });
        register("LOCATE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                if (args.size() < 2 || args.size() > 3) {
                    throw new SqlExecException("LOCATE expects 2 or 3 arguments");
                }
                Object sub = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object str = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (sub == null || str == null) {
                    return null;
                }
                String needle = String.valueOf(sub);
                String hay = String.valueOf(str);
                int from = 0;
                if (args.size() == 3) {
                    from = (int) toLong(arg(args, 2, tuple, aliases), "LOCATE start");
                    from = Math.max(0, from - 1); // 1 基
                }
                int idx = hay.indexOf(needle, from);
                return (long) (idx < 0 ? 0 : idx + 1);
            }
        });
        register("LEFT", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "LEFT", 2);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object n = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (s == null || n == null) {
                    return null;
                }
                String str = String.valueOf(s);
                long len = Math.max(0, toLong(n, "LEFT length"));
                return str.substring(0, (int) Math.min(str.length(), len));
            }
        });
        register("RIGHT", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "RIGHT", 2);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object n = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (s == null || n == null) {
                    return null;
                }
                String str = String.valueOf(s);
                long len = Math.max(0, toLong(n, "RIGHT length"));
                return str.substring((int) Math.max(0, str.length() - len));
            }
        });
        register1("ASCII", new ArgFn() {
            @Override
            public Object apply(Object v) {
                if (v == null || String.valueOf(v).isEmpty()) {
                    return v == null ? null : 0L;
                }
                return (long) String.valueOf(v).charAt(0);
            }
        });
        register("CHAR", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                StringBuilder sb = new StringBuilder();
                for (Expression a : args) {
                    Object v = ExprEvaluator.eval(a, tuple, aliases);
                    if (v == null) {
                        continue;
                    }
                    sb.append((char) toLong(v, "CHAR code"));
                }
                return sb.toString();
            }
        });

        // ==================== 数值 ====================
        register1("ABS", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : Values.abs(v);
            }
        });
        register1("CEIL", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : (long) Math.ceil(Values.toDouble(v));
            }
        });
        register1("FLOOR", new ArgFn() {
            @Override
            public Object apply(Object v) {
                return v == null ? null : (long) Math.floor(Values.toDouble(v));
            }
        });
        register("ROUND", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                if (args.size() < 1 || args.size() > 2) {
                    throw new SqlExecException("ROUND expects 1 or 2 arguments");
                }
                Object v = ExprEvaluator.eval(args.get(0), tuple, aliases);
                if (v == null) {
                    return null;
                }
                if (args.size() == 2) {
                    long decimals = toLong(arg(args, 1, tuple, aliases), "ROUND decimals");
                    double scale = Math.pow(10, decimals);
                    return (double) Math.round(Values.toDouble(v) * scale) / scale;
                }
                return Values.round(v);
            }
        });
        register("TRUNCATE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "TRUNCATE", 2);
                Object v = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object d = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (v == null || d == null) {
                    return null;
                }
                long decimals = toLong(d, "TRUNCATE decimals");
                double scale = Math.pow(10, decimals);
                double x = Values.toDouble(v) * scale;
                // 向零截断：正数 floor、负数 ceil（对齐 MySQL TRUNCATE）
                double truncated = x >= 0 ? Math.floor(x) : Math.ceil(x);
                return truncated / scale;
            }
        });
        register("MOD", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "MOD", 2);
                Object a = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object b = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (a == null || b == null) {
                    return null;
                }
                if (a instanceof Double || b instanceof Double) {
                    double y = Values.toDouble(b);
                    if (y == 0) {
                        return null;
                    }
                    return Values.toDouble(a) % y;
                }
                long y = ((Number) b).longValue();
                if (y == 0) {
                    return null;
                }
                return ((Number) a).longValue() % y;
            }
        });
        register("POWER", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "POWER", 2);
                Object a = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object b = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (a == null || b == null) {
                    return null;
                }
                return Math.pow(Values.toDouble(a), Values.toDouble(b));
            }
        });
        register1("SQRT", new ArgFn() {
            @Override
            public Object apply(Object v) {
                if (v == null) {
                    return null;
                }
                double x = Values.toDouble(v);
                return x < 0 ? null : Math.sqrt(x);
            }
        });
        register("RAND", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                if (args.size() > 1) {
                    throw new SqlExecException("RAND expects 0 or 1 argument(s)");
                }
                if (args.size() == 1) {
                    // 固定种子 → 确定性序列（测试用）
                    Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                    long seed = s == null ? 0L : ((Number) s).longValue();
                    java.util.Random r = new java.util.Random(seed);
                    return r.nextDouble();
                }
                return ThreadLocalRandom.current().nextDouble();
            }
        });
        register1("SIGN", new ArgFn() {
            @Override
            public Object apply(Object v) {
                if (v == null) {
                    return null;
                }
                double x = Values.toDouble(v);
                return (long) (x > 0 ? 1 : (x < 0 ? -1 : 0));
            }
        });
        register("GREATEST", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                return extreme(args, tuple, aliases, true);
            }
        });
        register("LEAST", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                return extreme(args, tuple, aliases, false);
            }
        });

        // ==================== 日期时间（VARCHAR 时间表示） ====================
        register("NOW", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "NOW", 0);
                return LocalDateTime.now().format(TS_FMT);
            }
        });
        register("CURDATE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "CURDATE", 0);
                return LocalDate.now().toString();
            }
        });
        register("CURTIME", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "CURTIME", 0);
                return LocalTime.now().format(TIME_FMT);
            }
        });
        register("YEAR", new DatePartFn(0, "YEAR"));
        register("MONTH", new DatePartFn(1, "MONTH"));
        register("DAY", new DatePartFn(2, "DAY"));
        register("HOUR", new DatePartFn(3, "HOUR"));
        register("MINUTE", new DatePartFn(4, "MINUTE"));
        register("SECOND", new DatePartFn(5, "SECOND"));
        register("DATEDIFF", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "DATEDIFF", 2);
                Object a = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object b = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (a == null || b == null) {
                    return null;
                }
                try {
                    return (long) LocalDate.parse(String.valueOf(a).substring(0, 10))
                            .toEpochDay() - LocalDate.parse(String.valueOf(b).substring(0, 10)).toEpochDay();
                } catch (RuntimeException e) {
                    throw new SqlExecException("invalid date in DATEDIFF: " + String.valueOf(a));
                }
            }
        });
        register("DATE_FORMAT", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "DATE_FORMAT", 2);
                Object d = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object fmt = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (d == null || fmt == null) {
                    return null;
                }
                return formatDate(String.valueOf(d), String.valueOf(fmt));
            }
        });
        register("STR_TO_DATE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "STR_TO_DATE", 2);
                Object s = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object fmt = ExprEvaluator.eval(args.get(1), tuple, aliases);
                if (s == null || fmt == null) {
                    return null;
                }
                String text = String.valueOf(s);
                DateTimeFormatter pf = toJavaPattern(String.valueOf(fmt));
                try {
                    return LocalDateTime.parse(text, pf).format(TS_FMT);
                } catch (java.time.format.DateTimeParseException dateOnly) {
                    try {
                        return LocalDate.parse(text, pf).atStartOfDay().format(TS_FMT);
                    } catch (RuntimeException e) {
                        throw new SqlExecException("cannot parse '" + text
                                + "' with format '" + String.valueOf(fmt) + "'");
                    }
                }
            }
        });

        // ==================== 逻辑 / 流程 ====================
        register("IF", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "IF", 3);
                Object c = ExprEvaluator.eval(args.get(0), tuple, aliases);
                return Values.truthy(c) ? ExprEvaluator.eval(args.get(1), tuple, aliases)
                        : ExprEvaluator.eval(args.get(2), tuple, aliases);
            }
        });
        register("IFNULL", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "IFNULL", 2);
                Object a = ExprEvaluator.eval(args.get(0), tuple, aliases);
                return a != null ? a : ExprEvaluator.eval(args.get(1), tuple, aliases);
            }
        });
        register("NULLIF", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "NULLIF", 2);
                Object a = ExprEvaluator.eval(args.get(0), tuple, aliases);
                Object b = ExprEvaluator.eval(args.get(1), tuple, aliases);
                return Values.equals(a, b) ? null : a;
            }
        });
        register("COALESCE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                for (Expression a : args) {
                    Object v = ExprEvaluator.eval(a, tuple, aliases);
                    if (v != null) {
                        return v;
                    }
                }
                return null;
            }
        });

        // ==================== 会话 / 序列 ====================
        register("NEXTVAL", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "NEXTVAL", 1);
                Object v = ExprEvaluator.eval(args.get(0), tuple, aliases);
                return v == null ? null : session().nextValue(String.valueOf(v));
            }
        });
        register("CURRVAL", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "CURRVAL", 1);
                Object v = ExprEvaluator.eval(args.get(0), tuple, aliases);
                return v == null ? null : session().currval(String.valueOf(v));
            }
        });
        register("LAST_INSERT_ID", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                if (args.size() > 1) {
                    throw new SqlExecException("LAST_INSERT_ID expects 0 or 1 argument(s)");
                }
                if (args.size() == 1) {
                    Object v = ExprEvaluator.eval(args.get(0), tuple, aliases);
                    long id = v == null ? 0L : ((Number) v).longValue();
                    session().setLastInsertId(id);
                    return id;
                }
                return session().lastInsertId();
            }
        });
        register("DATABASE", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "DATABASE", 0);
                // P28：返回当前库名（USE 会话态）；null/空 = 默认根库
                return session().session().currentDatabase();
            }
        });
        // SCHEMA() 是 DATABASE() 的别名（MySQL 兼容）
        register("SCHEMA", FUNCTIONS.get("DATABASE"));
        register("CURRENT_USER", new ScalarFunction() {
            @Override
            public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
                require(args, "CURRENT_USER", 0);
                // P28：返回当前账号 'user'@'host'（主机为账号允许模式；匿名返回 null）
                User u = session().session().user();
                return u == null ? null : u.name() + "@" + u.host();
            }
        });
    }

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss");

    // ==================== 注册 ====================

    /** 注册标量函数（大写不敏感；重复注册覆盖）。P21 UDF 可调用。 */
    public static void register(String name, ScalarFunction fn) {
        if (name == null || fn == null) {
            throw new IllegalArgumentException("function name and impl must be non-null");
        }
        FUNCTIONS.put(name.toUpperCase(Locale.ROOT), fn);
    }

    /** 查表（未注册返回 null）。 */
    public static ScalarFunction lookup(String upperName) {
        return FUNCTIONS.get(upperName);
    }

    /** 注销已注册函数（P21 DROP FUNCTION）；未注册静默。注意：勿对内置函数误调用。 */
    public static void unregister(String name) {
        FUNCTIONS.remove(name.toUpperCase(Locale.ROOT));
    }

    /** 已注册函数名集合（大写）。 */
    public static Set<String> names() {
        return new HashSet<>(FUNCTIONS.keySet());
    }

    /** 求值入口：未知函数抛 SqlExecException。 */
    public static Object eval(FuncCallExpr f, Tuple tuple, Map<String, Expression> aliases) {
        String name = f.name().toUpperCase(Locale.ROOT);
        ScalarFunction fn = FUNCTIONS.get(name);
        if (fn == null) {
            throw new SqlExecException(com.github.obhen233.type.errorcode.ErrorCode.FUNCTION_NOT_FOUND,
                    "unknown function: " + name);
        }
        return fn.eval(f.args(), tuple, aliases);
    }

    // ==================== 工具 ====================

    private static ExecContext session() {
        ExecContext ctx = ExecContext.current();
        if (ctx == null) {
            throw new SqlExecException("session context not bound");
        }
        return ctx;
    }

    private static Object arg(List<Expression> args, int i, Tuple tuple,
                              Map<String, Expression> aliases) {
        Expression a = args.get(i);
        if (a instanceof StarExpr) {
            throw new SqlExecException("'*' is not allowed in scalar function arguments");
        }
        return ExprEvaluator.eval(a, tuple, aliases);
    }

    private static void require(List<Expression> args, String name, int n) {
        if (args.size() != n) {
            throw new SqlExecException(name + " expects " + n + " argument(s), got " + args.size());
        }
    }

    private static long toLong(Object v, String what) {
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v == null) {
            throw new SqlExecException(what + " must be non-null");
        }
        return (long) Double.parseDouble(String.valueOf(v).trim());
    }

    private static int lengthOf(Object v) {
        if (v instanceof byte[]) {
            return ((byte[]) v).length;
        }
        return String.valueOf(v).length();
    }

    private static String pad(String s, long len, String pad, boolean left) {
        int n = (int) len;
        if (n <= s.length()) {
            return s.substring(0, n); // MySQL：目标长度不足时截断
        }
        if (pad.isEmpty()) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        while (sb.length() < n - s.length()) {
            sb.append(pad);
        }
        String filler = sb.substring(0, n - s.length());
        return left ? filler + s : s + filler;
    }

    private static Object extreme(List<Expression> args, Tuple tuple,
                                  Map<String, Expression> aliases, boolean greatest) {
        if (args.isEmpty()) {
            throw new SqlExecException((greatest ? "GREATEST" : "LEAST") + " requires at least one argument");
        }
        Object best = null;
        for (Expression a : args) {
            Object v = ExprEvaluator.eval(a, tuple, aliases);
            if (v == null) {
                continue;
            }
            if (best == null) {
                best = v;
            } else {
                int c = Values.compare(v, best);
                if ((greatest && c > 0) || (!greatest && c < 0)) {
                    best = v;
                }
            }
        }
        return best;
    }

    /** 日期时间分量提取：0=年 1=月 2=日 3=时 4=分 5=秒。 */
    private static final class DatePartFn implements ScalarFunction {
        private final int part;
        private final String name;

        DatePartFn(int part, String name) {
            this.part = part;
            this.name = name;
        }

        @Override
        public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
            require(args, name, 1);
            Object v = ExprEvaluator.eval(args.get(0), tuple, aliases);
            if (v == null) {
                return null;
            }
            try {
                String s = String.valueOf(v).trim();
                LocalDateTime dt;
                if (s.length() <= 10) {
                    dt = LocalDate.parse(s.substring(0, 10)).atStartOfDay();
                } else {
                    dt = LocalDateTime.parse(s.substring(0, 19).replace('T', ' '), TS_FMT);
                }
                switch (part) {
                    case 0:
                        return (long) dt.getYear();
                    case 1:
                        return (long) dt.getMonthValue();
                    case 2:
                        return (long) dt.getDayOfMonth();
                    case 3:
                        return (long) dt.getHour();
                    case 4:
                        return (long) dt.getMinute();
                    default:
                        return (long) dt.getSecond();
                }
            } catch (RuntimeException e) {
                throw new SqlExecException("invalid datetime in " + name + ": " + String.valueOf(v));
            }
        }
    }

    /** 单参函数适配器。 */
    private abstract static class ArgFn implements ScalarFunction {
        @Override
        public Object eval(List<Expression> args, Tuple tuple, Map<String, Expression> aliases) {
            if (args.size() != 1) {
                throw new SqlExecException("function expects 1 argument, got " + args.size());
            }
            return apply(ExprEvaluator.eval(args.get(0), tuple, aliases));
        }

        abstract Object apply(Object v);
    }

    private static void register1(String name, ArgFn fn) {
        register(name, fn);
    }

    // ==================== 日期格式化 ====================

    /** DATE_FORMAT：支持 %Y %m %d %H %i %s %e %M %D %W 等 MySQL 格式符。 */
    private static String formatDate(String d, String fmt) {
        try {
            String s = d.trim();
            LocalDateTime dt = s.length() <= 10
                    ? LocalDate.parse(s.substring(0, 10)).atStartOfDay()
                    : LocalDateTime.parse(s.substring(0, 19).replace('T', ' '), TS_FMT);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < fmt.length(); i++) {
                char c = fmt.charAt(i);
                if (c != '%') {
                    sb.append(c);
                    continue;
                }
                if (i + 1 >= fmt.length()) {
                    sb.append('%');
                    break;
                }
                char code = fmt.charAt(++i);
                switch (code) {
                    case 'Y':
                        sb.append(String.format(Locale.ROOT, "%04d", dt.getYear()));
                        break;
                    case 'y':
                        sb.append(String.format(Locale.ROOT, "%02d", dt.getYear() % 100));
                        break;
                    case 'm':
                        sb.append(String.format(Locale.ROOT, "%02d", dt.getMonthValue()));
                        break;
                    case 'M':
                        sb.append(dt.format(DateTimeFormatter.ofPattern("MMM", Locale.ENGLISH)));
                        break;
                    case 'd':
                        sb.append(String.format(Locale.ROOT, "%02d", dt.getDayOfMonth()));
                        break;
                    case 'e':
                        sb.append(dt.getDayOfMonth());
                        break;
                    case 'H':
                        sb.append(String.format(Locale.ROOT, "%02d", dt.getHour()));
                        break;
                    case 'i':
                        sb.append(String.format(Locale.ROOT, "%02d", dt.getMinute()));
                        break;
                    case 's':
                        sb.append(String.format(Locale.ROOT, "%02d", dt.getSecond()));
                        break;
                    default:
                        sb.append('%').append(code);
                }
            }
            return sb.toString();
        } catch (RuntimeException e) {
            throw new SqlExecException("invalid date in DATE_FORMAT: " + d);
        }
    }

    /** STR_TO_DATE：MySQL 格式符 → java.time 模式。 */
    private static DateTimeFormatter toJavaPattern(String fmt) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fmt.length(); i++) {
            char c = fmt.charAt(i);
            if (c != '%') {
                sb.append(c);
                continue;
            }
            if (i + 1 >= fmt.length()) {
                sb.append('%');
                break;
            }
            char code = fmt.charAt(++i);
            switch (code) {
                case 'Y':
                    sb.append("uuuu");
                    break;
                case 'y':
                    sb.append("uu");
                    break;
                case 'm':
                    sb.append("MM");
                    break;
                case 'd':
                    sb.append("dd");
                    break;
                case 'H':
                    sb.append("HH");
                    break;
                case 'i':
                    sb.append("mm");
                    break;
                case 's':
                    sb.append("ss");
                    break;
                default:
                    sb.append('%').append(code);
            }
        }
        return DateTimeFormatter.ofPattern(sb.toString());
    }
}
