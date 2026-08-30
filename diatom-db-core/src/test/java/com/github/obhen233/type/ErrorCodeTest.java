package com.github.obhen233.type;

import com.github.obhen233.common.ByteUtil;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.EngineRegistry;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.exec.Executor;
import com.github.obhen233.exec.SqlExecException;
import com.github.obhen233.net.Session;
import com.github.obhen233.net.protocol.ResultPacket;
import com.github.obhen233.net.protocol.WireCodec;
import com.github.obhen233.shell.Shell;
import com.github.obhen233.sql.SqlParseException;
import com.github.obhen233.txn.CommitConflictException;
import com.github.obhen233.txn.LockTimeoutException;
import com.github.obhen233.type.errorcode.ErrorCode;
import com.github.obhen233.type.errorcode.ErrorCodeTable;
import com.github.obhen233.type.errorcode.ErrorCodes;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P29 错误码体系测试：枚举完整性 / 异常携带码 / ErrorCodes.resolve / WireCodec ERROR 包
 * 码往返（含旧包兼容）/ Session / Shell / Web 出口。
 */
public class ErrorCodeTest {

    // ============ 枚举完整性 ============

    @Test
    public void enumIsUniqueAndComplete() {
        Set<Integer> codes = new HashSet<>();
        for (ErrorCode e : ErrorCode.values()) {
            assertTrue("code 必须唯一: " + e.code(), codes.add(e.code()));
            assertTrue("description 必须非空", !e.description().isEmpty());
            assertEquals("sqlstate 须 5 字符: " + e, 5, e.sqlstate().length());
            assertTrue("category 非 UNKNOWN", !"UNKNOWN".equals(e.category()));
            // 分类段 = code/1000
            switch (e.code() / 1000) {
                case 1: assertEquals("PARSE", e.category()); break;
                case 2: assertEquals("EXEC", e.category()); break;
                case 3: assertEquals("AUTH", e.category()); break;
                case 4: assertEquals("TXN", e.category()); break;
                case 5: assertEquals("STORAGE", e.category()); break;
                case 6: assertEquals("PROTOCOL", e.category()); break;
                default: fail("unexpected code range: " + e.code());
            }
        }
        assertTrue(ErrorCode.values().length >= 12);
    }

    @Test
    public void lookupTables() {
        assertEquals(ErrorCode.TABLE_NOT_FOUND, ErrorCodes.byCode(2002));
        assertEquals(ErrorCode.PARSE_ERROR, ErrorCodes.bySqlstate("42000"));
        assertNull(ErrorCodes.byCode(9999));
        assertNull(ErrorCodes.bySqlstate(null));
    }

    @Test
    public void descriptionTemplateFormats() {
        assertEquals("Table 't' doesn't exist", ErrorCode.TABLE_NOT_FOUND.format("t"));
        assertEquals(ErrorCode.TABLE_NOT_FOUND.description(), ErrorCode.TABLE_NOT_FOUND.format());
    }

    @Test
    public void errorCodeTableRows() {
        assertEquals(ErrorCode.values().length, ErrorCodeTable.rows().size());
        assertEquals(4, ErrorCodeTable.columns().size());
        for (Object[] row : ErrorCodeTable.rows()) {
            assertEquals(4, row.length);
            assertTrue(row[0] instanceof Long);
            assertNotNull(row[1]);
            assertNotNull(row[2]);
            assertNotNull(row[3]);
        }
    }

    // ============ 异常携带码 ============

    @Test
    public void exceptionsCarryDefaultCodes() {
        SqlParseException pe = new SqlParseException("bad", 1, 1);
        assertEquals(ErrorCode.PARSE_ERROR.code(), pe.getErrorCode());
        assertEquals(ErrorCode.PARSE_ERROR, pe.errorCode());

        SqlExecException ee = new SqlExecException("boom");
        assertEquals(ErrorCode.EXEC_ERROR.code(), ee.getErrorCode());
        assertEquals(ErrorCode.EXEC_ERROR, ee.errorCode());

        SqlExecException withCause = new SqlExecException("boom", new IllegalStateException());
        assertEquals(ErrorCode.EXEC_ERROR.code(), withCause.getErrorCode());
    }

    @Test
    public void exceptionsCarrySpecificCodes() {
        SqlExecException tnf = new SqlExecException(ErrorCode.TABLE_NOT_FOUND, "no such table: x");
        assertEquals(2002, tnf.getErrorCode());
        assertEquals("42S02", tnf.errorCode().sqlstate());

        SqlParseException pe = new SqlParseException(ErrorCode.PARSE_ERROR, "bad", 1, 1);
        assertEquals(1001, pe.getErrorCode());
    }

