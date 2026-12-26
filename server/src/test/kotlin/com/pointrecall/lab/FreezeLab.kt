package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.order.SteppedDataSource
import com.pointrecall.payout.Line
import com.pointrecall.payout.Worker
import com.pointrecall.web.Rejected
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * 실험 2. 확인하는 동안 무엇을 얼려야 남이 손해를 보지 않나.
 *
 * 열에 셋에게만 줄 1만 원을 10만 명 모두에게 주기 시작했다. 2만 명이 받았을 때 알아채고, 그로부터 2초 뒤에 고친 명단이 나온다. 손님들은 세
 * 방법에서 같은 차례로 같은 것을 산다. 돈을 움직이는 코드는 모두 이 서버의 것이고, 멈춘 동안 무엇을 못 쓰게 하는지만 바꾼다.
 */
@Tag("lab")
class FreezeLab {

    enum class Frozen(val title: String, private val condition: String) {
        NOTHING("더 주는 것만 멈춘다", ""),
        WALLET(
            "받은 사람의 지갑을 통째로 얼린다",
            "AND NOT EXISTS (SELECT 1 FROM envelope x JOIN hold h ON h.payout = x.payout AND h.released_at IS NULL WHERE x.wallet = e.wallet AND x.given > 0)",
        ),
        ENVELOPE("그 지급이 준 봉투만 얼린다(이 서버)", NOT_HELD);

        fun rewrite(sql: String): String = sql.replace(NOT_HELD, condition)
    }

    @Test
    fun `무엇을 얼려야 하나`() {
        val results = Results(
            "freeze", "얼리는 것", "판", "알아챘을 때 받은 사람", "알아채기까지(ms)", "알아챈 뒤에 더 쓰인 잘못 준 돈(원)", "갚을 돈이 생긴 사람", "갚을 돈(원)",
            "제 돈이 있는데 거절당한 결제", "제 돈이 있는데 거절당한 사람", "거절당한 결제 모두", "결제 모두", "가장 늦은 손님(ms)", "고친 명단부터 다 되찾기까지(ms)",
        )
        run(Frozen.ENVELOPE) // 몸풀기. 적지 않는다.
        (1..RUNS).flatMap { run -> Frozen.entries.map { it to run } }.shuffled(Random(3)).forEach { (frozen, run) ->
            results.add(frozen.title, run, *onTime(frozen))
        }
    }

    /** 컴퓨터가 바빠서 손님들이 밀리면 방법마다 다른 때에 산 셈이 된다. 그런 판은 버리고 다시 한다. */
    private fun onTime(frozen: Frozen): Array<Any> {
        repeat(5) { run(frozen)?.let { return it } }
        error("다섯 번을 해도 손님들이 제때 오지 못했다")
    }

    /** 0.5초 넘게 늦은 손님이 있으면 null이다. */
    private fun run(frozen: Frozen): Array<Any>? {
        val name = "freeze_${next++}"
        val row = postgres.fresh(name, connections = 40, template = "ready", options = LIMITS).use { database ->
            val bank = Bank(SteppedDataSource(database, rewrite = frozen::rewrite))
            val payout = bank.db.sql("SELECT id FROM payout").query(Long::class.java).single()
            val worker = Worker(bank.db, bank.settler, workers = 4).also { it.start() }
            Shoppers(bank).use { shoppers ->
                val started = System.nanoTime()
                bank.awaitReceived(payout, NOTICED)
                val (received, noticed) = bank.received(payout) to Moment(bank)
                val after = ms(System.nanoTime() - started)
                val hold = bank.holds.place(payout, "이상하다", "담당")
                val found = System.nanoTime()
                val no = bank.payouts.upload(payout, (1L..PEOPLE).map { Line(it, rightly(it)) }, "담당")
                Thread.sleep(2_000 - (System.nanoTime() - found) / 1_000_000)

                val applied = System.nanoTime()
                bank.payouts.apply(payout, no, "승인", setOf(hold.id))
                while (bank.db.sql(ANY_OVER).param(payout).query(Boolean::class.java).single()) Thread.sleep(5)
                val took = ms(System.nanoTime() - applied)
                Thread.sleep(500)
                shoppers.close()
                worker.stop()
                assertThat(shoppers.surprises).isEmpty()
                if (shoppers.latest.get() > 500) {
                    println("${frozen.title}: 손님이 ${shoppers.latest.get()}ms까지 밀려서 버린다")
                    return@use null
                }

                bank.settleAll()
                assertThat(bank.mismatches()).isEmpty()
                assertThat(bank.notRight()).isEmpty()
                if (frozen != Frozen.NOTHING) assertThat(bank.leaks()).describedAs("답한 뒤에 쓰인 돈").isEmpty()
                val late = bank.db.sql(
                    """
                    SELECT coalesce(sum(t.amount), 0) FROM transfer t JOIN envelope e ON e.id = t.src AND e.payout = ? AND e.due = 0
                    WHERE t.kind = 'PAY' AND NOT pg_visible_in_snapshot(t.xact, ?::pg_snapshot)
                    """
                ).params(payout, noticed.toString()).query(Long::class.java).single()
                val (owing, owed) = bank.db.sql("SELECT count(*) AS people, coalesce(sum(debt), 0) AS owed FROM envelope WHERE payout = ? AND debt > 0")
                    .param(payout).query { it, _ -> it.getInt("people") to it.getLong("owed") }.single()
                arrayOf<Any>(
                    received, after, late, owing, owed, shoppers.wronged.size, shoppers.wronged.distinct().size, shoppers.refused.get(), shoppers.visits.get(),
                    shoppers.latest.get(), took,
                )
            }
        }
        postgres.drop(name)
        return row
    }

