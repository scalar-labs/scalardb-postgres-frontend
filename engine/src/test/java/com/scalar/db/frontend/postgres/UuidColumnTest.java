package com.scalar.db.frontend.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import com.scalar.db.api.DistributedTransaction;
import com.scalar.db.api.DistributedTransactionAdmin;
import com.scalar.db.api.Insert;
import com.scalar.db.api.Operation;
import com.scalar.db.api.Result;
import com.scalar.db.api.TableMetadata;
import com.scalar.db.common.ResultImpl;
import com.scalar.db.io.Column;
import com.scalar.db.io.DataType;
import com.scalar.db.io.TextColumn;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * uuid columns (issue 34), their declaration recorded: stored as canonical text, read as PostgreSQL
 * reads uuid input, and described to clients as uuid, so drivers map them to their UUID type.
 */
public class UuidColumnTest {
  private static final String NS = "ns";
  private static final String A = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11";
  private static final String B = "b1ffcd00-0000-4000-8000-000000000002";

  /** Table u as ScalarDB stores it: id uuid primary key, ref uuid. */
  private static final TableMetadata STORED =
      TableMetadata.newBuilder()
          .addColumn("id", DataType.TEXT)
          .addColumn("ref", DataType.TEXT)
          .addPartitionKey("id")
          .build();

  private DistributedTransactionAdmin admin;
  private DistributedTransaction transaction;
  private QueryParser parser;
  private List<Operation> executed;

  private static Result row(String id, String ref) {
    Map<String, Column<?>> columns = new LinkedHashMap<>();
    columns.put("id", TextColumn.of("id", id));
    columns.put("ref", TextColumn.of("ref", ref));
    return new ResultImpl(columns, STORED);
  }

  @BeforeEach
  public void setUp() throws Exception {
    admin = org.mockito.Mockito.mock(DistributedTransactionAdmin.class);
    org.mockito.Mockito.when(admin.getTableMetadata(NS, "u")).thenReturn(STORED);
    org.mockito.Mockito.when(admin.getNamespaceNames()).thenReturn(Collections.singleton(NS));
    org.mockito.Mockito.when(admin.getNamespaceTableNames(NS))
        .thenReturn(Collections.singleton("u"));
    parser = new QueryParser(admin, NS);
    MemoryTypeStore types = new MemoryTypeStore(admin);
    for (String c : Arrays.asList("id", "ref")) {
      types.seed(NS, "u", c, ColumnType.declared("uuid", ColumnType.MAX_SCALED_PRECISION));
    }
    parser.setTypeStore(types.store);
    transaction = org.mockito.Mockito.mock(DistributedTransaction.class);
    MemoryTable memory = new MemoryTable(STORED, transaction);
    executed = memory.executed;
    memory.rows.add(row(A, B));
  }

  private String state(String sql) {
    try {
      parser.parse(sql).execute(transaction);
    } catch (Exception e) {
      return PostgresServer.sqlState(e);
    }
    throw new AssertionError("expected a failure: " + sql);
  }

  @Test
  public void select_ShouldDescribeTheColumnsAsUuid() throws Exception {
    Plan plan = parser.parse("SELECT id, ref, id::text AS t FROM u");
    assertThat(plan.outputOids()).containsExactly(2950, 2950, 25);
    assertThat(plan.execute(transaction))
        .extracting(r -> String.valueOf(r.get("id")))
        .containsExactly(A);
    // a placeholder for a uuid column is a uuid, which a driver sends as one
    assertThat(parser.parse("INSERT INTO u VALUES ($1, $2)", Arrays.asList(A, null)).parameterOids)
        .containsEntry(1, 2950)
        .containsEntry(2, 2950);
  }

