package com.groupcollections.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * T515: the integration harness must support a concurrency test that needs three connections.
 *
 * <p>Any test proving a lock or a commit-time race needs at least two writers holding open
 * transactions and a third connection to observe or drive them. The shared harness caps the Hikari
 * pool at 2 — deliberately, so the growing set of Spring contexts does not exhaust Postgres — which
 * silently starves exactly those tests.
 *
 * <p>That starvation is what made an earlier T512 regression test unable to go red: the request
 * never reached the database, so "did not finish" impersonated "blocked", and the test passed
 * without exercising the lock. If this class fails, no concurrency test in the suite can be
 * trusted.
 *
 * <p>The pool is raised here with {@code @TestPropertySource} because the base class no longer
 * registers it as a dynamic property. It used to, and that made the value unoverridable: a
 * {@code @DynamicPropertySource} outranks {@code @TestPropertySource}, so asking for 4 silently
 * kept 2 — verified by reading the resolved value back. The default now lives in {@code
 * src/test/resources/application.properties}, where an override actually takes effect. It stays per
 * context rather than global: 23 test classes share one Postgres container.
 */
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=4")
class ConcurrencyHarnessIT extends ApiIntegrationTest {

  @Autowired private JdbcTemplate jdbc;

  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void twoTransactionsCanBeOpenAtOnceWhileAConnectionRemainsFree() throws Exception {
    TransactionTemplate first = new TransactionTemplate(transactionManager);
    TransactionTemplate second = new TransactionTemplate(transactionManager);
    CountDownLatch bothHeld = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> a = pool.submit(() -> holdTransaction(first, bothHeld, release));
      Future<?> b = pool.submit(() -> holdTransaction(second, bothHeld, release));

      assertThat(bothHeld.await(10, TimeUnit.SECONDS))
          .as(
              "two transactions must hold a connection simultaneously; with the harness default of "
                  + "2 the second acquisition blocks, and every concurrency test is unwritable")
          .isTrue();

      // A third statement must still get through while both transactions are open — this is the
      // probe connection a lock test needs, and it is what the default pool cannot supply. Time it,
      // because a starved pool blocks rather than fails and would otherwise pass slowly.
      long started = System.nanoTime();
      assertThat(jdbc.queryForObject("select 1", Integer.class)).isEqualTo(1);
      long elapsedMs = (System.nanoTime() - started) / 1_000_000;
      assertThat(elapsedMs)
          .as(
              "the probe must not wait for a connection; %d ms means the pool was exhausted",
              elapsedMs)
          .isLessThan(2_000);

      release.countDown();
      a.get(20, TimeUnit.SECONDS);
      b.get(20, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  private void holdTransaction(
      TransactionTemplate template, CountDownLatch bothHeld, CountDownLatch release) {
    template.executeWithoutResult(
        status -> {
          jdbc.queryForObject("select 1", Integer.class);
          bothHeld.countDown();
          await(release);
        });
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(20, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
