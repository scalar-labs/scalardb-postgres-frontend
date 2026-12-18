package com.scalar.db.frontend.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.scalar.db.api.DistributedTransaction;
import com.scalar.db.api.DistributedTransactionAdmin;
import com.scalar.db.api.TableMetadata;
import com.scalar.db.io.DataType;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Column DEFAULTs, which the frontend keeps in column_types, and a CREATE TABLE without a primary
 * key, kept in the session until ALTER TABLE ... ADD PRIMARY KEY: what Flyway's history table
 * needs.
 */
public class ColumnDefaultTest {
  private static final String NS = "ns";

  /** Table h as ScalarDB stores it: r int primary key, n int, d text, ts timestamp. */
  private static final TableMetadata STORED =
      TableMetadata.newBuilder()
          .addColumn("r", DataType.INT)
          .addColumn("n", DataType.INT)
          .addColumn("d", DataType.TEXT)
          .addColumn("ts", DataType.TIMESTAMP)
          .addPartitionKey("r")
          .build();

  private DistributedTransactionAdmin admin;
  private DistributedTransaction transaction;
  private MemoryTypeStore types;
  private QueryParser parser;

  @BeforeEach
  public void setUp() throws Exception {
    admin = mock(DistributedTransactionAdmin.class);
    when(admin.getTableMetadata(NS, "h")).thenReturn(STORED);
    when(admin.tableExists(NS, "h")).thenReturn(true);
    when(admin.namespaceExists(NS)).thenReturn(true);
    when(admin.getNamespaceNames()).thenReturn(Collections.singleton(NS));
    when(admin.getNamespaceTableNames(NS)).thenReturn(Collections.singleton("h"));
    types = new MemoryTypeStore(admin);
    types.seed(NS, "h", "n", ColumnType.of(DataType.INT).withDefault("41 + 1"));
    types.seed(NS, "h", "d", ColumnType.of(DataType.TEXT).withDefault("'x'"));
    types.seed(NS, "h", "ts", ColumnType.of(DataType.TIMESTAMP).withDefault("now()"));
    parser = new QueryParser(admin, NS);
    parser.setTypeStore(types.store);
    transaction = mock(DistributedTransaction.class);
    new MemoryTable(STORED, transaction);
  }

  private List<Map<String, Object>> run(String sql) throws Exception {
    return parser.parse(sql).execute(transaction);
  }

  private String row(int r) throws Exception {
    Map<String, Object> row = run("SELECT n, d, ts IS NOT NULL AS ts FROM h WHERE r = " + r).get(0);
    return row.get("n") + " " + row.get("d") + " " + row.get("ts");
  }

  @Test
  public void insert_ShouldFillWhatItLeavesOutWithTheDefault() throws Exception {
    run("INSERT INTO h (r) VALUES (1)"); // straight to an Insert
    assertThat(row(1)).isEqualTo("42 x true");
    run("INSERT INTO h VALUES (2, DEFAULT, 'y')"); // DEFAULT, and ts left out of a short row
    assertThat(row(2)).isEqualTo("42 y true");
    run("INSERT INTO h (r, d) VALUES (3, NULL) RETURNING r"); // read-driven; NULL stays NULL
    assertThat(row(3)).isEqualTo("42 null true");
    run("INSERT INTO h (r, n) SELECT 4, 5");
    assertThat(row(4)).isEqualTo("5 x true");
    run("INSERT INTO h (r, d) VALUES (5, DEFAULT) RETURNING d");
    assertThat(row(5)).isEqualTo("42 x true");
    run("UPDATE h SET d = 'z', n = 0 WHERE r = 1");
    run("UPDATE h SET d = DEFAULT WHERE r = 1"); // by key
    run("UPDATE h SET n = DEFAULT WHERE n = 0"); // read-driven
    assertThat(row(1)).isEqualTo("42 x true");
    run(
        "MERGE INTO h USING (SELECT 6 AS k) s ON h.r = s.k WHEN NOT MATCHED THEN INSERT (r) VALUES (s.k)");
    assertThat(row(6)).isEqualTo("42 x true");
  }

