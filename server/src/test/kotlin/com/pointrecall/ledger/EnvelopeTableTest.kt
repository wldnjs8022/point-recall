package com.pointrecall.ledger

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/** 봉투의 식은 Envelope와 테이블의 생성 열, 두 군데에 있다. 둘이 같은지 작은 숫자를 빠짐없이 넣어 본다. */
class EnvelopeTableTest {
    private val bank = Bank(database)

    @Test
    fun `남은 돈, 남아 있어야 할 돈, 더 쓴 돈의 식이 코드와 같다`() {
        // 원장에 적지 않고 봉투만 만드는 테스트라 데이터베이스를 따로 쓴다.
        val rows = Bank(TestPostgres.fresh("envelope_formula")).db.sql(
            """
            WITH numbers AS (SELECT generate_series(0, 6) AS n), wallets AS (
                INSERT INTO wallet SELECT generate_series(1, 7 * 7 * 7 * 7 * 7) RETURNING id
            )
            INSERT INTO envelope (wallet, due, given, taken, gone, repaid)
            SELECT row_number() OVER (), due.n, given.n, taken.n, gone.n, repaid.n
            FROM numbers due, numbers given, numbers taken, numbers gone, numbers repaid
            WHERE given.n >= taken.n + gone.n
            RETURNING id, wallet, due, given, taken, gone, repaid, remaining, keep, debt, (remaining <> keep OR repaid > debt) AS unsettled
            """
        ).query { row, _ ->
            Envelope(
                row.getLong("id"), row.getLong("wallet"), null, row.getLong("due"),
                row.getLong("given"), row.getLong("taken"), row.getLong("gone"), row.getLong("repaid"),
            ) to listOf<Any>(row.getLong("remaining"), row.getLong("keep"), row.getLong("debt"), !row.getBoolean("unsettled"))
        }.list()

        assertThat(rows).hasSize(84 * 49)
        assertThat(rows).allSatisfy { (envelope, table) ->
            assertThat(table).containsExactly(envelope.remaining, envelope.keep, envelope.debt, envelope.settled)
        }
    }

    @Test
    fun `가진 것보다 많이 꺼내면 DB가 막는다`() {
        bank.wallets.create(listOf(100_001), 500)
        val envelope = bank.envelopes(100_001).single().id

        assertThatThrownBy { bank.ledger.post(null, listOf(Move(Move.Kind.PAY, envelope, null, 501))) }
            .hasMessageContaining("envelope_remaining_check")
        assertThat(bank.envelopes(100_001).single().remaining).isEqualTo(500)
        assertThat(bank.mismatches() + bank.notRight()).isEmpty()
    }

    @Test
    fun `원장은 고치거나 지울 수 없다`() {
        bank.wallets.create(listOf(100_002), 500)
        for (sql in listOf("UPDATE transfer SET amount = 1", "DELETE FROM transfer", "TRUNCATE transfer")) {
            assertThatThrownBy { bank.db.sql(sql).update() }.hasMessageContaining("원장은 고치거나 지울 수 없다")
        }
    }

    private companion object {
        val database = TestPostgres.fresh("envelope_table")
    }
}