  @Test
  public void insert_ShouldStoreTheCanonicalForm() throws Exception {
    parser
        .parse("INSERT INTO u VALUES ('{B1FFCD00-00004000-80000000-00000002}', NULL)")
        .execute(transaction);
    Insert insert = (Insert) executed.get(0);
    assertThat(insert.getPartitionKey().getColumns().get(0).getTextValue()).isEqualTo(B);
    assertThat(state("INSERT INTO u VALUES ('not a uuid', NULL)")).isEqualTo("22P02");
    assertThat(state("INSERT INTO u VALUES (' " + B + "', NULL)")).isEqualTo("22P02");
  }

  @Test
  public void where_ShouldMatchAnySpellingOfTheValue() throws Exception {
    // PostgreSQL reads the literal as a uuid: upper case and braces find the row
    assertThat(
            parser
                .parse(
                    "SELECT ref FROM u WHERE id = '{" + A.toUpperCase(java.util.Locale.ROOT) + "}'")
                .execute(transaction))
        .extracting(r -> String.valueOf(r.get("ref")))
        .containsExactly(B);
    assertThat(parser.parse("SELECT id FROM u WHERE ref > '" + A + "'").execute(transaction))
        .hasSize(1);
    assertThat(state("SELECT id FROM u WHERE id = 'nope'")).isEqualTo("22P02");
  }

  @Test
  public void evaluatedComparisons_ShouldReadQuotedValuesAsUuids() throws Exception {
    String upper = "'" + A.toUpperCase(java.util.Locale.ROOT) + "'";
    assertThat(parser.parse("SELECT id = " + upper + " AS m FROM u").execute(transaction))
        .extracting(r -> r.get("m"))
        .containsExactly(true);
    assertThat(
            parser
                .parse("SELECT $1 = id AS m FROM u", Arrays.asList(upper.replace("'", "")))
                .execute(transaction))
        .extracting(r -> r.get("m"))
        .containsExactly(true);
    for (String where :
        new String[] {
          "id IS NOT DISTINCT FROM " + upper,
          "NOT (id <> " + upper + ")",
          "(id, ref) = (" + upper + ", '{" + B + "}')",
          "id = " + upper + " OR ref IS NULL",
        }) {
      assertThat(parser.parse("SELECT ref FROM u WHERE " + where).execute(transaction))
          .as(where)
          .hasSize(1);
    }
    assertThat(
            parser.parse("SELECT id FROM u GROUP BY id HAVING id = " + upper).execute(transaction))
        .hasSize(1);
    assertThat(
            parser.parse("SELECT ref FROM u WHERE id NOT IN (" + upper + ")").execute(transaction))
        .isEmpty();
    // nothing to delete: the one row is the uuid the literal names
    parser.parse("DELETE FROM u WHERE id NOT IN (" + upper + ")").execute(transaction);
    assertThat(executed).noneMatch(o -> o instanceof com.scalar.db.api.Delete);
    assertThat(state("SELECT id = 'nope' FROM u")).isEqualTo("22P02");
  }

  @Test
  public void operatorsUuidLacks_ShouldFailAsInPostgres() throws Exception {
    // no LIKE on a uuid, and no = with a number or a text value
    for (String where :
        new String[] {
          "id LIKE 'a0ee%'",
          "id = 5",
          "id = '" + A + "'::text",
          "id IN ('" + A + "'::varchar)",
          "id = ref || ''",
          "id = upper('" + A + "')",
        }) {
      assertThat(state("SELECT ref FROM u WHERE " + where)).as(where).isEqualTo("42883");
    }
    try {
      parser.parse("SELECT ref FROM u WHERE id = 5").execute(transaction);
    } catch (PgException.Argument e) {
      assertThat(e).hasMessageContaining("uuid = integer");
    }
    assertThat(state("SELECT '" + A + "'::uuid LIKE 'a%'")).isEqualTo("42883");
    // casts and uuid functions compare as uuids
    assertThat(
            parser
                .parse(
                    "SELECT id = '" + A.toUpperCase(java.util.Locale.ROOT) + "'::uuid AS m FROM u")
                .execute(transaction))
        .extracting(r -> r.get("m"))
        .containsExactly(true);
  }
}
