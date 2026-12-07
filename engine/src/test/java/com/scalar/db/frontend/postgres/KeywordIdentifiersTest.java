package com.scalar.db.frontend.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.scalar.db.api.DistributedTransactionAdmin;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Words PostgreSQL takes as names but JSQLParser reserves (issue 33). */
public class KeywordIdentifiersTest {
  private static final String[] SHAPES = {
    "CREATE TABLE t2 (id INT PRIMARY KEY, %s TEXT)",
    "SELECT %s FROM t",
    "SELECT t.%s FROM t",
    "SELECT id FROM t WHERE %s = 'b'",
    "INSERT INTO t (id, %s) VALUES (1, 'x')",
    "UPDATE t SET %s = 'c' WHERE id = 1",
    "SELECT id AS %s FROM t",
    "SELECT %s.id FROM t %<s",
    "CREATE TABLE %s (id INT PRIMARY KEY)",
    "SELECT id FROM %s",
  };

  // JSQLParser's TYPE_ tokens match type names rather than one word each
  private static final List<String> TYPE_WORDS =
      Arrays.asList(
          ("bit blob bytea binary varbinary bytes boolean bool clob enum map decimal numeric dec"
                  + " tinyint int1 smallint int2 short integer int int4 signed unsigned bigint int8"
                  + " long hugeint utinyint usmallint uinteger ubigint uhugeint real float4 float"
                  + " double float8 varchar nvarchar char character string text time timestamp"
                  + " timestamptz uuid date datetime json jsonb interval year month day hour minute"
                  + " second zone")
              .split(" "));

  // PostgreSQL's syntax uses these where a name could stand, so they are not quoted for the
  // parser: as names they still need quotes, in the shapes listed
  private static final Map<String, Set<Integer>> STILL_REFUSED =
      Map.of(
          "between", Set.of(0, 1, 2, 3, 4, 5, 7, 9),
          "current", Set.of(0, 4, 5, 6, 7, 9),
          "exclude", Set.of(0),
          "exists", Set.of(0, 1, 2, 3, 4, 5, 7, 9),
          "set", Set.of(7),
          "unbounded", Set.of(0, 1, 2, 3, 4, 5, 6, 7, 9),
          "unknown", Set.of(0, 1, 2, 3, 4, 5, 6, 7, 9));

  @Test
  public void quotedNames_ShouldQuoteNamesOnly() {
    assertThat(QueryParser.quotedNames("SELECT uuid, SAMPLE, t.csv FROM t WHERE int = 1"))
        .isEqualTo("SELECT \"uuid\", \"sample\", t.\"csv\" FROM t WHERE \"int\" = 1");
    // a column named for a type is quoted; the types are not
    assertThat(
            QueryParser.quotedNames(
                "CREATE TABLE t (id int PRIMARY KEY, uuid uuid, n numeric(10, 2), a int[])"))
        .isEqualTo("CREATE TABLE t (id int PRIMARY KEY, \"uuid\" uuid, n numeric(10, 2), a int[])");
    for (String unchanged :
        new String[] {
          "SELECT x::uuid, CAST(y AS int), int '5', double precision '1.5' FROM t",
          "SELECT 'sample', \"sample\", $$ sample $$, sample_rate FROM t -- sample",
          "SELECT xor(1, 2), final(x) FROM t",
        }) {
      assertThat(QueryParser.quotedNames(unchanged)).as(unchanged).isEqualTo(unchanged);
    }
  }

  @Test
  public void parse_WordsPostgresTakesAsNames_ShouldParse() throws Exception {
    DistributedTransactionAdmin admin = mock(DistributedTransactionAdmin.class);
    when(admin.getNamespaceNames()).thenReturn(Collections.singleton("ns"));
    QueryParser parser = new QueryParser(admin, "ns");
    Method parse = QueryParser.class.getDeclaredMethod("parseStatement", String.class);
    parse.setAccessible(true);

    Set<String> words = new TreeSet<>(TYPE_WORDS);
    for (String image : net.sf.jsqlparser.parser.CCJSqlParserConstants.tokenImage) {
      if (image.matches("<K_[A-Z_]+>")) {
        words.add(image.substring(3, image.length() - 1).toLowerCase(Locale.ROOT));
      }
    }
    Set<String> reserved = new HashSet<>(); // PostgreSQL refuses these as names too
    for (Map<String, Object> keyword : Catalog.keywords()) {
      if ("R".equals(keyword.get("catcode")) || "T".equals(keyword.get("catcode"))) {
        reserved.add((String) keyword.get("word"));
      }
    }
    List<String> wrong = new ArrayList<>();
    for (String w : words) {
      if (reserved.contains(w)) {
        continue;
      }
      for (int i = 0; i < SHAPES.length; i++) {
        boolean expected = !STILL_REFUSED.getOrDefault(w, Set.of()).contains(i);
        boolean parsed = true;
        try {
          parse.invoke(parser, String.format(SHAPES[i], w));
        } catch (InvocationTargetException e) {
          parsed = false;
        }
        if (parsed != expected) {
          wrong.add((expected ? "refused: " : "now parses: ") + String.format(SHAPES[i], w));
        }
      }
    }
    // a new JSQLParser keyword shows here: add it to QueryParser's DIALECT_KEYWORD
    assertThat(wrong).isEmpty();
  }
}
