package com.groupcollections.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.groupcollections.support.ApiIntegrationTest;
import com.groupcollections.support.Criterion;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

class LedgerPostingIT extends ApiIntegrationTest {

  @Autowired private LedgerRepository ledger;

  @Test
  @Criterion("INV-LEDGER-001")
  void balancedPostingSetsCommit() {
    UUID postingSet = UUID.randomUUID();

    insertBalanced(postingSet, 1_000);

    Integer entries =
        jdbc.queryForObject(
            "select count(*) from ledger_entries where posting_set_id = ?",
            Integer.class,
            postingSet);
    assertThat(entries).isEqualTo(2);
  }

  @Test
  @Criterion("INV-LEDGER-001")
  void unbalancedPostingSetsAreRejected() {
    UUID postingSet = UUID.randomUUID();

    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
                    insert into ledger_entries
                        (posting_set_id, account, entry_type, direction, amount_minor_units)
                    values (?, 'PARTNER_HELD', 'CONTRIBUTION', 'DEBIT', 100)
                    """,
                    postingSet))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @Criterion("INV-LEDGER-002")
  void ledgerEntriesCannotBeUpdatedOrDeleted() {
    UUID postingSet = UUID.randomUUID();
    insertBalanced(postingSet, 1_000);

    assertThatThrownBy(
            () ->
                jdbc.update(
                    "update ledger_entries set amount_minor_units = 1 where posting_set_id = ?",
                    postingSet))
        .isInstanceOf(DataIntegrityViolationException.class);

    assertThatThrownBy(
            () -> jdbc.update("delete from ledger_entries where posting_set_id = ?", postingSet))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @Criterion("INV-LEDGER-004")
  void aPostingSetRowAppearsAtMostOnce() {
    UUID postingSet = UUID.randomUUID();
    insertBalanced(postingSet, 1_000);

    // Asserts the unique constraint by name, not just the exception type. Once
    // `ledger_entries_goal_pool_non_negative` exists, a row that also happens to be unattributable
    // or overdrawing would raise the same exception class, and this test would pass for the wrong
    // reason.
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
                    insert into ledger_entries
                        (posting_set_id, contribution_id, account, entry_type, direction,
                         amount_minor_units)
                    values (?, ?, 'GOAL_POOL', 'CONTRIBUTION', 'CREDIT', 1_000)
                    """,
                    postingSet,
                    fixtureContribution()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasMessageContaining("ledger_entries_posting_set_key");
  }

  @Test
  @Criterion("INV-LEDGER-002")
  void appendOnlyTablesCannotBeTruncated() {
    assertThatThrownBy(() -> jdbc.execute("truncate table ledger_entries"))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> jdbc.execute("truncate table contribution_events"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void financialColumnsUseMinorUnitsNames() {
    assertThat(
            jdbc.queryForObject(
                """
                select count(*) from information_schema.columns
                where table_schema = 'public' and column_name like '%pesewas%'
                """,
                Integer.class))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                """
                select count(*) from information_schema.columns
                where table_schema = 'public'
                  and column_name in ('amount_minor_units', 'fixed_amount_minor_units',
                                      'minimum_amount_minor_units', 'total_minor_units')
                """,
                Integer.class))
        .isGreaterThanOrEqualTo(4);
  }

  @Test
  @Criterion("INV-LEDGER-007")
  void ledgerRepositoryWritesTheEntryCurrency() {
    String slug = insertGoal("ledger-currency", "OPEN", null);
    Map<String, Object> contribution = createContribution(slug, 5_000, "0240000001").getBody();
    assertThat(contribution).isNotNull();
    UUID contributionId = UUID.fromString((String) contribution.get("id"));
    UUID postingSet = UUID.randomUUID();
    ledger.post(
        contributionId,
        new PostingSet(
            postingSet,
            List.of(
                new LedgerEntry(
                    LedgerAccount.PARTNER_HELD,
                    LedgerEntryType.CONTRIBUTION,
                    LedgerDirection.DEBIT,
                    Money.of(100, "NGN")),
                new LedgerEntry(
                    LedgerAccount.GOAL_POOL,
                    LedgerEntryType.CONTRIBUTION,
                    LedgerDirection.CREDIT,
                    Money.of(100, "NGN")))));
    assertThat(
            jdbc.queryForObject(
                "select count(*) from ledger_entries where posting_set_id = ? and currency_code = 'NGN'",
                Integer.class,
                postingSet))
        .isEqualTo(2);
  }

