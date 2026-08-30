package com.github.obhen233.exec;
import com.github.obhen233.engine.EngineContext;
import com.github.obhen233.engine.StorageEngine;
import com.github.obhen233.engine.row.RowMemoryEngine;
public class DebugNull {
    public static void main(String[] a) throws Exception {
        StorageEngine e = RowMemoryEngine.factory().create();
        e.open(EngineContext.of(java.nio.file.Files.createTempDirectory("dbg")));
        Executor ex = new Executor(e);
        ex.execute("CREATE TABLE t (id BIGINT NOT NULL, name VARCHAR NOT NULL, age INT, PRIMARY KEY (id))");
        ex.execute("INSERT INTO t VALUES (1, 'a', NULL), (2, 'b', 20), (3, 'c', 30)");
        QueryResult r = ex.execute("SELECT id, age FROM t ORDER BY id");
        for (int i=0;i<r.rowCount();i++) System.out.println("row id="+r.value(i,0)+" age="+r.value(i,1));
        try {
            QueryResult q = ex.execute("SELECT COUNT(*) FROM t WHERE age = 999 AND nosuch = 1");
            System.out.println("no error, count="+q.value(0,0));
        } catch (Exception exx) {
            System.out.println("error: "+exx.getClass().getSimpleName()+": "+exx.getMessage());
        }
        e.close();
    }
}
