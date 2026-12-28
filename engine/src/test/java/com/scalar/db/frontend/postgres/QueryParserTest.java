package com.scalar.db.frontend.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.scalar.db.api.AndConditionSet;
import com.scalar.db.api.ConditionBuilder;
import com.scalar.db.api.ConditionSetBuilder;
import com.scalar.db.api.Delete;
import com.scalar.db.api.DistributedTransaction;
import com.scalar.db.api.DistributedTransactionAdmin;
import com.scalar.db.api.DistributedTransactionManager;
import com.scalar.db.api.Get;
import com.scalar.db.api.Insert;
import com.scalar.db.api.Operation;
import com.scalar.db.api.Result;
import com.scalar.db.api.Scan;
import com.scalar.db.api.Selection;
import com.scalar.db.api.TableMetadata;
import com.scalar.db.api.TransactionCrudOperable;
import com.scalar.db.api.Update;
import com.scalar.db.api.Upsert;
import com.scalar.db.common.ResultImpl;
import com.scalar.db.io.BigIntColumn;
import com.scalar.db.io.BooleanColumn;
import com.scalar.db.io.Column;
import com.scalar.db.io.DataType;
import com.scalar.db.io.DoubleColumn;
import com.scalar.db.io.IntColumn;
import com.scalar.db.io.Key;
import com.scalar.db.io.TextColumn;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class QueryParserTest {
  private static final String NS = "ns";
  private static final TableMetadata METADATA =
      TableMetadata.newBuilder()
          .addColumn("id", DataType.INT)
          .addColumn("seq", DataType.BIGINT)
          .addColumn("name", DataType.TEXT)
          .addColumn("price", DataType.DOUBLE)
          .addColumn("active", DataType.BOOLEAN)
          .addPartitionKey("id")
          .addClusteringKey("seq")
          .addSecondaryIndex("name")
          .build();

  private DistributedTransactionAdmin admin;
  private QueryParser parser;
  private DistributedTransaction transaction;

  @BeforeEach
  public void setUp() throws Exception {
    admin = mock(DistributedTransactionAdmin.class);
    when(admin.getTableMetadata(NS, "t")).thenReturn(METADATA);
    when(admin.getNamespaceNames()).thenReturn(Collections.singleton(NS));
    when(admin.getNamespaceTableNames(NS)).thenReturn(Collections.singleton("t"));
    parser = new QueryParser(admin, NS);
    parser.setTypeStore(new MemoryTypeStore(admin).store);
    transaction = mock(DistributedTransaction.class);
    when(transaction.get(any())).thenReturn(java.util.Optional.empty());
    TestScanners.stub(transaction);
  }

  private static Result map(
      int id, long seq, String name, @Nullable Double price, @Nullable Boolean active) {
    Map<String, Column<?>> columns = new LinkedHashMap<>();
    columns.put("id", IntColumn.of("id", id));
    columns.put("seq", BigIntColumn.of("seq", seq));
    columns.put("name", TextColumn.of("name", name));
    columns.put(
        "price", price == null ? DoubleColumn.ofNull("price") : DoubleColumn.of("price", price));
    columns.put(
        "active",
        active == null ? BooleanColumn.ofNull("active") : BooleanColumn.of("active", active));
    return new ResultImpl(columns, METADATA);
  }

  /** Answers Get, partition Scan, index Scan and ScanAll from an in-memory table. */
  private void stubTable(List<Result> rows) throws Exception {
    when(transaction.scan(any()))
        .thenAnswer(
            invocation -> {
              Scan scan = invocation.getArgument(0);
              List<Result> out = new ArrayList<>();
              for (Result r : rows) {
                if (scan instanceof com.scalar.db.api.ScanAll
                    || (scan instanceof com.scalar.db.api.ScanWithIndex
                        && r.getText("name").equals(scan.getPartitionKey().getTextValue(0)))
                    || (!(scan instanceof com.scalar.db.api.ScanWithIndex)
                        && r.getInt("id") == scan.getPartitionKey().getIntValue(0))) {
                  out.add(r);
                }
              }
              return out;
            });
    when(transaction.get(any()))
        .thenAnswer(
            invocation -> {
              Get get = invocation.getArgument(0);
              for (Result r : rows) {
                if (r.getInt("id") == get.getPartitionKey().getIntValue(0)
                    && r.getBigInt("seq") == get.getClusteringKey().get().getBigIntValue(0)) {
                  return java.util.Optional.of(r);
                }
              }
              return java.util.Optional.empty();
            });
  }

  private static Map<String, Object> map(Object... namesAndValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      map.put((String) namesAndValues[i], namesAndValues[i + 1]);
    }
    return map;
  }

  @Test
  public void unterminated_ShouldFindOnlyAnOpenQuoteOrComment() {
    for (String open :
        new String[] {
          "'",
          "SELECT 'a",
          "SELECT \"a",
          "SELECT 1 /* a",
          "SELECT 1 /* a /* b */",
          "SELECT $$a",
          "SELECT $q$a$$",
          "SELECT E'a\\'",
          "SELECT 'it''s"
        }) {
      assertThat(QueryParser.unterminated(open)).as(open).isTrue();
    }
    for (String closed :
        new String[] {
          "SELECT 'a;b'", "SELECT E'a\\'b;'", "SELECT E'a\\\\'", "SELECT $$a;b$$",
          "SELECT $q$a$q$", "SELECT 1 -- note 'q", "SELECT 1 /* a /* b */ */", "SELECT 'it''s'",
          "SELECT ''", "SELECT ''''", "SELECT \"a\"\"b\"", "SELECT foo_$x$y FROM t",
          "SELECT a$b$ FROM t", "SELECT $1", ""
        }) {
      assertThat(QueryParser.unterminated(closed)).as(closed).isFalse();
    }
  }

  @Test
  public void parse_Step4Functions_ShouldGivePostgreSqlResults() throws Exception {
    // values as PostgreSQL 18 prints them (checked against it), numeric scales included
    String[][] cases = {
      {"split_part('a,b,c', ',', -1)", "c"},
      {"string_to_array('a,*,b', ',', '*')", "{a,NULL,b}"},
      {"('{\" a \", b }'::text[])[1] || 'x'", " a x"},
      {"repeat('ab', 2) || chr(8364)", "abab€"},
      {"overlay('Txxxxas' placing 'hom' from 2 for 4)", "Thomas"},
      {"ln(2.0)", "0.6931471805599453"},
      {"log(2, 8)", "3.0000000000000000"},
      {"exp(-100.5)", "0.00000000000000000000000000000000000000000002256340135917036"},
      {"ln(1.0000000001)", "0.00000000009999999999500000"},
      {"trunc(1234.5, -2)", "1200"},
      {"width_bucket(5.35, 0.024, 10.06, 5)", "3"},
      {"jsonb_set('[1,2,3]', '{-10}', '9')", "[9, 1, 2, 3]"},
      {"jsonb_insert('{\"a\":[0,1]}', '{a,1}', '5', true)", "{\"a\": [0, 1, 5]}"},
      {"jsonb_strip_nulls('{\"a\":null,\"b\":[null]}')", "{\"b\": [null]}"},
      {"date_trunc('decade', timestamp '0005-01-01 BC')", "0011-01-01 00:00:00 BC"},
      {
        "date_bin('15 minutes', timestamp '2020-02-11 15:44:17', timestamp '2001-01-01 00:02:30')",
        "2020-02-11 15:32:30"
      },
      {"make_timestamp(-44, 3, 15, 12, 0, 0)", "0044-03-15 12:00:00 BC"},
      {"'epoch'::date", "1970-01-01"},
      {"'Allballs'::time", "00:00:00"},
      {"('tomorrow'::date - 'yesterday'::date)", "2"},
      {"'2020-07-01 12:00 PST'::timestamptz = '2020-07-01 20:00+00'", "t"},
      {"'2020-11-01 01:30 america/new_york'::timestamptz = '2020-11-01 06:30+00'", "t"},
      {"'2020-01-01 12:00 EST'::timestamp", "2020-01-01 12:00:00"}
    };
    for (String[] c : cases) {
      Object v = parser.parse("SELECT " + c[0] + " AS v").execute(transaction).get(0).get("v");
      assertThat(Evaluator.outputText(v)).as(c[0]).isEqualTo(c[1]);
    }
    assertThat(
            parser
                .parse(
                    "SELECT stddev(x) AS s, var_pop(x) AS p FROM (VALUES (1), (2), (3), (4), (10)) v(x)")
                .execute(transaction))
        .containsExactly(
            map(
                "s",
                new java.math.BigDecimal("3.5355339059327376"),
                "p",
                new java.math.BigDecimal("10.0000000000000000")));
  }

  @Test
  public void parse_ValuesColumns_ShouldTakePostgreSqlCommonTypes() throws Exception {
    // 1 is int4, so its sum is bigint; a NULL takes the typed items' type, quoted literals alone
    // text
    assertThat(
            parser
                .parse("SELECT g, sum(x) FROM (VALUES (1, 1), (1, 4)) v(g, x) GROUP BY g")
                .outputOids())
        .containsExactly(23, 20);
    assertThat(
            parser
                .parse("SELECT * FROM (VALUES (NULL, 'a', 1), (2.5, 'b', 2::int8)) v")
                .outputOids())
        .containsExactly(1700, 25, 20);
    // a WITH query calling random() would run once per reference here, where PostgreSQL runs it
    // once
    assertThatThrownBy(
            () ->
                parser.parse(
                    "WITH q AS (SELECT random() AS r) SELECT * FROM q UNION SELECT * FROM q"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    // a quoted literal is read as the column's type
    assertThatThrownBy(() -> parser.parse("SELECT * FROM (VALUES ('x'), (9)) v"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("22P02"));
  }

  @Test
  public void parse_ConstantSubexpressions_ShouldFailWhilePlanningAsPostgreSqlFolds() {
    // PostgreSQL's planner evaluates them though no row reaches them
    for (String sql :
        List.of(
            "SELECT CASE WHEN id > 100 THEN 1/0 ELSE 0 END FROM t",
            "SELECT id FROM t WHERE id > 0 AND 1/0 = 1",
            "SELECT CASE WHEN false THEN 'x'::int END")) {
      assertThatThrownBy(() -> parser.parse(sql)).as(sql).isInstanceOf(PgException.class);
    }
    // but not past the points where its simplifier stops
    for (String sql :
        List.of(
            "SELECT CASE WHEN true THEN 0 ELSE 1/0 END",
            "SELECT CASE WHEN 1 = 2 THEN 1/0 ELSE 0 END",
            "SELECT coalesce(1, 1/0)",
            "SELECT false AND 1/0 = 1",
            "SELECT 'pg_class'::regclass::oid")) {
      assertThatCode(() -> parser.parse(sql)).as(sql).doesNotThrowAnyException();
    }
  }

  @Test
  public void parse_DeeplyNestedParentheses_ShouldFailFast() throws Exception {
    // JSQLParser's time grows with the cube of the depth: these ran for minutes unbounded
    for (String sql :
        List.of(
            "SELECT " + "(".repeat(20000) + "1" + ")".repeat(20000) + " + 1",
            "SELECT 1 FROM " + "(".repeat(20000) + "t" + ")".repeat(20000))) {
      long start = System.nanoTime();
      assertThatThrownBy(() -> parser.parse(sql))
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo("54001"));
      assertThat(System.nanoTime() - start).isLessThan(QueryParser.PARSE_BUDGET_NANOS);
    }
    // brackets in literals and comments are data, not nesting
    assertThat(parser.parse("SELECT '" + "(".repeat(300) + "' /* " + "[".repeat(300) + " */"))
        .isNotNull();
    // as the parser reads them: 300 levels of brackets, so refused
    assertThatThrownBy(
            () -> parser.parse("SELECT " + "(".repeat(300) + "1" + ")".repeat(300) + " /* ' */"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("54001"));
  }

  @Test
  public void parse_SelectWithFullPrimaryKey_ShouldReturnGet() throws Exception {
    assertThat(
            parser
                .parse("SELECT name FROM t WHERE id = 1 AND seq = 2 AND active = TRUE")
                .getOperations())
        .containsExactly(
            Get.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 2))
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("active").isEqualToBoolean(true))
                .build());
  }

  @Test
  public void parse_SelectOnPartitionWithClusteringOrder_ShouldPushDownRangeOrderAndLimit()
      throws Exception {
    Plan plan =
        parser.parse(
            "SELECT * FROM ns.t WHERE id = 1 AND seq > -2 AND price < 3.5 "
                + "ORDER BY seq DESC LIMIT 10 OFFSET 2");

    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .start(Key.ofBigInt("seq", -2), false)
                .projections("id", "seq", "name", "price", "active")
                .ordering(Scan.Ordering.desc("seq"))
                .limit(12)
                .where(ConditionBuilder.column("price").isLessThanDouble(3.5))
                .build());
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 3, "c", 3.0, true), map(1, 2, "b", 2.0, false), map(1, 1, "a", 1.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(map("id", 1, "seq", 1L, "name", "a", "price", 1.0, "active", true));
  }

  @Test
  public void parse_ConditionOnEncryptedColumn_ShouldBeEvaluatedHereNotPushedDown()
      throws Exception {
    TableMetadata encrypted =
        TableMetadata.newBuilder()
            .addColumn("id", DataType.INT)
            .addColumn("ssn", DataType.TEXT, true)
            .addColumn("v", DataType.INT)
            .addPartitionKey("id")
            .build();
    when(admin.getTableMetadata(NS, "e")).thenReturn(encrypted);
    Plan plan = parser.parse("SELECT v FROM e WHERE id = 1 AND ssn = 'x' AND v > 0");
    assertThat(plan.getOperations())
        .containsExactly(
            Get.newBuilder()
                .namespace(NS)
                .table("e")
                .partitionKey(Key.ofInt("id", 1))
                .projections("id", "ssn", "v")
                .where(ConditionBuilder.column("v").isGreaterThanInt(0))
                .build());
    Map<String, Column<?>> columns = new LinkedHashMap<>();
    columns.put("id", IntColumn.of("id", 1));
    columns.put("ssn", TextColumn.of("ssn", "y"));
    columns.put("v", IntColumn.of("v", 5));
    when(transaction.get(any()))
        .thenReturn(java.util.Optional.of(new ResultImpl(columns, encrypted)));
    assertThat(plan.execute(transaction)).isEmpty();
    // a keyed UPDATE whose condition names an encrypted column reads the row and compares here
    assertThat(parser.parse("UPDATE e SET v = 2 WHERE id = 1 AND ssn = 'x'").getOperations())
        .noneMatch(o -> o instanceof com.scalar.db.api.Update);
  }

  @Test
  public void parse_SelectWithIndexColumn_ShouldReturnIndexScan() throws Exception {
    assertThat(parser.parse("SELECT * FROM t WHERE name = 'x' AND price >= 1").getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .indexKey(Key.ofText("name", "x"))
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("price").isGreaterThanOrEqualToDouble(1))
                .build());
  }

  @Test
  public void parse_SelectWithoutKey_ShouldReturnScanAllWithPushedConditions() throws Exception {
    assertThat(
            parser
                .parse("SELECT id FROM t WHERE name LIKE 'a%' AND price IS NOT NULL")
                .getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .all()
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("name").isLikeText("a%", "\\"))
                .and(ConditionBuilder.column("price").isNotNullDouble())
                .build());
  }

  @Test
  public void parse_SelectWithOrCondition_ShouldFilterInMemory() throws Exception {
    Plan plan = parser.parse("SELECT name FROM t WHERE id = 1 AND (seq = 1 OR UPPER(name) = 'B')");

    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .projections("id", "seq", "name", "price", "active")
                .build());
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.5, true), map(1, 2, "b", 2.5, false), map(1, 3, "c", 1.0, true)));
    assertThat(plan.execute(transaction)).containsExactly(map("name", "a"), map("name", "b"));
  }

  @Test
  public void execute_AggregateFailingWhileOpening_ShouldCloseTheScanner() throws Exception {
    TransactionCrudOperable.Scanner scanner = mock(TransactionCrudOperable.Scanner.class);
    when(scanner.one())
        .thenReturn(java.util.Optional.of(map(1, 1, "a", 1.5, true)))
        .thenReturn(java.util.Optional.empty());
    doReturn(scanner).when(transaction).getScanner(any());
    Plan plan = parser.parse("SELECT active, nosuchfn(max(name)) FROM t GROUP BY active");

    assertThatThrownBy(() -> plan.execute(transaction))
        .hasMessageContaining("Unsupported function");
    verify(scanner).close();
  }

  @Test
  public void parse_SelectWithAggregates_ShouldGroupInMemory() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT active, COUNT(*) AS n, SUM(price) AS total FROM t GROUP BY active "
                + "HAVING COUNT(*) > 1 ORDER BY n DESC, active");

    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .all()
                .projections("id", "seq", "name", "price", "active")
                .build());
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.5, true),
                map(1, 2, "b", 2.5, false),
                map(1, 3, "c", 3.0, true),
                map(2, 1, "d", 4.0, null),
                map(2, 2, "e", 1.0, null)));
    assertThat(plan.execute(transaction))
        .containsExactly(
            map("active", true, "n", 2L, "total", 4.5), map("active", null, "n", 2L, "total", 5.0));
  }

  @Test
  public void parse_ColumnOnlyInSqlStandardFunctionForms_ShouldBeRead() throws Exception {
    // substring(... FROM ... FOR ...), position(... IN ...), overlay(... PLACING ...) and
    // trim(... FROM ...) keep their operands where JSQLParser's own walk does not look
    Plan plan =
        parser.parse(
            "SELECT substring(name FROM 1 FOR 2) AS s, position('b' IN name) AS p,"
                + " overlay(name PLACING 'X' FROM 1) AS o, trim(BOTH 'a' FROM name) AS t"
                + " FROM t WHERE substring(name FROM 1 FOR 1) = 'a'");

    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .all()
                .projections("id", "seq", "name", "price", "active")
                .build());
    when(transaction.scan(any()))
        .thenReturn(Arrays.asList(map(1, 1, "abca", 1.5, true), map(1, 2, "bc", 2.5, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(map("s", "ab", "p", 2L, "o", "Xbca", "t", "bc"));
  }

  @Test
  public void parse_SelectWithExpressionsDistinctAndOffset_ShouldSortAndSliceInMemory()
      throws Exception {
    Plan plan =
        parser.parse("SELECT DISTINCT id, price * 2 AS p FROM t ORDER BY p DESC LIMIT 2 OFFSET 1");

    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .all()
                .projections("id", "seq", "name", "price", "active")
                .build());
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.5, true),
                map(1, 2, "b", 1.5, true),
                map(1, 3, "c", 3.0, true),
                map(2, 1, "d", 4.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(map("id", 1, "p", 6.0), map("id", 1, "p", 3.0));
  }

  @Test
  public void parse_LeftJoin_ShouldPushDownPerTableAndJoinInMemory() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a LEFT JOIN t b "
                + "ON a.id = b.id AND b.seq = 2 WHERE a.seq = 1 ORDER BY a.name");

    Scan left =
        Scan.newBuilder()
            .namespace(NS)
            .table("t")
            .all()
            .projections("id", "seq", "name", "price", "active")
            .where(ConditionBuilder.column("seq").isEqualToBigInt(1))
            .build();
    // b is bound on its full primary key (a.id, 2): a Get per row of a, not a scan
    assertThat(plan.getOperations()).containsExactly(left);
    assertThat(String.join("\n", parser.explain(plan)))
        .contains(
            "-> Left Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=2} projections=[id, seq, name, price, active] AS b");
    stubTable(Arrays.asList(map(1, 2, "x", 1.0, true), map(2, 2, "y", 1.0, true)));
    when(transaction.scan(left))
        .thenReturn(
            Arrays.asList(
                map(2, 1, "b", 1.0, true), map(1, 1, "a", 1.0, true), map(3, 1, "c", 1.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(
            map("name", "a", "other", "x"),
            map("name", "b", "other", "y"),
            map("name", "c", "other", null));
  }

  @Test
  public void parse_SelectWithSubqueries_ShouldEvaluateInMemory() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT x.name FROM t x WHERE x.price > (SELECT AVG(price) FROM t) "
                + "AND EXISTS (SELECT 1 FROM t y WHERE y.id = x.id AND y.seq <> x.seq) "
                + "AND x.seq IN (SELECT seq FROM t) ORDER BY x.name");

    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .all()
                .projections("id", "seq", "name", "price", "active")
                .build());
    // the correlated EXISTS reads y's partition for each row of x
    assertThat(String.join("\n", parser.explain(plan)))
        .contains(
            "Lookup (per outer row): ScalarDB Scan ns.t partitionKey={id=x.id} "
                + "projections=[id, seq, name, price, active] AS y");
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.0, true),
            map(1, 2, "b", 3.0, false),
            map(2, 1, "c", 5.0, true),
            map(2, 2, "d", 4.0, false)));
    assertThat(plan.execute(transaction)).containsExactly(map("name", "c"), map("name", "d"));
  }

  @Test
  public void parse_GroupByOverJoin_ShouldKeepEveryColumnTheAggregateReads() throws Exception {
    // the group rows drop the join columns nothing reads: HAVING, ORDER BY, a quoted name, a
    // correlated subquery and a whole-row reference still find theirs
    String a = "(VALUES (1, 10, 'p', 0), (2, 20, 'q', 0)) a(g, y, \"Z\", unused)";
    assertThat(
            parser
                .parse(
                    "SELECT a.g, sum(b.x) AS s FROM "
                        + a
                        + ", (VALUES (1, 5), (1, 6), (2, 7)) b(g, x) WHERE a.g = b.g"
                        + " GROUP BY a.g HAVING max(a.y) > 5 ORDER BY max(a.\"Z\") DESC")
                .execute(transaction))
        .containsExactly(map("g", 2L, "s", 7L), map("g", 1L, "s", 11L));
    assertThat(
            parser
                .parse(
                    "SELECT a.g, (SELECT count(*) FROM (VALUES (1), (1), (2)) c(k) WHERE c.k = a.g)"
                        + " AS n FROM "
                        + a
                        + " GROUP BY a.g ORDER BY a.g")
                .execute(transaction))
        .containsExactly(map("g", 1L, "n", 2L), map("g", 2L, "n", 1L));
    assertThat(
            parser
                .parse(
                    "SELECT count(a) AS n, min(a::text) AS r FROM "
                        + a
                        + ", (VALUES (3)) b(z) GROUP BY b.z")
                .execute(transaction))
        .containsExactly(map("n", 2L, "r", "(1,10,p,0)"));
  }

  @Test
  public void parse_SelectFromDerivedTable_ShouldEvaluateInMemory() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT s.n, COUNT(*) AS c FROM (SELECT name AS n, id FROM t WHERE price > 1) s "
                + "GROUP BY s.n ORDER BY c DESC, n");

    assertThat(plan.getOperations()).isEmpty();
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 2.0, true), map(2, 1, "a", 3.0, true), map(2, 2, "b", 4.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(map("n", "a", "c", 2L), map("n", "b", "c", 1L));
  }

  @Test
  public void parse_SelectWithScalarFunctionsCaseAndCast_ShouldEvaluateInMemory() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT UPPER(name) AS u, LENGTH(name) AS l, COALESCE(price, 0) AS p, "
                + "CASE WHEN active THEN 'y' ELSE 'n' END AS c, CAST(seq AS TEXT) || '!' AS s, "
                + "ROUND(price * 3, 1) AS r, seq % 2 AS m FROM t WHERE id = 1 AND seq = 1");

    when(transaction.get(any())).thenReturn(java.util.Optional.of(map(1, 1, "ab", null, true)));
    assertThat(plan.execute(transaction))
        .containsExactly( // coalesce(double, 0) is double precision, as in PostgreSQL
            map("u", "AB", "l", 2L, "p", 0.0, "c", "y", "s", "1!", "r", null, "m", 1L));
  }

  @Test
  public void execute_SyntaxUnblockedByJsqlparser5_ShouldEvaluateLikePostgres() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT $$it's$$ AS s, 5 # 3 AS x, 1 << 2 AS l, 8 >> 1 AS r, ~5 AS n, 6 & 3 AS a,"
                        + " 6 | 3 AS o")
                .execute(transaction))
        .containsExactly(map("s", "it's", "x", 6L, "l", 4L, "r", 4L, "n", -6L, "a", 2L, "o", 7L));
    assertThat(
            parser
                .parse(
                    "SELECT 1 IS DISTINCT FROM NULL AS a, NULL IS NOT DISTINCT FROM NULL AS b,"
                        + " 1 IS DISTINCT FROM 1 AS c")
                .execute(transaction))
        .containsExactly(map("a", true, "b", true, "c", false));
    assertThat(
            parser
                .parse(
                    "SELECT 'abc' SIMILAR TO '(a|x)%' AS a, 'abc' SIMILAR TO 'a_' AS b,"
                        + " 'a.c' SIMILAR TO 'a.c' AS c, 'abc' NOT SIMILAR TO 'a%' AS d,"
                        + " 'a%' SIMILAR TO 'a!%' ESCAPE '!' AS e")
                .execute(transaction))
        .containsExactly(map("a", true, "b", false, "c", true, "d", false, "e", true));
    assertThat(
            parser
                .parse(
                    "SELECT 'abc' SIMILAR TO 'a%' ESCAPE NULL AS a, 'abc' LIKE 'a%' ESCAPE NULL AS b")
                .execute(transaction))
        .containsExactly(map("a", null, "b", null));
    assertThatThrownBy(
            () -> parser.parse("SELECT 'abc' SIMILAR TO 'a%' ESCAPE '##'").execute(transaction))
        .hasMessageContaining("invalid escape string");
    assertThat(
            parser
                .parse(
                    "SELECT 2 BETWEEN SYMMETRIC 3 AND 1 AS a, (1, 'x') = (1, 'x') AS b,"
                        + " (1, 2) < (1, 3) AS c, (1, NULL) = (1, 2) AS d, (ARRAY[10, 20, 30])[2] AS e,"
                        + " (ARRAY[10, 20, 30])[2:3] AS f, (ARRAY[10, 20, 30])[5] AS g")
                .execute(transaction))
        .containsExactly(
            map(
                "a",
                true,
                "b",
                true,
                "c",
                true,
                "d",
                null,
                "e",
                20L,
                "f",
                Arrays.asList(20L, 30L),
                "g",
                null));
    assertThat(
            parser
                .parse(
                    "SELECT a FROM (VALUES (1, 'a'), (3, 'c')) AS v(a, b)"
                        + " WHERE (a, b) IN ((1, 'a'), (2, 'b'))")
                .execute(transaction))
        .containsExactly(map("a", 1L));
    assertThat(
            parser
                .parse(
                    "SELECT length(gen_random_uuid()::text) AS n,"
                        + " 'A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11'::uuid AS u, '{\"a\":1}'::json::text AS j")
                .execute(transaction))
        .containsExactly(
            map(
                "n",
                36L,
                "u",
                new Evaluator.Uuid("a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11"),
                "j",
                "{\"a\":1}"));
    assertThat(parser.parse("ANALYZE t").commandTag(0)).isEqualTo("ANALYZE");
    assertThat(parser.parse("VACUUM ANALYZE t").commandTag(0)).isEqualTo("VACUUM");
    assertThat(parser.parse("SELECT 1 EXCEPT ALL SELECT 2").execute(transaction))
        .containsExactly(map("?column?", 1L));
    // grouping() tells a subtotal row from a NULL key
    assertThat(
            parser
                .parse(
                    "SELECT a, grouping(a) AS g, count(*) AS n FROM (VALUES (1), (1), (NULL)) AS v(a)"
                        + " GROUP BY ROLLUP (a) ORDER BY g, a")
                .execute(transaction))
        .containsExactly(
            map("a", 1L, "g", 0L, "n", 2L),
            map("a", null, "g", 0L, "n", 1L),
            map("a", null, "g", 1L, "n", 3L));
    // SELECT * gives a join's USING columns first, then the rest of each side, as PostgreSQL
    assertThat(
            new ArrayList<>(
                parser
                    .parse(
                        "SELECT * FROM (VALUES (1, 2)) a(i, j) JOIN (VALUES (3, 2)) b(k, j)"
                            + " USING (j)")
                    .execute(transaction)
                    .get(0)
                    .keySet()))
        .containsExactly("j", "a.i", "b.k");
    // a recursive query PostgreSQL rejects, or whose SEARCH or CYCLE would be dropped, is refused
    for (String sql :
        Arrays.asList(
            "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM t WHERE n < 3)"
                + " SEARCH DEPTH FIRST BY n SET s SELECT * FROM t",
            "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT count(*) FROM t) SELECT * FROM t",
            "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT t.n + 1 FROM (VALUES (1)) v(x)"
                + " LEFT JOIN t ON t.n = v.x) SELECT * FROM t",
            "WITH RECURSIVE t(n) AS (SELECT 1 UNION ALL SELECT n * 2.5 FROM t WHERE n < 9)"
                + " SELECT * FROM t")) {
      assertThatThrownBy(() -> parser.parse(sql)).as(sql).isInstanceOf(PgException.class);
    }
    assertThat(
            parser
                .parse(
                    "WITH RECURSIVE t(n) AS (SELECT 1::bigint UNION ALL SELECT n * 2 FROM t"
                        + " WHERE n < 4) SELECT n FROM t")
                .execute(transaction))
        .containsExactly(map("n", 1L), map("n", 2L), map("n", 4L));
    // a frame exclusion is refused rather than ignored
    assertThatThrownBy(
            () ->
                parser
                    .parse(
                        "SELECT sum(x) OVER (ORDER BY x ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING"
                            + " EXCLUDE CURRENT ROW) FROM (VALUES (1), (2)) v(x)")
                    .execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    // an aggregate over only outer columns aggregates the outer rows in PostgreSQL: refused
    assertThatThrownBy(
            () ->
                parser.parse(
                    "SELECT (SELECT max(o.x) FROM (VALUES (1)) i(y)) FROM (VALUES (1), (2)) o(x)"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    // ON clauses nesting joins are refused rather than attached to the wrong join
    assertThatThrownBy(
            () ->
                parser.parse(
                    "SELECT 1 FROM (VALUES (1)) a(x) LEFT JOIN (VALUES (1)) b(y)"
                        + " LEFT JOIN (VALUES (1)) c(z) ON y = z ON x = y"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    assertThat( // inner joins give the same rows wherever their ON applies
            parser
                .parse(
                    "SELECT x, y, z FROM (VALUES (1), (2)) a(x) JOIN (VALUES (1), (2)) b(y)"
                        + " JOIN (VALUES (1)) c(z) ON y = z ON x = y")
                .execute(transaction))
        .containsExactly(map("x", 1L, "y", 1L, "z", 1L));
    // a WHERE equality stays above a later FULL JOIN, which null-extends the inner join's side
    assertThat(
            parser
                .parse(
                    "SELECT x, z, y FROM (VALUES (1)) a(x) JOIN (VALUES (1)) c(z) ON true"
                        + " FULL JOIN (VALUES (2)) b(y) ON false WHERE x = z")
                .execute(transaction))
        .containsExactly(map("x", 1L, "z", 1L, "y", null));
    // a set leaving an item out nulls it in the output, while aggregates still see the values
    assertThat(
            parser
                .parse(
                    "SELECT a + 0 AS k, sum(a) AS s FROM (VALUES (1), (2)) AS v(a)"
                        + " GROUP BY ROLLUP (a + 0) ORDER BY k")
                .execute(transaction))
        .containsExactly(map("k", 1L, "s", 1L), map("k", 2L, "s", 2L), map("k", null, "s", 3L));
    assertThatThrownBy(
            () -> parser.parse("SELECT a, a AS y FROM (VALUES (1)) AS v(a) GROUP BY a, ROLLUP (y)"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    assertThat(
            parser
                .parse("SELECT v, n FROM unnest(ARRAY['x', 'y']) WITH ORDINALITY AS u(v, n)")
                .execute(transaction))
        .containsExactly(map("v", "x", "n", 1L), map("v", "y", "n", 2L));
    assertThat(
            parser
                .parse(
                    "SELECT a FROM (VALUES (3), (2), (2), (1)) AS v(a) ORDER BY a DESC"
                        + " FETCH FIRST 2 ROWS WITH TIES")
                .execute(transaction))
        .containsExactly(map("a", 3L), map("a", 2L), map("a", 2L));
  }

  @Test
  public void parseArrayText_ShouldAcceptWhatPostgresAccepts() {
    assertThat(QueryParser.parseArrayText("{ }")).isEmpty();
    assertThat(QueryParser.parseArrayText("{a , \"b c\",NULL}")).containsExactly("a", "b c", null);
    // an empty element is malformed unless quoted, as in PostgreSQL
    for (String malformed : new String[] {"{a,,b}", "{a,}", "{,a}", "{,}"}) {
      assertThatThrownBy(() -> QueryParser.parseArrayText(malformed))
          .hasMessageContaining("malformed array literal");
    }
  }

  @Test
  public void parse_SelectWithoutFrom_ShouldReturnOneRow() throws Exception {
    Plan plan = parser.parse("SELECT 1 AS one, 'a' || 'b' AS ab, NOW() IS NOT NULL");

    assertThat(plan.getOperations()).isEmpty();
    assertThat(plan.getOutputColumns()).containsExactly("one", "ab", "?column?");
    assertThat(plan.execute(transaction))
        .containsExactly(map("one", 1L, "ab", "ab", "?column?", true));
    // typed literals, subscripted casts and AT TIME ZONE are named as PostgreSQL's FigureColname
    assertThat(
            parser
                .parse(
                    "SELECT date '2020-01-01', timestamp '2020-01-01' AT TIME ZONE 'UTC',"
                        + " ('{1,2}'::int[])[1]")
                .getColumnLabels())
        .containsExactly("date", "timezone", "int4");
  }

  @Test
  public void execute_ScalarAndDateFunctions_ShouldMatchPostgres() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT position('e' in 'abcde'), greatest(1, NULL, 3), least(2, 5), sign(-4),"
                + " reverse('abc'), 2 ^ 3, EXTRACT(YEAR FROM DATE '2024-02-29'),"
                + " EXTRACT(DOW FROM DATE '2024-02-25'),"
                + " date_trunc('month', TIMESTAMP '2024-02-29 13:45:00'),"
                + " DATE '2024-02-28' + 2, DATE '2024-03-01' - DATE '2024-02-01'");

    assertThat(plan.execute(transaction).get(0).values())
        .containsExactly(
            5L,
            3L,
            2L,
            -1L,
            "cba",
            8.0,
            2024L,
            0L,
            java.time.LocalDateTime.of(2024, 2, 1, 0, 0),
            java.time.LocalDate.of(2024, 3, 1),
            29);
  }

  @Test
  public void execute_FilteredAndNewAggregates_ShouldGroupInMemory() throws Exception {
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.5, true), map(1, 2, "b", 2.5, false), map(1, 3, "c", 1.0, true)));
    Plan plan =
        parser.parse(
            "SELECT active AS on_sale, count(*) FILTER (WHERE price > 1.2) AS pricey,"
                + " bool_or(price > 2) AS any_dear, string_agg(name, '|' ORDER BY name DESC) AS names"
                + " FROM t GROUP BY on_sale ORDER BY on_sale");

    assertThat(plan.execute(transaction))
        .containsExactly(
            map("on_sale", false, "pricey", 1L, "any_dear", true, "names", "b"),
            map("on_sale", true, "pricey", 1L, "any_dear", false, "names", "c|a"));
  }

  @Test
  public void constant_WithRepeatedLabels_ShouldKeepThemAndKeyRowsByUniqueNames() {
    // psql's \\d asks a catalog query with "pubname, NULL, NULL"; the fallback answers it empty
    Plan plan =
        Plan.constant(
            Arrays.asList("pubname", "?column?", "?column?"), Collections.emptyList(), "SELECT");

    assertThat(plan.getColumnLabels()).containsExactly("pubname", "?column?", "?column?");
    assertThat(plan.getOutputColumns()).containsExactly("pubname", "?column?", "?column?_2");
  }

  @Test
  public void execute_LagWithNullOffset_ShouldReturnNull() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT x, lag(x, NULL) OVER (ORDER BY x) AS l FROM (VALUES (1), (2)) AS v(x)");

    assertThat(plan.execute(transaction))
        .containsExactly(map("x", 1L, "l", null), map("x", 2L, "l", null));
  }

  @Test
  public void trimStatement_ShouldDropSurroundingWhitespaceAndOneFinalSemicolon() {
    assertThat(QueryParser.trimStatement("  SET x = 'a;b' ;  ")).isEqualTo("SET x = 'a;b'");
    assertThat(QueryParser.trimStatement("\tSHOW x\n")).isEqualTo("SHOW x");
    assertThat(QueryParser.trimStatement("SELECT 1;;")).isEqualTo("SELECT 1;");
    assertThat(QueryParser.trimStatement(" ; ")).isEmpty();
    // and comments around it, but not a -- or /* inside a quoted string or identifier
    assertThat(QueryParser.trimStatement("-- a\n/* b /* c */ */ SET x TO s -- d\n; /* e */"))
        .isEqualTo("SET x TO s");
    assertThat(QueryParser.trimStatement("SHOW x /* y */")).isEqualTo("SHOW x");
    assertThat(QueryParser.trimStatement("SET x = '-- a' -- b")).isEqualTo("SET x = '-- a'");
    assertThat(QueryParser.trimStatement("SET x = \"/* a\" /* b */;"))
        .isEqualTo("SET x = \"/* a\"");
    assertThat(QueryParser.trimStatement("SET x = $$ ; -- $$ ;")).isEqualTo("SET x = $$ ; -- $$");
  }

  @Test
  public void firstWord_ShouldReadTheKeywordAsTheTrimmedStatementStarts() {
    for (String sql :
        Arrays.asList(
            "select 1",
            "  BEGIN;",
            "commit ; -- x",
            "-- a\n/* b /* c */ */ update t set x = 1",
            "SELECT 1;;",
            "BEGIN;;",
            " ; ",
            "",
            "select/*x*/1",
            "\tDISCARD ALL\n")) {
      assertThat(QueryParser.firstWord(sql))
          .as(sql)
          .isEqualTo(
              QueryParser.trimStatement(sql)
                  .split("\\s+", 2)[0]
                  .toUpperCase(java.util.Locale.ROOT));
    }
  }

  @Test
  public void parse_StatementPaddedWithWhitespace_ShouldNotBacktrack() {
    // a few thousand spaces before a final character used to take minutes in the statement
    // patterns; 20,000 would take hours
    String pad = " ".repeat(20_000) + "x";
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          for (String sql :
              new String[] {
                "EXPLAIN SELECT 1", "CREATE SCHEMA s", "CREATE COORDINATOR TABLES", "VACUUM"
              }) {
            try {
              parser.parse(sql + pad);
            } catch (RuntimeException e) {
              // invalid SQL is fine; only the time matters
            }
          }
        });
  }

  @Test
  public void label_ShouldFollowPostgresColumnNaming() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT id, t.name, COUNT(*), count(name), UPPER(name), CAST(price AS INT),"
                + " CAST(1.5 AS INTEGER), '7'::bigint, CASE WHEN active THEN 1 END, id + 1,"
                + " (SELECT MAX(seq) FROM t), EXISTS (SELECT 1 FROM t), TRIM(name), 1, true"
                + " FROM t GROUP BY id, name, price, active");

    assertThat(plan.getColumnLabels())
        .containsExactly(
            "id",
            "name",
            "count",
            "count",
            "upper",
            "price",
            "int4",
            "int8",
            "case",
            "?column?",
            "max",
            "exists",
            "btrim",
            "?column?",
            "?column?");
    // internal names stay unique so rows can be keyed by them
    assertThat(plan.getOutputColumns())
        .containsExactly(
            "id",
            "name",
            "count",
            "count_2",
            "upper",
            "price",
            "int4",
            "int8",
            "case",
            "?column?",
            "max",
            "exists",
            "btrim",
            "?column?_2",
            "?column?_3");
  }

  @Test
  public void parse_MultiRowInsert_ShouldReturnOneInsertPerRow() throws Exception {
    assertThat(
            parser
                .parse(
                    "INSERT INTO t (id, seq, name, price, active) "
                        + "VALUES (1, 2, 'x', 3.5, FALSE), (2, 1, 'y', NULL, NULL)")
                .getOperations())
        .containsExactly(
            Insert.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 2))
                .textValue("name", "x")
                .doubleValue("price", 3.5)
                .booleanValue("active", false)
                .build(),
            Insert.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 2))
                .clusteringKey(Key.ofBigInt("seq", 1))
                .textValue("name", "y")
                .doubleValue("price", null)
                .booleanValue("active", null)
                .build());
  }

  @Test
  public void parse_UpdateWithExtraCondition_ShouldReturnConditionalUpdate() throws Exception {
    assertThat(
            parser
                .parse(
                    "UPDATE t SET name = 'y', price = NULL "
                        + "WHERE id = 1 AND seq = 2 AND active = TRUE")
                .getOperations())
        .containsExactly(
            Update.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 2))
                .textValue("name", "y")
                .doubleValue("price", null)
                .condition(
                    ConditionBuilder.updateIf(
                        Collections.singletonList(
                            ConditionBuilder.column("active").isEqualToBoolean(true))))
                .build());
  }

  @Test
  public void parse_Delete_ShouldReturnDelete() throws Exception {
    assertThat(parser.parse("DELETE FROM t WHERE seq = 2 AND id = 1").getOperations())
        .containsExactly(
            Delete.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 2))
                .condition(ConditionBuilder.deleteIfExists())
                .build());
  }

  @Test
  public void parse_UnsupportedSql_ShouldThrowIllegalArgumentException() throws Exception {
    when(transaction.scan(any())).thenReturn(Collections.singletonList(map(1, 1, "a", 1.0, true)));
    for (String sql :
        new String[] {
          "DELETE FROM t WHERE nope = 1",
          "UPDATE t SET nope = 'x' WHERE id = 1 AND seq = 1 OR active = TRUE",
          "SELECT * FROM t a JOIN t b ON a.id = b.id WHERE name = 'x'",
          "SELECT * FROM (SELECT 1)",
          "SELECT * FROM missing",
          "SELECT nope FROM t",
          "SELECT * FROM t WHERE id = 1 OR nope = 2",
          "SELECT * FROM t ORDER BY nope",
          "SELECT NOPE(name) FROM t",
          "this is not sql",
        }) {
      assertThatThrownBy(() -> parser.parse(sql).execute(transaction))
          .as(sql)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  public void parse_Explain_ShouldDescribePushdownAndInMemorySteps() throws Exception {
    Plan plan =
        parser.parse(
            "EXPLAIN SELECT c.name, COUNT(*) AS n FROM t c JOIN t o ON c.id = o.id "
                + "WHERE o.price > 2 AND (c.seq = 1 OR c.seq = 2) AND c.id = 1 "
                + "GROUP BY c.name ORDER BY n DESC LIMIT 3");

    assertThat(plan.getOutputColumns()).containsExactly("QUERY PLAN");
    assertThat(plan.commandTag(0)).isEqualTo("EXPLAIN");
    List<String> lines = new ArrayList<>();
    for (Map<String, Object> row : plan.execute(transaction)) {
      lines.add((String) row.get("QUERY PLAN"));
    }
    assertThat(lines)
        .containsExactly(
            "Project [name, n]",
            "  -> Limit 3",
            "    -> Sort n DESC",
            "      -> Aggregate [name, n] GROUP BY c.name",
            "        -> Lookup Join (per outer row): ScalarDB Scan ns.t partitionKey={id=c.id} "
                + "conditions=[price > 2.0] projections=[id, seq, name, price, active] AS o",
            "          -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=1} "
                + "clusteringKey={seq=$in1.v} projections=[id, seq, name, price, active] AS c",
            "            -> Values IN (1, 2) AS $in1 (in memory)");
  }

  @Test
  public void parse_TextOrder_ShouldBeScalarDbsCodePointOrder() throws Exception {
    // U+FFFD sorts before U+1F600 by code point and UTF-8 byte, as ScalarDB and PostgreSQL's C
    // collation order them; by UTF-16 code unit (String.compareTo) it would sort after
    stubTable(
        Arrays.asList(
            map(1, 1, "\uD83D\uDE00", 1.0, true),
            map(2, 1, "\uFFFD", 1.0, true),
            map(3, 1, "a", 1.0, true)));
    assertThat(Evaluator.compare("\uFFFD", "\uD83D\uDE00")).isNegative();
    assertThat(parser.parse("SELECT id FROM t ORDER BY name").execute(transaction))
        .containsExactly(map("id", 3), map("id", 2), map("id", 1));
    // an expression, so compared in memory rather than pushed down
    assertThat(
            parser
                .parse("SELECT id FROM t WHERE name || '' > '\uFFFD' ORDER BY id")
                .execute(transaction))
        .containsExactly(map("id", 1));
  }

  @Test
  public void parse_PsqlListTablesQuery_ShouldAnswerFromMetadata() throws Exception {
    // psql \dt public.*, verbatim: OPERATOR(pg_catalog.~), COLLATE, regex, ORDER BY ordinals;
    // the connected namespace is shown as schema public
    Plan plan =
        parser.parse(
            "SELECT n.nspname as \"Schema\", c.relname as \"Name\", "
                + "CASE c.relkind WHEN 'r' THEN 'table' WHEN 'i' THEN 'index' END as \"Type\", "
                + "pg_catalog.pg_get_userbyid(c.relowner) as \"Owner\" "
                + "FROM pg_catalog.pg_class c "
                + "LEFT JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                + "LEFT JOIN pg_catalog.pg_am am ON am.oid = c.relam "
                + "WHERE c.relkind IN ('r','p','t','s','') "
                + "AND n.nspname OPERATOR(pg_catalog.~) '^(public)$' COLLATE pg_catalog.default "
                + "ORDER BY 1,2");

    assertThat(plan.getOperations()).isEmpty();
    assertThat(plan.execute(transaction))
        .containsExactly(
            map("Schema", "public", "Name", "t", "Type", "table", "Owner", "scalardb"));
    // a column a RIGHT or FULL JOIN USING merged is refused where only one side's copy would be
    // read; after INNER or LEFT the left copy is the merged value
    for (String sql :
        new String[] {
          "SELECT oid FROM pg_catalog.pg_am a FULL JOIN pg_catalog.pg_am b USING (oid)",
          "SELECT 1 FROM pg_catalog.pg_am a RIGHT JOIN pg_catalog.pg_am b USING (oid)"
              + " JOIN pg_catalog.pg_am c USING (oid)"
        }) {
      assertThatThrownBy(() -> parser.parse(sql))
          .as(sql)
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    }
    parser.parse("SELECT oid FROM pg_catalog.pg_am a LEFT JOIN pg_catalog.pg_am b USING (oid)");
    parser.parse("SELECT * FROM pg_catalog.pg_am a FULL JOIN pg_catalog.pg_am b USING (oid)");
    // an alias's column list renames the table's first columns; more names than columns is 42P10
    assertThat(
            parser
                .parse("SELECT n FROM pg_catalog.pg_namespace AS ns (x, n) WHERE n = 'public'")
                .execute(transaction))
        .containsExactly(map("n", "public"));
    assertThatThrownBy(() -> parser.parse("SELECT * FROM pg_catalog.pg_am AS a (p, q, r, s, t)"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42P10"));
    // count(c.*) skips a row the outer join extended with NULLs for c; count(*) counts it
    assertThat(
            parser
                .parse(
                    "SELECT count(c.*) AS c, count(*) AS n FROM pg_catalog.pg_namespace n"
                        + " LEFT JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND false"
                        + " WHERE n.nspname = 'public'")
                .execute(transaction))
        .containsExactly(map("c", 0L, "n", 1L));
    assertThat(
            parser
                .parse(
                    "SELECT column_name, data_type, is_nullable, udt_name "
                        + "FROM information_schema.columns "
                        + "WHERE table_name = 't' ORDER BY ordinal_position")
                .execute(transaction))
        .containsExactly(
            map(
                "column_name",
                "id",
                "data_type",
                "integer",
                "is_nullable",
                "NO",
                "udt_name",
                "int4"),
            map(
                "column_name",
                "seq",
                "data_type",
                "bigint",
                "is_nullable",
                "NO",
                "udt_name",
                "int8"),
            map(
                "column_name",
                "name",
                "data_type",
                "text",
                "is_nullable",
                "YES",
                "udt_name",
                "text"),
            map(
                "column_name",
                "price",
                "data_type",
                "double precision",
                "is_nullable",
                "YES",
                "udt_name",
                "float8"),
            map(
                "column_name",
                "active",
                "data_type",
                "boolean",
                "is_nullable",
                "YES",
                "udt_name",
                "bool"));
  }

  @Test
  public void parse_PsqlDescribeTableQueries_ShouldAnswerFromMetadata() throws Exception {
    // psql \d t: find the OID, then columns and indexes, verbatim
    List<Map<String, Object>> found =
        parser
            .parse(
                "SELECT c.oid, n.nspname, c.relname FROM pg_catalog.pg_class c "
                    + "LEFT JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "WHERE c.relname OPERATOR(pg_catalog.~) '^(t)$' COLLATE pg_catalog.default "
                    + "AND pg_catalog.pg_table_is_visible(c.oid) ORDER BY 2, 3")
            .execute(transaction);
    assertThat(found).hasSize(1);
    String oid = String.valueOf(found.get(0).get("oid"));

    List<Map<String, Object>> columns =
        parser
            .parse(
                "SELECT a.attname, pg_catalog.format_type(a.atttypid, a.atttypmod), "
                    + "(SELECT pg_catalog.pg_get_expr(d.adbin, d.adrelid, true) "
                    + " FROM pg_catalog.pg_attrdef d WHERE d.adrelid = a.attrelid "
                    + " AND d.adnum = a.attnum AND a.atthasdef), a.attnotnull, "
                    + "(SELECT c.collname FROM pg_catalog.pg_collation c, pg_catalog.pg_type t "
                    + " WHERE c.oid = a.attcollation AND t.oid = a.atttypid "
                    + " AND a.attcollation <> t.typcollation) AS attcollation, "
                    + "a.attidentity, a.attgenerated FROM pg_catalog.pg_attribute a "
                    + "WHERE a.attrelid = '"
                    + oid
                    + "' AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum")
            .execute(transaction);
    assertThat(columns).hasSize(5);
    assertThat(columns.get(0).values()).containsExactly("id", "integer", null, true, null, "", "");
    assertThat(columns.get(3).values())
        .containsExactly("price", "double precision", null, false, null, "", "");

    List<Map<String, Object>> indexes =
        parser
            .parse(
                "SELECT c2.relname, i.indisprimary, i.indisunique, "
                    + "pg_catalog.pg_get_indexdef(i.indexrelid, 0, true) AS def, "
                    + "pg_catalog.pg_get_constraintdef(con.oid, true) AS con, contype "
                    + "FROM pg_catalog.pg_class c, pg_catalog.pg_class c2, pg_catalog.pg_index i "
                    + "LEFT JOIN pg_catalog.pg_constraint con ON (conrelid = i.indrelid "
                    + "AND conindid = i.indexrelid AND contype IN ('p','u','x')) "
                    + "WHERE c.oid = '"
                    + oid
                    + "' AND c.oid = i.indrelid AND i.indexrelid = c2.oid "
                    + "ORDER BY i.indisprimary DESC, c2.relname")
            .execute(transaction);
    assertThat(indexes)
        .containsExactly(
            map(
                "relname",
                "t_pkey",
                "indisprimary",
                true,
                "indisunique",
                true,
                "def",
                "CREATE UNIQUE INDEX t_pkey ON public.t USING btree (id, seq)",
                "con",
                "PRIMARY KEY (id, seq)",
                "contype",
                "p"),
            map(
                "relname",
                "t_name_idx",
                "indisprimary",
                false,
                "indisunique",
                false,
                "def",
                "CREATE INDEX t_name_idx ON public.t USING btree (name)",
                "con",
                null,
                "contype",
                null));
  }

  @Test
  public void catalog_ShouldTellThePartitionKeyAndClusteringOrder() throws Exception {
    when(admin.getTableMetadata(NS, "o"))
        .thenReturn(
            TableMetadata.newBuilder()
                .addColumn("w", DataType.INT)
                .addColumn("d", DataType.INT)
                .addColumn("o", DataType.INT)
                .addColumn("n", DataType.INT)
                .addPartitionKey("w")
                .addPartitionKey("d")
                .addClusteringKey("o", Scan.Ordering.Order.DESC)
                .addClusteringKey("n")
                .build());
    when(admin.getNamespaceTableNames(NS))
        .thenReturn(new java.util.TreeSet<>(Arrays.asList("o", "t")));
    List<Map<String, Object>> rows =
        parser
            .parse(
                "SELECT c.relname, obj_description(c.oid, 'pg_class') AS d, "
                    + "pg_get_indexdef(i.indexrelid) AS def FROM pg_class c "
                    + "JOIN pg_index i ON i.indrelid = c.oid AND i.indisprimary "
                    + "WHERE c.relname IN ('o', 't') ORDER BY 1")
            .execute(transaction);
    assertThat(rows)
        .containsExactly(
            map(
                "relname",
                "o",
                "d",
                "ScalarDB partition key (w, d), clustering key (o DESC, n)",
                "def",
                "CREATE UNIQUE INDEX o_pkey ON public.o USING btree (w, d, o DESC, n)"),
            map(
                "relname",
                "t",
                "d",
                "ScalarDB partition key (id), clustering key (seq)",
                "def",
                "CREATE UNIQUE INDEX t_pkey ON public.t USING btree (id, seq)"));
  }

  @Test
  public void parse_CatalogQueryBeyondEngine_ShouldFailLikeAnyOther() throws Exception {
    // a UNION over catalog tables runs for real
    Plan union =
        parser.parse(
            "SELECT pubname FROM pg_catalog.pg_publication p WHERE p.puballtables "
                + "UNION SELECT pubname FROM pg_catalog.pg_publication ORDER BY 1");
    assertThat(union.getOutputColumns()).containsExactly("pubname");
    assertThat(union.execute(transaction)).isEmpty();

    // what the engine cannot plan fails, as it would without pg_catalog in it: an empty answer
    // would be made up (todo 057)
    assertThatThrownBy(
            () ->
                parser.parse(
                    "SELECT relname, c.oid AS id, count(*)"
                        + " FROM pg_catalog.pg_class c, json_each('{}') j"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    assertThatThrownBy(
            () -> parser.parse("SELECT * FROM pg_catalog.pg_class EXCEPT ALL SELECT 'x'"))
        .isInstanceOf(IllegalArgumentException.class);
    // an undeclared catalog table does not exist, as PostgreSQL words it
    assertThatThrownBy(() -> parser.parse("SELECT * FROM pg_catalog.pg_nosuch"))
        .hasMessage("relation \"pg_catalog.pg_nosuch\" does not exist")
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42P01"));
    assertThatThrownBy(() -> parser.parse("SELECT * FROM pg_nosuch"))
        .hasMessage("relation \"pg_nosuch\" does not exist");
    // where the frontend cannot tell a placeholder's type, it stays unspecified (0) rather than a
    // wrong guess: now() + $1 is an interval in PostgreSQL, jsonb ? $1 a text
    for (String sql :
        new String[] {
          "SELECT now() + $1", "SELECT CURRENT_DATE - $1", "SELECT '{}'::jsonb ? $1", "SELECT $1"
        }) {
      assertThat(parser.parse(sql, Collections.singletonList(null)).parameterOid(1))
          .as(sql)
          .isZero();
    }
    // a NULL step gives no rows, and the series stops at the end of bigint, as in PostgreSQL
    assertThat(parser.parse("SELECT * FROM generate_series(1, 10, NULL)").execute(transaction))
        .isEmpty();
    assertThat(
            parser
                .parse("SELECT * FROM generate_series(9223372036854775806, 9223372036854775807) g")
                .execute(transaction))
        .hasSize(2);
    assertThat(
            parser
                .parse("SELECT generate_series(9223372036854775806, 9223372036854775807) AS g")
                .execute(transaction))
        .hasSize(2);
    // generate_series is capped in the select list as in FROM
    assertThatThrownBy(
            () ->
                parser.parse("SELECT generate_series(1, 9000000000000000000)").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("54000"));
  }

  @Test
  public void parse_PsqlListDatabasesAndDescribePlus_ShouldAnswerFromMetadata() throws Exception {
    // psql \l as sent to a version-16 server
    assertThat(
            parser
                .parse(
                    "SELECT d.datname as \"Name\", pg_catalog.pg_get_userbyid(d.datdba) as \"Owner\", "
                        + "pg_catalog.pg_encoding_to_char(d.encoding) as \"Encoding\", "
                        + "d.daticulocale as \"Locale\", "
                        + "CASE WHEN pg_catalog.array_length(d.datacl, 1) = 0 THEN '(none)' "
                        + "ELSE pg_catalog.array_to_string(d.datacl, E'\\n') END AS \"Access privileges\" "
                        + "FROM pg_catalog.pg_database d ORDER BY 1")
                .execute(transaction))
        .containsExactly(
            map(
                "Name",
                NS,
                "Owner",
                "scalardb",
                "Encoding",
                "UTF8",
                "Locale",
                null,
                "Access privileges",
                null));

    // psql \d+ table header query: ARRAY(SELECT ... FROM unnest(...) x) and a self LEFT JOIN
    List<Map<String, Object>> found =
        parser
            .parse(
                "SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relname = 't' AND c.relkind = 'r'")
            .execute(transaction);
    List<Map<String, Object>> header =
        parser
            .parse(
                "SELECT c.relkind, pg_catalog.array_to_string(c.reloptions || "
                    + "array(select 'toast.' || x from pg_catalog.unnest(tc.reloptions) x), ', ') "
                    + "AS options, am.amname FROM pg_catalog.pg_class c "
                    + "LEFT JOIN pg_catalog.pg_class tc ON (c.reltoastrelid = tc.oid) "
                    + "LEFT JOIN pg_catalog.pg_am am ON (c.relam = am.oid) WHERE c.oid = '"
                    + found.get(0).get("oid")
                    + "'")
            .execute(transaction);
    assertThat(header).containsExactly(map("relkind", "r", "options", "", "amname", "heap"));
  }

  @Test
  public void parse_CommaJoinOnPartitionKey_ShouldLookUpPerOuterRow() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a, t b WHERE b.id = a.id AND b.seq = 2 "
                + "AND b.price > 0");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name, other]",
            "  -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=2} conditions=[price > 0.0] "
                + "projections=[id, seq, name, price, active] AS b",
            "    -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS a");
    stubTable(Arrays.asList(map(1, 2, "x", 1.0, true), map(2, 2, "y", 1.0, true)));
    when(transaction.scan((Scan) plan.getOperations().get(0)))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true), map(2, 1, "b", 1.0, true), map(3, 1, "c", 1.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(map("name", "a", "other", "x"), map("name", "b", "other", "y"));
  }

  @Test
  public void parse_CommaJoinWithCrossProductInWrittenOrder_ShouldJoinConnectedSourceFirst()
      throws Exception {
    // b has no condition with a; c does, and b joins c: run as a, c, b
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a, t b, t c "
                + "WHERE c.id = a.id AND c.seq = 2 AND b.price = c.price");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name, other]",
            "  -> Hash Join ON c.price = b.price",
            "    -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=2} projections=[id, seq, name, price, active] AS c",
            "      -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS a",
            "    -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS b");
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 5.0, true), map(1, 2, "b", 1.0, true), map(2, 2, "c", 2.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactlyInAnyOrder(
            map("name", "a", "other", "b"),
            map("name", "b", "other", "b"),
            map("name", "c", "other", "c"));
  }

  @Test
  public void parse_CrossProductFeedingKeyedRead_ShouldKeepWrittenOrder() throws Exception {
    // c's full key needs both sides: id from a, seq from b; the cross product only feeds Gets of c
    Plan plan =
        parser.parse(
            "SELECT a.name, c.name AS other FROM t a, t b, t c "
                + "WHERE a.seq = 1 AND b.id = 5 AND c.id = a.id AND c.seq = b.seq");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name, other]",
            "  -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=b.seq} projections=[id, seq, name, price, active] AS c",
            "    -> Nested Loop Join (no condition)",
            "      -> ScalarDB ScanAll ns.t conditions=[seq = 1] "
                + "projections=[id, seq, name, price, active] AS a",
            "      -> ScalarDB Scan ns.t partitionKey={id=5} "
                + "projections=[id, seq, name, price, active] AS b");
  }

  @Test
  public void parse_FeedingCrossProductAndUnavoidableOne_ShouldKeepWrittenOrder() throws Exception {
    // a x b feeds Gets of c; d crosses too, but nothing ties d or e to a, b, c, so no order avoids
    // it, and a new order would undo the feeding one
    String query =
        "SELECT c.name, e.name AS other FROM t a, t b, t c, t d, t e "
            + "WHERE a.seq = 1 AND b.id = 5 AND c.id = a.id AND c.seq = b.seq "
            + "AND d.seq = 3 AND e.id = d.id";
    Plan plan = parser.parse(query);

    assertThat(parser.explain(plan))
        .contains(
            "      -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=b.seq} projections=[id, seq, name, price, active] AS c");
  }

  @Test
  public void parse_CrossProductFeedingKeyedReadOfLaterSource_ShouldKeepWrittenOrder()
      throws Exception {
    // a x b feeds Gets of c, with d (which needs only a) written between them
    Plan plan =
        parser.parse(
            "SELECT c.name FROM t a, t b, t d, t c "
                + "WHERE a.seq = 1 AND b.id = 5 AND d.id = a.id AND c.id = a.id AND c.seq = b.seq");

    assertThat(parser.explain(plan))
        .contains(
            "  -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=b.seq} projections=[id, seq, name, price, active] AS c");
  }

  @Test
  public void parse_ReorderThatLosesKeyedRead_ShouldKeepWrittenOrder() throws Exception {
    // c connects to a by price, but moving c before b turns its Get into a Scan of partition 7
    Plan plan =
        parser.parse(
            "SELECT c.name FROM t a, t b, t c "
                + "WHERE b.id = 5 AND b.seq = 1 AND c.id = 7 AND c.seq = b.seq AND c.price = a.price");

    assertThat(parser.explain(plan))
        .anyMatch(
            line ->
                line.contains("ScalarDB Get ns.t partitionKey={id=7} clusteringKey={seq=b.seq} "))
        .anyMatch(line -> line.contains("Nested Loop Join (no condition)"));
  }

  @Test
  public void parse_FilteredCrossProductAndUnavoidableUnfilteredOne_ShouldKeepWrittenOrder()
      throws Exception {
    // as the filtered case, but d has no filter: no order avoids crossing d, so it is no reason to
    // give up c's Get
    Plan plan =
        parser.parse(
            "SELECT c.name, e.name AS other FROM t a, t b, t c, t d, t e "
                + "WHERE a.seq = 1 AND b.id = 5 AND c.id = a.id AND c.seq = b.seq AND e.id = d.id");

    assertThat(parser.explain(plan))
        .anyMatch(
            line ->
                line.contains(
                    "ScalarDB Get ns.t partitionKey={id=a.id} clusteringKey={seq=b.seq} "));
  }

  @Test
  public void parse_JoinConditionInEveryOrBranch_ShouldJoinByIt() throws Exception {
    // CH-benCHmark Q19 repeats the join condition in each branch
    Plan plan =
        parser.parse(
            "SELECT a.name FROM t a, t b "
                + "WHERE (b.id = a.price AND a.name = 'x') OR (b.id = a.price AND b.name = 'y')");

    assertThat(parser.explain(plan))
        .noneMatch(line -> line.contains("Nested Loop Join (no condition)"))
        .anyMatch(line -> line.contains("partitionKey={id=a.price}"));
  }

  @Test
  public void conjuncts_VolatileBetween_ShouldNotSplit() throws Exception {
    // random() BETWEEN 0.25 AND 0.75 split in two would draw random() twice
    assertThat(
            QueryParser.conjuncts(
                net.sf.jsqlparser.parser.CCJSqlParserUtil.parseCondExpression(
                    "random() BETWEEN 0.25 AND 0.75")))
        .hasSize(1);
    assertThat(
            QueryParser.conjuncts(
                net.sf.jsqlparser.parser.CCJSqlParserUtil.parseCondExpression(
                    "id BETWEEN 1 AND 2")))
        .hasSize(2);
  }

  @Test
  public void parse_FactoredOr_ShouldReturnRowsLikeThreeValuedLogic() throws Exception {
    String from =
        "SELECT x.k, y.v FROM (VALUES (1, 'a'), (2, NULL), (NULL, 'c')) AS x(k, s),"
            + " (VALUES (1, 10), (2, 20), (NULL, 30)) AS y(k, v) WHERE ";
    assertThat(
            parser
                .parse(
                    from
                        + "(x.k = y.k AND x.s = 'a') OR (x.k = y.k AND x.s IS NULL)"
                        + " OR (y.v > 15 AND x.k = y.k) ORDER BY 1")
                .execute(transaction))
        .containsExactly(map("k", 1L, "v", 10L), map("k", 2L, "v", 20L));
    // a branch that is only the common part keeps every row it matches
    assertThat(
            parser
                .parse(from + "x.k = y.k OR (x.k = y.k AND x.s = 'zz') ORDER BY 1")
                .execute(transaction))
        .containsExactly(map("k", 1L, "v", 10L), map("k", 2L, "v", 20L));
  }

  @Test
  public void parse_UnfilteredCrossProductFeedingKeyedRead_ShouldReorder() throws Exception {
    // as CH-benCHmark Q3: all of b is crossed with a to Get c; reordered, c is a Scan and b a Get
    Plan plan =
        parser.parse(
            "SELECT c.name FROM t a, t b, t c "
                + "WHERE a.name = 'x' AND c.id = a.id AND c.seq = b.seq AND b.id = c.price");

    assertThat(parser.explain(plan))
        .noneMatch(line -> line.contains("Nested Loop Join (no condition)"))
        .anyMatch(line -> line.contains("ScalarDB Scan ns.t partitionKey={id=a.id} "));
  }

  @Test
  public void parse_CrossProductOfValuesFeedingKeyedRead_ShouldKeepWrittenOrder() throws Exception {
    // a VALUES list is small with no filter of its own
    Plan plan =
        parser.parse(
            "SELECT c.name FROM t a, (VALUES (1), (2)) AS v(x), t c "
                + "WHERE a.seq = 1 AND c.id = a.id AND c.seq = v.x");

    assertThat(parser.explain(plan))
        .anyMatch(
            line ->
                line.contains("ScalarDB Get ns.t partitionKey={id=a.id} clusteringKey={seq=v.x} "));
  }

  @Test
  public void parse_CrossProductOfDerivedTableFeedingKeyedRead_ShouldKeepWrittenOrder()
      throws Exception {
    // a derived table carries its filter inside
    Plan plan =
        parser.parse(
            "SELECT c.name FROM t a, (SELECT seq FROM t WHERE id = 5) AS v, t c "
                + "WHERE a.seq = 1 AND c.id = a.id AND c.seq = v.seq");

    assertThat(parser.explain(plan))
        .anyMatch(
            line ->
                line.contains(
                    "ScalarDB Get ns.t partitionKey={id=a.id} clusteringKey={seq=v.seq} "));
  }

  @Test
  public void parse_CrossProductFilteredBySubqueryFeedingKeyedRead_ShouldKeepWrittenOrder()
      throws Exception {
    // b's filter holds a subquery; it still restricts b
    Plan plan =
        parser.parse(
            "SELECT c.name FROM t a, t b, t c WHERE a.seq = 1 "
                + "AND b.id IN (SELECT id FROM t WHERE name = 'x') AND c.id = a.id AND c.seq = b.seq");

    assertThat(parser.explain(plan))
        .anyMatch(
            line ->
                line.contains(
                    "ScalarDB Get ns.t partitionKey={id=a.id} clusteringKey={seq=b.seq} "));
  }

  @Test
  public void parse_CrossProductWhoseKeyedReadAnotherOrderKeeps_ShouldReorder() throws Exception {
    // a x b feeds d's Get, but c (joined to a by price) gives d the same key, so a, c, d, b
    Plan plan =
        parser.parse(
            "SELECT d.name FROM t a, t b, t c, t d "
                + "WHERE c.price = a.price AND d.id = a.id AND d.seq = b.seq AND d.seq = c.seq");

    assertThat(parser.explain(plan))
        .noneMatch(line -> line.contains("Nested Loop Join (no condition)"))
        .anyMatch(line -> line.contains("ScalarDB Get ns.t partitionKey={id=a.id} "));
  }

  @Test
  public void parse_OuterJoinWithCrossProduct_ShouldKeepWrittenOrder() throws Exception {
    for (String join : Arrays.asList("RIGHT", "FULL")) {
      assertThat(
              parser.explain(
                  parser.parse(
                      "SELECT a.name FROM t a JOIN t b ON true "
                          + join
                          + " JOIN t c ON c.id = a.id AND b.price = c.price")))
          .as(join)
          .anyMatch(line -> line.contains("Nested Loop Join ON true"));
    }
  }

  @Test
  public void parse_SelectStarOverReorderedSources_ShouldKeepWrittenColumnOrder() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT * FROM t a, (SELECT name AS bn, price AS bp FROM t) b, t c "
                + "WHERE c.id = a.id AND c.seq = 2 AND b.bp = c.price");

    assertThat(parser.explain(plan).get(0))
        .isEqualTo(
            "Project [a.id, a.seq, a.name, a.price, a.active, b.bn, b.bp, "
                + "c.id, c.seq, c.name, c.price, c.active]");
    assertThat(parser.explain(plan)).anyMatch(line -> line.contains("Hash Join"));
  }

  @Test
  public void parse_AvoidableCrossProductAfterTwoSources_ShouldReturnSameRowsAsConnectedOrder()
      throws Exception {
    // c crosses a, b although d connects to a: run as a, b, d, c
    String written =
        "SELECT a.name, b.name AS b, c.name AS c, d.name AS d FROM t a, t b, t c, t d "
            + "WHERE b.id = a.id AND c.price = d.price AND d.id = a.id";
    String connected = written.replace("t c, t d", "t d, t c");
    Plan plan = parser.parse(written);

    assertThat(parser.explain(plan)).isEqualTo(parser.explain(parser.parse(connected)));
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.0, true), map(1, 2, "b", 2.0, true), map(2, 1, "c", 1.0, true)));
    List<Map<String, Object>> rows = plan.execute(transaction);
    assertThat(rows).hasSize(14);
    assertThat(rows)
        .containsExactlyInAnyOrderElementsOf(parser.parse(connected).execute(transaction));
  }

  @Test
  public void parse_ExplicitInnerJoinsWithCrossProduct_ShouldJoinConnectedSourceFirst()
      throws Exception {
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a JOIN t b ON true "
                + "JOIN t c ON c.id = a.id AND c.seq = 2 AND b.price = c.price");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name, other]",
            "  -> Filter true",
            "    -> Hash Join ON c.price = b.price",
            "      -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=a.id} "
                + "clusteringKey={seq=2} projections=[id, seq, name, price, active] AS c",
            "        -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS a",
            "      -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS b");
  }

  @Test
  public void parse_LeftJoinAfterCrossProduct_ShouldKeepWrittenOrder() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a JOIN t b ON true "
                + "LEFT JOIN t c ON c.id = a.id AND b.price = c.price");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name, other]",
            "  -> Left Lookup Join (per outer row): ScalarDB Scan ns.t partitionKey={id=a.id} "
                + "projections=[id, seq, name, price, active] AS c",
            "    -> Nested Loop Join ON true",
            "      -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS a",
            "      -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS b");
  }

  @Test
  public void parse_JoinOnNonKeyColumns_ShouldUseHashJoin() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a JOIN t b ON a.price = b.price AND a.id < b.id");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name, other]",
            "  -> Hash Join ON a.price = b.price AND a.id < b.id",
            "    -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS a",
            "    -> ScalarDB ScanAll ns.t projections=[id, seq, name, price, active] AS b");
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.0, true),
            map(2, 1, "b", 1.0, true),
            map(3, 1, "c", 2.0, true),
            map(4, 1, "d", 1.0, true)));
    assertThat(plan.execute(transaction))
        .containsExactly(
            map("name", "a", "other", "b"),
            map("name", "a", "other", "d"),
            map("name", "b", "other", "d"));
  }

  @Test
  public void open_LimitAfterInMemoryFilter_ShouldStopPullingAndCloseScanner() throws Exception {
    List<Result> rows = new ArrayList<>();
    for (int i = 1; i <= 100; i++) {
      rows.add(map(i, 1, "n" + i, 1.0, i % 2 == 0));
    }
    java.util.Iterator<Result> iterator = rows.iterator();
    java.util.concurrent.atomic.AtomicInteger pulled =
        new java.util.concurrent.atomic.AtomicInteger();
    com.scalar.db.api.TransactionCrudOperable.Scanner scanner =
        mock(com.scalar.db.api.TransactionCrudOperable.Scanner.class);
    when(scanner.one())
        .thenAnswer(
            invocation -> {
              pulled.incrementAndGet();
              return iterator.hasNext()
                  ? java.util.Optional.of(iterator.next())
                  : java.util.Optional.empty();
            });
    org.mockito.Mockito.doReturn(scanner).when(transaction).getScanner(any());

    // "active" is filtered in memory (NOT), so the LIMIT cannot be pushed down
    Plan plan = parser.parse("SELECT name FROM t WHERE NOT active LIMIT 2");
    try (Plan.Cursor cursor = plan.open(transaction)) {
      assertThat(cursor.next()).isEqualTo(map("name", "n1"));
      assertThat(cursor.next()).isEqualTo(map("name", "n3"));
      assertThat(cursor.next()).isNull();
      verify(scanner, never()).close();
    }
    verify(scanner).close();
    assertThat(pulled.get()).isEqualTo(3); // n1, n2 (filtered out), n3; nothing after the limit
  }

  @Test
  public void parse_ShouldBindThenOptimizeIntoLogicalPlan() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT a.name, b.name AS other FROM t a JOIN t b ON b.id = a.id AND b.seq = 2 "
                + "WHERE a.price > 1 AND a.name <> b.name");

    LogicalPlan logical = plan.getLogical();
    assertThat(logical).isNotNull();
    assertThat(logical.sources).extracting(s -> s.qualifier).containsExactly("a", "b");
    assertThat(logical.outputNames).containsExactly("name", "other");
    // pushed to ScalarDB: a.price > 1 (WHERE) and b.seq = 2 (ON)
    assertThat(logical.sources.get(0).pushed)
        .extracting(c -> c.getColumn().getName())
        .containsExactly("price");
    assertThat(logical.sources.get(1).pushed)
        .extracting(c -> c.getColumn().getName())
        .containsExactly("seq");
    // b.id = a.id became a keyed lookup of b; a.name <> b.name stays a WHERE conjunct
    assertThat(logical.sources.get(1).lookupParams.keySet()).containsExactly("id");
    assertThat(logical.joins.get(0).on).isEmpty();
    assertThat(logical.where).extracting(Object::toString).containsExactly("a.name <> b.name");
  }

  @Test
  public void pgNamespace_ConnectedNamespaceWithoutTables_ShouldBeListedAsPublic()
      throws Exception {
    // ScalarDB 3.x's JDBC admin lists only namespaces with tables; Flyway looks for its schema in
    // pg_namespace and, not finding it, tries to create it (#48)
    when(admin.getNamespaceNames()).thenReturn(Collections.emptySet());
    when(admin.getNamespaceTableNames(NS)).thenReturn(Collections.emptySet());
    String sql = "SELECT count(*) AS n FROM pg_catalog.pg_namespace WHERE nspname = 'public'";
    when(admin.namespaceExists(NS)).thenReturn(true);
    assertThat(new QueryParser(admin, NS).parse(sql).execute(transaction))
        .containsExactly(map("n", 1L));
    when(admin.namespaceExists(NS)).thenReturn(false);
    assertThat(new QueryParser(admin, NS).parse(sql).execute(transaction))
        .containsExactly(map("n", 0L));
  }

  @Test
  public void parse_CreateTableWithPartitionKey_ShouldTakeTheRestOfThePrimaryKeyAsClusteringKey()
      throws Exception {
    // {table, its key declaration, partition key, clustering key}: without clustering_key, the
    // primary key columns that partition_key leaves out (#50)
    String[][] cases = {
      {"k1", "(a TEXT, b TEXT, v TEXT, PRIMARY KEY (a, b))", "a", "b"},
      {"k2", "(a TEXT, b TEXT, v TEXT, PRIMARY KEY (a, b)) WITH (partition_key = 'a')", "a", "b"},
      {
        "k3",
        "(a TEXT, b TEXT, v TEXT, PRIMARY KEY (a, b)) WITH (partition_key = 'a, b')",
        "a,b",
        ""
      },
      {
        "k4",
        "(a TEXT, b TEXT, v TEXT, PRIMARY KEY (a, b))"
            + " WITH (partition_key = 'a, b', clustering_key = '')",
        "a,b",
        ""
      },
      {
        "k5",
        "(a TEXT, b TEXT, c TEXT, v TEXT, PRIMARY KEY (a, b, c)) WITH (partition_key = 'a, b')",
        "a,b",
        "c"
      },
      {
        "k6",
        "(a TEXT, b TEXT, c TEXT, v TEXT, PRIMARY KEY (a, b, c))"
            + " WITH (partition_key = 'a, b', clustering_key = 'c')",
        "a,b",
        "c"
      },
      {"k7", "(b TEXT, a TEXT, v TEXT, PRIMARY KEY (a, b)) WITH (partition_key = 'b')", "b", "a"},
    };
    for (String[] c : cases) {
      parser.parse("CREATE TABLE " + c[0] + " " + c[1]).getDdl().run();
      org.mockito.ArgumentCaptor<TableMetadata> metadata =
          org.mockito.ArgumentCaptor.forClass(TableMetadata.class);
      verify(admin).createTable(eq(NS), eq(c[0]), metadata.capture(), eq(false));
      assertThat(String.join(",", metadata.getValue().getPartitionKeyNames()))
          .as(c[1])
          .isEqualTo(c[2]);
      assertThat(String.join(",", metadata.getValue().getClusteringKeyNames()))
          .as(c[1])
          .isEqualTo(c[3]);
    }
  }

  @Test
  public void parse_CreateTableWithKeysOtherThanPrimaryKey_ShouldFailWith42P16() {
    // the ScalarDB key would leave out a PRIMARY KEY column, add one, or repeat one
    for (String sql :
        new String[] {
          "CREATE TABLE r1 (b TEXT, a TEXT, v TEXT, PRIMARY KEY (a, b))"
              + " WITH (partition_key = 'b', clustering_key = '')",
          "CREATE TABLE r2 (a TEXT, b TEXT, v TEXT, PRIMARY KEY (a)) WITH (partition_key = 'a, b')",
          "CREATE TABLE r3 (a TEXT, b TEXT, v TEXT, PRIMARY KEY (a, b))"
              + " WITH (partition_key = 'a', clustering_key = 'v')",
          "CREATE TABLE r4 (a TEXT, b TEXT, v TEXT, PRIMARY KEY (a, b))"
              + " WITH (partition_key = 'a, b', clustering_key = 'b')",
          "CREATE TABLE r5 (a TEXT, b TEXT, v TEXT) WITH (partition_key = 'a', clustering_key = 'a')",
        }) {
      assertThatThrownBy(() -> parser.parse(sql))
          .as(sql)
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42P16"));
    }
  }

  @Test
  public void parse_CreateTableIfNotExistsOnAnExistingTable_ShouldSkipBeforeCheckingIt()
      throws Exception {
    // as PostgreSQL: a re-run startup script is not refused for keys the frontend now checks
    when(admin.tableExists(NS, "t")).thenReturn(true);
    String bad =
        " t (b TEXT, a TEXT, v TEXT, PRIMARY KEY (a, b))"
            + " WITH (partition_key = 'b', clustering_key = '')";
    Plan plan = parser.parse("CREATE TABLE IF NOT EXISTS" + bad);
    assertThat(plan.commandTag(0)).isEqualTo("CREATE TABLE");
    assertThat(plan.notices).containsExactly("relation \"t\" already exists, skipping");
    plan.getDdl().run();
    verify(admin, never()).createTable(any(), any(), any(), anyBoolean());
    // without IF NOT EXISTS the definition is still checked first
    assertThatThrownBy(() -> parser.parse("CREATE TABLE" + bad))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42P16"));
  }

  @Test
  public void parse_CreateTable_ShouldBuildMetadataFromKeysAndOptions() throws Exception {
    Plan plan =
        parser.parse(
            "CREATE TABLE ns.o (customer_id int, order_id bigint, item text, "
                + "amount double precision, paid boolean, PRIMARY KEY (customer_id, order_id)) "
                + "WITH (clustering_key = 'order_id DESC')");
    assertThat(plan.commandTag(0)).isEqualTo("CREATE TABLE");
    plan.getDdl().run();
    verify(admin)
        .createTable(
            NS,
            "o",
            TableMetadata.newBuilder()
                .addColumn("customer_id", DataType.INT)
                .addColumn("order_id", DataType.BIGINT)
                .addColumn("item", DataType.TEXT)
                .addColumn("amount", DataType.DOUBLE)
                .addColumn("paid", DataType.BOOLEAN)
                .addPartitionKey("customer_id")
                .addClusteringKey("order_id", Scan.Ordering.Order.DESC)
                .build(),
            false);

    parser
        .parse(
            "CREATE TABLE IF NOT EXISTS c (id int PRIMARY KEY, name varchar(20), created timestamptz)")
        .getDdl()
        .run();
    verify(admin)
        .createTable(
            NS,
            "c",
            TableMetadata.newBuilder()
                .addColumn("id", DataType.INT)
                .addColumn("name", DataType.TEXT) // varchar(20), its length in column_types
                .addColumn("created", DataType.TIMESTAMPTZ)
                .addPartitionKey("id")
                .build(),
            false); // IF NOT EXISTS is the frontend's: it checks, then creates
    // without a key, kept in the session until ALTER TABLE ... ADD PRIMARY KEY (ColumnDefaultTest)
    assertThat(parser.parse("CREATE TABLE nokey (id int, name text)").notices)
        .anyMatch(n -> n.contains("has no primary key"));
    assertThatThrownBy(
            () ->
                parser
                    .parse("SELECT array_agg(x) FROM (VALUES (NULL::int[])) t(x)")
                    .execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("22004"));
    // found by the full regression run: each fails as in PostgreSQL rather than answering
    for (String[] bad :
        new String[][] {
          {"SELECT power(2.0, '3')", "0A000"},
          {"SELECT 1 WHERE 1 IN (SELECT '1'::text)", "42883"},
          {"SELECT ('{}'::int[])[1][1][1][1][1][1][1]", "54000"},
          {"SELECT interval '1 day' * 'NaN'::float8", "22008"},
          // a condition is boolean: no truth value for a number (found by SQLancer's TLP)
          {"SELECT 1 WHERE 0.5::real", "42804"},
          {"SELECT true AND 2", "42804"},
          {"SELECT 0.5::float8::boolean", "42846"},
          {"SELECT 1 WHERE 'x'::text", "42804"},
          // an aggregate not implemented must not run as a function (none over no rows)
          {"SELECT bit_or(id) FROM t WHERE false", "0A000"},
          // int4 arithmetic overflows also through parentheses; no collation on a boolean
          {"SELECT 1 WHERE (1 = 1) COLLATE \"C\"", "42804"}
        }) {
      assertThatThrownBy(() -> parser.parse(bad[0]).execute(transaction))
          .as(bad[0])
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo(bad[1]));
    }
    assertThatThrownBy(() -> parser.parse("SELECT (2147483647) + (1)").execute(transaction))
        .hasMessageContaining("integer out of range"); // int4 through parentheses too
    // under the C collation (BINARY), upper() and lower() change only ASCII letters
    assertThat(parser.parse("SELECT lower('ÄBC') AS l, upper('äbc') AS u").execute(transaction))
        .containsExactly(map("l", "Äbc", "u", "äBC"));
    // x NOTNULL is x IS NOT NULL (found by differential testing)
    assertThat(
            parser
                .parse("SELECT 1 NOTNULL AS a, NULL NOTNULL AS b, 1 ISNULL AS c")
                .execute(transaction))
        .containsExactly(map("a", true, "b", false, "c", false));
    // a comma binds more loosely than JOIN (found by SQLancer)
    assertThatThrownBy(() -> parser.parse("SELECT 1 FROM t a, t b JOIN t c ON a.id = c.id"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42P01"));
    assertThatThrownBy(() -> parser.parse("SELECT 1 FROM t a, t b RIGHT JOIN t c ON b.id = c.id"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    assertThat(parser.parse("SELECT 1 FROM t a, t b LEFT JOIN t c ON b.id = c.id")).isNotNull();
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE p (a int PRIMARY KEY) PARTITION BY RANGE (a)"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    // a short VALUES row leaves trailing columns NULL, unless they are keys or listed
    for (String sql :
        new String[] {
          "INSERT INTO t VALUES (1)",
          "INSERT INTO t (id, seq, name) VALUES (1, 2)",
          "INSERT INTO t VALUES (1, 2), (3, 4, 'x')"
        }) {
      assertThatThrownBy(() -> parser.parse(sql).execute(transaction))
          .as(sql)
          .isInstanceOf(PgException.class);
    }
    // ScalarDB stores the key columns first: another declared order would move values around
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE late (a int, k int PRIMARY KEY)").getDdl().run())
        .isInstanceOfSatisfying(PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"))
        .hasMessageContaining("(k, a)");
  }

  @Test
  public void parse_CreateTableWithEncrypted_ShouldEncryptThoseColumns() throws Exception {
    parser
        .parse(
            "CREATE TABLE s (id int PRIMARY KEY, ssn text, card text, v int) "
                + "WITH (encrypted = 'ssn, card')")
        .getDdl()
        .run();
    verify(admin)
        .createTable(
            NS,
            "s",
            TableMetadata.newBuilder()
                .addColumn("id", DataType.INT)
                .addColumn("ssn", DataType.TEXT, true)
                .addColumn("card", DataType.TEXT, true)
                .addColumn("v", DataType.INT)
                .addPartitionKey("id")
                .build(),
            false);
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE s (id int PRIMARY KEY) WITH (encrypted = 'nope')"))
        .hasMessage("column \"nope\" named in encrypted does not exist");
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE s (id int PRIMARY KEY) WITH (encrypted = 'id')"))
        .hasMessage("key column \"id\" cannot be encrypted");
  }

  @Test
  public void parse_CreateSchemaThatExists_ShouldFailWith42P06() throws Exception {
    doThrow(new IllegalArgumentException("DB-CORE-10050: The namespace already exists"))
        .when(admin)
        .createNamespace(NS, false);
    // a refusal of an existing namespace that is not "already exists", such as Cluster's
    // privilege check, is passed on as it was
    doThrow(new IllegalArgumentException("DB-AUTH-10000: permission denied"))
        .when(admin)
        .createNamespace("other", false);
    when(admin.namespaceExists(any())).thenReturn(true);

    assertThatThrownBy(() -> parser.parse("CREATE SCHEMA public").getDdl().run())
        .isInstanceOf(PgException.Argument.class)
        .hasMessage("schema \"public\" already exists")
        .satisfies(e -> assertThat(((PgException) e).sqlState()).isEqualTo("42P06"));
    assertThatThrownBy(() -> parser.parse("CREATE SCHEMA other").getDdl().run())
        .hasMessage("DB-AUTH-10000: permission denied")
        .isNotInstanceOf(PgException.class);
  }

  @Test
  public void parse_OtherDdl_ShouldCallAdmin() throws Exception {
    when(admin.getNamespaceTableNames(NS)).thenReturn(Collections.singleton("t"));
    when(admin.namespaceExists(NS)).thenReturn(true);

    parser.parse("CREATE SCHEMA IF NOT EXISTS shop").getDdl().run();
    verify(admin).createNamespace("shop", true);
    parser.parse("CREATE INDEX t_price ON t (price)").getDdl().run();
    verify(admin).createIndex(NS, "t", "price", false);
    parser.parse("DROP INDEX t_name_idx").getDdl().run();
    verify(admin).dropIndex(NS, "t", "name");
    parser.parse("ALTER TABLE t ADD COLUMN note text, ADD flag boolean").getDdl().run();
    verify(admin).addNewColumnToTable(NS, "t", "note", DataType.TEXT);
    verify(admin).addNewColumnToTable(NS, "t", "flag", DataType.BOOLEAN);
    // keywords that PostgreSQL takes as names there, which JSQLParser alone refuses
    parser
        .parse("ALTER TABLE t ADD COLUMN comment text, ADD COLUMN IF NOT EXISTS Set int")
        .getDdl()
        .run();
    verify(admin).addNewColumnToTable(NS, "t", "comment", DataType.TEXT);
    verify(admin).addNewColumnToTable(NS, "t", "set", DataType.INT);
    parser.parse("ALTER TABLE t RENAME COLUMN name TO text").getDdl().run();
    verify(admin).renameColumn(NS, "t", "name", "text");
    parser.parse("TRUNCATE t").getDdl().run();
    verify(admin).truncateTable(NS, "t");
    parser.parse("DROP TABLE IF EXISTS ns.t").getDdl().run();
    verify(admin).dropTable(NS, "t", true);
    // public is the connected namespace, in DDL as in queries
    parser.parse("TRUNCATE public.t").getDdl().run();
    verify(admin, times(2)).truncateTable(NS, "t");
    parser.parse("CREATE SCHEMA public").getDdl().run();
    verify(admin).createNamespace(NS, false);
    assertThatThrownBy(() -> parser.parse("DROP SCHEMA public CASCADE"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("public");
    parser.parse("DROP SCHEMA ns CASCADE").getDdl().run();
    verify(admin).dropNamespace(NS, false);
    parser.parse("CREATE COORDINATOR TABLES").getDdl().run();
    verify(admin).createCoordinatorTables(true);
    assertThat(parser.parse("DROP SCHEMA ns CASCADE").commandTag(0)).isEqualTo("DROP SCHEMA");
    assertThat(parser.parse("SELECT 1").getDdl()).isNull();
  }

  @Test
  public void parse_InListOnPartitionKey_ShouldLookUpEachValue() throws Exception {
    Plan plan =
        parser.parse("SELECT name FROM t WHERE id IN (2, 1, 2, NULL) AND seq = 1 AND price > 0");

    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name]",
            "  -> Lookup Join (per outer row): ScalarDB Get ns.t partitionKey={id=$in1.v} "
                + "clusteringKey={seq=1} conditions=[price > 0.0] "
                + "projections=[id, seq, name, price, active] AS t",
            "    -> Values IN (2, 1) AS $in1 (in memory)");
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.0, true), map(2, 1, "b", 1.0, true), map(3, 1, "c", 1.0, true)));
    assertThat(plan.execute(transaction)).containsExactly(map("name", "b"), map("name", "a"));

    // OR of equalities on the key is the same thing
    assertThat(
            String.join(
                "\n", parser.explain(parser.parse("SELECT name FROM t WHERE id = 1 OR id = 2"))))
        .contains("Values IN (1, 2) AS $in1");
    // an IN on a non-key column stays an in-memory filter
    assertThat(
            String.join(
                "\n", parser.explain(parser.parse("SELECT name FROM t WHERE price IN (1, 2)"))))
        .contains("Filter t.price IN (1, 2)");
  }

  @Test
  public void parse_OrOnOneTable_ShouldPushDisjunctionToScalarDb() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT name FROM t WHERE (price > 5 OR active = TRUE AND seq < 3) AND name LIKE 'a%'");

    Set<AndConditionSet> alternatives = new LinkedHashSet<>();
    alternatives.add(
        ConditionSetBuilder.andConditionSet(
                new HashSet<>(
                    Arrays.asList(
                        ConditionBuilder.column("name").isLikeText("a%", "\\"),
                        ConditionBuilder.column("price").isGreaterThanDouble(5))))
            .build());
    alternatives.add(
        ConditionSetBuilder.andConditionSet(
                new HashSet<>(
                    Arrays.asList(
                        ConditionBuilder.column("name").isLikeText("a%", "\\"),
                        ConditionBuilder.column("active").isEqualToBoolean(true),
                        ConditionBuilder.column("seq").isLessThanBigInt(3))))
            .build());
    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .all()
                .projections("id", "seq", "name", "price", "active")
                .whereOr(alternatives)
                .build());
    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [name]",
            "  -> ScalarDB ScanAll ns.t conditions=[active = true AND name LIKE 'a%' AND seq < 3 OR "
                + "name LIKE 'a%' AND price > 5.0] "
                + "projections=[id, seq, name, price, active] AS t");
    // an OR spanning two tables cannot be pushed down
    assertThat(
            String.join(
                "\n",
                parser.explain(
                    parser.parse(
                        "SELECT a.name FROM t a, t b WHERE b.id = a.id AND (a.price > 1 OR b.price > 1)"))))
        .contains("Filter a.price > 1 OR b.price > 1");
  }

  @Test
  public void parse_SetOperations_ShouldCombineMembers() throws Exception {
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.0, true),
            map(1, 2, "a", 1.0, true),
            map(2, 1, "b", 1.0, true),
            map(3, 1, "c", 1.0, true)));

    Plan union =
        parser.parse(
            "SELECT name FROM t WHERE id = 1 UNION SELECT name FROM t WHERE id = 2 "
                + "ORDER BY 1 DESC LIMIT 5");
    assertThat(parser.explain(union))
        .containsExactly(
            "Limit 5",
            "  -> Sort 1 DESC",
            "    -> Union",
            "      -> Project [name]",
            "        -> ScalarDB Scan ns.t partitionKey={id=1} projections=[id, seq, name, price, active] AS t",
            "      -> Project [name]",
            "        -> ScalarDB Scan ns.t partitionKey={id=2} projections=[id, seq, name, price, active] AS t");
    assertThat(union.getOutputColumns()).containsExactly("name");
    assertThat(union.execute(transaction)).containsExactly(map("name", "b"), map("name", "a"));

    assertThat(
            parser
                .parse(
                    "SELECT name FROM t WHERE id = 1 UNION ALL SELECT name AS other FROM t WHERE id = 2")
                .execute(transaction))
        .containsExactly(map("name", "a"), map("name", "a"), map("name", "b"));
    assertThat(
            parser
                .parse("SELECT name FROM t INTERSECT SELECT name FROM t WHERE id = 1")
                .execute(transaction))
        .containsExactly(map("name", "a"));
    assertThat(
            parser
                .parse("SELECT name FROM t EXCEPT SELECT name FROM t WHERE id = 1")
                .execute(transaction))
        .containsExactly(map("name", "b"), map("name", "c"));
    // INTERSECT binds tighter than UNION: a UNION (b INTERSECT c)
    assertThat(
            String.join(
                "\n",
                parser.explain(
                    parser.parse(
                        "SELECT name FROM t WHERE id = 1 UNION SELECT name FROM t "
                            + "INTERSECT SELECT name FROM t WHERE id = 2"))))
        .startsWith("Union\n  -> Project [name]\n    -> ScalarDB Scan ns.t partitionKey={id=1}")
        .contains("  -> Intersect");
    // VALUES as a member, and a set operation as a subquery
    assertThat(parser.parse("SELECT 1 AS x UNION ALL VALUES (2), (3)").execute(transaction))
        .containsExactly(map("x", 1L), map("x", 2L), map("x", 3L));
    assertThat(
            parser
                .parse("SELECT name FROM t WHERE id IN (SELECT 2 UNION ALL SELECT 3) ORDER BY name")
                .execute(transaction))
        .containsExactly(map("name", "b"), map("name", "c"));
    assertThatThrownBy(() -> parser.parse("SELECT name FROM t UNION SELECT name, id FROM t"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("same number of columns");
  }

  @Test
  public void parse_UpdateByScan_ShouldReadThenUpdateEachRowUnderTheCap() throws Exception {
    Plan plan =
        parser.parse("UPDATE t SET price = price * 2, active = FALSE WHERE id = 1 AND NOT active");

    assertThat(plan.getWrite()).isNotNull();
    assertThat(plan.commandTag(3)).isEqualTo("UPDATE 3");
    assertThat(parser.explain(plan))
        .containsExactly(
            "Update ns.t: one ScalarDB Update per row read",
            "  -> Project [id, seq, $1, $2]",
            "    -> Filter NOT t.active",
            "      -> ScalarDB Scan ns.t partitionKey={id=1} projections=[id, seq, name, price, active] AS t");
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(1, 2, "b", 0.5, false)));
    assertThat(plan.executeWrite(transaction, 10)).isEqualTo(1);
    verify(transaction)
        .mutate(
            Collections.singletonList(
                Update.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 1))
                    .clusteringKey(Key.ofBigInt("seq", 2))
                    .doubleValue("price", 1.0)
                    .booleanValue("active", false)
                    .build()));

    // the cap is checked before anything is written
    Plan all = parser.parse("UPDATE t SET active = TRUE WHERE id = 1");
    assertThatThrownBy(() -> all.executeWrite(transaction, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("max_rows_per_write");
    verify(transaction, times(1)).mutate(any());
    // a key change is a Delete of the old key and an Insert under the new one, one row in the tag
    org.mockito.Mockito.clearInvocations(transaction);
    assertThat(
            parser
                .parse("UPDATE t SET seq = 5 WHERE id = 1 AND seq = 1")
                .executeWrite(transaction, 10))
        .isEqualTo(1);
    @SuppressWarnings("unchecked")
    org.mockito.ArgumentCaptor<List<com.scalar.db.api.Mutation>> moved =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(transaction).mutate(moved.capture());
    assertThat(moved.getValue()).hasSize(2);
    assertThat(moved.getValue().get(0)).isInstanceOf(com.scalar.db.api.Delete.class);
    assertThat(moved.getValue().get(0).getClusteringKey()).contains(Key.ofBigInt("seq", 1));
    assertThat(moved.getValue().get(1)).isInstanceOf(com.scalar.db.api.Insert.class);
    assertThat(moved.getValue().get(1).getClusteringKey()).contains(Key.ofBigInt("seq", 5));
    // a cast to char(n), varchar(n) or numeric(p,s) reports the modifier, so char(n) is padded
    assertThat(
            parser
                .parse(
                    "SELECT 'ab'::char(5) AS c, 'x'::varchar(3) AS v, 1::numeric(10,2) AS n, 1::int AS i")
                .outputTypmods())
        .containsExactly(9, 7, (10 << 16 | 2) + 4, -1);
    // ordered-set aggregates are refused at planning, even over no rows
    assertThatThrownBy(
            () ->
                parser.parse(
                    "select percent_rank(0) within group (order by x) from generate_series(1,0) x"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    // a subscripted target assigns one element; it is refused rather than overwriting the column
    for (String sql :
        new String[] {
          "UPDATE t SET price['a'] = '1' WHERE id = 1 AND seq = 1",
          "UPDATE t SET price[2] = 1 WHERE id = 1",
          "INSERT INTO t (id, seq, price[1]) VALUES (1, 1, 2)",
          "INSERT INTO t VALUES (1, 1, 2) ON CONFLICT (id, seq) DO UPDATE SET price[1] = 3"
        }) {
      assertThatThrownBy(() -> parser.parse(sql))
          .as(sql)
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    }
  }

  @Test
  public void execute_JsonOperatorsAndFunctions_ShouldFollowPostgres() throws Exception {
    String j = "'{\"a\": {\"b\": [10, \"s\"]}, \"n\": 1.50, \"t\": \"x\"}'::jsonb";
    assertThat(
            parser
                .parse(
                    "SELECT "
                        + j
                        + " -> 'a' -> 'b' ->> 0 AS b0, "
                        + j
                        + " #>> '{a,b,1}' AS b1, "
                        + j
                        + " ->> 'n' AS n, "
                        + j
                        + " -> 'zz' AS zz, "
                        + j
                        + " @> '{\"t\": \"x\"}' AS has, "
                        + j
                        + " ? 'n' AS k, ("
                        + j
                        + " || '{\"z\": null}') - 'a' AS edited, jsonb_typeof("
                        + j
                        + " -> 'a') AS kind")
                .execute(transaction))
        .containsExactly(
            map(
                "b0",
                "10",
                "b1",
                "s",
                "n",
                "1.50",
                "zz",
                null,
                "has",
                true,
                "k",
                true,
                "edited",
                Json.cast("{\"n\": 1.50, \"t\": \"x\", \"z\": null}", true),
                "kind",
                "object"));
    // jsonb prints sorted by key length then bytes; json keeps its order and " : "
    assertThat(
            parser
                .parse(
                    "SELECT jsonb_build_object('bb', 1, 'a', ARRAY[1, 2], 'B', true)::text AS b,"
                        + " json_build_object('b', 1, 'a', 'x')::text AS j,"
                        + " '{\"b\":1,\"a\":2}'::json::text AS v")
                .execute(transaction))
        .containsExactly(
            map(
                "b",
                "{\"B\": true, \"a\": [1, 2], \"bb\": 1}",
                "j",
                "{\"b\" : 1, \"a\" : \"x\"}",
                "v",
                "{\"b\":1,\"a\":2}"));
    // a json value built from parts keeps each part's text, a jsonb part printed as jsonb
    assertThat(
            parser
                .parse(
                    "SELECT json_build_object('e', '{\"x\":1}'::jsonb, 'f', '[1,2]'::json)::text"
                        + " AS o, json_build_array(ARRAY[1, 2], 1.50)::text AS a")
                .execute(transaction))
        .containsExactly(map("o", "{\"e\" : {\"x\": 1}, \"f\" : [1,2]}", "a", "[[1,2], 1.50]"));
    assertThat(
            parser
                .parse("SELECT json_array_elements_text('[1e2, [1,2]]') AS v")
                .execute(transaction))
        .containsExactly(map("v", "1e2"), map("v", "[1,2]"));
    assertThatThrownBy(() -> parser.parse("SELECT json_array_elements('[1]')::text"))
        .hasMessageContaining("set-returning function inside an expression");
    // no implicit casts between text and numbers, except for a quoted literal
    for (String sql :
        new String[] {
          "SELECT length(42)", "SELECT 3 || 4.0", "SELECT 1 WHERE 1 = (SELECT '1'::text)"
        }) {
      assertThatThrownBy(() -> parser.parse(sql).execute(transaction))
          .as(sql)
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42883"));
    }
    assertThat(parser.parse("SELECT 3 || 'a' AS a WHERE 1 = '1'").execute(transaction))
        .containsExactly(map("a", "3a"));
    // BC dates: read and written with the era, the year counted without a year 0
    assertThat(
            parser
                .parse(
                    "SELECT DATE '2020-08-11 BC'::text AS d, EXTRACT(YEAR FROM DATE '2020-08-11 BC')"
                        + " AS y, (DATE '0001-01-01' - 1)::text AS p")
                .execute(transaction))
        .containsExactly(map("d", "2020-08-11 BC", "y", -2020L, "p", "0001-12-31 BC"));
    assertThat(
            parser
                .parse(
                    "SELECT EXTRACT(EPOCH FROM DATE '1970-01-02')::text AS e,"
                        + " date_part('second', TIMESTAMP '2020-01-01 00:00:05.5') AS s")
                .execute(transaction))
        .containsExactly(map("e", "86400", "s", 5.5));
    assertThatThrownBy(
            () -> parser.parse("SELECT EXTRACT(HOUR FROM DATE '2020-08-11')").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    assertThatThrownBy(() -> parser.parse("SELECT DATE '4714-11-23 BC'").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("22008"));
    // a bit-string literal holds only binary digits, and nothing is in an empty one
    assertThatThrownBy(() -> parser.parse("SELECT b'12'").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("22P02"));
    assertThat(parser.parse("SELECT position(B'' IN B'') AS p").execute(transaction))
        .containsExactly(map("p", 0L));
    // "char" is one byte: \\ooo or the first byte, written \\ooo past ASCII
    assertThat(
            parser
                .parse("SELECT '\\101'::\"char\" AS a, 'abc'::\"char\" AS b, 'é'::\"char\" AS c")
                .execute(transaction))
        .containsExactly(map("a", "A", "b", "a", "c", "\\303"));
    // json extraction keeps the text as written (strings re-escaped, the last duplicate key); jsonb
    // normalises
    String raw =
        "'{\"a\" : [1 ,{\"c\" :  -0.10 }], \"a\": {\"b\":1e2}, \"s\": \"x\\u0041\"}'::json";
    assertThat(
            parser
                .parse(
                    "SELECT "
                        + raw
                        + " -> 'a' AS a, "
                        + raw
                        + " #> '{a,b}' AS b, "
                        + raw
                        + " ->> 's' AS s, json_extract_path_text('[1, [2 ,3]]', '-1') AS e,"
                        + " '{\"a\" : [1 ,2]}'::jsonb -> 'a' AS n")
                .execute(transaction))
        .extracting(
            r ->
                r.values().stream()
                    .map(String::valueOf)
                    .collect(java.util.stream.Collectors.toList()))
        .containsExactly(Arrays.asList("{\"b\":1e2}", "1e2", "xA", "[2 ,3]", "[1, 2]"));
    // ^ binds tighter than * / % and associates to the left, as in PostgreSQL
    assertThat(
            parser
                .parse("SELECT 2 * 3 ^ 2 AS a, 2 ^ 3 ^ 2 AS b, 64 / 2 ^ 3 AS c, 2 * 3 ^ 2 ^ 2 AS d")
                .execute(transaction))
        .containsExactly(map("a", 18.0, "b", 64.0, "c", 8.0, "d", 162.0));
    // the empty grouping set yields its row over no input, grouping columns NULL, GROUPING() 1
    assertThat(
            parser
                .parse(
                    "SELECT x, count(*) AS n, grouping(x) AS g FROM generate_series(1, 0) AS s(x)"
                        + " GROUP BY ROLLUP(x)")
                .execute(transaction))
        .containsExactly(map("x", null, "n", 0L, "g", 1L));
    // smallint op smallint stays smallint and overflows; casts to oid keep its range
    for (String sql :
        new String[] {
          "SELECT 32767::int2 + 1::int2",
          "SELECT 4567890123456789::int8::oid",
          "SELECT '4294967296'::oid"
        }) {
      assertThatThrownBy(() -> parser.parse(sql).execute(transaction))
          .as(sql)
          .isInstanceOf(ArithmeticException.class);
    }
    assertThat(
            parser
                .parse("SELECT 32767::int2 + 1 AS i, (-1)::int4::oid AS o, '-1'::oid AS t")
                .execute(transaction))
        .containsExactly(map("i", 32768, "o", 4294967295L, "t", 4294967295L));
    // array_length and array_upper take a dimension; array_to_string skips or replaces NULLs
    assertThat(
            parser
                .parse(
                    "SELECT array_length(array[[1,2,3],[4,5,6]], 2) AS l2,"
                        + " array_length(array[1,2,3], 2) AS none,"
                        + " array_upper(array[[1,2,3],[4,5,6]], 2) AS u2,"
                        + " array_to_string(array[1,2,NULL,6], ',') AS s,"
                        + " array_to_string(array[1,2,NULL,6], ',', '*') AS r,"
                        + " array_to_string(array[1,2], NULL) AS n,"
                        + " array_to_string(array[[1,2],[3,4]], ',') AS f")
                .execute(transaction))
        .containsExactly(
            map(
                "l2", 3L, "none", null, "u2", 3L, "s", "1,2,6", "r", "1,2,*,6", "n", null, "f",
                "1,2,3,4"));
    // jsonb subscripts read as -> does: a key, an index from 0 or the end, a numeric key on an
    // object
    assertThat(
            parser
                .parse(
                    "SELECT ('{\"a\":{\"b\":[1,2]}}'::jsonb)['a']['b'][-1] AS l,"
                        + " ('[1,2]'::jsonb)['1'] AS t, ('{\"1\":5}'::jsonb)[1] AS k,"
                        + " ('[1]'::jsonb)['x'] AS n")
                .execute(transaction))
        .containsExactly(
            map(
                "l",
                Json.cast("2", true),
                "t",
                Json.cast("2", true),
                "k",
                Json.cast("5", true),
                "n",
                null));
    assertThatThrownBy(() -> parser.parse("SELECT ('{}'::json)['a']").execute(transaction))
        .hasMessageContaining("does not support subscripting");
    // chains JSQLParser misreads: -> -1 -> (a sign) and (j -> 'a') -> (a lambda)
    assertThat(
            parser
                .parse(
                    "SELECT '[1,{\"b\":[3]}]'::jsonb -> -1 -> 'b' AS s,"
                        + " ('{\"a\":{\"b\":1}}'::jsonb -> 'a') -> 'b' AS p")
                .execute(transaction))
        .containsExactly(map("s", Json.cast("[3]", true), "p", Json.cast("1", true)));
    assertThat(
            parser
                .parse(
                    "SELECT k, json_agg(v ORDER BY v)::text AS vs,"
                        + " jsonb_object_agg(k, v ORDER BY v)::text AS o"
                        + " FROM (VALUES ('x', 2), ('x', 1), ('y', NULL)) AS t(k, v)"
                        + " GROUP BY k ORDER BY k")
                .execute(transaction))
        .containsExactly(
            map("k", "x", "vs", "[1, 2]", "o", "{\"x\": 2}"), // the last value of a key wins
            map("k", "y", "vs", "[null]", "o", "{\"y\": null}"));
    assertThat(
            parser
                .parse(
                    "SELECT t.id, e.v FROM (VALUES (1, '[\"b\", \"a\"]'), (2, '[]')) AS t(id, j),"
                        + " jsonb_array_elements_text(t.j::jsonb) AS e(v) ORDER BY t.id, e.v")
                .execute(transaction))
        .containsExactly(map("id", 1L, "v", "a"), map("id", 1L, "v", "b"));
  }

  @Test
  public void parse_GroupingExpressionWrittenAnotherWay_ShouldMatchLikePostgres() throws Exception {
    // CH-benCHmark Q22: GROUP BY substring(x from 1 for 1) ... ORDER BY substring(x, 1, 1)
    assertThat(
            parser
                .parse(
                    "SELECT substring(v from 1 for 1) AS c, count(*) AS n"
                        + " FROM (VALUES ('ab'), ('ac'), ('b')) AS x(v)"
                        + " GROUP BY substring(v from 1 for 1) ORDER BY SUBSTRING(V, 1, 1) DESC")
                .execute(transaction))
        .containsExactly(map("c", "b", "n", 1L), map("c", "a", "n", 2L));
    parser.parse("SELECT UPPER(name) FROM t GROUP BY upper(NAME)");
    assertThatThrownBy(
            () ->
                parser.parse(
                    "SELECT substring(name from 2 for 1) FROM t GROUP BY substring(name, 1, 1)"))
        .hasMessageContaining("must appear in the GROUP BY clause");
    // under ROLLUP execution nulls the total row's expression by its exact text: refused, not a
    // wrong non-NULL total
    assertThatThrownBy(
            () -> parser.parse("SELECT UPPER(name), count(*) FROM t GROUP BY ROLLUP(upper(name))"))
        .hasMessageContaining("must appear in the GROUP BY clause");
  }

  @Test
  public void parse_InvalidGrouping_ShouldFailLikePostgres() throws Exception {
    assertThatThrownBy(() -> parser.parse("SELECT id, name FROM t GROUP BY id"))
        .hasMessageContaining("must appear in the GROUP BY clause");
    assertThatThrownBy(() -> parser.parse("SELECT count(*), name FROM t"))
        .hasMessageContaining("must appear in the GROUP BY clause");
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t WHERE max(price) > 1"))
        .hasMessageContaining("not allowed in WHERE");
    assertThatThrownBy(() -> parser.parse("SELECT max(count(*)) FROM t GROUP BY id"))
        .hasMessageContaining("cannot be nested");
    assertThatThrownBy(() -> parser.parse("SELECT count(*) FROM t GROUP BY id ORDER BY name"))
        .hasMessageContaining("must appear in the GROUP BY clause");
    assertThatThrownBy(() -> parser.parse("SELECT max(id) FILTER (WHERE sum(price) > 0) FROM t"))
        .hasMessageContaining("not allowed in FILTER");
    assertThatThrownBy(
            () -> parser.parse("SELECT string_agg(DISTINCT name, ',' ORDER BY name || 'x') FROM t"))
        .hasMessageContaining("must appear in argument list");
    assertThatThrownBy(
            () ->
                parser.parse(
                    "SELECT count(*) OVER w FROM t WINDOW w AS (ORDER BY id), w AS (ORDER BY id)"))
        .hasMessageContaining("window \"w\" is already defined");
    assertThat(parser.parse("SELECT count(*) c FROM t GROUP BY id ORDER BY c, id, max(seq)"))
        .isNotNull();
    // a set operation sorts by a result column's name or position only; WITH TIES needs ORDER BY
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t UNION SELECT seq FROM t ORDER BY seq"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42703"));
    assertThatThrownBy(
            () -> parser.parse("SELECT id FROM t UNION SELECT seq FROM t ORDER BY id + 1"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t FETCH FIRST 1 ROW WITH TIES"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42601"));
    assertThatThrownBy(() -> parser.parse("SELECT grouping(id) FROM t"))
        .hasMessageContaining("arguments to GROUPING must be grouping expressions");
    assertThatThrownBy(() -> parser.parse("SELECT (SELECT grouping(t.id)) FROM t GROUP BY id"))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    // the whole primary key grouped lets the other columns through (functional dependency), and
    // grouped expressions may be reused as a whole
    assertThat(parser.parse("SELECT id, seq, name, price * 2 FROM t GROUP BY id, seq").getWrite())
        .isNull();
    assertThat(parser.parse("SELECT price * 2, count(*) FROM t GROUP BY price * 2").getWrite())
        .isNull();
    assertThat(parser.parse("SELECT id, count(*) OVER () FROM t GROUP BY id").getWrite()).isNull();
  }

  @Test
  public void parse_DecimalLiteralAgainstIntegerColumn_ShouldCompareInMemory() throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(2, 1, "b", 2.5, false)));
    Plan plan = parser.parse("SELECT id FROM t WHERE id > 1.5 AND id < 2.5");
    assertThat(parser.explain(plan).get(0)).doesNotContain("partitionKey");
    assertThat(plan.execute(transaction)).containsExactly(map("id", 2));
    // text that is not a number still fails as PostgreSQL does
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t WHERE id = 'abc'").execute(transaction))
        .hasMessageContaining("invalid input syntax for type integer");
  }

  @Test
  public void parse_IdentifiersAndDdlChecks_ShouldFollowPostgres() throws Exception {
    assertThat(QueryParser.unquote("\"we\"\"ird\"")).isEqualTo("we\"ird");
    assertThat(QueryParser.quoteIfNeeded("T92 Mixed")).isEqualTo("\"T92 Mixed\"");
    assertThat(QueryParser.quoteIfNeeded("plain_1")).isEqualTo("plain_1");
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE d (id INT, v INT, v TEXT, PRIMARY KEY (id))"))
        .hasMessageContaining("specified more than once");
    // no array column: the element type alone would take array values as scalars
    for (String sql :
        new String[] {
          "CREATE TABLE d (id INT PRIMARY KEY, a INT[])",
          "CREATE TABLE d (id INT PRIMARY KEY, a TEXT[][])",
          "ALTER TABLE t ADD COLUMN tags TEXT[]"
        }) {
      assertThatThrownBy(() -> parser.parse(sql))
          .as(sql)
          .isInstanceOfSatisfying(
              PgException.class, e -> assertThat(e.sqlState()).isEqualTo("0A000"));
    }
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE d (id INT, \"a\" INT, \"A\" INT, PRIMARY KEY (id))"))
        .hasMessageContaining("differing only in case");
    assertThat(parser.parse("SELECT USER AS u").execute(transaction))
        .containsExactly(map("u", "scalardb"));
    // DEFAULT in VALUES is the (non-existent) column default, so NULL
    assertThat(
            parser
                .parse("INSERT INTO t VALUES (1, 2, DEFAULT, 1.0, true)")
                .getOperations()
                .get(0)
                .toString())
        .contains("name, value=null");
  }

  @Test
  public void parse_CreateTableWithConstraintsAndModifiers_ShouldNoticeWhatIsNotEnforced()
      throws Exception {
    Plan plan =
        parser.parse(
            "CREATE TABLE n (id INT NOT NULL, v INT NOT NULL CHECK (v > 0), u INT UNIQUE,"
                + " d INT DEFAULT NULL, c CHAR(5), m NUMERIC(10,2), s SMALLINT, f FLOAT(10),"
                + " g INT GENERATED BY DEFAULT AS IDENTITY, PRIMARY KEY (id), UNIQUE (v, u))");
    assertThat(plan.notices)
        .anyMatch(n -> n.startsWith("NOT NULL on column \"v\""))
        .noneMatch(n -> n.startsWith("NOT NULL on column \"id\""))
        .anyMatch(n -> n.startsWith("CHECK on column \"v\""))
        .anyMatch(n -> n.startsWith("UNIQUE on column \"u\""))
        .noneMatch(n -> n.contains("DEFAULT")) // DEFAULT NULL is what an omitted column reads
        // char(5), numeric(10,2) and smallint are kept as declared now
        .noneMatch(n -> n.startsWith("CHAR on column \"c\""))
        .noneMatch(n -> n.startsWith("NUMERIC on column \"m\""))
        .noneMatch(n -> n.startsWith("SMALLINT on column \"s\""))
        .anyMatch(n -> n.startsWith("identity on column \"g\""))
        .anyMatch(n -> n.contains("UNIQUE (v, u)"));
    assertThat(plan.notices).hasSize(5);
    // on a new column, the existing rows would read NULL rather than the default: refused
    assertThatThrownBy(() -> parser.parse("ALTER TABLE t ADD COLUMN v INT DEFAULT 7"))
        .hasMessageContaining("DEFAULT on new column \"v\"");
    plan.getDdl().run();
    org.mockito.ArgumentCaptor<TableMetadata> metadata =
        org.mockito.ArgumentCaptor.forClass(TableMetadata.class);
    verify(admin).createTable(eq(NS), eq("n"), metadata.capture(), eq(false));
    assertThat(metadata.getValue().getColumnDataType("f")).isEqualTo(DataType.FLOAT);
    // numeric(10,2) is a bigint holding the value times 100, its type recorded in column_types
    assertThat(metadata.getValue().getColumnDataType("m")).isEqualTo(DataType.BIGINT);
    assertThat(parser.parse("CREATE TABLE p (id INT, PRIMARY KEY (id))").notices).isEmpty();
    // DEC(5,1) is the same type, though the parser keeps its modifiers apart from its name
    Plan dec = parser.parse("CREATE TABLE q (id INT, d DEC(5,1), PRIMARY KEY (id))");
    assertThat(dec.notices).isEmpty();
    dec.getDdl().run();
    verify(admin).createTable(eq(NS), eq("q"), metadata.capture(), eq(false));
    assertThat(metadata.getValue().getColumnDataType("d")).isEqualTo(DataType.BIGINT);
  }

  @Test
  public void parse_CreateTable_ShouldRefuseWhatPostgresRefusesOrScalarDbCannotKeep()
      throws Exception {
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE d (id INT, v VARCHAR(10485761), PRIMARY KEY (id))"))
        .hasMessage("length for type varchar cannot exceed 10485760");
    assertThatThrownBy(() -> parser.parse("CREATE TABLE d (id INT, v CHAR(0), PRIMARY KEY (id))"))
        .hasMessage("length for type char must be at least 1");
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE d (id INT, v NUMERIC(1001), PRIMARY KEY (id))"))
        .hasMessage("NUMERIC precision 1001 must be between 1 and 1000");
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE d (id INT, v NUMERIC(10, 1001), PRIMARY KEY (id))"))
        .hasMessage("NUMERIC scale 1001 must be between -1000 and 1000");
    // names PostgreSQL would truncate: ScalarDB keeps the full name, and adds before_ to columns
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE " + "t".repeat(64) + " (id INT, PRIMARY KEY (id))"))
        .hasMessageContaining("is too long: at most 63 bytes");
    assertThatThrownBy(
            () ->
                parser.parse(
                    "CREATE TABLE d (id INT, " + "c".repeat(57) + " INT, PRIMARY KEY (id))"))
        .hasMessageContaining("is too long: at most 56 bytes");
    assertThatThrownBy(() -> parser.parse("ALTER TABLE t ADD COLUMN " + "c".repeat(57) + " INT"))
        .hasMessageContaining("is too long: at most 56 bytes");
    assertThat(
            parser.parse(
                    "CREATE TABLE "
                        + "t".repeat(63)
                        + " (id INT, "
                        + "c".repeat(56)
                        + " INT, at TIMESTAMP(3), PRIMARY KEY (id))")
                .notices)
        .isEmpty();
    // ScalarDB keeps milliseconds: said at CREATE TABLE unless the declaration asks for no more
    assertThat(parser.parse("CREATE TABLE d (id INT, at TIMESTAMP, PRIMARY KEY (id))").notices)
        .anyMatch(n -> n.startsWith("TIMESTAMP on column \"at\""));
    assertThat(parser.parse("CREATE TABLE d (id INT, at TIMESTAMPTZ(6), PRIMARY KEY (id))").notices)
        .anyMatch(n -> n.startsWith("TIMESTAMP on column \"at\""));
  }

  @Test
  public void execute_UncorrelatedSubquery_ShouldRunOnce() throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(2, 2, "b", 2.5, false)));
    String once =
        String.join(
            "\n",
            parser
                .parse("EXPLAIN ANALYZE SELECT id FROM t WHERE price IN (SELECT price FROM t)")
                .execute(transaction)
                .stream()
                .map(r -> String.valueOf(r.get("QUERY PLAN")))
                .collect(java.util.stream.Collectors.toList()));
    assertThat(once).contains("Subquery").doesNotContain("loops="); // evaluated once: no loops
    String perRow =
        String.join(
            "\n",
            parser
                .parse(
                    "EXPLAIN ANALYZE SELECT id FROM t WHERE price IN"
                        + " (SELECT t2.price FROM t t2 WHERE t2.id = t.id)")
                .execute(transaction)
                .stream()
                .map(r -> String.valueOf(r.get("QUERY PLAN")))
                .collect(java.util.stream.Collectors.toList()));
    assertThat(perRow).contains("loops=2");
  }

  @Test
  public void parse_SetOperationTypes_ShouldMatchOrFail() throws Exception {
    assertThat(parser.parse("SELECT '7' UNION SELECT 7").execute(transaction))
        .containsExactly(map("?column?", 7));
    assertThat(parser.parse("SELECT 7 UNION SELECT '7'").outputOids()).containsExactly(23);
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t UNION SELECT name FROM t"))
        .hasMessageContaining("UNION types integer and text cannot be matched");
    assertThatThrownBy(() -> parser.parse("SELECT 1 UNION SELECT 'a'").execute(transaction))
        .hasMessageContaining("invalid input syntax for type integer: \"a\"");
  }

  @Test
  public void execute_PrecisionCasts_ShouldRoundLikePostgres() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT '2024-01-01 12:34:56.789+00'::timestamptz(0)::text AS a,"
                        + " '2024-01-01 12:34:56.75'::timestamp(1)::text AS b,"
                        + " '12:34:56.789'::time(0)::text AS c,"
                        + " '2024-01-01 23:59:59.9'::timestamp(0)::text AS d")
                .execute(transaction))
        .containsExactly(
            map(
                "a",
                "2024-01-01 12:34:57+00",
                "b",
                "2024-01-01 12:34:56.8",
                "c",
                "12:34:57",
                "d",
                "2024-01-02 00:00:00"));
  }

  @Test
  public void parse_TextColumnComparedWithNumber_ShouldFailLikePostgres() throws Exception {
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t WHERE name = 1"))
        .hasMessage("operator does not exist: text = integer");
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t WHERE 2.5 < name"))
        .hasMessage("operator does not exist: text < numeric");
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t WHERE name IN (1, 2)"))
        .hasMessage("operator does not exist: text IN integer");
    assertThatThrownBy(
            () -> parser.parse("SELECT x.name FROM (SELECT name FROM t) x WHERE x.name = -1"))
        .hasMessage("operator does not exist: text = integer");
    // an untyped literal and an integer column are fine, as in PostgreSQL
    assertThat(parser.parse("SELECT id FROM t WHERE id = '1' AND name = '1'")).isNotNull();
  }

  @Test
  public void parse_SilentlyDifferentClauses_ShouldFailOrWarn() throws Exception {
    assertThatThrownBy(() -> parser.parse("SELECT count(*) FROM t TABLESAMPLE SYSTEM (10)"))
        .hasMessageContaining("TABLESAMPLE");
    assertThatThrownBy(() -> parser.parse("SELECT 'b' COLLATE \"en_US\" AS c").execute(transaction))
        .hasMessageContaining("collation");
    assertThat(parser.parse("SELECT 'b' COLLATE \"C\" AS c").execute(transaction))
        .containsExactly(map("c", "b"));
    // a column has ScalarDB's one collation, so a definition may name only "default"
    assertThatThrownBy(
            () -> parser.parse("CREATE TABLE x (id int PRIMARY KEY, n text COLLATE \"C\")"))
        .isInstanceOf(PgException.class)
        .hasMessageContaining("for a column");
    assertThat(parser.parse("CREATE TABLE x (id int PRIMARY KEY, n text COLLATE \"default\")"))
        .isNotNull();
    assertThatThrownBy(() -> parser.parse("SELECT DISTINCT name FROM t ORDER BY price"))
        .hasMessageContaining("for SELECT DISTINCT");
    assertThat(parser.parse("SELECT DISTINCT name FROM t ORDER BY name").getWrite()).isNull();
    assertThatThrownBy(() -> parser.parse("CREATE TEMP TABLE x (id INT PRIMARY KEY)"))
        .hasMessageContaining("Temporary tables");
    assertThatThrownBy(() -> parser.parse("SELECT id INTO copy FROM t"))
        .hasMessageContaining("SELECT INTO");
    assertThatThrownBy(
            () ->
                parser.parse(
                    "SELECT * FROM (WITH d AS (DELETE FROM t WHERE id = 1 RETURNING id)"
                        + " SELECT * FROM d) s"))
        .hasMessageContaining("must be at the top level");
    assertThatThrownBy(() -> parser.parse("CREATE INDEX i ON t (lower(name))"))
        .hasMessageContaining("Expression indexes");
    assertThat(parser.parse("CREATE UNIQUE INDEX u ON t (name) WHERE price > 0").notices)
        .anyMatch(n -> n.startsWith("UNIQUE on index u"))
        .anyMatch(n -> n.contains("WHERE of index u"));
    assertThat(parser.parse("SELECT 1 AS a LIMIT ALL").execute(transaction))
        .containsExactly(map("a", 1L));
    assertThat(parser.parse("UPDATE t SET name = DEFAULT WHERE id = 1 AND seq = 1").getOperations())
        .hasSize(1);
  }

  @Test
  public void execute_SessionTimeZone_ShouldShapeTimestamptz() throws Exception {
    Evaluator.setZone(java.time.ZoneId.of("Asia/Tokyo"));
    try {
      assertThat(
              parser
                  .parse(
                      "SELECT '2024-01-01 00:00:00+00'::timestamptz::text AS t,"
                          + " '2024-01-01 09:00:00'::timestamptz = '2024-01-01 00:00:00+00'::timestamptz AS same,"
                          + " '2024-01-01'::timestamptz::date AS d, 'abcdef'::varchar(3) AS v,"
                          + " extract(hour from '2024-01-01 00:00:00+00'::timestamptz) AS h")
                  .execute(transaction))
          .containsExactly(
              map(
                  "t",
                  "2024-01-01 09:00:00+09",
                  "same",
                  true,
                  "d",
                  java.time.LocalDate.of(2024, 1, 1),
                  "v",
                  "abc",
                  "h",
                  9L));
      assertThat(
              parser
                  .parse( // (0) rounds half up, so compare against its own truncation, not now()'s
                      "SELECT current_timestamp(0) = date_trunc('second', current_timestamp(0)) AS whole")
                  .execute(transaction))
          .containsExactly(map("whole", true));
    } finally {
      Evaluator.setZone(java.time.ZoneOffset.UTC);
    }
  }

  @Test
  public void parse_SearchPath_ShouldResolveUnqualifiedTables() throws Exception {
    when(admin.getTableMetadata("other", "t")).thenReturn(null);
    when(admin.getTableMetadata("other", "o")).thenReturn(METADATA);
    parser.setSearchPath("other, public");
    assertThat(parser.parse("SELECT id FROM t").getOperations().get(0).forNamespace())
        .contains(NS); // not in other, found in public (= the connected namespace)
    assertThat(parser.parse("SELECT id FROM o").getOperations().get(0).forNamespace())
        .contains("other");
    parser.setSearchPath("nosuch");
    assertThatThrownBy(() -> parser.parse("SELECT id FROM t"))
        .hasMessageContaining("does not exist");
    parser.setSearchPath("\"$user\", public");
  }

  @Test
  public void parse_LateralSubquery_ShouldRunPerLeftRow() throws Exception {
    String q = "(VALUES (1), (2), (3)) AS q(id)";
    assertThat(
            parser
                .parse(
                    "SELECT p.id, l.m FROM (VALUES (1), (2), (3)) AS p(id)"
                        + " JOIN LATERAL (SELECT max(q.id) AS m FROM "
                        + q
                        + " WHERE q.id < p.id) l ON true ORDER BY p.id")
                .execute(transaction))
        .containsExactly(map("id", 1L, "m", null), map("id", 2L, "m", 1L), map("id", 3L, "m", 2L));
    // LEFT JOIN LATERAL keeps a left row whose subquery yields nothing; the comma form is a cross
    assertThat(
            parser
                .parse(
                    "SELECT p.id, l.m FROM (VALUES (1), (3)) AS p(id)"
                        + " LEFT JOIN LATERAL (SELECT q.id AS m FROM "
                        + q
                        + " WHERE q.id < p.id ORDER BY q.id DESC LIMIT 1) l ON true ORDER BY p.id")
                .execute(transaction))
        .containsExactly(map("id", 1L, "m", null), map("id", 3L, "m", 2L));
    assertThat(
            parser
                .parse(
                    "SELECT count(*) AS n FROM (VALUES (2), (3)) AS p(id), LATERAL (SELECT q.id"
                        + " FROM "
                        + q
                        + " WHERE q.id < p.id) l")
                .execute(transaction))
        .containsExactly(map("n", 3L));
    assertThat(
            parser.explain(
                parser.parse(
                    "SELECT p.id FROM (VALUES (1)) AS p(id) JOIN LATERAL (SELECT 1 AS x) l ON true")))
        .anyMatch(line -> line.contains("Lateral INNER join l (subquery per left row)"));
  }

  @Test
  public void parse_UpdateFromAndDeleteUsing_ShouldJoinThenWriteEachTargetKeyOnce()
      throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(2, 2, "b", 2.5, false)));

    // two joined rows match the same target row: PostgreSQL writes it once
    Plan update =
        parser.parse(
            "UPDATE t SET name = v.n FROM (VALUES (1.5, 'x'), (1.5, 'y')) AS v(p, n)"
                + " WHERE t.price = v.p");
    assertThat(update.getWrite()).isNotNull();
    assertThat(parser.explain(update).get(0)).contains("joined with FROM");
    assertThat(update.executeWrite(transaction, 10)).isEqualTo(1);
    verify(transaction)
        .mutate(
            Collections.singletonList(
                Update.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 1))
                    .clusteringKey(Key.ofBigInt("seq", 1))
                    .textValue("name", "x")
                    .build()));

    Plan delete = parser.parse("DELETE FROM t USING (VALUES (2.5)) AS v(p) WHERE t.price = v.p");
    assertThat(delete.executeWrite(transaction, 10)).isEqualTo(1);
    verify(transaction)
        .mutate(
            Collections.singletonList(
                Delete.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 2))
                    .clusteringKey(Key.ofBigInt("seq", 2))
                    .build()));
  }

  @Test
  public void parse_DeleteByScanAndInsertSelect_ShouldReadThenMutate() throws Exception {
    stubTable(Arrays.asList(map(1, 2, "a", 1.5, true), map(2, 2, "b", 2.5, false)));

    Plan delete = parser.parse("DELETE FROM t WHERE seq = 2");
    assertThat(parser.explain(delete))
        .containsExactly(
            "Delete ns.t: one ScalarDB Delete per row read",
            "  -> Project [id, seq]",
            "    -> ScalarDB ScanAll ns.t conditions=[seq = 2] projections=[id, seq, name, price, active] AS t");
    assertThat(delete.executeWrite(transaction, 100)).isEqualTo(2);
    verify(transaction)
        .mutate(
            Arrays.asList(
                Delete.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 1))
                    .clusteringKey(Key.ofBigInt("seq", 2))
                    .build(),
                Delete.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 2))
                    .clusteringKey(Key.ofBigInt("seq", 2))
                    .build()));

    Plan copy =
        parser.parse(
            "INSERT INTO t (id, seq, name, price, active) "
                + "SELECT id + 10, seq, UPPER(name), price, active FROM t WHERE id = 1");
    assertThat(copy.commandTag(1)).isEqualTo("INSERT 0 1");
    assertThat(copy.executeWrite(transaction, 100)).isEqualTo(1);
    verify(transaction)
        .mutate(
            Collections.singletonList(
                Insert.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 11))
                    .clusteringKey(Key.ofBigInt("seq", 2))
                    .textValue("name", "A")
                    .doubleValue("price", 1.5)
                    .booleanValue("active", true)
                    .build()));
    assertThatThrownBy(() -> parser.parse("INSERT INTO t (id, seq) SELECT id FROM t"))
        .hasMessageContaining("one value per target column");
    assertThat(parser.parse("EXPLAIN DELETE FROM t WHERE seq = 2").execute(transaction))
        .extracting(r -> r.get("QUERY PLAN"))
        .containsExactly(
            "Delete ns.t: one ScalarDB Delete per row read",
            "  -> Project [id, seq]",
            "    -> ScalarDB ScanAll ns.t conditions=[seq = 2] projections=[id, seq, name, price, active] AS t");
  }

  @Test
  public void parse_ExplainAnalyze_ShouldRunTheQueryAndReportActualCounts() throws Exception {
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.5, true), map(1, 2, "b", 0.5, false), map(2, 1, "c", 2.0, true)));

    List<Map<String, Object>> report =
        parser
            .parse(
                "EXPLAIN ANALYZE SELECT a.name, b.name FROM t a JOIN t b"
                    + " ON b.id = a.id AND b.seq = a.seq WHERE a.id = 1 AND a.price > 1")
            .execute(transaction);

    assertThat(report)
        .extracting(r -> (String) r.get("QUERY PLAN"))
        .satisfiesExactly(
            l -> assertThat(l).isEqualTo("Project [name, name_2] (actual rows=2)"),
            l ->
                assertThat(l)
                    .isEqualTo(
                        "  -> Lookup Join (per outer row): ScalarDB Get ns.t"
                            + " partitionKey={id=a.id} clusteringKey={seq=a.seq}"
                            + " projections=[id, seq, name, price, active] AS b"
                            + " (actual rows=2 ScalarDB reads=1)"),
            l ->
                assertThat(l)
                    .isEqualTo(
                        "    -> ScalarDB Scan ns.t partitionKey={id=1} conditions=[price > 1.0]"
                            + " projections=[id, seq, name, price, active] AS a"
                            + " (actual rows=2 ScalarDB reads=1)"),
            l -> assertThat(l).matches("Execution Time: \\d+\\.\\d{3} ms"));
  }

  @Test
  public void parse_Cte_ShouldPlanEachReferenceAsASubquery() throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(1, 2, "b", 0.5, false)));

    Plan plan =
        parser.parse(
            "WITH cheap AS (SELECT id, seq, price FROM t WHERE id = 1 AND price < 1),"
                + " v(k, label) AS (VALUES (2, 'two'), (3, 'three'))"
                + " SELECT cheap.seq, v.label FROM cheap JOIN v ON v.k = cheap.seq");
    assertThat(parser.explain(plan))
        .containsExactly(
            "Project [seq, label]",
            "  -> Hash Join ON cheap.seq = v.k",
            "    -> Subquery AS cheap",
            "      -> Project [id, seq, price]",
            "        -> ScalarDB Scan ns.t partitionKey={id=1} conditions=[price < 1.0]"
                + " projections=[id, seq, name, price, active] AS t",
            "    -> Subquery AS v",
            "      -> Values");
    assertThat(plan.execute(transaction)).containsExactly(map("seq", 2L, "label", "two"));

    // a CTE sees the ones before it
    assertThat(
            parser
                .parse("WITH a AS (SELECT 1 AS x), b AS (SELECT x + 1 AS y FROM a) SELECT y FROM b")
                .execute(transaction))
        .containsExactly(Collections.singletonMap("y", 2L));
  }

  @Test
  public void parse_InsertOnConflict_ShouldUpsertOrReadThenDecide() throws Exception {
    stubTable(Collections.singletonList(map(1, 1, "a", 1.5, true)));

    // the plain EXCLUDED form is a ScalarDB Upsert
    Plan upsert =
        parser.parse(
            "INSERT INTO t (id, seq, name) VALUES (1, 1, 'z')"
                + " ON CONFLICT (id, seq) DO UPDATE SET name = EXCLUDED.name");
    assertThat(upsert.getOperations())
        .containsExactly(
            Upsert.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 1))
                .textValue("name", "z")
                .build());
    assertThat(upsert.commandTag(0)).isEqualTo("INSERT 0 1");

    // otherwise each row is looked up first
    Plan merge =
        parser.parse(
            "INSERT INTO t (id, seq, name, price, active) VALUES (1, 1, 'z', 9.0, TRUE),"
                + " (3, 3, 'new', 1.0, FALSE)"
                + " ON CONFLICT (id, seq) DO UPDATE SET price = t.price + EXCLUDED.price"
                + " WHERE t.active RETURNING id, seq, name, price");
    assertThat(merge.execute(transaction))
        .containsExactly(
            map("id", 1, "seq", 1L, "name", "a", "price", 10.5),
            map("id", 3, "seq", 3L, "name", "new", "price", 1.0));
    // the lookup names every column, or Cluster's ABAC leaves its data tag column out
    verify(transaction)
        .get(
            Get.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 1))
                .projections("id", "seq", "name", "price", "active")
                .build());
    verify(transaction)
        .mutate(
            Arrays.asList(
                Update.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 1))
                    .clusteringKey(Key.ofBigInt("seq", 1))
                    .doubleValue("price", 10.5)
                    .build(),
                Insert.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 3))
                    .clusteringKey(Key.ofBigInt("seq", 3))
                    .textValue("name", "new")
                    .doubleValue("price", 1.0)
                    .booleanValue("active", false)
                    .build()));

    Plan skip =
        parser.parse(
            "INSERT INTO t (id, seq, name) VALUES (1, 1, 'dup'), (5, 5, 'n')"
                + " ON CONFLICT DO NOTHING");
    assertThat(skip.executeWrite(transaction, 100)).isEqualTo(1);
    verify(transaction)
        .mutate(
            Collections.singletonList(
                Insert.newBuilder()
                    .namespace(NS)
                    .table("t")
                    .partitionKey(Key.ofInt("id", 5))
                    .clusteringKey(Key.ofBigInt("seq", 5))
                    .textValue("name", "n")
                    .build()));
    assertThatThrownBy(
            () ->
                parser.parse("INSERT INTO t (id, seq) VALUES (1, 1) ON CONFLICT (name) DO NOTHING"))
        .hasMessageContaining("primary key");
  }

  @Test
  public void parse_Returning_ShouldYieldTheRowsLeftByTheWrite() throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(1, 2, "b", 0.5, false)));

    Plan update =
        parser.parse("UPDATE t SET price = price * 2 WHERE id = 1 RETURNING seq, price AS p");
    assertThat(update.getOutputColumns()).containsExactly("seq", "p");
    assertThat(update.execute(transaction))
        .containsExactly(map("seq", 1L, "p", 3.0), map("seq", 2L, "p", 1.0));

    // a keyed DELETE with RETURNING reads the row first (with a Get)
    Plan delete = parser.parse("DELETE FROM t WHERE id = 1 AND seq = 2 RETURNING *");
    assertThat(parser.explain(delete))
        .containsExactly(
            "Delete ns.t: one ScalarDB Delete per row read",
            "  -> Project [id, seq, name, price, active]",
            "    -> ScalarDB Get ns.t partitionKey={id=1} clusteringKey={seq=2}"
                + " projections=[id, seq, name, price, active] AS t");
    assertThat(delete.execute(transaction))
        .containsExactly(map("id", 1, "seq", 2L, "name", "b", "price", 0.5, "active", false));

    Plan insert =
        parser.parse(
            "INSERT INTO t (id, seq, name) VALUES (7, 7, 'g') RETURNING id * 2 AS d, name");
    assertThat(insert.execute(transaction)).containsExactly(map("d", 14, "name", "g"));
    assertThat(insert.commandTag(1)).isEqualTo("INSERT 0 1");
  }

  @Test
  public void parse_RightFullUsingAndNaturalJoins_ShouldNullExtendEitherSide() throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(2, 1, "b", 2.5, false)));

    Plan right =
        parser.parse(
            "SELECT t.name, v.k FROM t RIGHT JOIN (VALUES (1), (3)) AS v(k) ON v.k = t.id"
                + " ORDER BY v.k");
    assertThat(parser.explain(right)).anyMatch(l -> l.contains("Right Hash Join ON t.id = v.k"));
    assertThat(right.execute(transaction))
        .containsExactly(map("name", "a", "k", 1L), map("name", null, "k", 3L));

    // FULL JOIN ... USING: the merged column comes out once, from whichever side has it
    Plan full =
        parser.parse(
            "SELECT * FROM (VALUES (1, 'x'), (3, 'z')) AS v(id, tag) FULL JOIN t USING (id)"
                + " ORDER BY id");
    assertThat(full.getOutputColumns())
        .containsExactly("id", "v.tag", "t.seq", "t.name", "t.price", "t.active");
    assertThat(full.execute(transaction))
        .containsExactly(
            map(
                "id",
                1L,
                "v.tag",
                "x",
                "t.seq",
                1L,
                "t.name",
                "a",
                "t.price",
                1.5,
                "t.active",
                true),
            map(
                "id",
                2,
                "v.tag",
                null,
                "t.seq",
                1L,
                "t.name",
                "b",
                "t.price",
                2.5,
                "t.active",
                false),
            map(
                "id",
                3L,
                "v.tag",
                "z",
                "t.seq",
                null,
                "t.name",
                null,
                "t.price",
                null,
                "t.active",
                null));

    // NATURAL JOIN: the common column is unambiguous and the lookup still applies
    Plan natural =
        parser.parse("SELECT id, name, tag FROM (VALUES (2, 'y')) AS v(id, tag) NATURAL JOIN t");
    assertThat(parser.explain(natural))
        .anyMatch(
            l ->
                l.contains(
                    "Lookup Join (per outer row): ScalarDB Scan ns.t partitionKey={id=v.id}"));
    assertThat(natural.execute(transaction))
        .containsExactly(map("id", 2L, "name", "b", "tag", "y"));

    // a WHERE condition on the null-extended side stays after the join
    Plan where =
        parser.parse(
            "SELECT v.k FROM t RIGHT JOIN (VALUES (1), (3)) AS v(k) ON v.k = t.id"
                + " WHERE t.name IS NULL");
    assertThat(where.execute(transaction)).containsExactly(map("k", 3L));
    assertThatThrownBy(() -> parser.parse("SELECT * FROM t JOIN (VALUES (1)) AS v(x) USING (id)"))
        .hasMessageContaining("USING column");
  }

  @Test
  public void parse_SelectForUpdate_ShouldPlanLikeAPlainSelect() throws Exception {
    Plan plan = parser.parse("SELECT name FROM t WHERE id = 1 AND seq = 2 FOR UPDATE");

    // Locks are not taken: Consensus Commit validates the read at commit time instead
    assertThat(plan.getOperations())
        .containsExactly(
            Get.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 2))
                .projections("id", "seq", "name", "price", "active")
                .build());
  }

  @Test
  public void parse_WithParameters_ShouldPlanLikeLiteralsAndReuseTheParsedStatement()
      throws Exception {
    String sql = "SELECT name FROM t WHERE id = $1 AND seq = $2 AND price > $3";
    Plan first = parser.parse(sql, Arrays.asList(1L, 2L, 0.5));
    Plan second = parser.parse(sql, Arrays.asList(3L, 4L, 1.5));

    assertThat(first.getOperations())
        .containsExactly(
            Get.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .clusteringKey(Key.ofBigInt("seq", 2))
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("price").isGreaterThanDouble(0.5))
                .build());
    assertThat(second.getOperations())
        .containsExactly(
            Get.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 3))
                .clusteringKey(Key.ofBigInt("seq", 4))
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("price").isGreaterThanDouble(1.5))
                .build());
    // the plan is bound to the placeholders, not to the values, so it can be reused
    assertThat(parser.explain(second))
        .containsExactly(
            "Project [name]",
            "  -> Lookup (per outer row): ScalarDB Get ns.t partitionKey={id=$1}"
                + " clusteringKey={seq=$2} projections=[id, seq, name, price, active]"
                + " conditions=t.price > $3 AS t");
    // LIMIT takes a parameter too (pushed into the scan here)
    assertThat(
            parser.explain(
                parser.parse("SELECT name FROM t WHERE id = $1 LIMIT $2", Arrays.asList(1L, 3L))))
        .anyMatch(l -> l.contains("limit=3"));

    // a null parameter behaves like a NULL literal (not pushed), a string one like a string
    assertThat(
            parser
                .parse("SELECT id FROM t WHERE price = $1", Collections.singletonList(null))
                .getOperations())
        .allSatisfy(op -> assertThat(op).isInstanceOf(com.scalar.db.api.ScanAll.class));
    assertThat(
            parser
                .parse(
                    "INSERT INTO t (id, seq, name, active) VALUES ($1, $2, $3, $4)",
                    Arrays.asList(7L, 8L, "n", true))
                .getOperations())
        .containsExactly(
            Insert.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 7))
                .clusteringKey(Key.ofBigInt("seq", 8))
                .textValue("name", "n")
                .booleanValue("active", true)
                .build());

    // parameters are evaluated in memory too, with the values the plan was made with
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(1, 2, "b", 0.5, false)));
    assertThat(
            parser
                .parse(
                    "SELECT name, price * $1 AS p FROM t WHERE id = $2 ORDER BY seq",
                    Arrays.asList(2L, 1L))
                .execute(transaction))
        .containsExactly(map("name", "a", "p", 3.0), map("name", "b", "p", 1.0));
    assertThatThrownBy(
            () -> parser.parse("SELECT name FROM t WHERE id = $2", Collections.singletonList(1L)))
        .hasMessageContaining("parameter $2");
  }

  @Test
  public void parse_CacheablePlan_ShouldRebindToOtherValues() throws Exception {
    stubTable(Arrays.asList(map(1, 1, "a", 1.5, true), map(1, 2, "b", 0.5, false)));
    Plan plan =
        parser.parse("SELECT name FROM t WHERE id = $1 AND price > $2", Arrays.asList(1L, 1.0));

    assertThat(plan.isCacheable()).isTrue();
    // the stubbed scan ignores pushed conditions: the read itself is checked below
    assertThat(plan.execute(transaction)).containsExactly(map("name", "a"), map("name", "b"));
    assertThat(plan.getOperations())
        .containsExactly(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("price").isGreaterThanDouble(1.0))
                .build());
    plan.rebind(Arrays.asList(1L, 0.1));
    assertThat(plan.execute(transaction)).containsExactly(map("name", "a"), map("name", "b"));
    assertThat(plan.getOperations())
        .first()
        .isEqualTo(
            Scan.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 1))
                .projections("id", "seq", "name", "price", "active")
                .where(ConditionBuilder.column("price").isGreaterThanDouble(0.1))
                .build());

    // DML binds its values when the mutations are built
    Plan insert =
        parser.parse(
            "INSERT INTO t (id, seq, name) VALUES ($1, $2, $3)", Arrays.asList(1L, 1L, "x"));
    assertThat(insert.isCacheable()).isTrue();
    insert.rebind(Arrays.asList(5L, 6L, "y"));
    assertThat(insert.getOperations())
        .containsExactly(
            Insert.newBuilder()
                .namespace(NS)
                .table("t")
                .partitionKey(Key.ofInt("id", 5))
                .clusteringKey(Key.ofBigInt("seq", 6))
                .textValue("name", "y")
                .build());
    assertThat(
            parser
                .parse(
                    "UPDATE t SET price = $1 WHERE id = $2 AND seq = $3",
                    Arrays.asList(2.0, 1L, 1L))
                .isCacheable())
        .isTrue();

    // values that become part of the plan keep it from being reused
    assertThat(
            parser
                .parse("SELECT name FROM t WHERE id = 1 LIMIT $1", Collections.singletonList(2L))
                .isCacheable())
        .isFalse();
    assertThat(
            parser
                .parse("SELECT name FROM t WHERE id IN ($1, $2)", Arrays.asList(1L, 2L))
                .isCacheable())
        .isFalse();
    assertThat(parser.parse("SELECT name FROM t WHERE id = 1").isCacheable()).isTrue();
    assertThat(parser.parse("EXPLAIN SELECT name FROM t WHERE id = 1").isCacheable()).isFalse();
  }

  @Test
  public void execute_LookupJoinIntoOnePartition_ShouldBatchTheLookupsIntoScans() throws Exception {
    // 40 outer rows looked up by full key in one partition: the first batch of 16 and the next
    // 24 each become one scan with an OR of the keys, matched back to the outer rows by key
    List<Result> rows = new ArrayList<>();
    for (int i = 1; i <= 40; i++) {
      rows.add(map(1, i, "n" + i, 1.0 * i, true));
    }
    DistributedTransactionManager manager = mock(DistributedTransactionManager.class);
    TestScanners.stub(manager);
    when(manager.scan(any())).thenReturn(rows); // the stub ignores conditions: every row comes back

    Plan plan =
        parser.parse(
            "SELECT a.seq, b.name FROM t a JOIN t b ON b.id = a.id AND b.seq = a.seq"
                + " WHERE a.id = 1");
    List<Map<String, Object>> out = plan.execute(manager);

    assertThat(out).hasSize(40);
    for (int i = 0; i < 40; i++) {
      assertThat(out.get(i))
          .containsEntry("seq", (long) (i + 1))
          .containsEntry("name", "n" + (i + 1));
    }
    verify(manager, never()).get(any());
    org.mockito.ArgumentCaptor<Scan> scans = org.mockito.ArgumentCaptor.forClass(Scan.class);
    verify(manager, times(3)).scan(scans.capture()); // the outer scan, then two lookup scans
    assertThat(scans.getAllValues().get(1).getConjunctions()).hasSize(16);
    assertThat(scans.getAllValues().get(2).getConjunctions()).hasSize(24);
    assertThat(scans.getAllValues().get(2).getConjunctions())
        .contains(Selection.Conjunction.of(ConditionBuilder.column("seq").isEqualToBigInt(40)));

    // the same inside a transaction, where the scan goes through the transaction
    stubTable(rows);
    assertThat(plan.execute(transaction)).hasSize(40);
    verify(transaction, never()).get(any());
  }

  @Test
  public void execute_LookupJoinAcrossPartitions_ShouldSendTheGetsAsOneBatch() throws Exception {
    // 40 outer rows looked up in 40 partitions cannot share a scan: the first 16 Gets and the
    // next 24 each go to ScalarDB as one batch (one round trip through Cluster), in outer order
    List<Result> rows = new ArrayList<>();
    for (int i = 1; i <= 40; i++) {
      rows.add(map(1, i, "n" + i, 1.0 * i, true));
    }
    when(transaction.scan(any())).thenReturn(rows);
    when(transaction.get(any()))
        .thenAnswer(
            invocation -> {
              long seq = invocation.<Get>getArgument(0).getClusteringKey().get().getBigIntValue(0);
              return java.util.Optional.of(map((int) seq, seq, "m" + seq, 1.0, true));
            });

    List<Map<String, Object>> out =
        parser
            .parse(
                "SELECT a.seq, b.name FROM t a JOIN t b ON b.id = a.seq AND b.seq = a.seq"
                    + " WHERE a.id = 1")
            .execute(transaction);

    assertThat(out).hasSize(40);
    for (int i = 0; i < 40; i++) {
      assertThat(out.get(i))
          .containsEntry("seq", (long) (i + 1))
          .containsEntry("name", "m" + (i + 1));
    }
    @SuppressWarnings("unchecked")
    org.mockito.ArgumentCaptor<List<Operation>> batches =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(transaction, times(2)).batch(batches.capture());
    assertThat(batches.getAllValues().get(0)).hasSize(16).allMatch(o -> o instanceof Get);
    assertThat(batches.getAllValues().get(1)).hasSize(24);
  }

  @Test
  public void execute_KeylessWriteOnQuotedMixedCaseKey_ShouldWriteByTheKey() throws Exception {
    // #45: the read behind a write without a key condition named the key "Id" unquoted, as id
    for (String key : new String[] {"Id", "ID"}) {
      TableMetadata mc =
          TableMetadata.newBuilder()
              .addColumn(key, DataType.INT)
              .addColumn("Name", DataType.TEXT)
              .addPartitionKey(key)
              .build();
      String table = key.equals("Id") ? "mc_a" : "mc_c"; // the parser caches metadata per table
      when(admin.getTableMetadata(NS, table)).thenReturn(mc);
      Map<String, Column<?>> columns = new LinkedHashMap<>();
      columns.put(key, IntColumn.of(key, 1));
      columns.put("Name", TextColumn.of("Name", "x"));
      when(transaction.scan(any())).thenReturn(List.of(new ResultImpl(columns, mc)));
      String k = "\"" + key + "\"";

      for (String sql :
          new String[] {
            "UPDATE " + table + " SET \"Name\" = 'y' WHERE \"Name\" = 'x'",
            "UPDATE " + table + " AS c SET \"Name\" = 'y' WHERE c.\"Name\" = 'x'",
            "UPDATE " + table + " SET \"Name\" = 'z' RETURNING " + k,
            "DELETE FROM " + table + " WHERE \"Name\" = 'x'",
            "DELETE FROM " + table + " AS c WHERE c.\"Name\" = 'x'"
          }) {
        org.mockito.Mockito.clearInvocations(transaction);
        when(transaction.scan(any())).thenReturn(List.of(new ResultImpl(columns, mc)));
        parser.parse(sql).execute(transaction);
        List<com.scalar.db.api.Mutation> written = new ArrayList<>();
        for (org.mockito.invocation.Invocation i :
            org.mockito.Mockito.mockingDetails(transaction).getInvocations()) {
          for (Object a : i.getArguments()) {
            for (Object o : a instanceof List ? (List<?>) a : List.of(a)) {
              if (o instanceof com.scalar.db.api.Mutation) {
                written.add((com.scalar.db.api.Mutation) o);
              }
            }
          }
        }
        assertThat(written)
            .as(sql)
            .isNotEmpty()
            .allSatisfy(
                m ->
                    assertThat(m.getPartitionKey().getColumns())
                        .containsExactly(IntColumn.of(key, 1)));
      }
    }
  }

  @Test
  public void execute_LookupJoinOnRepeatedKeys_ShouldReadEachRecordOncePerBatch() throws Exception {
    // 40 outer rows joined to only 4 records of a table keyed by one column (many suppliers to
    // one nation): each batch reads the 4 records once, and every outer row still gets its row
    TableMetadata k =
        TableMetadata.newBuilder()
            .addColumn("id", DataType.BIGINT)
            .addColumn("label", DataType.TEXT)
            .addPartitionKey("id")
            .build();
    when(admin.getTableMetadata(NS, "k")).thenReturn(k);
    List<Result> rows = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      rows.add(map(1, i % 4 + 1, "n" + i, 1.0 * i, true));
    }
    when(transaction.scan(any())).thenReturn(rows);
    when(transaction.get(any()))
        .thenAnswer(
            invocation -> {
              long id = invocation.<Get>getArgument(0).getPartitionKey().getBigIntValue(0);
              Map<String, Column<?>> columns = new LinkedHashMap<>();
              columns.put("id", BigIntColumn.of("id", id));
              columns.put("label", TextColumn.of("label", "k" + id));
              return java.util.Optional.of(new ResultImpl(columns, k));
            });

    List<Map<String, Object>> out =
        parser
            .parse("SELECT a.name, b.label FROM t a JOIN k b ON b.id = a.seq WHERE a.id = 1")
            .execute(transaction);

    assertThat(out).hasSize(40);
    for (int i = 0; i < 40; i++) {
      assertThat(out.get(i))
          .containsEntry("name", "n" + i)
          .containsEntry("label", "k" + (i % 4 + 1));
    }
    @SuppressWarnings("unchecked")
    org.mockito.ArgumentCaptor<List<Operation>> batches =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(transaction, times(2)).batch(batches.capture());
    for (List<Operation> batch : batches.getAllValues()) {
      assertThat(batch).hasSize(4).doesNotHaveDuplicates();
    }
    verify(transaction, times(8)).get(any());
  }

  @Test
  public void parse_KeywordColumns_ShouldEvaluateToSessionValues() throws Exception {
    // pgjdbc's metadata queries start with SELECT current_catalog
    assertThat(parser.parse("SELECT current_catalog AS c, current_user AS u").execute(transaction))
        .containsExactly(map("c", NS, "u", Catalog.OWNER));
  }

  @Test
  public void parse_UnquotedIdentifiers_ShouldFoldToLowerCaseLikePostgres() throws Exception {
    stubTable(Collections.singletonList(map(1, 1, "a", 1.5, true)));
    // BenchBase writes SQL in upper case against lower-case tables
    assertThat(
            parser
                .parse("SELECT NAME, Price AS P FROM T WHERE ID = 1 AND SEQ = 1")
                .execute(transaction))
        .containsExactly(map("name", "a", "p", 1.5));
  }

  @Test
  public void localDateTime_ShouldAcceptADateAlone() {
    assertThat(QueryParser.localDateTime("2026-09-01"))
        .isEqualTo(java.time.LocalDateTime.of(2026, 9, 1, 0, 0));
    assertThat(QueryParser.instant("2026-09-01"))
        .isEqualTo(
            java.time.LocalDateTime.of(2026, 9, 1, 0, 0).toInstant(java.time.ZoneOffset.UTC));
  }

  @Test
  public void parse_Between_ShouldPushBothBoundsDown() throws Exception {
    Plan plan = parser.parse("SELECT name FROM t WHERE id = 1 AND price BETWEEN 1 AND 2");
    String explain = String.join("\n", parser.explain(plan));
    assertThat(explain).doesNotContain("Filter");
    assertThat(explain).contains("price >= 1.0", "price <= 2.0");
  }

  @Test
  public void localDateTime_ShouldAcceptTheOffsetsDriversSend() {
    java.time.LocalDateTime t = java.time.LocalDateTime.of(2026, 10, 2, 10, 4, 34, 785_000_000);
    assertThat(QueryParser.localDateTime("2026-10-02 10:04:34.785+09")).isEqualTo(t);
    assertThat(QueryParser.localDateTime("2026-10-02 10:04:34.785+09:00")).isEqualTo(t);
    assertThat(QueryParser.localDateTime("2026-10-02T10:04:34.785")).isEqualTo(t);
    assertThat(QueryParser.instant("2026-10-02 10:04:34+09"))
        .isEqualTo(java.time.Instant.parse("2026-10-02T01:04:34Z"));
  }

  @Test
  public void execute_RankingWindowFunctions_ShouldComputeOverPartitions() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT id, seq, row_number() OVER (PARTITION BY id ORDER BY price DESC) AS rn, "
                + "rank() OVER (ORDER BY price) AS r, dense_rank() OVER (ORDER BY price) AS dr, "
                + "ntile(2) OVER (ORDER BY seq) AS nt FROM t ORDER BY id, seq");
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true),
                map(1, 2, "b", 3.0, true),
                map(1, 3, "c", 3.0, true),
                map(2, 1, "d", 2.0, true)));

    assertThat(plan.execute(transaction))
        .containsExactly(
            map("id", 1, "seq", 1L, "rn", 3L, "r", 1L, "dr", 1L, "nt", 1L),
            map("id", 1, "seq", 2L, "rn", 1L, "r", 3L, "dr", 3L, "nt", 2L),
            map("id", 1, "seq", 3L, "rn", 2L, "r", 3L, "dr", 3L, "nt", 2L),
            map("id", 2, "seq", 1L, "rn", 1L, "r", 2L, "dr", 2L, "nt", 1L));
    assertThat(String.join("\n", parser.explain(plan))).contains("Window [row_number()");
  }

  @Test
  public void execute_ValueAndAggregateWindowFunctions_ShouldUseFrames() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT seq, lag(name) OVER w AS prev, lead(name, 2, '-') OVER w AS next2, "
                + "first_value(name) OVER w AS f, last_value(name) OVER w AS l, "
                + "sum(price) OVER w AS running, count(*) OVER () AS n, "
                + "avg(price) OVER (ORDER BY seq ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING) AS mv "
                + "FROM t WHERE id = 1 WINDOW w AS (ORDER BY seq)");
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true),
                map(1, 2, "b", 2.0, true),
                map(1, 3, "c", 3.0, true),
                map(1, 4, "d", 4.0, true)));

    assertThat(plan.execute(transaction))
        .containsExactly(
            map(
                "seq", 1L, "prev", null, "next2", "c", "f", "a", "l", "a", "running", 1.0, "n", 4L,
                "mv", 1.5),
            map(
                "seq", 2L, "prev", "a", "next2", "d", "f", "a", "l", "b", "running", 3.0, "n", 4L,
                "mv", 2.0),
            map(
                "seq", 3L, "prev", "b", "next2", "-", "f", "a", "l", "c", "running", 6.0, "n", 4L,
                "mv", 3.0),
            map(
                "seq", 4L, "prev", "c", "next2", "-", "f", "a", "l", "d", "running", 10.0, "n", 4L,
                "mv", 3.5));
  }

  @Test
  public void execute_WindowOverGroups_ShouldRankTheGroups() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT active, count(*) AS n, rank() OVER (ORDER BY count(*) DESC) AS r, "
                + "sum(count(*)) OVER () AS total FROM t GROUP BY active ORDER BY r");
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true),
                map(1, 2, "b", 2.0, false),
                map(1, 3, "c", 3.0, true),
                map(2, 1, "d", 4.0, true)));

    assertThat(plan.execute(transaction))
        .containsExactly(
            map("active", true, "n", 3L, "r", 1L, "total", 4L),
            map("active", false, "n", 1L, "r", 2L, "total", 4L));
  }

  @Test
  public void execute_WindowFunctionInWhere_ShouldFail() throws Exception {
    Plan plan = parser.parse("SELECT id FROM t WHERE row_number() OVER () = 1");
    when(transaction.scan(any())).thenReturn(Collections.singletonList(map(1, 1, "a", 1.0, true)));

    assertThatThrownBy(() -> plan.execute(transaction))
        .hasMessageContaining("Window functions are allowed only");
  }

  @Test
  public void execute_RecursiveCteWithoutTable_ShouldIterateUntilTheStepIsEmpty() throws Exception {
    Plan plan =
        parser.parse(
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 4) "
                + "SELECT i, i * 10 AS t FROM n");

    assertThat(plan.execute(transaction))
        .containsExactly(
            map("i", 1L, "t", 10L),
            map("i", 2L, "t", 20L),
            map("i", 3L, "t", 30L),
            map("i", 4L, "t", 40L));
    assertThat(String.join("\n", parser.explain(plan)))
        .contains("Recursive Union ALL [i]")
        .contains("Working table n");
  }

  @Test
  public void execute_RecursiveCteOverTable_ShouldWalkTheChainAndDropRepeats() throws Exception {
    // price points at the parent id: 3 -> 2 -> 1 -> 3 is a cycle that UNION stops
    Plan plan =
        parser.parse(
            "WITH RECURSIVE r AS (SELECT id, price FROM t WHERE id = 3 "
                + "UNION SELECT t.id, t.price FROM r JOIN t ON t.id = CAST(r.price AS INT)) "
                + "SELECT id FROM r");
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 3.0, true), map(2, 1, "b", 1.0, true), map(3, 1, "c", 2.0, true)));

    assertThat(plan.execute(transaction)).containsExactly(map("id", 3), map("id", 2), map("id", 1));
  }

  @Test
  public void execute_WithRecursiveOnAPlainUnion_ShouldNotIterate() throws Exception {
    Plan plan =
        parser.parse("WITH RECURSIVE u AS (SELECT 1 AS x UNION ALL SELECT 2) SELECT x FROM u");

    assertThat(plan.execute(transaction)).containsExactly(map("x", 1L), map("x", 2L));
  }

  @Test
  public void execute_DecimalLiterals_ShouldFollowPostgresNumericRules() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT 2500 * 1.5 AS a, 7.0 / 2 AS b, 7 / 2 AS c, 1.5 + 2.25 AS d, "
                + "CAST(2.345 AS NUMERIC(10, 2)) AS e, round(2.5) AS f, -1.5 AS g, "
                + "1e3 + 0.5 AS h, 10 % 3.5 AS i, 1.5 * 2.0 AS j");

    assertThat(plan.execute(transaction))
        .containsExactly(
            map(
                "a", new java.math.BigDecimal("3750.0"),
                "b", new java.math.BigDecimal("3.5000000000000000"),
                "c", 3,
                "d", new java.math.BigDecimal("3.75"),
                "e", new java.math.BigDecimal("2.35"),
                "f", new java.math.BigDecimal("3"),
                "g", new java.math.BigDecimal("-1.5"),
                "h", new java.math.BigDecimal("1000.5"),
                "i", new java.math.BigDecimal("3.0"),
                "j", new java.math.BigDecimal("3.00")));
  }

  @Test
  public void execute_AveragesAndSums_ShouldBeNumericUnlessADoubleIsInvolved() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT avg(seq) AS a, sum(seq) AS b, avg(price) AS c, sum(price) AS d, "
                + "price * 1.5 AS e FROM t GROUP BY price * 1.5");
    when(transaction.scan(any()))
        .thenReturn(Arrays.asList(map(1, 1, "a", 2.0, true), map(1, 2, "b", 2.0, true)));

    assertThat(plan.execute(transaction))
        .containsExactly(
            map(
                "a", new java.math.BigDecimal("1.5000000000000000"),
                "b", 3L,
                "c", 2.0,
                "d", 4.0,
                "e", 3.0));
  }

  @Test
  public void execute_DistinctOn_ShouldKeepTheFirstRowPerKeyInOrderByOrder() throws Exception {
    Plan plan = parser.parse("SELECT DISTINCT ON (id) id, seq FROM t ORDER BY id, seq DESC");
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true), map(1, 2, "b", 2.0, true), map(2, 1, "c", 3.0, true)));

    assertThat(plan.execute(transaction))
        .containsExactly(map("id", 1, "seq", 2L), map("id", 2, "seq", 1L));
    assertThatThrownBy(() -> parser.parse("SELECT DISTINCT ON (id) id, seq FROM t ORDER BY seq"))
        .hasMessageContaining("must match initial ORDER BY");
  }

  @Test
  public void execute_Rollup_ShouldGroupByEveryPrefix() throws Exception {
    Plan plan =
        parser.parse("SELECT id, active, count(*) AS n FROM t GROUP BY ROLLUP (id, active)");
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true), map(1, 2, "b", 2.0, true), map(2, 1, "c", 3.0, false)));

    assertThat(plan.execute(transaction))
        .containsExactlyInAnyOrder(
            map("id", 1, "active", true, "n", 2L),
            map("id", 2, "active", false, "n", 1L),
            map("id", 1, "active", null, "n", 2L),
            map("id", 2, "active", null, "n", 1L),
            map("id", null, "active", null, "n", 3L));
  }

  @Test
  public void execute_FetchFirst_ShouldLimitLikeLimit() throws Exception {
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true), map(1, 2, "b", 2.0, true), map(1, 3, "c", 3.0, true)));

    // ORDER BY a non-key column keeps the limit in memory, where the stubbed scan cannot ignore it
    assertThat(
            parser
                .parse("SELECT seq FROM t WHERE id = 1 ORDER BY name FETCH FIRST 2 ROWS ONLY")
                .execute(transaction))
        .containsExactly(map("seq", 1L), map("seq", 2L));
    assertThat(
            parser
                .parse(
                    "SELECT seq FROM t WHERE id = 1 ORDER BY name OFFSET 2 ROWS FETCH FIRST ROW ONLY")
                .execute(transaction))
        .containsExactly(map("seq", 3L));
  }

  @Test
  public void execute_EscapeString_ShouldProcessBackslashes() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT E'a\\nb' AS s, length(E'\\x41\\101\\u0042') AS n, E'it\\'s' AS q, "
                + "'a\\nb' AS plain");

    assertThat(plan.execute(transaction))
        .containsExactly(map("s", "a\nb", "n", 3L, "q", "it's", "plain", "a\\nb"));
  }

  @Test
  public void execute_GenerateSeries_ShouldProduceRowsAndOtherTableFunctionsFail()
      throws Exception {
    assertThat(
            parser
                .parse("SELECT n * 2 AS d FROM generate_series(1, 5, 2) AS g(n)")
                .execute(transaction))
        .containsExactly(map("d", 2L), map("d", 6L), map("d", 10L));
    assertThat(parser.parse("SELECT * FROM generate_series(3, 1)").execute(transaction)).isEmpty();
    assertThatThrownBy(() -> parser.parse("SELECT * FROM json_each('{}')"))
        .hasMessageContaining("Unsupported");
    assertThatThrownBy(() -> parser.parse("CREATE TABLE x AS SELECT 1"))
        .hasMessageContaining("Unsupported CREATE TABLE form");
  }

  @Test
  public void execute_RegclassCastAndPgIndexes_ShouldAnswerFromTheCatalog() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT c.relname FROM pg_catalog.pg_class c "
                        + "WHERE c.oid = 'public.t'::regclass AND c.relnamespace = 'ns'::regnamespace")
                .execute(transaction))
        .containsExactly(map("relname", "t"));
    assertThat(parser.parse("SELECT 'int4'::regtype = 23 AS same").execute(transaction))
        .containsExactly(map("same", true));
    assertThat(
            parser
                .parse("SELECT indexname FROM pg_indexes WHERE tablename = 't' ORDER BY indexname")
                .execute(transaction))
        .containsExactly(map("indexname", "t_name_idx"), map("indexname", "t_pkey"));
    assertThatThrownBy(() -> parser.parse("SELECT 'nosuch'::regclass").execute(transaction))
        .hasMessageContaining("does not exist");
  }

  @Test
  public void execute_TableFunctionsOverOtherColumns_ShouldRunAsPostgreSqlDoes() throws Exception {
    // Django's inspectdb: unnest over two arrays WITH ORDINALITY, under SELECT * in a derived table
    assertThat(
            parser
                .parse(
                    "SELECT idx.key, idx.option, idx.arridx FROM (SELECT * FROM pg_index i,"
                        + " unnest(i.indkey, i.indoption) WITH ORDINALITY koi(key, option, arridx)"
                        + " WHERE i.indrelid = 't'::regclass AND i.indisprimary) idx"
                        + " ORDER BY idx.arridx")
                .execute(transaction))
        .containsExactly(
            map("key", 1L, "option", 0L, "arridx", 1L), map("key", 2L, "option", 0L, "arridx", 2L));
    // psql \d+: a table function in a subquery over a column of the enclosing query
    assertThat(
            parser
                .parse(
                    "SELECT c.relname, (SELECT count(*) FROM generate_series(1, length(c.relname)) s)"
                        + " AS n, array(SELECT x FROM pg_catalog.unnest(c.reloptions) x) AS o"
                        + " FROM pg_catalog.pg_class c WHERE c.relname = 't'")
                .execute(transaction))
        .containsExactly(map("relname", "t", "n", 1L, "o", Collections.emptyList()));
    // a FROM subquery reading the enclosing row makes its query correlated too
    assertThat(
            parser
                .parse(
                    "SELECT (SELECT y FROM (SELECT c.relname AS y) d) AS r"
                        + " FROM pg_catalog.pg_class c WHERE c.relname = 't'")
                .execute(transaction))
        .containsExactly(map("r", "t"));
  }

  @Test
  public void execute_Int2VectorSubscripts_ShouldCountFromZero() throws Exception {
    // ActiveRecord's primary key lookup: generate_subscripts over indkey, then indkey[idx]
    assertThat(
            parser
                .parse(
                    "SELECT a.attname FROM (SELECT indrelid, indkey,"
                        + " generate_subscripts(indkey, 1) idx FROM pg_index"
                        + " WHERE indrelid = 't'::regclass AND indisprimary) i"
                        + " JOIN pg_attribute a ON a.attrelid = i.indrelid"
                        + " AND a.attnum = i.indkey[i.idx] ORDER BY i.idx")
                .execute(transaction))
        .containsExactly(map("attname", "id"), map("attname", "seq"));
    assertThat(
            parser
                .parse(
                    "SELECT array_lower(indkey, 1) AS l, array_upper(indkey, 1) AS u,"
                        + " array_lower(ARRAY[5, 6], 1) AS al, array_upper(ARRAY[5, 6], 1) AS au"
                        + " FROM pg_index WHERE indrelid = 't'::regclass AND indisprimary")
                .execute(transaction))
        .containsExactly(map("l", 0L, "u", 1L, "al", 1L, "au", 2L));
  }

  @Test
  public void execute_IndexOperatorClasses_ShouldBeTheDefaultBtreeOnes() throws Exception {
    // SQLAlchemy's get_indexes and psql's \dAc read these as PostgreSQL 16 writes them
    assertThat(
            parser
                .parse(
                    "SELECT indnatts AS n, indnkeyatts AS k, indclass::text AS c,"
                        + " indclass[0] AS c0, o.opcname, f.opfname FROM pg_index i"
                        + " JOIN pg_opclass o ON o.oid = i.indclass[0]"
                        + " JOIN pg_opfamily f ON f.oid = o.opcfamily"
                        + " WHERE indrelid = 't'::regclass ORDER BY indisprimary")
                .execute(transaction))
        .containsExactly(
            map(
                "n",
                1L,
                "k",
                1L,
                "c",
                "3126",
                "c0",
                3126L,
                "opcname",
                "text_ops",
                "opfname",
                "text_ops"),
            map(
                "n",
                2L,
                "k",
                2L,
                "c",
                "1978 3124",
                "c0",
                1978L,
                "opcname",
                "int4_ops",
                "opfname",
                "integer_ops"));
    assertThat(
            parser
                .parse(
                    "SELECT lanname, obj_description(oid, 'pg_language') AS d,"
                        + " obj_description(oid, 'pg_class') AS c FROM pg_language")
                .execute(transaction))
        .containsExactly(map("lanname", "internal", "d", "built-in functions", "c", null));
  }

  @Test
  public void execute_SearchPath_ShouldDecideWhatIsVisible() throws Exception {
    // namespace other has its own t, which shadows the connected namespace's t when first
    when(admin.getNamespaceNames())
        .thenReturn(new java.util.LinkedHashSet<>(Arrays.asList(NS, "other")));
    when(admin.getNamespaceTableNames("other"))
        .thenReturn(new java.util.LinkedHashSet<>(Arrays.asList("t", "u", "My T")));
    when(admin.getTableMetadata("other", "t")).thenReturn(METADATA);
    when(admin.getTableMetadata("other", "u")).thenReturn(METADATA);
    when(admin.getTableMetadata("other", "My T")).thenReturn(METADATA);
    String visible =
        "SELECT n.nspname || '.' || c.relname AS r FROM pg_class c"
            + " JOIN pg_namespace n ON n.oid = c.relnamespace"
            + " WHERE c.relkind = 'r' AND n.nspname <> 'pg_catalog' AND pg_table_is_visible(c.oid)"
            + " ORDER BY 1";
    String names =
        "SELECT current_schemas(true) AS a, current_schemas(false) AS b, current_schema() AS c,"
            + " 'public.t'::regclass::text AS d, 'other.t'::regclass::text AS e,"
            + " pg_table_is_visible('pg_class'::regclass) AS f, current_schema AS g,"
            + " 'PUBLIC.T'::regclass::text AS h, 'other.\"My T\"'::regclass::text AS i,"
            + " pg_table_is_visible(999999) AS j";
    assertThat(parser.parse(visible).execute(transaction)).containsExactly(map("r", "public.t"));
    assertThat(parser.parse(names).execute(transaction))
        .containsExactly(
            map(
                "a",
                Arrays.asList("pg_catalog", "public"),
                "b",
                Arrays.asList("public"),
                "c",
                "public",
                "d",
                "t",
                "e",
                "other.t",
                "f",
                true,
                "g",
                "public",
                "h",
                "t",
                "i",
                "other.\"My T\"",
                "j",
                null));
    assertThatThrownBy(() -> parser.parse("SELECT 'u'::regclass").execute(transaction))
        .hasMessageContaining("relation \"u\" does not exist");

    parser.setSearchPath("other, public");
    assertThat(parser.parse(visible).execute(transaction))
        .containsExactly(map("r", "other.My T"), map("r", "other.t"), map("r", "other.u"));
    assertThat(parser.parse(names).execute(transaction))
        .containsExactly(
            map(
                "a",
                Arrays.asList("pg_catalog", "other", "public"),
                "b",
                Arrays.asList("other", "public"),
                "c",
                "other",
                "d",
                "public.t",
                "e",
                "t",
                "f",
                true,
                "g",
                "other",
                "h",
                "public.t",
                "i",
                "\"My T\"",
                "j",
                null));

    // a path of one other schema: the connected namespace's tables are not visible
    parser.setSearchPath("other");
    assertThat(parser.parse(visible).execute(transaction))
        .containsExactly(map("r", "other.My T"), map("r", "other.t"), map("r", "other.u"));
    assertThat(parser.parse("SELECT current_schemas(false) AS a").execute(transaction))
        .containsExactly(map("a", Arrays.asList("other")));

    // an explicit pg_catalog, placed later, is where the path says
    parser.setSearchPath("other, pg_catalog");
    assertThat(parser.parse("SELECT current_schemas(false) AS a").execute(transaction))
        .containsExactly(map("a", Arrays.asList("other", "pg_catalog")));

    parser.setSearchPath("nosuch");
    assertThat(
            parser
                .parse("SELECT current_schema() AS c, current_schemas(false) AS s")
                .execute(transaction))
        .containsExactly(map("c", null, "s", Collections.emptyList()));
    assertThat(parser.parse(visible).execute(transaction)).isEmpty();

    // SET search_path = '': no schema, so nothing user-made is visible by its bare name
    parser.setSearchPath("");
    assertThat(
            parser
                .parse(
                    "SELECT current_schema AS c, current_schemas(true) AS s,"
                        + " 'public.t'::regclass::text AS t, to_regclass('Public.T')::text AS r")
                .execute(transaction))
        .containsExactly(
            map("c", null, "s", Arrays.asList("pg_catalog"), "t", "public.t", "r", "public.t"));
    assertThatThrownBy(() -> parser.parse("SELECT 'a..b'::regclass").execute(transaction))
        .hasMessageContaining("invalid name syntax");
  }

  @Test
  public void execute_CatalogRows_ShouldDescribeWhatExists() throws Exception {
    // t's dependencies, as PostgreSQL records them: its secondary index on column 3, the key's
    // index on the key, t on its namespace, the key on columns 1 and 2, t's row type on t
    assertThat(
            parser
                .parse(
                    "SELECT classid::regclass::text AS c, refclassid::regclass::text AS r,"
                        + " refobjsubid AS s, deptype AS d FROM pg_depend ORDER BY 1, 2, 3")
                .execute(transaction))
        .containsExactly(
            map("c", "pg_class", "r", "pg_class", "s", 3L, "d", "a"),
            map("c", "pg_class", "r", "pg_constraint", "s", 0L, "d", "i"),
            map("c", "pg_class", "r", "pg_namespace", "s", 0L, "d", "n"),
            map("c", "pg_constraint", "r", "pg_class", "s", 1L, "d", "a"),
            map("c", "pg_constraint", "r", "pg_class", "s", 2L, "d", "a"),
            map("c", "pg_type", "r", "pg_class", "s", 0L, "d", "i"));
    assertThat(parser.parse("SELECT collname FROM pg_collation ORDER BY oid").execute(transaction))
        .containsExactly(
            map("collname", "default"),
            map("collname", "C"),
            map("collname", "POSIX"),
            map("collname", "ucs_basic"));
    // information_schema's domains exist, but are not on the default search_path; a catalog table
    // is not publishable
    assertThat(
            parser
                .parse(
                    "SELECT 'information_schema.sql_identifier'::regtype::text AS t,"
                        + " pg_type_is_visible('information_schema.sql_identifier'::regtype) AS v,"
                        + " pg_relation_is_publishable('pg_class'::regclass) AS p")
                .execute(transaction))
        .containsExactly(map("t", "information_schema.sql_identifier", "v", false, "p", false));
    // a catalog column and an array type as PostgreSQL 16 has them: the domain's C collation
    assertThat(
            parser
                .parse(
                    "SELECT atttypid::regtype::text AS t, attcollation AS c, attlen AS l,"
                        + " attstorage AS s FROM pg_attribute"
                        + " WHERE attrelid = 'information_schema.columns'::regclass"
                        + " AND attname = 'is_nullable'")
                .execute(transaction))
        .containsExactly(map("t", "information_schema.yes_or_no", "c", 950L, "l", -1L, "s", "x"));
    assertThat(
            parser
                .parse("SELECT typcollation AS c FROM pg_type WHERE oid = 'text[]'::regtype")
                .execute(transaction))
        .containsExactly(map("c", 100L));
    // information_schema is a schema, which search_path may name
    parser.setSearchPath("information_schema");
    assertThat(
            parser
                .parse(
                    "SELECT 'information_schema'::regnamespace::oid AS o, current_schema() AS c,"
                        + " current_schemas(false) AS s")
                .execute(transaction))
        .containsExactly(
            map("o", 13276L, "c", "information_schema", "s", Arrays.asList("information_schema")));
  }

  @Test
  public void execute_CatalogViews_ShouldListWhatExists() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT schemaname, tablename, tableowner, hasindexes FROM pg_tables"
                        + " WHERE schemaname <> 'pg_catalog'")
                .execute(transaction))
        .containsExactly(
            map(
                "schemaname",
                "public",
                "tablename",
                "t",
                "tableowner",
                "scalardb",
                "hasindexes",
                true));
    assertThat(parser.parse("SELECT usename, usesuper, passwd FROM pg_user").execute(transaction))
        .containsExactly(map("usename", "scalardb", "usesuper", true, "passwd", "********"));
    // the catalog's own tables and views, as the frontend declares them
    assertThat(
            parser
                .parse("SELECT schemaname, tablename FROM pg_tables WHERE tablename = 'pg_class'")
                .execute(transaction))
        .containsExactly(map("schemaname", "pg_catalog", "tablename", "pg_class"));
    assertThat(
            parser
                .parse(
                    "SELECT schemaname, viewname, definition FROM pg_views"
                        + " WHERE viewname IN ('pg_tables', 'tables') ORDER BY 1")
                .execute(transaction))
        .containsExactly(
            map("schemaname", "information_schema", "viewname", "tables", "definition", null),
            map("schemaname", "pg_catalog", "viewname", "pg_tables", "definition", null));
    assertThat(
            parser
                .parse(
                    "SELECT abbrev, utc_offset::text AS o, is_dst FROM pg_timezone_names"
                        + " WHERE name IN ('Asia/Tokyo', 'Asia/Kolkata', 'Etc/GMT-14')"
                        + " ORDER BY name")
                .execute(transaction))
        .containsExactly(
            map("abbrev", "IST", "o", "05:30:00", "is_dst", false),
            map("abbrev", "JST", "o", "09:00:00", "is_dst", false),
            map("abbrev", "+14", "o", "14:00:00", "is_dst", false));
    // every zone listed is one SET TimeZone takes
    List<Map<String, Object>> zones =
        parser.parse("SELECT name FROM pg_timezone_names").execute(transaction);
    assertThat(zones).hasSizeGreaterThan(400);
    for (Map<String, Object> zone : zones) {
      QueryProcessor.zoneOf((String) zone.get("name"));
    }
  }

  @Test
  public void execute_Format_ShouldQuoteAsPostgreSqlDoes() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT format('%I.%I', 'public', 'My t') AS a, format('%I', 'select') AS b,"
                        + " format('%L, %L, %s%%', 'it''s', NULL, NULL) AS c,"
                        + " quote_ident('abc') AS d, quote_literal('a\\b') AS e,"
                        + " format('%s %L', true, false) AS f, concat(true, 1) AS g")
                .execute(transaction))
        .containsExactly(
            map(
                "a",
                "public.\"My t\"",
                "b",
                "\"select\"",
                "c",
                "'it''s', NULL, %",
                "d",
                "abc",
                "e",
                "E'a\\\\b'",
                "f",
                "t 'f'",
                "g",
                "t1"));
    assertThatThrownBy(() -> parser.parse("SELECT format('%I', NULL)").execute(transaction))
        .hasMessageContaining("null values cannot be formatted");
    assertThatThrownBy(() -> parser.parse("SELECT format('%s %s', 'a')").execute(transaction))
        .hasMessageContaining("too few arguments");
  }

  @Test
  public void execute_RegValues_ShouldPrintAsNamesAndCompareAsOids() throws Exception {
    // asyncpg names its codecs from typ::regtype::text; psql prints c.oid::regclass
    assertThat(
            parser
                .parse(
                    "SELECT 23::regtype::text AS a, 1043::regtype::text AS b, 0::regtype::text AS c,"
                        + " 't'::regclass::text AS d, 'pg_class'::regclass::text AS e,"
                        + " 'pg_catalog'::regnamespace::text AS f, 'int4'::regtype::oid AS g,"
                        + " 99999::regtype::text AS h, 'int4'::regtype = 23 AS i")
                .execute(transaction))
        .containsExactly(
            map(
                "a",
                "integer",
                "b",
                "character varying",
                "c",
                "-",
                "d",
                "t",
                "e",
                "pg_class",
                "f",
                "pg_catalog",
                "g",
                23L,
                "h",
                "99999",
                "i",
                true));
    assertThat(
            parser
                .parse(
                    "SELECT c.oid::regclass::text AS r FROM pg_catalog.pg_class c"
                        + " WHERE c.oid = 't'::regclass")
                .execute(transaction))
        .containsExactly(map("r", "t"));
    assertThatThrownBy(() -> parser.parse("SELECT 'nosuch'::regtype").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42704"));
    assertThatThrownBy(() -> parser.parse("SELECT 'nosuch'::regclass").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("42P01"));
  }

  @Test
  public void execute_Intervals_ShouldFollowPostgresArithmeticAndText() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT interval '1 year 2 months 3 days 04:05:06.5' AS a, interval '90 minutes' AS b, "
                + "interval '1.5 days' AS c, interval '1 day' * 2.5 AS d, "
                + "-interval '1 day 01:00:00' AS e, "
                + "timestamp '2024-01-31 10:00:00' + interval '1 month' AS f, "
                + "date '2024-02-28' + interval '1 day 2 hours' AS g, "
                + "timestamp '2024-03-01 00:00:00' - timestamp '2024-01-15 12:30:00' AS h, "
                + "age(timestamp '2024-03-01 00:00:00', timestamp '2023-01-15 12:30:00') AS i, "
                + "extract(epoch from interval '1 day 00:00:01') AS j, "
                + "extract(hour from interval '1 day 05:30:00') AS k, "
                + "interval '1 day' = interval '24 hours' AS l, '36 hours'::interval AS m, "
                + "timestamp '2024-01-01 00:00:00' AT TIME ZONE 'Asia/Tokyo' AS n, "
                + "timestamptz '2024-01-01 00:00:00+00' AT TIME ZONE 'Asia/Tokyo' AS o, "
                + "interval '1 day' / 3 AS p, interval '1' day AS q");

    Map<String, Object> row = plan.execute(transaction).get(0);
    assertThat(Evaluator.text(row.get("a"))).isEqualTo("1 year 2 mons 3 days 04:05:06.5");
    assertThat(Evaluator.text(row.get("b"))).isEqualTo("01:30:00");
    assertThat(Evaluator.text(row.get("c"))).isEqualTo("1 day 12:00:00");
    assertThat(Evaluator.text(row.get("d"))).isEqualTo("2 days 12:00:00");
    assertThat(Evaluator.text(row.get("e"))).isEqualTo("-1 days -01:00:00");
    assertThat(Evaluator.text(row.get("f"))).isEqualTo("2024-02-29 10:00:00");
    assertThat(Evaluator.text(row.get("g"))).isEqualTo("2024-02-29 02:00:00");
    assertThat(Evaluator.text(row.get("h"))).isEqualTo("45 days 11:30:00");
    assertThat(Evaluator.text(row.get("i"))).isEqualTo("1 year 1 mon 16 days 11:30:00");
    assertThat(row.get("j")).isEqualTo(new java.math.BigDecimal("86401.000000"));
    assertThat(row.get("k")).isEqualTo(5L);
    assertThat(row.get("l")).isEqualTo(true);
    assertThat(Evaluator.text(row.get("m"))).isEqualTo("36:00:00");
    assertThat(Evaluator.text(row.get("n"))).isEqualTo("2023-12-31 15:00:00+00");
    assertThat(Evaluator.text(row.get("o"))).isEqualTo("2024-01-01 09:00:00");
    assertThat(Evaluator.text(row.get("p"))).isEqualTo("08:00:00");
    assertThat(Evaluator.text(row.get("q"))).isEqualTo("1 day");
  }

  @Test
  public void execute_ConstantExpressionCondition_ShouldBePushedDownWhenOpened() throws Exception {
    Plan plan = parser.parse("SELECT seq FROM t WHERE price > 10 - 8.5");
    List<Scan> scans = new ArrayList<>();
    when(transaction.scan(any()))
        .thenAnswer(
            invocation -> {
              scans.add(invocation.getArgument(0));
              return Collections.singletonList(map(1, 3, "c", 3.0, true));
            });

    assertThat(plan.execute(transaction)).containsExactly(map("seq", 3L));
    assertThat(scans).hasSize(1);
    assertThat(scans.get(0).getConjunctions())
        .anySatisfy(
            conjunction ->
                assertThat(conjunction.getConditions())
                    .anySatisfy(
                        c -> {
                          assertThat(c.getColumn().getName()).isEqualTo("price");
                          assertThat(c.getColumn().getValueAsObject()).isEqualTo(1.5);
                          assertThat(c.getOperator())
                              .isEqualTo(com.scalar.db.api.ConditionalExpression.Operator.GT);
                        }));
  }

  @Test
  public void execute_AnyOverArrays_ShouldBecomeMembershipAndReadByKey() throws Exception {
    stubTable(
        Arrays.asList(
            map(1, 1, "a", 1.0, true), map(2, 1, "b", 2.0, true), map(3, 1, "c", 3.0, true)));

    Plan plan = parser.parse("SELECT id FROM t WHERE id = ANY(ARRAY[1, 3]) ORDER BY id");
    assertThat(plan.execute(transaction)).containsExactly(map("id", 1), map("id", 3));
    assertThat(String.join("\n", parser.explain(plan))).contains("Lookup");
    // a bound parameter in PostgreSQL's array text, as drivers send it
    assertThat(
            parser
                .parse(
                    "SELECT id FROM t WHERE id = ANY($1) ORDER BY id",
                    Collections.singletonList("{2,3}"))
                .execute(transaction))
        .containsExactly(map("id", 2), map("id", 3));
    assertThat(
            parser
                .parse("SELECT id FROM t WHERE name = ANY('{a,\"c\"}') ORDER BY id")
                .execute(transaction))
        .containsExactly(map("id", 1), map("id", 3));
    assertThat(parser.parse("SELECT id FROM t WHERE id <> ALL(ARRAY[1, 2])").execute(transaction))
        .containsExactly(map("id", 3));
    assertThat(
            parser
                .parse("SELECT id FROM t WHERE id > ANY(ARRAY[2, 5]) OR id < ALL('{0,1}'::int[])")
                .execute(transaction))
        .containsExactly(map("id", 3));
    assertThat(parser.parse("SELECT id FROM t WHERE id = ANY(ARRAY[]::int[])").execute(transaction))
        .isEmpty();
  }

  @Test
  public void execute_ArrayValues_ShouldPrintAndUnnestLikePostgres() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT ARRAY[1, 2] AS a, ARRAY['x', 'y z', NULL] AS b, '{1,2}'::int[] AS c, "
                        + "cardinality(ARRAY[1, 2, 3]) AS n, array_length('{}'::int[], 1) AS e")
                .execute(transaction))
        .containsExactly(
            map(
                "a", Arrays.asList(1L, 2L),
                "b", Arrays.asList("x", "y z", null),
                "c", Arrays.asList(1, 2), // int[] elements are int4
                "n", 3L,
                "e", null));
    assertThat(Evaluator.text(Arrays.asList("x", "y z", null, "a\"b")))
        .isEqualTo("{x,\"y z\",NULL,\"a\\\"b\"}");
    assertThat(
            parser
                .parse("SELECT n * 10 AS d FROM unnest(ARRAY[3, 4]) AS u(n)")
                .execute(transaction))
        .containsExactly(map("d", 30L), map("d", 40L));
    assertThat(
            parser
                .parse("SELECT * FROM unnest($1)", Collections.singletonList("{p,q}"))
                .execute(transaction))
        .containsExactly(map("unnest", "p"), map("unnest", "q"));
    // || on arrays concatenates them, as psql's \\d+ does with reloptions
    assertThat(
            parser
                .parse(
                    "SELECT ARRAY[1, 2] || ARRAY[3] AS a, ARRAY[1] || 2 AS b, 0 || ARRAY[1] AS c, "
                        + "NULL::int[] || ARRAY[1] AS d")
                .execute(transaction))
        .containsExactly(
            map(
                "a", Arrays.asList(1L, 2L, 3L),
                "b", Arrays.asList(1L, 2L),
                "c", Arrays.asList(0L, 1L),
                "d", Arrays.asList(1L)));
    // a quoted literal beside an array is an array literal, and a 2-D array takes rows
    assertThat(
            parser
                .parse("SELECT ARRAY['a'] || '{b,c}' AS a, ARRAY[ARRAY[1, 2]] || ARRAY[3, 4] AS b")
                .execute(transaction))
        .containsExactly(
            map(
                "a", Arrays.asList("a", "b", "c"),
                "b", Arrays.asList(Arrays.asList(1L, 2L), Arrays.asList(3L, 4L))));
    assertThatThrownBy(() -> parser.parse("SELECT ARRAY['a'] || 'b'").execute(transaction))
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("22P02"));
  }

  @Test
  public void parse_OutputOids_ShouldBeInferredForComputedAndReturningColumns() throws Exception {
    Plan plan =
        parser.parse(
            "SELECT count(*) AS c, avg(price) AS a, sum(id) AS s, id * 2 AS d, name || 'x' AS t, "
                + "CAST(price AS int) AS i, price > 1 AS b, now() AS n, array_agg(name) AS arr, "
                + "max(name) AS m FROM t GROUP BY id, name, price");
    assertThat(plan.outputOids()).containsExactly(20, 701, 20, 23, 25, 23, 16, 1184, 1009, 25);
    assertThat(
            parser
                .parse("INSERT INTO t (id, seq, name) VALUES (1, 1, 'a') RETURNING id, name")
                .outputOids())
        .containsExactly(23, 25);
    assertThat(parser.parse("SELECT 1 AS x UNION ALL SELECT 2").outputOids()).containsExactly(23);
  }

  @Test
  public void execute_ArrayAggAndCatalogHelpers_ShouldServeDrivers() throws Exception {
    when(transaction.scan(any()))
        .thenReturn(
            Arrays.asList(
                map(1, 1, "a", 1.0, true), map(1, 2, "b", 2.0, true), map(2, 1, "c", 3.0, true)));
    assertThat(
            parser
                .parse(
                    "SELECT id, array_agg(name ORDER BY seq DESC) AS names FROM t GROUP BY id ORDER BY id")
                .execute(transaction))
        .containsExactly(
            map("id", 1, "names", Arrays.asList("b", "a")),
            map("id", 2, "names", Collections.singletonList("c")));
    // reserved words as aliases, as Sequelize writes them, and the ORM helper functions
    assertThat(
            parser
                .parse(
                    "SELECT true AS primary, false AS unique, to_regtype('int4')::text AS t, "
                        + "to_regtype('hstore') AS none, to_regclass('t') IS NOT NULL AS exists, "
                        + "current_schemas(false) AS schemas")
                .execute(transaction))
        .containsExactly(
            map(
                "primary",
                true,
                "unique",
                false,
                "t",
                "integer",
                "none",
                null,
                "exists",
                true,
                "schemas",
                Collections.singletonList("public")));
    assertThat(QueryParser.instant("2024-01-01 00:00:00Z"))
        .isEqualTo(java.time.Instant.parse("2024-01-01T00:00:00Z"));
  }

  @Test
  public void regex_Budget_ShouldCoverTheWholeStatement() throws Exception {
    // each match well under the budget, but a statement's matches together run out of it; on a
    // thread of its own, so the spent budget does not follow other tests
    java.util.regex.Pattern slow = java.util.regex.Pattern.compile("(a+)+b");
    String text = "a".repeat(24);
    java.util.concurrent.atomic.AtomicReference<Throwable> thrown =
        new java.util.concurrent.atomic.AtomicReference<>();
    Thread statement =
        new Thread(
            () -> {
              Evaluator.startStatement();
              long start = System.nanoTime();
              try {
                while (System.nanoTime() - start < 3 * Evaluator.REGEX_BUDGET_NANOS) {
                  Evaluator.match(slow, text, false);
                }
              } catch (RuntimeException e) {
                thrown.set(e);
              }
            });
    statement.start();
    statement.join();
    assertThat(thrown.get())
        .isInstanceOfSatisfying(
            PgException.class, e -> assertThat(e.sqlState()).isEqualTo("2201B"));
  }

  @Test
  public void parse_ColumnlessRead_ShouldProjectThePartitionKeyOnly() throws Exception {
    // count(*) and EXISTS read no column; an empty projection list would fetch them all
    assertThat(String.join("\n", parser.explain(parser.parse("SELECT count(*) FROM t"))))
        .contains("projections=[id]");
    assertThat(String.join("\n", parser.explain(parser.parse("SELECT * FROM t"))))
        .contains("projections=[id, seq, name, price, active]");
  }

  @Test
  public void parse_DdlWithQuotesOrControlCharactersInNames_ShouldFailWithInvalidName() {
    // ScalarDB writes names into SQL unescaped (todo 053), so such names never reach it
    for (String sql :
        Arrays.asList(
            "CREATE TABLE \"x'y\" (id INT PRIMARY KEY)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a',NULL);--\" INT)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a\"\"b\" INT)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a`b\" INT)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a[b]\" INT)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a\\b\" INT)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a;b\" INT)",
            "CREATE TABLE u (id INT PRIMARY KEY, \"a\tb\" INT)",
            "CREATE TABLE \"s'x\".u (id INT PRIMARY KEY)",
            "ALTER TABLE t ADD COLUMN \"a'b\" INT",
            "ALTER TABLE t RENAME COLUMN name TO \"a'b\"",
            "ALTER TABLE t RENAME COLUMN \"a'b\" TO c",
            "ALTER TABLE \"t'x\" ADD COLUMN c INT",
            "CREATE INDEX i ON \"t'x\" (name)",
            "CREATE INDEX \"i'x\" ON t (name)",
            "DROP TABLE \"t'x\"",
            "DROP SCHEMA \"s;x\"",
            "TRUNCATE \"t'x\"")) {
      assertThatThrownBy(() -> parser.parse(sql))
          .as(sql)
          .isInstanceOfSatisfying(
              PgException.Argument.class, e -> assertThat(e.sqlState()).isEqualTo("42602"));
    }
    // an index on such a column is refused before that, as an expression index
    assertThatThrownBy(() -> parser.parse("CREATE INDEX i ON t (\"a'b\")"))
        .isInstanceOf(PgException.Argument.class);
  }

  @Test
  public void execute_CaseAndCoalesceOverIntegersAndDecimals_ShouldBeNumericAsInPostgres()
      throws Exception {
    // a decimal literal is numeric: an integer branch becomes numeric, not double precision
    assertThat(
            parser
                .parse(
                    "SELECT (coalesce(3, 1.5) / 2)::text AS a, (coalesce(3, 1.5::float8) / 2)::text"
                        + " AS b, (CASE WHEN true THEN 1 ELSE 2.5 END)::text AS c,"
                        + " greatest(1, 2.5)::text AS d")
                .execute(transaction))
        .containsExactly(map("a", "1.5000000000000000", "b", "1.5", "c", "1", "d", "2.5"));
    // a branch the evaluator cannot type by shape (an aggregate) widens as the planner types it
    assertThat(
            parser
                .parse(
                    "SELECT ((CASE WHEN true THEN 3 ELSE avg(1) END) / 2)::text AS a,"
                        + " (coalesce(3, max(1.5)) / 2)::text AS b")
                .execute(transaction))
        .containsExactly(map("a", "1.5000000000000000", "b", "1.5000000000000000"));
    // avg over a double precision column is double precision, so 1 / 2 divides as a float
    assertThat(
            parser
                .parse("SELECT ((CASE WHEN true THEN 1 ELSE avg(price) END) / 2)::text AS a FROM t")
                .execute(transaction))
        .containsExactly(map("a", "0.5"));
    assertThat(
            parser
                .parse(
                    "SELECT coalesce(3, 1.5) AS a, coalesce(3, 1.5::float8) AS b,"
                        + " CASE WHEN true THEN 1 ELSE 2.5 END AS c, nullif(1, 2) AS d,"
                        + " coalesce(1, 2::bigint) AS e")
                .outputOids())
        .containsExactly(1700, 701, 1700, 23, 20);
  }

  @Test
  public void execute_FormatTypeWithTypmod_ShouldPrintModifiersAsPostgres() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT format_type(1700, 655366) AS a, format_type(1700, 329730) AS b,"
                        + " format_type(1700, -1) AS c, format_type(1043, 24) AS d,"
                        + " format_type(1043, -1) AS e, format_type(1042, 7) AS f,"
                        + " format_type(1042, -1) AS g, format_type(1042, NULL) AS h,"
                        + " format_type(1114, 3) AS i, format_type(1184, 0) AS j,"
                        + " format_type(23, 99) AS k, format_type(9999, -1) AS l,"
                        + " format_type(1015, 24) AS m")
                .execute(transaction))
        .containsExactly(
            map(
                "a", "numeric(10,2)",
                "b", "numeric(5,-2)",
                "c", "numeric",
                "d", "character varying(20)",
                "e", "character varying",
                "f", "character(3)",
                "g", "bpchar",
                "h", "character",
                "i", "timestamp(3) without time zone",
                "j", "timestamp(0) with time zone",
                "k", "integer",
                "l", "???",
                "m", "character varying(20)[]"));
  }

  @Test
  public void execute_CharCasts_ShouldTruncateAndIgnoreTrailingSpacesAsPostgres() throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT 'abc'::char AS a, 'abcd'::char(3) AS b, 'ab   '::char(5) AS c,"
                        + " '[' || 'a'::char(3) || ']' AS d, length('a'::char(3))::text AS e,"
                        + " 'ab   '::varchar(5) AS f, 'abc'::bpchar AS g,"
                        + " 'abcd'::character varying(3) AS h")
                .execute(transaction))
        .containsExactly(
            map(
                "a", "a", "b", "abc", "c", "ab", "d", "[a]", "e", "1", "f", "ab   ", "g", "abc",
                "h", "abc"));
  }

  @Test
  public void execute_FloatToNumeric_ShouldKeepFifteenSignificantDigitsAsPostgres()
      throws Exception {
    assertThat(
            parser
                .parse(
                    "SELECT ((0.1::float8 + 0.2)::numeric)::text AS a,"
                        + " (1.005::float8::numeric(10,2))::text AS b,"
                        + " (1.2345678901234567::float8::numeric)::text AS c")
                .execute(transaction))
        .containsExactly(map("a", "0.3", "b", "1.01", "c", "1.23456789012346"));
  }

  @Test
  void mergeActions_RewritesWhatJsqlParserCannotParse() {
    String nothing = QueryParser.MERGE_DO_NOTHING;
    // DO NOTHING by the kind of clause it ends, also past a literal in the clause's condition
    assertThat(
            QueryParser.mergeActions(
                "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED AND s.n = 'WHEN NOT MATCHED'"
                    + " THEN DO NOTHING WHEN NOT MATCHED AND s.n <> 'x' THEN DO NOTHING"))
        .isEqualTo(
            "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED AND s.n = 'WHEN NOT MATCHED'"
                + " THEN UPDATE SET "
                + nothing
                + " = NULL WHEN NOT MATCHED AND s.n <> 'x'"
                + " THEN INSERT VALUES ("
                + nothing
                + ")");
    assertThat(
            QueryParser.mergeActions(
                "merge into t using s on t.id = s.id when not matched by target then do nothing"
                    + " when not matched by source then do nothing"))
        .isEqualTo(
            "merge into t using s on t.id = s.id when not matched by target THEN INSERT VALUES ("
                + nothing
                + ") when not matched by source THEN UPDATE SET "
                + nothing
                + " = NULL");
    assertThat(
            QueryParser.mergeActions(
                "MERGE INTO t USING s ON t.id = s.id WHEN NOT MATCHED THEN INSERT DEFAULT VALUES"))
        .isEqualTo(
            "MERGE INTO t USING s ON t.id = s.id WHEN NOT MATCHED THEN INSERT VALUES (DEFAULT)");
    // a comment between THEN and the action
    assertThat(
            QueryParser.mergeActions(
                "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN /* x */ DO NOTHING"
                    + " WHEN NOT MATCHED THEN -- y\n DO NOTHING"))
        .isEqualTo(
            "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN /* x */ UPDATE SET "
                + nothing
                + " = NULL WHEN NOT MATCHED THEN -- y\n INSERT VALUES ("
                + nothing
                + ")");
    // nothing else changes: ON CONFLICT DO NOTHING, and text that only mentions the words
    String other = "INSERT INTO t VALUES (1) ON CONFLICT DO NOTHING";
    assertThat(QueryParser.mergeActions(other)).isSameAs(other);
    String quoted = "SELECT 'MERGE ... THEN DO NOTHING'";
    assertThat(QueryParser.mergeActions(quoted)).isEqualTo(quoted);
  }

  @Test
  void plainTimestamp_AgreesWithTheGeneralParser() {
    String[] inputs = {
      "2026-11-05 14:16:27.001242+09", "2026-11-05 14:16:27+09", "2026-11-05 14:16:27.5-05:30",
      "2026-11-05T14:16:27.123456+0900", "2026-11-05 14:16:27", "2026-01-01 00:00:00.000001",
      "1999-12-31 23:59:59.999999+00", "2024-02-29 12:00:00-11", "0001-01-01 00:00:00"
    };
    for (String s : inputs) {
      assertThat(QueryParser.plainTimestamp(s)).as(s).isEqualTo(QueryParser.parsedLocalDateTime(s));
    }
    String[] general = {
      "2026-11-05 14:16:27.1234567", "2026-11-05 24:00:00", "2026-11-05 14:16:60",
          "2026-02-30 00:00:00",
      "2026-11-05 14:16:27 JST", "2026-11-05", "0000-01-01 00:00:00", "2026-11-05 14:16:27+16",
      "epoch", "2026-11-05 14:16:27.+09", "2026-11-05 14:16:27+09:"
    };
    for (String s : general) {
      assertThat(QueryParser.plainTimestamp(s)).as(s).isNull();
    }
    // the general parser refuses an offset whose colon is not followed by minutes
    assertThatThrownBy(() -> QueryParser.parsedLocalDateTime("2026-11-05 14:16:27+09:"))
        .isInstanceOf(RuntimeException.class);
  }
}
