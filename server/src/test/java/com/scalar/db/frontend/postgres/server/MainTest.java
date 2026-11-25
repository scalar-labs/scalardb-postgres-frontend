package com.scalar.db.frontend.postgres.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Properties;
import org.junit.jupiter.api.Test;

public class MainTest {
  private static Properties properties(String... pairs) {
    Properties properties = new Properties();
    for (int i = 0; i < pairs.length; i += 2) {
      properties.setProperty(pairs[i], pairs[i + 1]);
    }
    return properties;
  }

  @Test
  public void collationProblem_ShouldAcceptOnlyBytewiseCollations() {
    assertThat(Main.collationProblem(true, "C")).isNull();
    assertThat(Main.collationProblem(true, "C.UTF-8")).isNull();
    assertThat(Main.collationProblem(true, "ja_JP.UTF-8")).contains("ja_JP.UTF-8");
    assertThat(Main.collationProblem(false, "utf8mb4_0900_bin")).isNull();
    assertThat(Main.collationProblem(false, "utf8mb4_bin")).isNotNull(); // pads spaces
    assertThat(Main.collationProblem(false, "utf8mb4_0900_ai_ci")).isNotNull();
    // nothing to check against Cluster, or another storage
    Main.checkBackendCollation(properties("scalar.db.transaction_manager", "cluster"));
  }

  @Test
  public void checkNoAuth_ShouldRefuseAnyAuthButNone() {
    Main.checkNoAuth(properties());
    Main.checkNoAuth(properties("scalar.db.postgres.auth", " NONE "));
    for (String auth : new String[] {"auto", "userpass", "oidc_jwt"}) {
      assertThatThrownBy(() -> Main.checkNoAuth(properties("scalar.db.postgres.auth", auth)))
          .hasMessageContaining("needs the frontend in a ScalarDB Cluster node");
    }
  }

  @Test
  public void resolvePlaceholders_ShouldResolveEveryValueAndDropEmptyOnes() {
    Properties properties =
        properties(
            "scalar.db.postgres.ssl.require", "${sys:frontend.test.require:-false}",
            "scalar.db.username", "${sys:frontend.test.unset:-}",
            "scalar.db.storage", "jdbc");
    Main.resolvePlaceholders(properties);
    assertThat(properties.getProperty("scalar.db.postgres.ssl.require")).isEqualTo("false");
    assertThat(properties.containsKey("scalar.db.username")).isFalse();
    assertThat(properties.getProperty("scalar.db.storage")).isEqualTo("jdbc");
  }
}
