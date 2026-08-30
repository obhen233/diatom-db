/* DiatomDB 管理控制台：前端逻辑（原生 JS，无依赖） */
(function () {
    "use strict";

    var editor = document.getElementById("sqlEditor");
    var statusEl = document.getElementById("status");
    var resultBox = document.getElementById("resultBox");
    var serverInfoEl = document.getElementById("serverInfo");
    var userInfoEl = document.getElementById("userInfo");
    var loginOverlay = document.getElementById("loginOverlay");
    var loginError = document.getElementById("loginError");
    var dbSelect = document.getElementById("dbSelect");
    var tplSelect = document.getElementById("tplSelect");

    /* ============ 状态 ============ */

    var S = {
        token: null,
        user: null,
        info: null,
        databases: [],
        schema: [],          // 当前库表清单
        dataPage: 0,
        dataPageSize: 100,
        dataCols: [],        // 当前数据表列定义
        dataRows: []
    };

    /* ============ 认证 ============ */

    function loadAuth() {
        S.token = localStorage.getItem("diatom.token") || null;
        S.user = localStorage.getItem("diatom.user") || null;
        if (S.token && S.user) {
            userInfoEl.textContent = S.user;
            document.getElementById("btnLogout").classList.remove("hidden");
        }
    }

    function authHeaders() {
        var h = { "Content-Type": "application/json" };
        if (S.token) {
            h["Authorization"] = "Bearer " + S.token;
        }
        return h;
    }

    /** 统一 fetch：401 → 弹登录并拒绝；其余按 JSON 返回。 */
    function api(url, options) {
        options = options || {};
        options.headers = options.headers || {};
        Object.keys(authHeaders()).forEach(function (k) {
            if (!options.headers[k]) {
                options.headers[k] = authHeaders()[k];
            }
        });
        return fetch(url, options).then(function (r) {
            if (r.status === 401) {
                showLogin("Session expired, please log in again");
                throw new Error("unauthorized");
            }
            return r.json();
        });
    }

    function showLogin(msg) {
        loginOverlay.classList.remove("hidden");
        loginError.textContent = msg || "";
        document.getElementById("loginPassword").focus();
    }

    function hideLogin() {
        loginOverlay.classList.add("hidden");
        loginError.textContent = "";
    }

    function login() {
        var user = document.getElementById("loginUser").value.trim();
        var pass = document.getElementById("loginPassword").value;
        if (!user) {
            loginError.textContent = "Please enter a username";
            return;
        }
        fetch("/api/login", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ user: user, password: pass })
        }).then(function (r) {
            if (r.status === 401) {
                return r.json().then(function (d) {
                    loginError.textContent = d.error || "Login failed";
                    throw new Error(d.error);
                });
            }
            return r.json();
        }).then(function (d) {
            if (d.ok) {
                S.token = d.token;
                S.user = d.user;
                localStorage.setItem("diatom.token", d.token);
                localStorage.setItem("diatom.user", d.user);
                userInfoEl.textContent = d.user;
                document.getElementById("btnLogout").classList.remove("hidden");
                hideLogin();
                refreshAll();
            } else {
                loginError.textContent = d.error || "Login failed";
            }
        }).catch(function () { /* handled above */ });
    }

    function logout() {
        S.token = null;
        S.user = null;
        localStorage.removeItem("diatom.token");
        localStorage.removeItem("diatom.user");
        userInfoEl.textContent = "";
        document.getElementById("btnLogout").classList.add("hidden");
        showLogin("");
    }

    document.getElementById("btnLogin").addEventListener("click", login);
    document.getElementById("btnLogout").addEventListener("click", logout);
    loginOverlay.addEventListener("click", function (ev) {
        if (ev.target === loginOverlay) {
            hideLogin(); // 点击遮罩关闭
        }
    });

    /* ============ 工具 ============ */

    function setStatus(text, isError) {
        statusEl.textContent = text || "";
        statusEl.className = "status" + (isError ? " error" : "");
    }

    function showError(el, message) {
        el.innerHTML = "<div class='error'>" + escapeHtml(message || "") + "</div>";
    }

    function showInfo(el, message) {
        el.innerHTML = "<div class='muted'>" + escapeHtml(message || "") + "</div>";
    }

    function escapeHtml(s) {
        return String(s)
            .replace(/&/g, "&amp;")
            .replace(/</g, "&lt;")
            .replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;");
    }

    function displayValue(v) {
        if (v === null || v === undefined) {
            return "<em class='muted'>NULL</em>";
        }
        if (typeof v === "string") {
            return escapeHtml(v);
        }
        return escapeHtml(JSON.stringify(v));
    }

    /** 结果 JSON → 表格 HTML（与 /api/query 与 /api/cluster/query 同构）。 */
    function tableHtml(d) {
        if (!d.ok) {
            return "<div class='error'>" + escapeHtml(d.error || "unknown error")
                + (d.line !== undefined ? " (line " + d.line + ", col " + d.col + ")" : "") + "</div>";
        }
        if (!d.isQuery) {
            return "<div class='muted'>" + escapeHtml(d.message || "OK")
                + " (" + d.affectedRows + " row(s) affected)</div>";
        }
        if (!d.columns || d.columns.length === 0) {
            return "<div class='muted'>Empty result set</div>";
        }
        var html = "<table class='grid'><thead><tr>";
        for (var c = 0; c < d.columns.length; c++) {
            html += "<th>" + escapeHtml(d.columns[c]) + " <span class='muted'>"
                + escapeHtml(d.types && d.types[c] ? d.types[c] : "") + "</span></th>";
        }
        html += "</tr></thead><tbody>";
        (d.rows || []).forEach(function (row) {
            html += "<tr>";
            row.forEach(function (v) {
                html += "<td>" + displayValue(v) + "</td>";
            });
            html += "</tr>";
        });
        html += "</tbody></table>";
        if (d.truncated) {
            html += "<div class='truncated-note'>Result truncated, showing a subset of rows</div>";
        }
        return html;
    }

    function currentDb() {
        return dbSelect.value || null;
    }

    function queryBody(sql, extra) {
        var b = { sql: sql, maxRows: 1000 };
        if (currentDb()) {
            b.database = currentDb();
        }
        if (extra) {
            Object.keys(extra).forEach(function (k) { b[k] = extra[k]; });
        }
        return b;
    }

    /* ============ 服务信息 / 数据库 ============ */

    function loadInfo() {
        return fetch("/api/info").then(function (r) { return r.json(); }).then(function (info) {
            S.info = info;
            var parts = [];
            parts.push("v" + info.version);
            parts.push("engine " + info.engine);
            parts.push("mode " + info.mode);
            parts.push("persistence " + info.persistence);
            if (info.multiDb) {
                parts.push("multi-db");
            }
            serverInfoEl.textContent = parts.join(" · ");
            return info;
        }).catch(function () { serverInfoEl.textContent = ""; });
    }

    function loadDatabases() {
        // 免认证优先：未登录也尝试（401 时静默）
        return api("/api/databases").then(function (d) {
            S.databases = d.ok ? (d.databases || []) : [];
            var val = dbSelect.value;
            dbSelect.innerHTML = "";
            var opt = document.createElement("option");
            opt.value = "";
            opt.textContent = "(root)";
            dbSelect.appendChild(opt);
            S.databases.forEach(function (name) {
                var o = document.createElement("option");
                o.value = name;
                o.textContent = name;
                dbSelect.appendChild(o);
            });
            dbSelect.value = val; // 保持选择
            return S.databases;
        }).catch(function () {
            S.databases = [];
            dbSelect.innerHTML = "";
            var opt = document.createElement("option");
            opt.value = "";
            opt.textContent = "(root)";
            dbSelect.appendChild(opt);
        });
    }

    function loadSchema(db) {
        var url = "/api/schema";
        if (db) {
            url += "?db=" + encodeURIComponent(db);
        }
        return api(url).then(function (tables) {
            S.schema = tables || [];
            return S.schema;
        });
    }

    function refreshAll() {
        loadDatabases().then(function () {
            fillTableSelects();
            loadInfo();
            if (S.token) {
                loadSchema(currentDb()).then(function () {
                    renderSchema(S.schema);
                    loadObjects();
                });
            }
        });
    }

    /* ============ 数据库选择 ============ */

    dbSelect.addEventListener("change", function () {
        dataPageReset();
        refreshAll();
    });

    /* ============ SQL 查询 / EXPLAIN ============ */

    function runQuery() {
        var sql = editor.value.trim();
        if (!sql) {
            return;
        }
        resultBox.innerHTML = "<div class='muted'>Running…</div>";
        setStatus("");
        api("/api/query", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(queryBody(sql))
        }).then(function (d) {
            renderQueryResult(d);
            return d;
        }).catch(function () { /* 401 已处理 */ });
    }

    function renderQueryResult(d) {
        if (!d.ok) {
            resultBox.innerHTML = tableHtml(d);
            setStatus("", false);
            return;
        }
        var info = [];
        if (d.message) {
            info.push(d.message);
        }
        if (!d.isQuery) {
            info.push("Affected rows: " + d.affectedRows);
        }
        info.push("Time: " + d.costMs + " ms");
        setStatus(info.join(" · "), false);
        resultBox.innerHTML = tableHtml(d);
        loadSchema(currentDb()).then(function () {
            fillTableSelects();
        });
    }

    function runExplain() {
        var sql = editor.value.trim();
        if (!sql) {
            return;
        }
        api("/api/explain", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(queryBody(sql))
        }).then(function (d) {
            if (!d.ok) {
                showError(resultBox, d.error || "parse failed");
                return;
            }
            var html = "<h4>AST Tree</h4><pre>" + escapeHtml(d.tree) + "</pre>";
            if (d.plan) {
                html += "<h4>Physical Plan (CBO)</h4><pre>" + escapeHtml(d.plan) + "</pre>";
            } else if (d.planError) {
                html += "<div class='muted'>Physical plan generation failed: " + escapeHtml(d.planError) + "</div>";
            } else {
                html += "<div class='muted'>Non-SELECT statement, no physical plan</div>";
            }
            resultBox.innerHTML = html;
            setStatus("");
        }).catch(function () { /* 401 已处理 */ });
    }

    document.getElementById("btnRun").addEventListener("click", runQuery);
    document.getElementById("btnExplain").addEventListener("click", runExplain);
    editor.addEventListener("keydown", function (ev) {
        if ((ev.ctrlKey || ev.metaKey) && ev.key === "Enter") {
            ev.preventDefault();
            runQuery();
        }
    });

    /* ============ SQL 模板 ============ */

    var TEMPLATES = {
        "CREATE INDEX": "CREATE INDEX idx_<col> ON <table> (<col>);",
        "DROP INDEX": "DROP INDEX <index> ON <table>;",
        "TRUNCATE TABLE": "TRUNCATE TABLE <table>;",
        "RENAME TABLE": "RENAME TABLE <old> TO <new>;",
        "ALTER ADD COLUMN": "ALTER TABLE <table> ADD COLUMN <col> <TYPE>;",
        "ALTER DROP COLUMN": "ALTER TABLE <table> DROP COLUMN <col>;",
        "ALTER MODIFY COLUMN": "ALTER TABLE <table> MODIFY COLUMN <col> <TYPE>;",
        "ALTER RENAME COLUMN": "ALTER TABLE <table> RENAME COLUMN <old> TO <new>;",
        "CREATE SEQUENCE": "CREATE SEQUENCE <seq> START WITH 1 INCREMENT BY 1;",
        "CREATE TRIGGER": "CREATE TRIGGER <name> BEFORE INSERT ON <table> FOR EACH ROW SET NEW.<col> = 'X';",
        "CREATE VIEW": "CREATE VIEW <view> AS SELECT * FROM <table>;",
        "CREATE EVENT": "CREATE EVENT <name> ON SCHEDULE EVERY 1 MINUTE DO INSERT INTO <table> VALUES (1);",
        "CREATE DATABASE": "CREATE DATABASE <dbname>;",
        "DROP DATABASE": "DROP DATABASE <dbname>;",
        "USE DB": "USE <dbname>;",
        "SHOW DATABASES": "SHOW DATABASES;",
        "CREATE USER": "CREATE USER 'root' PASSWORD 'x';",
        "SHOW TABLES": "SHOW TABLES;"
    };

    Object.keys(TEMPLATES).forEach(function (name) {
        var o = document.createElement("option");
        o.value = name;
        o.textContent = name;
        tplSelect.appendChild(o);
    });
    tplSelect.addEventListener("change", function () {
        var name = tplSelect.value;
        if (!name) {
            return;
        }
        editor.value = TEMPLATES[name];
        tplSelect.value = "";
        switchTab("sql");
        editor.focus();
    });

    /* ============ Tab 切换 ============ */

    function switchTab(name) {
        var tabs = document.querySelectorAll(".tab");
        for (var i = 0; i < tabs.length; i++) {
            tabs[i].classList.toggle("active", tabs[i].getAttribute("data-tab") === name);
        }
        var panes = document.querySelectorAll(".tabpane");
        for (var j = 0; j < panes.length; j++) {
            panes[j].classList.toggle("active", panes[j].id === "tab" + cap(name));
        }
        if (name === "data") {
            loadDataTab();
        } else if (name === "schema") {
            loadSchemaTab();
        } else if (name === "objects") {
            loadObjects();
        } else if (name === "cluster") {
            loadClusterTab();
        }
    }

    function cap(s) {
        return s.charAt(0).toUpperCase() + s.slice(1);
    }

    var tabBtns = document.querySelectorAll(".tab");
    for (var ti = 0; ti < tabBtns.length; ti++) {
        (function (btn) {
            btn.addEventListener("click", function () {
                switchTab(btn.getAttribute("data-tab"));
            });
        })(tabBtns[ti]);
    }

    /* ============ Schema 渲染（表结构侧 + 表结构 tab） ============ */

    function fillTableSelects() {
        var dataSel = document.getElementById("dataTable");
        var schemaSel = document.getElementById("schemaTable");
        var prevD = dataSel.value;
        var prevS = schemaSel.value;
        dataSel.innerHTML = "";
        schemaSel.innerHTML = "";
        S.schema.forEach(function (t) {
            var o1 = document.createElement("option");
            o1.value = t.name;
            o1.textContent = t.name;
            dataSel.appendChild(o1);
            var o2 = document.createElement("option");
            o2.value = t.name;
            o2.textContent = t.name;
            schemaSel.appendChild(o2);
        });
        if (prevD && S.schema.some(function (t) { return t.name === prevD; })) {
            dataSel.value = prevD;
        }
        if (prevS && S.schema.some(function (t) { return t.name === prevS; })) {
            schemaSel.value = prevS;
        }
        loadObjects();
    }

    function renderSchema(tables) {
        if (!S.token) {
            return;
        }
        var sel = document.getElementById("schemaTable");
        if (!sel.value && tables.length > 0) {
            sel.value = tables[0].name;
        }
        // 表结构 tab 由 renderSchemaDetail 负责，这里只回填下拉
    }

    function renderSchemaDetail() {
        var sel = document.getElementById("schemaTable");
        var box = document.getElementById("schemaBox");
        var t = S.schema.filter(function (x) { return x.name === sel.value; })[0];
        if (!t) {
            showInfo(box, "No tables yet — create one on the SQL tab.");
            return;
        }
        var html = "<div class='muted'>Table " + escapeHtml(t.name)
            + " · engine " + escapeHtml(t.engine || "-")
            + " · " + t.rowCount + " rows</div>";
        html += "<table class='grid'><thead><tr><th>Column</th><th>Type</th><th>Nullable</th>"
            + "<th>PK</th><th>Charset</th><th>Collation</th></tr></thead><tbody>";
        t.columns.forEach(function (c) {
            html += "<tr><td>" + escapeHtml(c.name) + "</td><td>" + escapeHtml(c.type)
                + "</td><td>" + (c.nullable ? "YES" : "NO") + "</td><td>"
                + (c.primaryKey ? "PRI" : "") + "</td><td>" + escapeHtml(c.charset || "-")
                + "</td><td>" + escapeHtml(c.collation || "-") + "</td></tr>";
        });
        html += "</tbody></table>";
        box.innerHTML = html;
    }

    function loadSchemaTab() {
        loadSchema(currentDb()).then(function () {
            fillTableSelects();
            renderSchemaDetail();
        });
    }

    document.getElementById("schemaTable").addEventListener("change", renderSchemaDetail);
    document.getElementById("btnRefreshSchema").addEventListener("click", function () {
        loadSchema(currentDb()).then(function () {
            fillTableSelects();
            renderSchemaDetail();
        });
    });

    /* ============ ALTER TABLE ============ */

    function alterTable(targetSql) {
        var table = document.getElementById("schemaTable").value || document.getElementById("dataTable").value;
        if (!table) {
            alert("Please select a table first");
            return;
        }
        var sql = targetSql(table);
        runSqlInEditor(sql);
    }

    function runSqlInEditor(sql) {
        editor.value = sql;
        switchTab("sql");
        runQuery();
    }

    document.getElementById("btnAddCol").addEventListener("click", function () {
        alterTable(function (t) {
            return "ALTER TABLE " + t + " ADD COLUMN " + val("alterColName") + " " + (val("alterColType") || "VARCHAR");
        });
    });
    document.getElementById("btnDropCol").addEventListener("click", function () {
        alterTable(function (t) {
            return "ALTER TABLE " + t + " DROP COLUMN " + val("alterColName");
        });
    });
    document.getElementById("btnModifyCol").addEventListener("click", function () {
        alterTable(function (t) {
            return "ALTER TABLE " + t + " MODIFY COLUMN " + val("alterColName") + " " + (val("alterColType") || "VARCHAR");
        });
    });
    document.getElementById("btnRenameCol").addEventListener("click", function () {
        alterTable(function (t) {
            return "ALTER TABLE " + t + " RENAME COLUMN " + val("alterColName") + " TO " + val("alterRenameNew");
        });
    });

    function val(id) {
        var v = document.getElementById(id).value.trim();
        return v;
    }

    /* ============ 数据管理 ============ */

    function dataPageReset() {
        S.dataPage = 0;
        S.dataCols = [];
        S.dataRows = [];
    }

    function selectedDataTable() {
        return document.getElementById("dataTable").value;
    }

    function loadDataTab() {
        if (!S.schema.length) {
            showInfo(document.getElementById("dataTableBox"), "No tables yet — please create one on the SQL tab.");
            document.getElementById("insertForm").innerHTML = "";
            return;
        }
        renderInsertForm();
        loadDataPage();
    }

    function loadDataPage() {
        var t = selectedDataTable();
        var box = document.getElementById("dataTableBox");
        if (!t) {
            showInfo(box, "No table selected");
            return;
        }
        var sql = "SELECT * FROM " + t + " PAGE " + S.dataPage + " SIZE " + S.dataPageSize;
        api("/api/query", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(queryBody(sql))
        }).then(function (d) {
            if (!d.ok) {
                showError(box, d.error);
                return;
            }
            S.dataCols = (d.columns || []).slice();
            S.dataRows = d.rows || [];
            box.innerHTML = tableHtml(d);
            var start = S.dataRows.length ? S.dataPage * S.dataPageSize + 1 : 0;
            var end = S.dataPage * S.dataPageSize + S.dataRows.length;
            document.getElementById("pageInfo").textContent = "Page " + (S.dataPage + 1) + " · " + start + "-" + end;
            document.getElementById("btnPrevPage").disabled = S.dataPage <= 0;
            document.getElementById("btnNextPage").disabled = S.dataRows.length < S.dataPageSize;
            renderInsertForm();
        });
    }

    document.getElementById("dataTable").addEventListener("change", function () {
        dataPageReset();
        renderInsertForm();
        loadDataPage();
    });
    document.getElementById("btnRefreshData").addEventListener("click", function () {
        loadDataPage();
    });
    document.getElementById("btnPrevPage").addEventListener("click", function () {
        if (S.dataPage > 0) {
            S.dataPage--;
            loadDataPage();
        }
    });
    document.getElementById("btnNextPage").addEventListener("click", function () {
        S.dataPage++;
        loadDataPage();
    });

    /** 插入表单：为当前表每个列生成输入框。 */
    function renderInsertForm() {
        var t = selectedDataTable();
        var form = document.getElementById("insertForm");
        var schema = S.schema.filter(function (x) { return x.name === t; })[0];
        if (!schema) {
            form.innerHTML = "";
            return;
        }
        var html = "<div class='row'>";
        schema.columns.forEach(function (c) {
            var placeholder = c.primaryKey ? "PK (blank = auto)" : (c.nullable ? "nullable" : "required");
            html += "<label>" + escapeHtml(c.name)
                + "<input data-col='" + escapeHtml(c.name) + "' placeholder='" + placeholder + "'></label>";
        });
        html += "</div><div class='row'><button id='btnInsert' class='primary'>Insert</button></div>";
        form.innerHTML = html;
        var btn = document.getElementById("btnInsert");
        if (btn) {
            btn.addEventListener("click", insertRow);
        }
    }

    function collectFormValues() {
        var inputs = document.querySelectorAll("#insertForm input[data-col]");
        var cols = [];
        var vals = [];
        for (var i = 0; i < inputs.length; i++) {
            var v = inputs[i].value.trim();
            if (v === "") {
                continue; // 省略 → 默认值/自增
            }
            cols.push(inputs[i].getAttribute("data-col"));
            vals.push(quoteValue(v));
        }
        return { cols: cols, vals: vals };
    }

    function quoteValue(v) {
        // 数字字面量直接透传，其余加单引号
        if (/^-?\d+(\.\d+)?$/.test(v)) {
            return v;
        }
        return "'" + String(v).replace(/'/g, "''") + "'";
    }

    function insertRow() {
        var t = selectedDataTable();
        if (!t) {
            return;
        }
        var f = collectFormValues();
        var sql;
        if (f.cols.length === 0) {
            sql = "INSERT INTO " + t + " DEFAULT VALUES";
        } else {
            sql = "INSERT INTO " + t + " (" + f.cols.join(", ") + ") VALUES (" + f.vals.join(", ") + ")";
        }
        runSqlInEditor(sql);
        renderInsertForm();
        loadDataPage();
    }

    /* ============ 表级操作 ============ */

    document.getElementById("btnTruncate").addEventListener("click", function () {
        var t = selectedDataTable();
        if (t && confirm("TRUNCATE TABLE " + t + "?")) {
            runSqlInEditor("TRUNCATE TABLE " + t + ";");
        }
    });
    document.getElementById("btnDropTable").addEventListener("click", function () {
        var t = selectedDataTable();
        if (t && confirm("DROP TABLE " + t + "? This cannot be undone!")) {
            runSqlInEditor("DROP TABLE " + t + ";");
        }
    });
    document.getElementById("btnRename").addEventListener("click", function () {
        var t = selectedDataTable();
        var neu = val("renameTo");
        if (t && neu) {
            runSqlInEditor("RENAME TABLE " + t + " TO " + neu + ";");
        }
    });

    /* ============ 对象管理 ============ */

    function loadObjects() {
        if (!S.token) {
            return;
        }
        loadObjectList("views", "SELECT * FROM information_schema.views", "viewsBox");
        loadObjectList("triggers", "SELECT * FROM information_schema.triggers", "triggersBox");
        loadObjectList("events", "SELECT * FROM information_schema.events", "eventsBox");
        loadObjectList("sequences", "SELECT * FROM information_schema.sequences", "sequencesBox");
    }

    function loadObjectList(name, sql, boxId) {
        var box = document.getElementById(boxId);
        api("/api/query", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(queryBody(sql))
        }).then(function (d) {
            box.innerHTML = tableHtml(d);
        }).catch(function () {
            box.innerHTML = "";
        });
    }

    function tplIntoEditor(name) {
        var o = document.createElement("option");
        o.value = name;
        o.textContent = name;
        tplSelect.appendChild(o);
        tplSelect.value = name;
        tplSelect.dispatchEvent(new Event("change"));
    }

    document.getElementById("btnTplView").addEventListener("click", function () {
        tplIntoEditor("CREATE VIEW");
    });
    document.getElementById("btnTplTrigger").addEventListener("click", function () {
        tplIntoEditor("CREATE TRIGGER");
    });
    document.getElementById("btnTplEvent").addEventListener("click", function () {
        tplIntoEditor("CREATE EVENT");
    });
    document.getElementById("btnTplSeq").addEventListener("click", function () {
        tplIntoEditor("CREATE SEQUENCE");
    });

    /* ============ 集群 ============ */

    function loadClusterTab() {
        loadClusterNodes();
    }

    function loadClusterNodes() {
        var list = document.getElementById("nodeList");
        api("/api/cluster/nodes").then(function (d) {
            if (!d.ok) {
                showError(list, d.error || "Failed to read nodes");
                return;
            }
            var nodes = d.nodes || [];
            list.innerHTML = "";
            nodes.forEach(function (n) {
                list.appendChild(nodeCard(n));
            });
            // 节点 SQL 下拉
            var sel = document.getElementById("queryNode");
            var prev = sel.value;
            sel.innerHTML = "";
            nodes.forEach(function (n) {
                var o = document.createElement("option");
                o.value = n.id;
                o.textContent = n.name + " (" + n.host + ":" + n.port + ")";
                sel.appendChild(o);
            });
            if (prev && nodes.some(function (n) { return n.id === prev; })) {
                sel.value = prev;
            }
        }).catch(function () { showError(list, "Please log in first"); });
    }

    function nodeCard(n) {
        var card = document.createElement("div");
        card.className = "node-card";
        card.setAttribute("data-id", n.id);
        card.innerHTML = "<div class='node-head'><strong>" + escapeHtml(n.name) + "</strong>"
            + " <span class='muted'>" + escapeHtml(n.host + ":" + n.port) + "</span>"
            + " <span class='badge down' id='health-" + n.id + "'>not checked</span></div>"
            + "<div class='row'><button data-act='health'>Check</button>"
            + "<button data-act='schema'>Schema</button>"
            + "<button data-act='delete' class='danger'>Delete</button></div>"
            + "<div class='node-out' id='out-" + n.id + "'></div>";
        card.querySelector("[data-act='health']").addEventListener("click", function () {
            healthCheck(n.id);
        });
        card.querySelector("[data-act='schema']").addEventListener("click", function () {
            clusterSchema(n.id);
        });
        card.querySelector("[data-act='delete']").addEventListener("click", function () {
            removeNode(n.id);
        });
        return card;
    }

    function healthCheck(id) {
        var badge = document.getElementById("health-" + id);
        var out = document.getElementById("out-" + id);
        badge.textContent = "checking…";
        api("/api/cluster/health", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ nodeId: id })
        }).then(function (d) {
            if (d.online) {
                badge.className = "badge ok";
                badge.textContent = "online " + d.latencyMs + "ms";
            } else {
                badge.className = "badge down";
                badge.textContent = "offline";
            }
            out.innerHTML = tableHtml(d);
        }).catch(function () {
            badge.className = "badge down";
            badge.textContent = "offline";
        });
    }

    function clusterSchema(id) {
        var out = document.getElementById("out-" + id);
        api("/api/cluster/schema?id=" + encodeURIComponent(id)).then(function (d) {
            if (!d.ok) {
                showError(out, d.error);
                return;
            }
            var html = "<div class='muted'>Remote tables:</div><pre>" + escapeHtml((d.tables || []).join("\n")) + "</pre>";
            out.innerHTML = html;
        }).catch(function () { showError(out, "Failed"); });
    }

    function removeNode(id) {
        if (!confirm("Remove node " + id + "?")) {
            return;
        }
        api("/api/cluster/nodes?id=" + encodeURIComponent(id), { method: "DELETE" }).then(function (d) {
            loadClusterNodes();
        });
    }

    document.getElementById("btnAddNode").addEventListener("click", function () {
        var host = val("nodeHost");
        var port = parseInt(val("nodePort"), 10);
        var name = val("nodeName");
        if (!host || !port) {
            alert("Please enter host and port");
            return;
        }
        api("/api/cluster/nodes", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ host: host, port: port, name: name })
        }).then(function (d) {
            if (!d.ok) {
                alert(d.error || "Failed to add node");
                return;
            }
            document.getElementById("nodeHost").value = "";
            document.getElementById("nodePort").value = "";
            document.getElementById("nodeName").value = "";
            loadClusterNodes();
        });
    });

    document.getElementById("btnNodeQuery").addEventListener("click", function () {
        var id = document.getElementById("queryNode").value;
        var sql = document.getElementById("nodeSqlEditor").value.trim();
        var box = document.getElementById("nodeResultBox");
        if (!id || !sql) {
            showInfo(box, "Please select a node and enter SQL");
            return;
        }
        box.innerHTML = "<div class='muted'>Running…</div>";
        api("/api/cluster/query", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ nodeId: id, sql: sql, maxRows: 1000 })
        }).then(function (d) {
            box.innerHTML = tableHtml(d);
        }).catch(function () { showError(box, "Failed"); });
    });

    /* ============ 初始化 ============ */

    loadAuth();
    loadInfo();
    if (S.token) {
        refreshAll();
    } else {
        // 未登录：尝试拉取 schema（无用户环境放行；有用户 401 → 弹登录）
        loadDatabases().then(function () {
            return loadSchema(currentDb());
        }).then(function () {
            fillTableSelects();
            renderSchema(S.schema);
        }).catch(function () { /* 401 弹登录 */ });
    }
})();