  @Test
  public void upsert_ShouldKeepTheDefaultColumnsOfARowThatExists() throws Exception {
    run("INSERT INTO h (r, n) VALUES (7, 1)");
    // a plain Upsert would write n = 42 over the existing row; PostgreSQL only updates d
    run("INSERT INTO h (r, d) VALUES (7, 'q') ON CONFLICT (r) DO UPDATE SET d = EXCLUDED.d");
    assertThat(row(7)).isEqualTo("1 q true");
    run("INSERT INTO h (r, d) VALUES (8, 'q') ON CONFLICT (r) DO UPDATE SET d = EXCLUDED.d");
    assertThat(row(8)).isEqualTo("42 q true");
  }

  @Test
  public void shortRow_ShouldLeaveAKeyColumnWithADefaultToIt() throws Exception {
    TableMetadata stored =
        TableMetadata.newBuilder()
            .addColumn("a", DataType.INT)
            .addColumn("k", DataType.INT)
            .addPartitionKey("k")
            .build();
    when(admin.getTableMetadata(NS, "g")).thenReturn(stored);
    when(admin.tableExists(NS, "g")).thenReturn(true);
    types.seed(NS, "g", "k", ColumnType.of(DataType.INT).withDefault("9"));
    DistributedTransaction tx = mock(DistributedTransaction.class);
    MemoryTable g = new MemoryTable(stored, tx);
    parser.parse("INSERT INTO g VALUES (1)").execute(tx); // straight to an Insert
    assertThat(parser.parse("SELECT k FROM g WHERE a = 1").execute(tx).get(0).get("k"))
        .isEqualTo(9);
    g.rows.clear();
    assertThat(parser.parse("INSERT INTO g VALUES (2) RETURNING k").execute(tx).get(0).get("k"))
        .isEqualTo(9); // read-driven
  }

  @Test
  public void createTable_ShouldRecordTheDefaultsAndShowThem() throws Exception {
    when(admin.namespaceExists(NS)).thenReturn(true);
    parser
        .parse(
            "CREATE TABLE c (k INT PRIMARY KEY, v TEXT DEFAULT 'a b' COLLATE \"default\","
                + " w INT DEFAULT NULL, ts TIMESTAMP NOT NULL DEFAULT now())")
        .getDdl()
        .run();
    assertThat(types.rows.keySet()).contains("ns.c/v", "ns.c/ts").doesNotContain("ns.c/w");
    assertThat(types.rows.get("ns.c/v").get(TypeStore.DEFAULT_COLUMN).getValueAsObject())
        .isEqualTo("'a b'");
    assertThat(types.rows.get("ns.c/ts").get(TypeStore.DEFAULT_COLUMN).getValueAsObject())
        .isEqualTo("now()");
    // a DEFAULT is evaluated without a row: a column in it is refused with the CREATE TABLE
    assertThat(failure("CREATE TABLE e (k INT PRIMARY KEY, v INT DEFAULT k)")).isNotNull();
    // the catalog shows them as written, as pg_get_expr and information_schema do
    assertThat(
            run(
                "SELECT column_name, column_default FROM information_schema.columns"
                    + " WHERE table_name = 'h' ORDER BY ordinal_position"))
        .extracting(r -> r.get("column_name") + "=" + r.get("column_default"))
        .containsExactly("r=null", "n=41 + 1", "d='x'", "ts=now()");
    assertThat(
            run(
                "SELECT a.attname, a.atthasdef, pg_get_expr(d.adbin, d.adrelid) AS e"
                    + " FROM pg_attribute a JOIN pg_attrdef d"
                    + " ON d.adrelid = a.attrelid AND d.adnum = a.attnum"
                    + " WHERE a.attrelid = 'h'::regclass ORDER BY a.attnum"))
        .extracting(r -> r.get("attname") + " " + r.get("atthasdef") + " " + r.get("e"))
        .containsExactly("n true 41 + 1", "d true 'x'", "ts true now()");
  }

