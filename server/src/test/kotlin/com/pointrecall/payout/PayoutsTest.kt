package com.pointrecall.payout

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.payout.Problem.Kind
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.util.concurrent.CompletableFuture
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
    fun `무엇을 했든 원장과 봉투가 맞는다`() = bank.assertRight()

    @Test
    fun `지급은 멈춘 채로 태어나고 처음 열 명을 확인한 다음에 흐른다`() {
        val people = people(25)
        val payout = bank.applied(*people.map { it to 1_000L }.toTypedArray())
        assertThat(bank.waiting()).doesNotContain(payout)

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
    fun `모두 받은 다음에 물어도 처음 열 명을 답한다`() {
        val people = people(15)
        val payout = bank.applied(*people.map { it to 1_000L }.toTypedArray())
        // 첫 사람이 마침 결제하는 중이라 건너뛰었다.
        val ten = bank.dataSource.connection.use { paying ->
            paying.autoCommit = false
            paying.createStatement().use { it.execute("SELECT id FROM wallet WHERE id = ${people.first()} FOR NO KEY UPDATE") }
            payouts.sample(payout).also { paying.rollback() }
        }
        assertThat(ten.map { it.wallet }).isEqualTo(people.subList(1, 11))
        bank.release(payout)
        bank.settle(payout)
        assertThat(payouts.sample(payout)).isEqualTo(ten)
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
        assertThat(bank.waiting()).doesNotContain(payout)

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
    fun `갚았던 돈을 돌려주게 되는 것도 미리 보여 준다`() {
        val (repaid, owing, fine) = people(3, own = 10_000)
        val payout = bank.paid(repaid to 10_000, owing to 10_000, fine to 10_000)
        for (person in listOf(repaid, owing)) bank.wallets.pay("$payout-$person", person, 10_000)
        bank.corrected(payout, repaid to 0, owing to 0, fine to 10_000)
        bank.settle(payout)
        bank.wallets.repay("$payout-갚기", repaid, payout, 10_000)

        bank.holds.place(payout, "또 틀렸다", "담당")
        val no = payouts.upload(payout, listOf(Line(repaid, 10_000), Line(owing, 4_000), Line(fine, 10_000)), "담당")
        assertThat(payouts.preview(payout, no)).isEqualTo(
            Preview(takeBack = Preview.Part(0, 0), give = Preview.Part(0, 0), refund = Preview.Part(1, 10_000), owing = Preview.Part(1, 6_000), same = 1),
        )
        payouts.apply(payout, no, "승인", bank.holds.active(payout).map { it.id }.toSet())
        bank.settle(payout)
        assertThat(bank.own(repaid)).isEqualTo(10_000)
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
        val strangers = people(5)
        val others = payouts.upload(half, (people.take(5) + strangers).map { Line(it, 1_000) }, "담당")
        assertThat(payouts.problems(half, others)).isEmpty()

        // 멀쩡한 명단으로 시작해 놓고 겹치는 명단으로 바꿔도, 처음 열 명에게 준 다음이라도 알아챈다.
        payouts.apply(half, others, "승인")
        val swapped = payouts.upload(half, (people.map { Line(it, 1_000) } + strangers.map { Line(it, 0) }), "담당")
        assertThat(payouts.problems(half, swapped).map { it.kind }).containsOnly(Kind.OVERLAP)
        payouts.sample(half)
        assertThat(payouts.problems(half, swapped).map { it.kind }).containsOnly(Kind.OVERLAP)

        // 앞 명단과 금액이 같은 사람은 그때 이미 살펴봤다.
        val fewer = payouts.upload(half, (people.take(5).map { Line(it, 1_000) } + strangers.map { Line(it, 0) }), "담당")
        assertThat(payouts.problems(half, fewer)).isEmpty()
        bank.release(half)
    }

    /** 커밋하기 전에는 서로의 봉투가 보이지 않는다. 그래서 명단은 한 번에 하나씩만 적용한다. */
    @Test
    fun `똑같은 지급 둘을 한꺼번에 승인해도 하나만 된다`() {
        val people = people(300)
        val twins = List(2) { payouts.create("8월 환급금", Plan(300, 300_000, 1_000), 100, "담당") }
        twins.forEach { payouts.upload(it, people.map { Line(it, 1_000) }, "담당") }
        val approvals = twins.map { twin -> CompletableFuture.supplyAsync { runCatching { payouts.apply(twin, 1, "승인") } } }.map { it.get() }

        assertThat(approvals.count { it.isSuccess }).isEqualTo(1)
        assertThat((approvals.firstNotNullOf { it.exceptionOrNull() } as Rejected).reason).isEqualTo(Reason.ROSTER_PROBLEM)
        // 아무에게도 주지 않은 채로 둔다. 다른 테스트가 모두 맞췄는지 볼 때 걸리지 않게 0원으로 고친다.
        twins.filter { bank.payouts.rosters(it).single().appliedAt != null }.forEach { twin -> people.forEach { payouts.correct(twin, it, 0, "연습", "담당") } }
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
        // 적용하고 풀기까지 했는데 답을 못 받아서 다시 누른 것이다.
        assertThat(rejected { payouts.apply(payout, newer, "승인", holds) }).isEqualTo(Reason.ALREADY_DONE)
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
        assertThat(rejected { payouts.correct(payout, me, 10_001, "한 사람에게 줄 돈보다 많다", "상담") }).isEqualTo(Reason.ROSTER_PROBLEM)
        assertThat(rejected { payouts.correct(payout, person(), 1, "받은 적 없다", "상담") }).isEqualTo(Reason.NOT_FOUND)
    }

    /** 혼자서 한 명씩 고쳐 승인받은 것보다 많이 주지 못하게 한다. */
    @Test
    fun `한 사람씩 고쳐도 계획한 합계와 사람 수를 넘지 못한다`() {
        val (rich, poor, none) = people(3)
        val payout = payouts.create("이벤트", Plan(2, 11_000, 10_000), 1_000_000, "담당")
        payouts.apply(payout, payouts.upload(payout, listOf(Line(rich, 10_000), Line(poor, 1_000), Line(none, 0)), "담당"), "승인")
        payouts.sample(payout)
        bank.release(payout)

        assertThat(rejected { payouts.correct(payout, poor, 1_001, "합계를 넘는다", "담당") }).isEqualTo(Reason.ROSTER_PROBLEM)
        payouts.correct(payout, rich, 5_000, "줄인다", "담당")
        assertThat(rejected { payouts.correct(payout, none, 1, "사람이 늘어난다", "담당") }).isEqualTo(Reason.ROSTER_PROBLEM)
        payouts.correct(payout, poor, 6_000, "합계 안에서 올린다", "담당")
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
        List(count) { nextPerson.incrementAndGet() }.also { bank.people(it, own) }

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