    @Test
    public void resolveMapsThrowables() {
        assertEquals(1001, ErrorCodes.resolve(new SqlParseException("bad", 1, 1)));
        assertEquals(2002, ErrorCodes.resolve(new SqlExecException(ErrorCode.TABLE_NOT_FOUND, "x")));
        assertEquals(2001, ErrorCodes.resolve(new SqlExecException("generic")));
        assertEquals(4001, ErrorCodes.resolve(new LockTimeoutException("lock timeout")));
        assertEquals(4003, ErrorCodes.resolve(new CommitConflictException("conflict")));
        assertEquals(5002, ErrorCodes.resolve(new IllegalStateException("internal")));
    }

    // ============ WireCodec ERROR 包 ============

    @Test
    public void errorPacketRoundTripsWithCode() {
        ResultPacket p = ResultPacket.error(3, 7, "permission denied", 3001);
        ResultPacket back = WireCodec.decodeResult(WireCodec.encodeResult(p));
        assertEquals(ResultPacket.Kind.ERROR, back.kind());
        assertEquals(3, back.errorLine());
        assertEquals(7, back.errorCol());
        assertEquals("permission denied", back.errorMessage());
        assertEquals(3001, back.errorCode());
    }

    @Test
    public void errorPacketOldFormatDecodesCodeZero() {
        // 旧格式（无尾部 code）：[kind=2][line][col][msgLen][msg]
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(2);
        out.write(ByteUtil.intToBytes(1), 0, 4);
        out.write(ByteUtil.intToBytes(2), 0, 4);
        byte[] msg = "old".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.write(ByteUtil.intToBytes(msg.length), 0, 4);
        out.write(msg, 0, msg.length);
        ResultPacket p = WireCodec.decodeResult(out.toByteArray());
        assertEquals(ResultPacket.Kind.ERROR, p.kind());
        assertEquals(1, p.errorLine());
        assertEquals(2, p.errorCol());
        assertEquals("old", p.errorMessage());
        assertEquals(0, p.errorCode()); // 旧包缺省 0
    }

    private static com.github.obhen233.web.QueryRequest req(String sql) {
        com.github.obhen233.web.QueryRequest r = new com.github.obhen233.web.QueryRequest();
        r.setSql(sql);
        r.setMaxRows(100);
        return r;
    }

    // ============ Session / Shell / Web 出口 ============

    @Test
    public void sessionPropagatesErrorCode() throws Exception {
        Path dir = Files.createTempDirectory("errcode-session");
        StorageEngine engine = EngineRegistry.create("row_mem", EngineContext.of(dir));
        try {
            Executor executor = new Executor(engine);
            Session session = new Session(engine, executor);
            // 解析错误 → 1001
            ResultPacket parse = session.execute("SELEC 1");
            assertEquals(ResultPacket.Kind.ERROR, parse.kind());
            assertEquals(1001, parse.errorCode());
            // 缺表 → 2002
            ResultPacket noTable = session.execute("SELECT * FROM nope");
            assertEquals(ResultPacket.Kind.ERROR, noTable.kind());
            assertEquals(2002, noTable.errorCode());
        } finally {
            engine.close();
        }
    }

    @Test
    public void shellRendersErrorCode() throws Exception {
        Path dir = Files.createTempDirectory("errcode-shell");
        StorageEngine engine = EngineRegistry.create("row_mem", EngineContext.of(dir));
        try {
            Shell sh = new Shell(engine);
            String bad = sh.execute("SELEC 1");
            assertTrue(bad, bad.startsWith("ERROR[1001]"));
            String noTable = sh.execute("SELECT * FROM nope");
            assertTrue(noTable, noTable.startsWith("ERROR[2002]"));
        } finally {
            engine.close();
        }
    }

    @Test
    public void webErrorJsonHasCode() throws Exception {
        Path dir = Files.createTempDirectory("errcode-web");
        StorageEngine engine = EngineRegistry.create("row_mem", EngineContext.of(dir));
        try {
            Executor executor = new Executor(engine);
            com.github.obhen233.web.QueryController ctrl =
                    new com.github.obhen233.web.QueryController(executor, engine);
            Map<String, Object> bad = ctrl.execute(req("SELEC 1"));
            assertEquals(Boolean.FALSE, bad.get("ok"));
            assertEquals(1001, ((Number) bad.get("code")).intValue());
            Map<String, Object> noTable = ctrl.execute(req("SELECT * FROM nope"));
            assertEquals(2002, ((Number) noTable.get("code")).intValue());
        } finally {
            engine.close();
        }
    }
}