  @Test
  public void renameColumn_ShouldKeepTheDefault() throws Exception {
    parser.parse("ALTER TABLE h RENAME COLUMN d TO d2").getDdl().run();
    assertThat(types.rows.get("ns.h/d2").get(TypeStore.DEFAULT_COLUMN).getValueAsObject())
        .isEqualTo("'x'");
  }

  @Test
  public void keylessTable_ShouldBeCreatedWhenItsPrimaryKeyIsAdded() throws Exception {
    // Flyway's history table: no key at CREATE TABLE, a DEFAULT, then the key
    Plan create =
        parser.parse(
            "CREATE TABLE \"ns\".\"hist\" (\"rank\" INT NOT NULL,"
                + " \"on\" TIMESTAMP NOT NULL DEFAULT now(), \"ok\" BOOLEAN NOT NULL)");
    assertThat(create.notices).anyMatch(n -> n.contains("has no primary key"));
    create.getDdl().run();
    verify(admin, never())
        .createTable(eq(NS), eq("hist"), org.mockito.ArgumentMatchers.any(), anyBoolean());
    assertThat(failure("CREATE TABLE hist (a INT)")).isEqualTo("42P07"); // this session has it
    parser.parse("CREATE TABLE IF NOT EXISTS hist (a INT)").getDdl().run(); // skipped
    // another session sees no table yet
    QueryParser other = new QueryParser(admin, NS);
    other.setTypeStore(types.store);
    assertThat(failure(other, "ALTER TABLE hist ADD PRIMARY KEY (\"rank\")")).isEqualTo("42P01");
    // and until then every statement on it says why
    assertThat(failure("INSERT INTO hist VALUES (1, now(), true)")).isEqualTo("0A000");
    assertThat(failure("SELECT * FROM hist")).isEqualTo("0A000");
    assertThat(failure(other, "SELECT * FROM hist")).isEqualTo("42P01");
    assertThat(failure("CREATE INDEX i ON hist (ok)")).isEqualTo("0A000");
    assertThat(failure(other, "CREATE INDEX i ON hist (ok)")).isEqualTo("42P01");

    parser
        .parse("ALTER TABLE \"ns\".\"hist\" ADD CONSTRAINT \"hist_pk\" PRIMARY KEY (\"rank\")")
        .getDdl()
        .run();
    verify(admin)
        .createTable(
            NS,
            "hist",
            TableMetadata.newBuilder()
                .addColumn("rank", DataType.INT)
                .addColumn("on", DataType.TIMESTAMP)
                .addColumn("ok", DataType.BOOLEAN)
                .addPartitionKey("rank")
                .build(),
            false);
    assertThat(types.rows.get("ns.hist/on").get(TypeStore.DEFAULT_COLUMN).getValueAsObject())
        .isEqualTo("now()");
    // created: the key of a table that exists cannot change
    when(admin.tableExists(NS, "hist")).thenReturn(true);
    assertThat(failure("ALTER TABLE hist ADD PRIMARY KEY (ok)")).isEqualTo("0A000");

    // dropped before it has a key: nothing was created, so nothing is dropped
    parser.parse("CREATE TABLE gone (a INT)").getDdl().run();
    parser.parse("DROP TABLE gone").getDdl().run();
    verify(admin, never()).dropTable(eq(NS), eq("gone"), anyBoolean());
    assertThat(failure("ALTER TABLE gone ADD PRIMARY KEY (a)")).isEqualTo("42P01");
  }

  private String failure(String sql) {
    return failure(parser, sql);
  }

  private String failure(QueryParser p, String sql) {
    try {
      Plan plan = p.parse(sql);
      if (plan.getDdl() != null) {
        plan.getDdl().run();
      } else {
        plan.execute(transaction);
      }
    } catch (Exception e) {
      return PostgresServer.sqlState(e);
    }
    return null;
  }
}