  @Test
  @Criterion("INV-LEDGER-007")
  void everyPostingRecordsCurrencyAndRejectsMixedCurrencySets() {
    UUID postingSet = UUID.randomUUID();
    insertBalanced(postingSet, 1_000);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from ledger_entries where posting_set_id = ? and currency_code = 'GHS'",
                Integer.class,
                postingSet))
        .isEqualTo(2);

    UUID mixed = UUID.randomUUID();
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
                    insert into ledger_entries
                        (posting_set_id, account, entry_type, direction, amount_minor_units,
                         currency_code)
                    values (?, 'PARTNER_HELD', 'CONTRIBUTION', 'DEBIT', 100, 'GHS'),
                           (?, 'GOAL_POOL', 'CONTRIBUTION', 'CREDIT', 100, 'NGN')
                    """,
                    mixed,
                    mixed))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  @Criterion("INV-LEDGER-006")
  void balancesAreDerivedFromEntriesAndNeverStored() {
    Integer balanceColumns =
        jdbc.queryForObject(
            """
            select count(*) from information_schema.columns
            where table_schema = 'public' and lower(column_name) like '%balance%'
            """,
            Integer.class);
    assertThat(balanceColumns).isZero();

    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    insertBalanced(first, 700);
    insertBalanced(second, 300);

    Long goalPoolBalance =
        jdbc.queryForObject(
            """
            select coalesce(sum(case when direction = 'CREDIT' then amount_minor_units
                                     else -amount_minor_units end), 0)
            from ledger_entries
            where account = 'GOAL_POOL' and posting_set_id in (?, ?)
            """,
            Long.class,
            first,
            second);
    assertThat(goalPoolBalance).isEqualTo(1_000);
  }

  /**
   * A `GOAL_POOL` entry must be attributable to exactly one goal once `V20`'s
   * `ledger_entries_goal_pool_non_negative` trigger is in force, so the fixture seeds one confirmed
   * contribution and hangs every balanced set off it. The pool is credited only as far as these
   * sets require, so the non-negative floor holds.
   */
  private UUID ledgerFixtureContributionId;

  private UUID fixtureContribution() {
    if (ledgerFixtureContributionId == null) {
      String slug = insertGoal("ledger-posting", "OPEN", null);
      UUID goalId = jdbc.queryForObject("select id from goals where slug = ?", UUID.class, slug);
      ledgerFixtureContributionId =
          jdbc.queryForObject(
              """
              insert into contributions
                  (id, goal_id, amount_minor_units, processing_fee_minor_units,
                   platform_fee_minor_units, total_minor_units, currency_code, state,
                   provider_reference, payer_phone_ciphertext, payer_phone_hash, idempotency_key,
                   confirmed_at)
              values (gen_random_uuid(), ?, 100000, 0, 0, 100000, 'GHS', 'CONFIRMED', ?, ?, ?, ?,
                      now())
              returning id
              """,
              UUID.class,
              goalId,
              "ledger-fixture-" + UUID.randomUUID(),
              new byte[32],
              new byte[32],
              "ledger-fixture-" + UUID.randomUUID());
    }
    return ledgerFixtureContributionId;
  }

  private void insertBalanced(UUID postingSet, long amountPesewas) {
    UUID contributionId = fixtureContribution();
    jdbc.update(
        """
        insert into ledger_entries
            (posting_set_id, contribution_id, account, entry_type, direction, amount_minor_units)
        values (?, ?, 'PARTNER_HELD', 'CONTRIBUTION', 'DEBIT', ?),
               (?, ?, 'GOAL_POOL', 'CONTRIBUTION', 'CREDIT', ?)
        """,
        postingSet,
        contributionId,
        amountPesewas,
        postingSet,
        contributionId,
        amountPesewas);
  }
}
