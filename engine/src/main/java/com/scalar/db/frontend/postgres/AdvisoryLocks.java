package com.scalar.db.frontend.postgres;

import com.scalar.db.exception.storage.ExecutionException;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One session's PostgreSQL advisory locks (pg_advisory_lock and its kin), exclusive across every
 * frontend process on the same ScalarDB: each lock is a row of {@link TypeStore#LOCKS} naming its
 * owner, this session, and a lease the process renews while the session holds it. A process that
 * stops without releasing its locks loses them when their leases run out, {@link #LEASE_MILLIS}
 * later at most.
 *
 * <p>As in PostgreSQL, a session takes a lock it holds again without waiting and must release it as
 * many times; a transaction-level lock is released when the transaction ends, or, outside one, when
 * the statement does; session-level ones when the session ends. Shared locks are not supported.
 */
final class AdvisoryLocks {
  private static final Logger logger = LoggerFactory.getLogger(AdvisoryLocks.class);

  // ponytail: leases follow each process's own clock, so clocks more than a lease apart could let
  // two owners hold a lock; a database-side clock (or fencing tokens) if that ever matters
  static final long LEASE_MILLIS = 30_000;
  private static final long RENEW_MILLIS = LEASE_MILLIS / 3;
  // one renewal pass renews every lock of the process, a transaction each, one after another, and
  // a lock waits a pass plus RENEW_MILLIS between renewals: 100 locks keep that within the lease up
  // to about 200 ms a renewal. PostgreSQL's lock table, shared by all sessions, fails with 53200
  // likewise when full.
  // ponytail: serial renewal caps the locks; renew in parallel or in batches if more are needed
  static final int MAX_LOCKS_PER_PROCESS = 100;
  private static final AtomicInteger HELD = new AtomicInteger(); // locks of all sessions
  private static final String PROCESS = UUID.randomUUID().toString();
  private static final AtomicLong SESSIONS = new AtomicLong();
  private static final Set<AdvisoryLocks> HOLDING = ConcurrentHashMap.newKeySet();
  private static final ScheduledExecutorService RENEWER =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "advisory-lock-renewer");
            t.setDaemon(true);
            return t;
          });

  // runs as long as the process; renewAll handles its own failures
  @SuppressWarnings("unused") // never read: holding it documents that the renewal runs
  private static final ScheduledFuture<?> RENEWAL =
      RENEWER.scheduleWithFixedDelay(
          AdvisoryLocks::renewAll, RENEW_MILLIS, RENEW_MILLIS, TimeUnit.MILLISECONDS);

  private final TypeStore store;
  private final String database;
  private final String owner = PROCESS + "/" + SESSIONS.incrementAndGet();
  // how many times this session holds each lock, at each level; touched by the session's thread,
  // read by the renewer
  private final Map<String, Integer> session = new ConcurrentHashMap<>();
  private final Map<String, Integer> transaction = new ConcurrentHashMap<>();

  AdvisoryLocks(TypeStore store, String database) {
    this.store = store;
    this.database = database;
  }

  /** The lock a call names: one bigint, or two integers, a separate key space, in the database. */
  String key(long key) {
    return database + "/" + key;
  }

  String key(int high, int low) {
    return database + "/" + high + "," + low;
  }

  /** pg_try_advisory_lock and pg_try_advisory_xact_lock: true when the lock is now held. */
  boolean tryLock(String key, boolean xact) throws ExecutionException {
    if (!held(key)) {
      // counted once taken, so attempts in flight (a waiting lock's polls) take no room; sessions
      // racing at the cap can go a few past it
      if (HELD.get() >= MAX_LOCKS_PER_PROCESS) {
        throw new PgException.Argument(
            "53200",
            "out of shared memory: the sessions of a frontend process hold at most "
                + MAX_LOCKS_PER_PROCESS
                + " advisory locks");
      }
      long now = System.currentTimeMillis();
      if (!store.tryLock(key, owner, now, now + LEASE_MILLIS)) {
        return false;
      }
      HELD.incrementAndGet();
      HOLDING.add(this);
    }
    (xact ? transaction : session).merge(key, 1, Integer::sum);
    return true;
  }

  /** pg_advisory_lock and pg_advisory_xact_lock: waits until the lock is held. */
  void lock(String key, boolean xact) throws ExecutionException {
    long pause = 10;
    while (!tryLock(key, xact)) {
      Evaluator
          .checkInterruptNow(); // a cancel or statement_timeout ends the wait, as in PostgreSQL
      try {
        Thread.sleep(pause);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new PgException.Argument("57014", "canceling statement due to user request");
      }
      pause = Math.min(pause * 2, 500);
    }
  }

  /** pg_advisory_unlock: false, as in PostgreSQL, when the session holds no such session lock. */
  boolean unlock(String key) throws ExecutionException {
    Integer n = session.get(key); // a transaction-level lock cannot be released early
    if (n == null) {
      return false;
    }
    if (n > 1) {
      session.put(key, n - 1);
    } else {
      session.remove(key);
    }
    release(key);
    return true;
  }

  /** pg_advisory_unlock_all and DISCARD ALL: the session-level locks. */
  void unlockAll() throws ExecutionException {
    releaseEach(session);
  }

  /** The end of the session's transaction, or of an implicit one. */
  void endTransaction() throws ExecutionException {
    releaseEach(transaction);
  }

  /** The end of the session: every lock it holds, whatever fails. */
  void close() {
    try {
      endTransaction();
    } catch (ExecutionException | RuntimeException e) {
      logger.warn("Releasing the advisory locks of a session failed: {}", e.getMessage());
    }
    try {
      unlockAll();
    } catch (ExecutionException | RuntimeException e) {
      logger.warn("Releasing the advisory locks of a session failed: {}", e.getMessage());
    }
  }

  /**
   * Forgets every lock of one level and releases each that the other level does not hold. A release
   * that fails leaves its row to its lease, which is no longer renewed, and does not stop the
   * others; the first failure is thrown after them.
   */
  private void releaseEach(Map<String, Integer> level) throws ExecutionException {
    Exception failure = null;
    for (String key : new ArrayList<>(level.keySet())) {
      level.remove(key);
      try {
        release(key);
      } catch (ExecutionException | RuntimeException e) {
        if (failure == null) {
          failure = e;
        }
      }
    }
    if (failure instanceof ExecutionException) {
      throw (ExecutionException) failure;
    }
    if (failure != null) {
      throw (RuntimeException) failure;
    }
  }

  private boolean held(String key) {
    return session.containsKey(key) || transaction.containsKey(key);
  }

  /** Deletes the row once neither level holds the lock any more. */
  private void release(String key) throws ExecutionException {
    if (!held(key)) {
      HELD.decrementAndGet(); // the session no longer counts it, whatever the delete does
      if (session.isEmpty() && transaction.isEmpty()) {
        HOLDING.remove(this);
      }
      store.unlock(key, owner);
    }
  }

  /** How many locks the sessions of this process hold, for tests. */
  static int heldInProcess() {
    return HELD.get();
  }

  private static void renewAll() {
    long start = System.currentTimeMillis();
    for (AdvisoryLocks locks : HOLDING) {
      for (String key : locks.heldKeys()) {
        try {
          // a full lease from now, not from the pass's start, however long the pass takes
          long until = System.currentTimeMillis() + LEASE_MILLIS;
          if (!locks.store.renewLock(key, locks.owner, until) && locks.held(key)) {
            logger.warn(
                "Advisory lock {} was lost: its lease ran out before it was renewed, and another"
                    + " session may hold it",
                key);
          }
        } catch (ExecutionException | RuntimeException e) {
          logger.warn("Renewing advisory lock {} failed: {}", key, e.getMessage());
        }
      }
    }
    long took = System.currentTimeMillis() - start;
    if (took > LEASE_MILLIS / 2) {
      logger.warn(
          "Renewing the advisory locks of this process took {} ms, more than half their {} ms"
              + " lease: a lock renewed late may be taken by another session",
          took,
          LEASE_MILLIS);
    }
  }

  private Set<String> heldKeys() {
    Set<String> keys = ConcurrentHashMap.newKeySet();
    keys.addAll(session.keySet());
    keys.addAll(transaction.keySet());
    return keys;
  }
}
