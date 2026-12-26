package com.pointrecall.wallet

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.order.SteppedDataSource
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class WalletsTest {
    private val bank = Bank(database)
    private val wallets = bank.wallets

    @AfterEach
    fun `무엇을 했든 원장과 봉투가 맞는다`() = bank.assertRight()

    @Test
    fun `이벤트로 받은 돈부터 쓰고 제 돈은 마지막에 쓴다`() {
        val me = person(own = 5_000)
        val first = bank.paid(me to 1_000)
        val second = bank.paid(me to 2_000)

        wallets.pay("이벤트부터", me, 2_500)
        assertThat(bank.envelope(first, me).remaining).isZero()
        assertThat(bank.envelope(second, me).remaining).isEqualTo(500)
        assertThat(bank.own(me)).isEqualTo(5_000)

        wallets.pay("나머지는 제 돈", me, 1_500)
        assertThat(bank.envelope(second, me).remaining).isZero()
        assertThat(bank.own(me)).isEqualTo(4_000)
    }

    @Test
    fun `쓸 수 있는 돈보다 많이 쓸 수 없다`() {
        val me = person(own = 500)
        val rejected = assertThrows<Rejected> { wallets.pay("너무 많다", me, 501) }

        assertThat(rejected.reason).isEqualTo(Reason.NOT_ENOUGH)
        assertThat(rejected.details).isEqualTo(mapOf("usable" to 500L, "frozen" to 0L))
        assertThat(bank.requests.find("너무 많다")).isNull()
    }

    /** 송금은 받는 사람의 지갑을 잠그지 않는다. 그래서 돈이 모자란 것을 알고 까닭을 적는 사이에도 들어온다. */
    @Test
    fun `거절하는 순간에 들어온 돈을 확인하는 중이라고 하지 않는다`() {
        val (me, friend) = person(own = 0) to person(own = 5_000)
        val late = Bank(SteppedDataSource(database, before = { sql -> if ("sum(remaining)" in sql) wallets.send("막 보냈다", friend, me, 3_000) }))
        val rejected = assertThrows<Rejected> { late.wallets.pay("한발 늦었다", me, 1_000) }

        assertThat(rejected.details).isEqualTo(mapOf("usable" to 0L, "frozen" to 0L))
        assertThat(bank.own(me)).isEqualTo(3_000)
    }

    @Test
    fun `받은 돈은 보낸 사람이 어디서 났든 받은 사람의 제 돈이다`() {
        val (me, friend) = person(own = 0) to person(own = 0)
        val payout = bank.paid(me to 1_000)

        wallets.send("선물", me, friend, 700)
        assertThat(bank.envelope(payout, me).remaining).isEqualTo(300)
        assertThat(bank.own(friend)).isEqualTo(700)

        // 이벤트가 잘못된 것이었어도 친구의 돈은 그대로다.
        bank.corrected(payout, me to 0)
        bank.settle(payout)
        assertThat(bank.own(friend)).isEqualTo(700)
        assertThat(bank.envelope(payout, me).owed).isEqualTo(700)
    }

    @Test
    fun `취소한 돈은 꺼냈던 봉투로 돌아간다`() {
        val me = person(own = 5_000)
        val payout = bank.paid(me to 1_000)

        wallets.pay("신발", me, 3_000)
        wallets.cancel("신발 취소", "신발")
        assertThat(bank.envelope(payout, me).remaining).isEqualTo(1_000)
        assertThat(bank.own(me)).isEqualTo(5_000)

        assertThat(assertThrows<Rejected> { wallets.cancel("또 취소", "신발") }.reason).isEqualTo(Reason.ALREADY_DONE)
        assertThat(assertThrows<Rejected> { wallets.cancel("없는 결제", "모자") }.reason).isEqualTo(Reason.NOT_FOUND)
        assertThat(assertThrows<Rejected> { wallets.cancel("취소의 취소", "신발 취소") }.reason).isEqualTo(Reason.NOT_FOUND)
    }

    @Test
    fun `같은 번호로 여러 번 보내도 한 번만 한다`() {
        val me = person(own = 5_000)
        val friend = person(own = 0)

        val first = wallets.pay("같은 결제", me, 1_000)
        assertThat(wallets.pay("같은 결제", me, 1_000)).isEqualTo(first)
        wallets.send("같은 송금", me, friend, 500)
        wallets.send("같은 송금", me, friend, 500)
        wallets.cancel("같은 취소", "같은 결제")
        wallets.cancel("같은 취소", "같은 결제")

        assertThat(bank.own(me)).isEqualTo(4_500)
        assertThat(bank.own(friend)).isEqualTo(500)
    }

    @Test
    fun `번호는 같은데 내용이 다르면 거절한다`() {
        val me = person(own = 5_000)
        val other = person(own = 5_000)
        wallets.pay("내 번호", me, 1_000)

        for (different in listOf<() -> Any>(
            { wallets.pay("내 번호", me, 2_000) },
            { wallets.pay("내 번호", other, 1_000) },
            { wallets.send("내 번호", me, other, 1_000) },
        )) assertThat(assertThrows<Rejected> { different() }.reason).isEqualTo(Reason.KEY_REUSED)

        assertThat(bank.own(me)).isEqualTo(4_000)
        assertThat(bank.own(other)).isEqualTo(5_000)
    }

    @Test
    fun `없는 지갑, 0원, 자기에게 보내기는 거절한다`() {
        val me = person(own = 1_000)
        assertThat(assertThrows<Rejected> { wallets.pay("a", 999_999_999, 100) }.reason).isEqualTo(Reason.NOT_FOUND)
        assertThat(assertThrows<Rejected> { wallets.send("b", me, 999_999_999, 100) }.reason).isEqualTo(Reason.NOT_FOUND)
        assertThat(assertThrows<Rejected> { wallets.pay("c", me, 0) }.reason).isEqualTo(Reason.BAD_REQUEST)
        assertThat(assertThrows<Rejected> { wallets.pay("d", me, -100) }.reason).isEqualTo(Reason.BAD_REQUEST)
        assertThat(assertThrows<Rejected> { wallets.send("e", me, me, 100) }.reason).isEqualTo(Reason.BAD_REQUEST)
    }

    @Test
    fun `갚을 돈은 다른 돈으로 갚고, 갚을 돈보다 많이 갚지 못한다`() {
        val me = person(own = 5_000)
        val wrong = bank.paid(me to 10_000)
        wallets.pay("산 것", me, 8_000)
        bank.corrected(wrong, me to 1_000)
        bank.settle(wrong)
        assertThat(bank.envelope(wrong, me).owed).isEqualTo(7_000)

        wallets.repay("조금 갚기", me, wrong, 3_000)
        assertThat(bank.envelope(wrong, me).owed).isEqualTo(4_000)
        assertThat(bank.own(me)).isEqualTo(2_000)

        val tooMuch = assertThrows<Rejected> { wallets.repay("너무 많이", me, wrong, 4_001) }
        assertThat(tooMuch.details).isEqualTo(mapOf("owed" to 4_000L))
        assertThat(assertThrows<Rejected> { wallets.repay("돈이 없다", me, wrong, 4_000) }.reason).isEqualTo(Reason.NOT_ENOUGH)
    }

    @Test
    fun `갚은 다음에 산 것을 취소하면 갚은 돈이 제 돈으로 돌아온다`() {
        val me = person(own = 7_000)
        val wrong = bank.paid(me to 10_000)
        wallets.pay("무른 것", me, 8_000)
        bank.corrected(wrong, me to 1_000)
        bank.settle(wrong)
        wallets.repay("다 갚기", me, wrong, 7_000)
        assertThat(bank.own(me)).isZero()

        wallets.cancel("무르기", "무른 것")
        bank.settleAll()
        assertThat(bank.envelope(wrong, me).remaining).isEqualTo(1_000)
        assertThat(bank.own(me)).isEqualTo(7_000)
    }

    @Test
    fun `갚을 돈이 없는데 갚을 수는 없다`() {
        val me = person(own = 5_000)
        val payout = bank.paid(me to 1_000)
        assertThat(assertThrows<Rejected> { wallets.repay("없는 빚", me, payout, 1) }.details).isEqualTo(mapOf("owed" to 0L))
        assertThat(assertThrows<Rejected> { wallets.repay("없는 지급", me, 999_999, 1) }.details).isEqualTo(mapOf("owed" to 0L))
    }

    @Test
    fun `여럿이 한꺼번에 주고받아도 교착이 없고 돈이 맞는다`() {
        val people = List(6) { person(own = 10_000) }
        val payout = bank.paid(*people.map { it to 3_000L }.toTypedArray())
        val rejected = AtomicLong()

        Executors.newFixedThreadPool(12).use { pool ->
            repeat(1_200) { n ->
                pool.submit {
                    val (from, to) = people[n % 6] to people[(n + 1 + n / 6 % 5) % 6]
                    try {
                        when (n % 4) {
                            0 -> wallets.pay("함께-$n", from, 100L + n)
                            1 -> wallets.cancel("함께-$n", "함께-${n - 1}")
                            else -> wallets.send("함께-$n", from, to, 100L + n)
                        }
                    } catch (e: Rejected) {
                        rejected.incrementAndGet()
                    }
                }
            }
        }
        val done = bank.db.sql("SELECT count(*) FROM request WHERE key LIKE '함께-%'").query(Long::class.java).single()
        assertThat(done + rejected.get()).describedAs("거절한 것을 빼면 모두 끝났다").isEqualTo(1_200)
        assertThat(people.sumOf { bank.envelope(payout, it).given }).isEqualTo(18_000)
    }

    private fun person(own: Long): Long = nextPerson.incrementAndGet().also { bank.people(listOf(it), own) }

    private companion object {
        val database = TestPostgres.fresh("wallets")
        val nextPerson = AtomicLong()
    }
}
