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
    assertThat(plan.execute(transaction)).extracting(r -> r.get("id")).containsExactly(A);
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
        .extracting(r -> r.get("ref"))
        .containsExactly(B);
    assertThat(parser.parse("SELECT id FROM u WHERE ref > '" + A + "'").execute(transaction))
        .hasSize(1);
    assertThat(state("SELECT id FROM u WHERE id = 'nope'")).isEqualTo("22P02");
  }
}
