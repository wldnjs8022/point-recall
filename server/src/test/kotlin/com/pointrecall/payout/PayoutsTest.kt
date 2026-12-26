package com.pointrecall.payout

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.payout.Problem.Kind
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PayoutsTest {
    private val bank = Bank(database)
    private val payouts = bank.payouts

    @AfterEach
    fun `무엇을 했든 책이 맞는다`() = bank.assertRight()

    @Test
    fun `지급은 멈춘 채로 태어나고 처음 열 명을 확인한 다음에 흐른다`() {
        val people = people(25)
        val payout = bank.applied(*people.map { it to 1_000L }.toTypedArray())
        assertThat(bank.settler.waiting()).doesNotContain(payout)

        val tooEarly = assertThrows<Rejected> { bank.release(payout) }
        assertThat(tooEarly.message).contains("열 명에게 먼저")
        assertThat(bank.holds.active(payout)).hasSize(1)

        val ten = people.take(10).map { Line(it, 1_000) }
        assertThat(payouts.sample(payout)).isEqualTo(ten)
        assertThat(payouts.sample(payout)).describedAs("답을 못 받아 다시 눌러도 같은 열 명이다").isEqualTo(ten)
        assertThat(people.count { bank.envelope(payout, it).given > 0 }).isEqualTo(10)
        assertThat(notEnough { bank.wallets.pay("$payout-아직", people.first(), 1) }).isEqualTo(mapOf("usable" to 0L, "frozen" to 1_000L))

        bank.release(payout)
        bank.settle(payout)
        assertThat(people).allSatisfy { assertThat(bank.envelope(payout, it).remaining).isEqualTo(1_000) }
        bank.wallets.pay("$payout-이제", people.first(), 1)
    }

    @Test
    fun `열 명에게 주기 전에 누가 멈추면 열 명에게도 주지 않는다`() {
        val payout = bank.applied(*people(12).map { it to 1_000L }.toTypedArray())
        val start = bank.holds.active(payout).single()
        val stop = bank.holds.place(payout, "잠깐", "담당")
        // '시작 전'만 풀어서 멈춤이 하나인 것처럼 보이게 하지도 못한다.
        assertThat(assertThrows<Rejected> { payouts.release(payout, setOf(start.id), "승인") }.message).contains("열 명에게 먼저")
        assertThat(assertThrows<Rejected> { payouts.sample(payout) }.reason).isEqualTo(Reason.ON_HOLD)

        payouts.release(payout, setOf(stop.id), "승인")
        assertThat(payouts.sample(payout)).hasSize(10)
        bank.release(payout)
    }

    @Test
    fun `멈추면 받은 돈은 못 쓰지만 제 돈은 계속 쓴다`() {
        val me = person(own = 5_000)
        val payout = bank.paid(me to 10_000)
        bank.wallets.pay("$payout-앞서", me, 3_000)

        val hold = bank.holds.place(payout, "명단이 틀렸다", "담당")
        assertThat(hold.quietAt).isNotNull()
        assertThat(notEnough { bank.wallets.pay("$payout-많이", me, 5_001) }).isEqualTo(mapOf("usable" to 5_000L, "frozen" to 7_000L))
        bank.wallets.pay("$payout-제 돈", me, 4_000)
        assertThat(bank.own(me)).isEqualTo(1_000)

        // 멈춘 돈으로 산 것을 취소하면 멈춘 채로 돌아온다.
        bank.wallets.cancel("$payout-취소", "$payout-앞서")
        assertThat(notEnough { bank.wallets.pay("$payout-또", me, 1_001) }).isEqualTo(mapOf("usable" to 1_000L, "frozen" to 10_000L))
        assertThat(bank.settler.waiting()).doesNotContain(payout)

        bank.release(payout)
        bank.wallets.pay("$payout-풀렸다", me, 11_000)
    }

    @Test
    fun `멈춘 동안에는 갚지 못한다`() {
        val me = person(own = 5_000)
        val payout = bank.paid(me to 3_000)
        bank.wallets.pay("$payout-쓰기", me, 3_000)
        bank.corrected(payout, me to 1_000)
        bank.holds.place(payout, "고친 명단도 틀렸다", "담당")

        assertThat(assertThrows<Rejected> { bank.wallets.repay("$payout-갚기", me, payout, 2_000) }.reason).isEqualTo(Reason.ON_HOLD)
        bank.release(payout)
        bank.wallets.repay("$payout-갚기", me, payout, 2_000)
    }

    @Test
    fun `고친 명단대로 되찾고, 못 받은 사람에게는 더 준다`() {
        val (right, wrong, spent, missed) = people(4, own = 500)
        val payout = bank.paid(right to 10_000, wrong to 10_000, spent to 10_000, missed to 2_000, title = "첫 구매")
        bank.wallets.pay("$payout-쓰기", spent, 7_000)

        bank.corrected(payout, right to 10_000, wrong to 0, spent to 0, missed to 10_000)
        bank.settle(payout)

        assertThat(bank.envelope(payout, right).remaining).isEqualTo(10_000)
        assertThat(bank.envelope(payout, wrong).taken).isEqualTo(10_000)
        assertThat(bank.envelope(payout, spent)).satisfies({
            assertThat(it.taken).isEqualTo(3_000)
            assertThat(it.owed).isEqualTo(7_000)
        })
        assertThat(bank.envelope(payout, missed).given).isEqualTo(10_000)
        assertThat(bank.own(spent)).describedAs("갚을 돈이 있어도 제 돈에는 손대지 않는다").isEqualTo(500)
    }

    @Test
    fun `맞추기 전에도 더 받은 돈은 새지 않는다`() {
        val me = person(own = 0)
        val payout = bank.paid(me to 10_000)
        bank.corrected(payout, me to 1_000)

        assertThat(notEnough { bank.wallets.pay("$payout-새나", me, 1_001) }).isEqualTo(mapOf("usable" to 1_000L, "frozen" to 9_000L))
        bank.wallets.pay("$payout-맞는 만큼", me, 1_000)
    }

    @Test
    fun `미리 보여 준 대로 된다`() {
        val random = Random(7)
        repeat(20) {
            val people = people(30)
            val payout = bank.paid(*people.map { it to random.nextLong(1, 6) * 1_000 }.toTypedArray())
            for (person in people) {
                val has = bank.envelope(payout, person).remaining
                if (random.nextBoolean()) bank.wallets.pay("$payout-$person", person, random.nextLong(1, has + 1))
            }
            bank.holds.place(payout, "명단이 틀렸다", "담당")
            val no = payouts.upload(payout, people.map { Line(it, random.nextLong(0, 6) * 1_000) }.withinPlan(payout), "담당")
            val preview = payouts.preview(payout, no)
            val before = people.associateWith { bank.envelope(payout, it) }
            payouts.apply(payout, no, "승인", bank.holds.active(payout).map { it.id }.toSet())
            bank.settle(payout)

            val after = people.associateWith { bank.envelope(payout, it) }
            fun part(amount: (Long) -> Long) = people.map(amount).filter { it > 0 }.let { Preview.Part(it.size, it.sum()) }
            assertThat(preview.takeBack).isEqualTo(part { after[it]!!.taken - before[it]!!.taken })
            assertThat(preview.give).isEqualTo(part { after[it]!!.given - before[it]!!.given })
            assertThat(preview.owing).isEqualTo(part { after[it]!!.owed })
        }
    }

    @Test
    fun `계획과 다른 명단은 적용하지 못한다`() {
        val people = people(3)
        val payout = payouts.create("이벤트", Plan(people = 3, total = 3_000, each = 1_000), 100, "담당")

        assertThat(problems(payout, people.take(2).map { Line(it, 1_000) })).containsExactly(Kind.PEOPLE, Kind.TOTAL)
        assertThat(problems(payout, people.map { Line(it, 1_500) })).containsExactly(Kind.TOTAL, Kind.EACH)
        // 빗썸: 원으로 줄 것을 BTC로 적었다. 한 단위로 바꿔 견주면 금액이 터무니없이 크다.
        assertThat(problems(payout, people.map { Line(it, 1_000L * 98_000_000) })).containsExactly(Kind.TOTAL, Kind.EACH)
        assertThat(problems(payout, listOf(Line(people[0], 1_000), Line(people[1], 1_000), Line(888_888_888, 1_000)))).containsExactly(Kind.NO_WALLET)

        val no = payouts.upload(payout, people.map { Line(it, 1_500) }, "담당")
        val rejected = assertThrows<Rejected> { payouts.apply(payout, no, "승인") }
        assertThat(rejected.reason).isEqualTo(Reason.ROSTER_PROBLEM)
        assertThat(bank.envelopes(people[0])).isEmpty()

        // 앞의 것이 모두 거절됐으므로 다섯 번째로 올린 것이 처음 명단이다. 그래도 계획과 똑같아야 한다.
        assertThat(problems(payout, people.map { Line(it, 900) })).containsExactly(Kind.TOTAL)
        assertThat(problems(payout, people.map { Line(it, 1_000) })).isEmpty()
    }

    @Test
    fun `고친 명단에서 사람이 빠지면 적용하지 못한다`() {
        val people = people(8)
        val payout = bank.paid(*people.map { it to 1_000L }.toTypedArray())
        bank.holds.place(payout, "명단이 틀렸다", "담당")

        val no = payouts.upload(payout, people.take(2).map { Line(it, 1_000) }, "담당")
        val problem = payouts.problems(payout, no).single()
        assertThat(problem.kind).isEqualTo(Kind.MISSING)
        assertThat(problem.message).contains("6명이 빠졌습니다").endsWith(people.drop(2).take(5).joinToString(", ") { "${it}번" } + " …")
        assertThrows<Rejected> { payouts.apply(payout, no, "승인") }
        bank.release(payout)
    }

    @Test
    fun `며칠 안에 같은 사람들에게 같은 금액을 줬으면 알고 있다고 해야 한다`() {
        val people = people(10)
        bank.paid(*people.map { it to 1_000L }.toTypedArray(), title = "7월 환급금")
        val again = payouts.create("7월 환급금 다시", Plan(10, 10_000, 1_000), 100, "담당")
        val no = payouts.upload(again, people.map { Line(it, 1_000) }, "담당")

        val problem = payouts.problems(again, no).single()
        assertThat(problem.kind).isEqualTo(Kind.OVERLAP)
        assertThat(problem.message).contains("7월 환급금", "10명")
        assertThrows<Rejected> { payouts.apply(again, no, "승인") }
        payouts.apply(again, no, "승인", knowsOverlap = true)
        payouts.sample(again)
        bank.release(again)

        // 절반까지는 우연으로 친다.
        val half = payouts.create("다른 이벤트", Plan(10, 10_000, 1_000), 100, "담당")
        val others = payouts.upload(half, (people.take(5) + people(5)).map { Line(it, 1_000) }, "담당")
        assertThat(payouts.problems(half, others)).isEmpty()
    }

    @Test
    fun `적용은 멈춘 지급에, 마지막 명단을, 다른 사람이, 한 번만 한다`() {
        val me = person()
        val payout = bank.paid(me to 1_000)
        val no = payouts.upload(payout, listOf(Line(me, 500)), "담당")
        assertThat(rejected { payouts.apply(payout, no, "승인") }).isEqualTo(Reason.NOT_ON_HOLD)

        val holds = setOf(bank.holds.place(payout, "틀렸다", "담당").id)
        assertThat(rejected { payouts.apply(payout, no, "담당", holds) }).isEqualTo(Reason.BAD_REQUEST)
        val newer = payouts.upload(payout, listOf(Line(me, 600)), "담당")
        assertThat(rejected { payouts.apply(payout, no, "승인", holds) }).isEqualTo(Reason.BAD_REQUEST)

        payouts.apply(payout, newer, "승인")
        assertThat(bank.holds.active(payout)).describedAs("풀라고 하지 않으면 멈춘 채로 둔다").hasSize(1)
        assertThat(rejected { payouts.apply(payout, newer, "승인", holds) }).isEqualTo(Reason.ALREADY_DONE)
        bank.release(payout)
        bank.settle(payout)
        assertThat(bank.envelope(payout, me).remaining).isEqualTo(600)
    }

    @Test
    fun `화면에서 본 멈춤만 풀린다`() {
        val payout = bank.paid(person() to 1_000)
        val seen = bank.holds.place(payout, "먼저", "담당")
        val unseen = bank.holds.place(payout, "그사이", "다른 담당")

        payouts.release(payout, setOf(seen.id), "승인")
        assertThat(bank.holds.active(payout).map { it.id }).containsExactly(unseen.id)
        bank.release(payout)
        assertThat(bank.holds.active(payout)).isEmpty()
        assertThat(bank.holds.all(payout)).hasSize(3)
    }

    @Test
    fun `한 사람만 고칠 때는 멈추지 않아도 되고, 다음 명단을 적용하면 그 명단을 따른다`() {
        val (me, other) = people(2)
        val payout = bank.paid(me to 10_000, other to 10_000)
        bank.wallets.pay("$payout-쓰기", me, 2_000)

        payouts.correct(payout, me, 1_000, "문의가 왔다", "상담")
        bank.settle(payout)
        assertThat(bank.envelope(payout, me).owed).isEqualTo(1_000)
        payouts.correct(payout, me, 3_000, "다시 보니 아니다", "상담")
        bank.settle(payout)
        assertThat(bank.envelope(payout, me)).satisfies({
            assertThat(it.remaining).isEqualTo(1_000)
            assertThat(it.owed).isZero()
        })
        assertThat(bank.mismatches() + bank.notRight()).isEmpty()

        bank.corrected(payout, me to 5_000, other to 10_000)
        bank.settle(payout)
        assertThat(bank.envelope(payout, me).due).isEqualTo(5_000)
        assertThat(rejected { payouts.correct(payout, me, 10_001, "계획보다 많다", "상담") }).isEqualTo(Reason.ROSTER_PROBLEM)
        assertThat(rejected { payouts.correct(payout, person(), 1, "받은 적 없다", "상담") }).isEqualTo(Reason.NOT_FOUND)
    }

    @Test
    fun `굳어 버린 결제가 지갑 하나를 쥐고 있어도 나머지는 맞춘다`() {
        val people = people(5)
        val payout = bank.started(*people.map { it to 1_000L }.toTypedArray())
        bank.corrected(payout, *people.map { it to 0L }.toTypedArray())

        database.connection.use { frozen ->
            frozen.autoCommit = false
            frozen.createStatement().use { it.execute("SELECT 1 FROM wallet WHERE id = ${people[1]} FOR NO KEY UPDATE") }
            bank.settle(payout)
            assertThat(people.filter { !bank.envelope(payout, it).settled }).containsExactly(people[1])
            frozen.rollback()
        }
        bank.settle(payout)
        assertThat(people).allSatisfy { assertThat(bank.envelope(payout, it).settled).isTrue() }
    }

    private fun problems(payout: Long, lines: List<Line>) = payouts.problems(payout, payouts.upload(payout, lines, "담당")).map { it.kind }

    private fun rejected(work: () -> Unit): Reason = assertThrows<Rejected> { work() }.reason

    private fun notEnough(work: () -> Unit): Map<String, Any?> =
        assertThrows<Rejected> { work() }.also { assertThat(it.reason).isEqualTo(Reason.NOT_ENOUGH) }.details

    private fun person(own: Long = 0): Long = people(1, own).single()

    private fun people(count: Int, own: Long = 0): List<Long> =
        List(count) { nextPerson.incrementAndGet() }.also { bank.wallets.create(it, own) }

    /** 고친 명단은 계획한 합계를 넘지 못한다. 넘으면 뒤의 사람부터 0원으로 한다. */
    private fun List<Line>.withinPlan(payout: Long): List<Line> {
        var left = payouts.find(payout).plan.total
        return map { line -> if (line.amount <= left) line.also { left -= it.amount } else Line(line.wallet, 0) }
    }

    private companion object {
        val database = TestPostgres.fresh("payouts")
        val nextPerson = AtomicLong()
    }
}