    /** 1초에 3천 번, 정해진 때에 정해진 사람이 정해진 금액을 산다. 알아채기 전에 돈을 받은 2만 명 가운데서 고른다. */
    private class Shoppers(private val bank: Bank) : AutoCloseable {
        val visits = AtomicInteger()
        val refused = AtomicInteger()

        /** 정해진 때보다 가장 많이 늦은 시간(ms) */
        val latest = AtomicLong()
        val surprises = ConcurrentLinkedQueue<Throwable>()

        /** 제 돈으로 낼 수 있는데 거절당한 사람. 거절당할 때마다 하나씩 */
        val wronged = ConcurrentLinkedQueue<Long>()
        private val over = AtomicBoolean()
        private val started = System.nanoTime()
        private val threads = List(THREADS) { n ->
            thread(name = "손님-$n") {
                val random = Random(n)
                var round = 0
                while (!over.get()) {
                    val wait = started + (round * THREADS + n) * 1_000_000_000L / 3_000 - System.nanoTime()
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    latest.accumulateAndGet(-wait / 1_000_000, ::maxOf)
                    visit("$n-${round++}", random.nextLong(1, NOTICED + 1L), random.nextLong(1, 10) * 1_000)
                }
            }
        }

        private fun visit(key: String, wallet: Long, amount: Long) {
            visits.incrementAndGet()
            try {
                bank.wallets.pay(key, wallet, amount)
            } catch (_: Rejected) {
                refused.incrementAndGet()
                if (bank.own(wallet) >= amount) wronged += wallet
            } catch (e: Exception) {
                surprises += e
            }
        }

        override fun close() {
            over.set(true)
            threads.forEach { it.join() }
        }

        private companion object {
            const val THREADS = 24
        }
    }

    private companion object {
        const val PEOPLE = 100_000L

        /** 이만큼 받았을 때 알아챈다. */
        const val NOTICED = 20_000
        const val ANY_OVER = "SELECT EXISTS (SELECT 1 FROM (SELECT 1 FROM envelope WHERE payout = ? AND remaining > keep ORDER BY payout, wallet LIMIT 1) rest)"
        var next = 1

        fun rightly(wallet: Long): Long = if (wallet % 10 < 3) 10_000 else 0

        /** 사람마다 제 돈이 0원부터 3만 원까지 있고, 1초에 2만 명까지 1만 원을 줄 지급이 풀리기만 기다린다. */
        val postgres = TestPostgres("fsync=on", "shared_buffers=1GB", "max_wal_size=8GB").also { postgres ->
            postgres.fresh("ready", connections = 4).use { database ->
                val bank = Bank(database)
                (1L..PEOPLE).groupBy { it * 7_919 % 11 * 3_000 }.forEach { (own, wallets) -> bank.people(wallets, own) }
                val payout = bank.applied(*(1L..PEOPLE).map { it to 10_000L }.toTypedArray())
                bank.payouts.sample(payout)
                bank.release(payout)
                bank.db.sql("UPDATE payout SET per_second = 20000").update()
                bank.db.sql("VACUUM ANALYZE").update()
            }
        }
    }
}
