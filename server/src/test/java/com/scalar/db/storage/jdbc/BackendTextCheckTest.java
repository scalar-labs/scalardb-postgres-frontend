package com.scalar.db.storage.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class BackendTextCheckTest {
  @Test
  public void alter_OnPostgresql_ShouldKeepEachTypeAndAddTheCCollation() {
    Map<String, String> types = new LinkedHashMap<>();
    types.put("v", "character varying(255)");
    types.put("Note", "text");
    assertThat(BackendTextCheck.alter(new RdbEnginePostgresql(), "ns", "t", types, true))
        .isEqualTo(
            "ALTER TABLE \"ns\".\"t\" ALTER COLUMN \"v\" TYPE character varying(255) COLLATE \"C\","
                + " ALTER COLUMN \"Note\" TYPE text COLLATE \"C\";");
  }

  @Test
  public void alter_OnMysqlAndMariadb_ShouldRestateTheDefinitionWithTheirBinaryCollation() {
    Map<String, String> definitions = new LinkedHashMap<>();
    definitions.put("v", "varchar(128) {collation} NOT NULL");
    assertThat(BackendTextCheck.alter(new RdbEngineMysql(), "ns", "t", definitions, false))
        .isEqualTo(
            "ALTER TABLE `ns`.`t` MODIFY `v` varchar(128) CHARACTER SET utf8mb4 COLLATE"
                + " utf8mb4_0900_bin NOT NULL;");
    assertThat(BackendTextCheck.alter(new RdbEngineMariaDB(), "ns", "t", definitions, false))
        .contains("COLLATE utf8mb4_nopad_bin NOT NULL;");
  }

  @Test
  public void plainName_ShouldRefuseNamesThatWouldBreakOutOfTheQuotes() {
    assertThat(BackendTextCheck.plainName("order_items$2")).isTrue();
    assertThat(BackendTextCheck.plainName("名前")).isTrue();
    assertThat(BackendTextCheck.plainName("a\"; DROP TABLE x; --")).isFalse();
    assertThat(BackendTextCheck.plainName("a`b")).isFalse();
    assertThat(BackendTextCheck.plainName("a b")).isFalse();
    assertThat(BackendTextCheck.plainName("a\nb")).isFalse();
  }
}
