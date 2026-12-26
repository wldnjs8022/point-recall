package com.pointrecall

import com.pointrecall.payout.Line
import com.pointrecall.payout.Worker
import com.pointrecall.wallet.Request
import com.pointrecall.web.Rejected
import com.zaxxer.hikari.HikariDataSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder
import kotlin.concurrent.thread
import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * 서버 두 대에서 결제, 송금, 취소, 갚기가 쏟아지는 동안 담당자 셋이 같은 지급들을 멈추고 고치고 풀기를 되풀이한다. 순서를 정해 두고 돌리는
 * OverlapTest와 달리 진짜로 한꺼번에 돌린다. SQL 한 문장 안에서 겹치는 것까지 겪는다.
 */
class StormTest {

    @Test
    fun `쏟아지는 가운데 멈추고 고치고 풀어도 1원도 틀리지 않는다`() {
        val storm = Storm(TestPostgres.fresh("storm")).also { it.blow(seconds = 4) }

        assertThat(storm.surprises).isEmpty()
        assertThat(storm.done.sum()).isGreaterThan(500)
        assertThat(storm.stops.get()).isGreaterThan(20)
        assertThat(storm.bank.leaks()).isEmpty()
        storm.finish()
        storm.bank.assertRight()
    }
}

/** 사람 [people]명, 지급 셋. 숫자를 작게 잡아 같은 지갑에 자주 몰리게 한다. */
class Storm(database: HikariDataSource, private val people: Int = 30) {
    val bank = Bank(database)
    val done = LongAdder()
    val stops = AtomicInteger()

    /** 규칙에 어긋나 거절한 것이 아닌 예외 */
    val surprises: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val wallets = (1L..people).toList()
    private val payouts: List<Long>

    init {
        bank.people(wallets, 20_000)
        payouts = List(3) { bank.started(*wallets.map { it to 5_000L }.toTypedArray(), title = "지급 $it") }
    }

    fun blow(seconds: Int) {
        val over = AtomicBoolean()
        val servers = List(2) { Worker(bank.db, bank.settler, workers = 2).also { it.start() } }
        val threads = List(10) { n -> loop(over) { round -> customer(Random(n * 1_000_003 + round), "$n-$round") } } +
            List(3) { n -> loop(over) { round -> operator(Random(n * 7_919 + round)) } } +
            loop(over) { bank.auditor.audit() }
        Thread.sleep(seconds * 1_000L)
        over.set(true)
        threads.forEach { it.join() }
        servers.forEach { it.stop() }
        if (bank.db.sql("SELECT count(*) FROM hold WHERE placed_by = '대사'").query(Int::class.java).single() > 0) surprises += "멀쩡한데 대사가 멈췄다"
    }

    /** 멈춘 것을 모두 풀고 남은 일을 다 한다. */
    fun finish() {
        payouts.forEach { bank.release(it) }
        bank.settleAll()
    }

    private fun customer(random: Random, key: String) {
        val me = wallets.random(random)
        val amount = random.nextLong(1, 4_000)
        when (random.nextInt(6)) {
            0, 1 -> send(random) { bank.wallets.pay("결제-$key", me, amount) }
            2 -> wallets.filter { it != me }.random(random).let { friend -> send(random) { bank.wallets.send("송금-$key", me, friend, amount) } }
            3 -> send(random) { bank.wallets.pay("무를 결제-$key", me, amount) }.let { paid -> send(random) { bank.wallets.cancel("취소-$key", paid.key) } }
            4 -> {
                val payment = bank.db.sql("SELECT key FROM request WHERE kind = 'PAY' AND wallet = ? ORDER BY random() LIMIT 1")
                    .param(me).query(String::class.java).optional()
                if (payment.isPresent) send(random) { bank.wallets.cancel("늦은 취소-$key", payment.get()) }
            }
            else -> payouts.random(random).let { payout ->
                val owed = bank.envelope(payout, me).owed
                if (owed > 0) random.nextLong(1, owed + 1).let { part -> send(random) { bank.wallets.repay("갚기-$key", me, payout, part) } }
            }
        }
        done.increment()
    }

    /** 넷에 한 번은 같은 요청을 둘이 한꺼번에 보낸다. 답이 늦어 다시 보냈는데 먼저 보낸 것도 아직 처리 중이면 그렇게 된다. */
    private fun send(random: Random, request: () -> Request): Request {
        if (random.nextInt(4) > 0) return request()
        var again: Result<Request>? = null
        val other = thread { again = runCatching(request) }
        val first = runCatching(request)
        other.join()
        val answers = listOf(first, again!!).mapNotNull { it.getOrNull() }.toSet()
        if (answers.size > 1) surprises += "같은 요청에 다른 답을 했다: $answers"
        return first.getOrThrow()
    }

    private fun operator(random: Random) {
        Thread.sleep(random.nextLong(30))
        val payout = payouts.random(random)
        when (random.nextInt(8)) {
            0, 1 -> return bank.payouts.correct(payout, wallets.random(random), random.nextLong(5_001), "문의", "상담")
            // 남이 걸어 둔 것까지 보이는 대로 푼다. 그 가운데는 아직 "멈췄다"고 답하지 못한 것도 있다.
            2 -> return bank.release(payout)
        }
        val hold = bank.holds.place(payout, "이상하다", "담당")
        if (hold.releasedAt != null) return
        check(hold.quietAt != null) { "5초 안에 멈췄다고 답하지 못했다" }
        stops.incrementAndGet()
        if (random.nextBoolean()) {
            val no = bank.payouts.upload(payout, wallets.map { Line(it, random.nextLong(5_001)) }, "담당")
            Thread.sleep(random.nextLong(20))
            bank.payouts.apply(payout, no, "승인", setOf(hold.id))
        } else {
            Thread.sleep(random.nextLong(20))
            bank.payouts.release(payout, setOf(hold.id), "승인")
        }
    }

    private fun loop(over: AtomicBoolean, work: (Int) -> Unit): Thread = thread(isDaemon = true) {
        var round = 0
        while (!over.get()) {
            try {
                work(round++)
            } catch (_: Rejected) {
            } catch (e: Exception) {
                surprises += generateSequence<Throwable>(e) { it.cause }.last().toString()
            }
        }
    }
}
