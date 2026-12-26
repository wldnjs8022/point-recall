package com.pointrecall.ledger

import kotlin.math.max
import kotlin.math.min
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class EnvelopeTest {

    /** docs/design.md의 표. 10,000원을 줬는데 1,000원이 맞는 사람이다. */
    @ParameterizedTest
    @CsvSource(
        "0, 9000, 1000, 0",
        "600, 9000, 400, 0",
        "4000, 6000, 0, 3000",
        "10000, 0, 0, 9000",
    )
    fun `쓴 만큼은 갚을 돈이 되고 남은 만큼만 되찾는다`(gone: Long, taken: Long, left: Long, owed: Long) {
        val settled = envelope(due = 1_000, given = 10_000, gone = gone).settled()

        assertThat(settled.taken).isEqualTo(taken)
        assertThat(settled.remaining).isEqualTo(left)
        assertThat(settled.owed).isEqualTo(owed)
        assertThat(settled.taken + settled.owed).isEqualTo(9_000)
    }

    @Test
    fun `되찾은 뒤에 결제를 취소해도 처음부터 안 쓴 사람과 같아진다`() {
        val spent = envelope(due = 1_000, given = 10_000, gone = 4_000).settled()
        val cancelled = spent.copy(gone = 0).settled()

        assertThat(cancelled).isEqualTo(envelope(due = 1_000, given = 10_000).settled())
    }

    @Test
    fun `이미 갚았는데 취소가 오면 넘치는 만큼 돌려준다`() {
        val repaid = envelope(due = 1_000, given = 10_000, gone = 4_000).settled().copy(repaid = 3_000)
        assertThat(repaid.settled).isTrue()

        val afterCancel = repaid.copy(gone = 0)
        assertThat(afterCancel.settlement()).isEqualTo(Settlement(give = 0, giveBack = 0, take = 3_000, refund = 3_000))
    }

    @Test
    fun `맞는 돈을 도로 올리면 되찾았던 돈부터 돌려준다`() {
        val takenBack = envelope(due = 1_000, given = 10_000).settled()

        assertThat(takenBack.copy(due = 10_000).settlement()).isEqualTo(Settlement(0, giveBack = 9_000, 0, 0))
        assertThat(takenBack.copy(due = 12_000).settlement()).isEqualTo(Settlement(give = 2_000, giveBack = 9_000, 0, 0))
    }

    @Test
    fun `어떤 봉투든 한 번 맞추면 더 할 일이 없고 회사가 준 돈은 맞는 돈과 쓴 돈 가운데 큰 쪽이다`() {
        for (before in smallEnvelopes) {
            val after = before.settled()

            assertThat(after.settled).describedAs("%s", before).isTrue()
            assertThat(after.settlement()).describedAs("%s", before).isEqualTo(Settlement(0, 0, 0, 0))
            // 앞서 몇 번을 되찾고 돌려줬든 결과는 맞는 돈과 쓴 돈만으로 정해진다.
            assertThat(after.given - after.taken).describedAs("%s", before).isEqualTo(max(before.due, before.gone))
            assertThat(after.repaid).describedAs("%s", before).isEqualTo(min(before.repaid, before.debt))
        }
    }

    @Test
    fun `잘못 준 돈은 되찾은 돈, 갚은 돈, 갚을 돈으로 빈틈없이 나뉜다`() {
        for (after in smallEnvelopes.map { it.settled() }.filter { it.given > it.due }) {
            assertThat(after.taken + after.repaid + after.owed).describedAs("%s", after).isEqualTo(after.given - after.due)
        }
    }

    @Test
    fun `꺼낼 때는 앞의 봉투부터 쓰고 남아 있어야 할 돈까지만 쓴다`() {
        val overpaid = envelope(id = 1, due = 1_000, given = 10_000)
        val own = envelope(id = 2, due = 5_000, given = 5_000)

        assertThat(listOf(overpaid, own).draw(3_000)).containsExactly(overpaid to 1_000L, own to 2_000L)
        assertThat(listOf(overpaid, own).draw(6_000)).containsExactly(overpaid to 1_000L, own to 5_000L)
        assertThat(listOf(overpaid, own).draw(6_001)).isNull()
        assertThat(listOf(overpaid, own).draw(500)).containsExactly(overpaid to 500L)
    }

    private fun Envelope.settled(): Envelope = settlement().let {
        copy(given = given + it.give, taken = taken - it.giveBack + it.take, repaid = repaid - it.refund)
    }

    private fun envelope(id: Long = 1, due: Long, given: Long = 0, taken: Long = 0, gone: Long = 0, repaid: Long = 0) =
        Envelope(id, wallet = 1, payout = 1, due, given, taken, gone, repaid)

    /** 있을 수 있는 봉투를 작은 숫자로 빠짐없이 만든다. */
    private val smallEnvelopes = buildList {
        for (due in 0L..7) for (given in 0L..7) for (taken in 0..given) for (gone in 0..given - taken) for (repaid in 0L..7) {
            add(envelope(due = due, given = given, taken = taken, gone = gone, repaid = repaid))
        }
    }
}
