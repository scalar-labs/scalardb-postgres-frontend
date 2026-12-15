package com.scalar.db.frontend.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.scalar.db.api.Delete;
import com.scalar.db.api.DistributedTransaction;
import com.scalar.db.api.DistributedTransactionAdmin;
import com.scalar.db.api.DistributedTransactionManager;
import com.scalar.db.api.Result;
import com.scalar.db.api.TableMetadata;
import com.scalar.db.exception.storage.ExecutionException;
import com.scalar.db.exception.transaction.CommitConflictException;
import com.scalar.db.io.DataType;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AdvisoryLocksTest {
  /** The lock table in memory: who holds each key; leases are TypeStore's, tested below. */
  static final class FakeStore extends TypeStore {
    final Map<String, String> owners = new ConcurrentHashMap<>();
    final List<String> events = Collections.synchronizedList(new ArrayList<>()); // lock k, unlock k
    final Set<String> failUnlock = ConcurrentHashMap.newKeySet(); // keys whose next release fails
    int heldDuringTry = -1; // the process's count while the last tryLock was in flight

    FakeStore() {
      super(
          mock(DistributedTransactionManager.class),
          mock(DistributedTransactionAdmin.class),
          new Properties());
    }

    @Override
    boolean tryLock(String key, String owner, long now, long expiresAt) {
      events.add("lock " + key);
      heldDuringTry = AdvisoryLocks.heldInProcess();
      return owner.equals(owners.computeIfAbsent(key, k -> owner));
    }

    @Override
    boolean renewLock(String key, String owner, long expiresAt) {
      return owner.equals(owners.get(key));
    }

    @Override
    void unlock(String key, String owner) throws ExecutionException {
      events.add("unlock " + key); // attempted
      if (failUnlock.remove(key)) {
        throw new ExecutionException("unavailable");
      }
      owners.remove(key, owner);
    }
  }

  private FakeStore store;
  private AdvisoryLocks a;
  private AdvisoryLocks b;

  @org.junit.jupiter.api.AfterEach
  public void tearDown() {
    a.close(); // the process-wide count of held locks is shared by every test
    b.close();
  }

  @BeforeEach
  public void setUp() {
    store = new FakeStore();
    a = new AdvisoryLocks(store, "db");
    b = new AdvisoryLocks(store, "db");
  }

  @Test
  public void tryLock_HeldByAnotherSession_ShouldFailUntilReleased() throws Exception {
    assertThat(a.tryLock(a.key(1), false)).isTrue();
    int held = AdvisoryLocks.heldInProcess();
    assertThat(b.tryLock(b.key(1), false)).isFalse();
    assertThat(AdvisoryLocks.heldInProcess()).isEqualTo(held); // a lock not taken is not counted
    assertThat(b.tryLock(b.key(2), false)).isTrue(); // another key
    assertThat(a.unlock(a.key(1))).isTrue();
    assertThat(b.tryLock(b.key(1), false)).isTrue();
  }

  @Test
  public void keys_ShouldBeSeparatePerFormAndDatabase() throws Exception {
    // one bigint and two integers are separate key spaces in PostgreSQL, and so are databases
    assertThat(a.tryLock(a.key(1L << 32 | 2), false)).isTrue();
    assertThat(b.tryLock(b.key(1, 2), false)).isTrue();
    AdvisoryLocks other = new AdvisoryLocks(store, "other");
    assertThat(other.tryLock(other.key(1L << 32 | 2), false)).isTrue();
  }

  @Test
  public void sessionLock_TakenTwice_ShouldNeedTwoUnlocks() throws Exception {
    assertThat(a.tryLock(a.key(1), false)).isTrue();
    assertThat(a.tryLock(a.key(1), false)).isTrue(); // its own lock again, without waiting
    assertThat(a.unlock(a.key(1))).isTrue();
    assertThat(b.tryLock(b.key(1), false)).isFalse();
    assertThat(a.unlock(a.key(1))).isTrue();
    assertThat(b.tryLock(b.key(1), false)).isTrue();
    assertThat(a.unlock(a.key(1))).isFalse(); // no longer held
  }

  @Test
  public void xactLock_ShouldLastUntilTheTransactionEnds() throws Exception {
    assertThat(a.tryLock(a.key(1), true)).isTrue();
    assertThat(a.unlock(a.key(1))).isFalse(); // pg_advisory_unlock releases session locks only
    a.unlockAll(); // likewise
    assertThat(b.tryLock(b.key(1), false)).isFalse();
    a.endTransaction();
    assertThat(b.tryLock(b.key(1), false)).isTrue();
  }

  @Test
  public void bothLevels_ShouldKeepTheLockUntilBothRelease() throws Exception {
    assertThat(a.tryLock(a.key(1), false)).isTrue();
    assertThat(a.tryLock(a.key(1), true)).isTrue();
    a.endTransaction();
    assertThat(store.owners).isNotEmpty(); // the session lock is still held
    a.unlockAll();
    assertThat(store.owners).isEmpty();
  }

  @Test
  public void close_ShouldReleaseEveryLock() throws Exception {
    a.tryLock(a.key(1), false);
    a.tryLock(a.key(2), true);
    a.close();
    assertThat(store.owners).isEmpty();
  }

  @Test
  public void close_ReleasesFailing_ShouldStillTryEveryLock() throws Exception {
    a.tryLock(a.key(1), true);
    a.tryLock(a.key(2), false);
    a.tryLock(a.key(3), false);
    store.failUnlock.addAll(List.of(a.key(1), a.key(2), a.key(3)));
    a.close(); // logs the failures; the rows are left to their leases, no longer renewed
    assertThat(store.events).contains("unlock db/1", "unlock db/2", "unlock db/3");
    assertThat(a.tryLock(a.key(3), false)).isTrue(); // the session no longer counts 3 as held
    assertThat(store.events).endsWith("lock db/3");
  }

  @Test
  public void tryLock_PastTheProcessCap_ShouldFailWith53200() throws Exception {
    // the cap counts every session of the process, as the renewal pass renews them all
    int room = AdvisoryLocks.MAX_LOCKS_PER_PROCESS - AdvisoryLocks.heldInProcess();
    for (int i = 0; i < room - 1; i++) {
      AdvisoryLocks s = i % 2 == 0 ? a : b;
      assertThat(s.tryLock(s.key(i), i % 4 < 2)).isTrue();
    }
    assertThat(b.tryLock(b.key(0), false)).isFalse(); // a's: refused, and not counted
    assertThat(store.heldDuringTry).isEqualTo(AdvisoryLocks.MAX_LOCKS_PER_PROCESS - 1);
    // the last room left: an attempt in flight takes none, so it is not refused
    int last = room - 1;
    assertThat(b.tryLock(b.key(last), false)).isTrue();
    assertThat(store.heldDuringTry).isEqualTo(AdvisoryLocks.MAX_LOCKS_PER_PROCESS - 1);
    assertThat(a.tryLock(a.key(0), false)).isTrue(); // one it holds again: no new lock
    assertThatThrownBy(() -> b.tryLock(b.key(-1), false))
        .isInstanceOf(PgException.Argument.class)
        .satisfies(e -> assertThat(((PgException) e).sqlState()).isEqualTo("53200"));
    assertThat(store.owners).doesNotContainKey(b.key(-1));
    a.close();
    assertThat(b.tryLock(b.key(-1), false)).isTrue(); // room again
    b.close();
    assertThat(AdvisoryLocks.heldInProcess()).isEqualTo(AdvisoryLocks.MAX_LOCKS_PER_PROCESS - room);
  }

  @Test
  public void lock_ShouldWaitForTheHolder() throws Exception {
    a.lock(a.key(1), false);
    CompletableFuture<Void> waiting =
        CompletableFuture.runAsync(
            () -> {
              try {
                b.lock(b.key(1), false);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    Thread.sleep(100);
    assertThat(waiting).isNotDone();
    a.unlock(a.key(1));
    waiting.get(5, TimeUnit.SECONDS);
    assertThat(b.unlock(b.key(1))).isTrue();
  }

  @Test
  public void releaseWithNothingHeld_ShouldNotTouchTheStore() throws Exception {
    // Npgsql's pool reset calls pg_advisory_unlock_all on every frontend, metadata tables or not
    AdvisoryLocks none = new AdvisoryLocks(TypeStore.NONE, "db");
    assertThat(none.unlock(none.key(1))).isFalse();
    none.unlockAll();
    none.endTransaction();
    none.close();
    assertThatThrownBy(() -> none.tryLock(none.key(1), false))
        .isInstanceOf(PgException.Argument.class)
        .satisfies(e -> assertThat(((PgException) e).sqlState()).isEqualTo("55000"));
  }

  // ---- the rows: TypeStore ----

  @Test
  public void storeTryLock_ShouldTakeAFreeOrExpiredLockOnly() throws Exception {
    DistributedTransactionManager manager = mock(DistributedTransactionManager.class);
    DistributedTransaction tx = mock(DistributedTransaction.class);
    when(manager.begin(anyMap())).thenReturn(tx);
    DistributedTransactionAdmin admin = mock(DistributedTransactionAdmin.class);
    when(admin.tableExists(TypeStore.NAMESPACE, TypeStore.LOCKS)).thenReturn(true);
    TypeStore rows = new TypeStore(manager, admin, new Properties());
    Result held = mock(Result.class);
    when(held.getText("owner")).thenReturn("other");
    when(held.getBigInt("expires_at")).thenReturn(2_000L);

    when(tx.get(any())).thenReturn(Optional.of(held));
    assertThat(rows.tryLock("k", "me", 1_000, 31_000)).isFalse(); // another owner's live lease
    verify(tx, never()).upsert(any());
    assertThat(rows.tryLock("k", "me", 3_000, 33_000)).isTrue(); // its lease ran out
    when(tx.get(any())).thenReturn(Optional.empty());
    assertThat(rows.tryLock("k", "me", 3_000, 33_000)).isTrue(); // free
    verify(tx, times(2)).upsert(any());

    // two takers of a free lock: ScalarDB commits one of the two writes of the row
    doThrow(new CommitConflictException("conflict", "tx")).when(tx).commit();
    assertThat(rows.tryLock("k", "me", 3_000, 33_000)).isFalse();
  }

  @Test
  public void storeUnlock_ConflictingWithARenewal_ShouldBeRetried() throws Exception {
    DistributedTransactionManager manager = mock(DistributedTransactionManager.class);
    DistributedTransaction tx = mock(DistributedTransaction.class);
    when(manager.begin(anyMap())).thenReturn(tx);
    TypeStore rows =
        new TypeStore(manager, mock(DistributedTransactionAdmin.class), new Properties());
    Result mine = mock(Result.class);
    when(mine.getText("owner")).thenReturn("me");
    when(tx.get(any())).thenReturn(Optional.of(mine));
    // the renewal of the same row commits first, once
    doThrow(new CommitConflictException("conflict", "tx")).doNothing().when(tx).commit();
    rows.unlock("k", "me");
    verify(tx, times(2)).delete(any(Delete.class));
  }

  // ---- the session: QueryProcessor ----

  @Test
  public void xactLock_ShouldBeReleasedAtTheEndOfItsStatementOrTransaction() throws Exception {
    DistributedTransactionManager manager = mock(DistributedTransactionManager.class);
    DistributedTransaction transaction = mock(DistributedTransaction.class);
    when(manager.begin()).thenReturn(transaction);
    when(manager.beginReadOnly()).thenReturn(transaction);
    TestScanners.stub(transaction);
    TestScanners.stub(manager);
    DistributedTransactionAdmin admin = mock(DistributedTransactionAdmin.class);
    when(admin.getTableMetadata("ns", "t"))
        .thenReturn(
            TableMetadata.newBuilder().addColumn("id", DataType.INT).addPartitionKey("id").build());
    QueryProcessor p = new QueryProcessor(manager, admin, "ns");
    QueryProcessor q = new QueryProcessor(manager, admin, "ns");
    p.setTypeStore(store);
    q.setTypeStore(store);

    // outside a transaction, the statement's
    assertThat(first(p, "SELECT pg_try_advisory_xact_lock(1)")).isEqualTo(true);
    assertThat(store.owners).isEmpty();

    p.execute("BEGIN");
    assertThat(first(p, "SELECT pg_try_advisory_xact_lock(1)")).isEqualTo(true);
    assertThat(first(q, "SELECT pg_try_advisory_lock(1)")).isEqualTo(false);
    p.execute("COMMIT");
    assertThat(first(q, "SELECT pg_try_advisory_lock(1)")).isEqualTo(true);
    assertThat(first(q, "SELECT pg_advisory_unlock(1)")).isEqualTo(true);

    // COMMIT AND CHAIN ends the transaction, and its locks, before the next one starts
    p.execute("BEGIN");
    assertThat(first(p, "SELECT pg_try_advisory_xact_lock(1)")).isEqualTo(true);
    p.execute("COMMIT AND CHAIN");
    assertThat(p.inTransaction()).isTrue();
    assertThat(store.owners).isEmpty();
    p.execute("ROLLBACK");

    // a failed COMMIT ends it too
    p.execute("BEGIN");
    p.execute("SELECT id FROM t"); // starts the ScalarDB transaction COMMIT commits
    assertThat(first(p, "SELECT pg_try_advisory_xact_lock(1)")).isEqualTo(true);
    doThrow(new CommitConflictException("conflict", "tx")).when(transaction).commit();
    assertThatThrownBy(() -> p.execute("COMMIT")).isNotNull();
    assertThat(store.owners).isEmpty();

    // DISCARD ALL, a pool's reset, releases the session's locks
    assertThat(first(p, "SELECT pg_try_advisory_lock(5)")).isEqualTo(true);
    p.execute("DISCARD ALL");
    assertThat(store.owners).isEmpty();

    // a session lock lasts until the session ends
    assertThat(first(q, "SELECT pg_try_advisory_lock(2, 3)")).isEqualTo(true);
    assertThat(store.owners).containsOnlyKeys("ns/2,3");
    q.closeSession();
    assertThat(store.owners).isEmpty();
  }

  @Test
  public void xactLock_InASimpleQuery_ShouldLastUntilTheQueryEnds() throws Exception {
    DistributedTransactionManager manager = mock(DistributedTransactionManager.class);
    DistributedTransaction transaction = mock(DistributedTransaction.class);
    when(manager.begin()).thenReturn(transaction);
    when(manager.beginReadOnly()).thenReturn(transaction);
    TestScanners.stub(transaction);
    TestScanners.stub(manager);
    PostgresServer server = new PostgresServer(manager, mock(DistributedTransactionAdmin.class), 0);
    server.setTypeStore(store);
    server.start();
    try {
      Properties properties = new Properties();
      properties.setProperty("user", "test");
      properties.setProperty("preferQueryMode", "simple");
      try (Connection connection =
              DriverManager.getConnection(
                  "jdbc:postgresql://localhost:" + server.getPort() + "/ns", properties);
          Statement statement = connection.createStatement()) {
        // one Query, one implicit transaction: lock 1 is held while the second statement runs
        statement.execute("SELECT pg_try_advisory_xact_lock(1); SELECT pg_try_advisory_lock(2)");
        assertThat(store.events).containsExactly("lock ns/1", "lock ns/2", "unlock ns/1");
      }
      // the session's lock, when it ends
      for (int i = 0; i < 100 && store.events.size() < 4; i++) {
        Thread.sleep(20);
      }
      assertThat(store.events).endsWith("unlock ns/2");
    } finally {
      server.close();
    }
  }

  private static Object first(QueryProcessor p, String sql) throws Exception {
    return p.execute(sql).get(0).values().iterator().next(); // execute closes the statement
  }
}
