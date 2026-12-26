package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.web.Rejected
import java.io.File
import java.lang.management.ManagementFactory
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random

/** 서버가 연결마다 거는 제한 시간(application.yml) */
const val LIMITS = "-c lock_timeout=1s -c transaction_timeout=2s"

/** 방법마다 몇 번씩 재나. 빨리 한 번 돌려 볼 때는 RUNS=1을 준다. */
val RUNS = System.getenv("RUNS")?.toInt() ?: 5

/** 한 번 잴 때마다 한 줄씩 docs/results에 남긴다. 끊겨도 잰 데까지는 남는다. */
class Results(name: String, vararg columns: String) {
    private val file = File("../docs/results/$name.csv")
    private val width = columns.size + 1

    init {
        file.writeText((columns.toList() + "컴퓨터 부하").joinToString(",", postfix = "\n"))
    }

    fun add(vararg cells: Any) {
        // 재는 동안 이 컴퓨터가 얼마나 바빴나(1분 평균). 숫자가 튀면 이것부터 본다.
        val row = (cells.toList() + ManagementFactory.getOperatingSystemMXBean().systemLoadAverage)
            .map { if (it is Double) "%.1f".format(it) else it.toString() }
        check(row.size == width) { "칸은 ${width}개인데 ${row.size}개를 적으려 한다" }
        file.appendText(row.joinToString(",", postfix = "\n"))
        println(row.joinToString(" | "))
    }
}

fun ms(nanos: Long): Double = nanos / 1e6

fun Bank.clock(): OffsetDateTime = db.sql("SELECT clock_timestamp()").query(OffsetDateTime::class.java).single()

/** 쉬지 않고 결제하는 사람들. 스레드마다 하나를 끝내면 바로 다음 사람이 산다. */
class Crowd(private val bank: Bank, private val name: String, private val people: LongRange, threads: Int, private val amount: Long = 1_000) : AutoCloseable {

    /** @property failed 제한 시간에 걸려 끝내지 못했다. 돈이 모자라서 거절된 것은 여기에 들지 않는다 */
    class Payment(val from: Long, val to: Long, val failed: Boolean) {
        val took get() = ms(to - from)
    }

    private val over = AtomicBoolean()
    private val payments = List(threads) { ArrayList<Payment>(100_000) }
    private val shoppers = payments.mapIndexed { n, mine ->
        thread(name = "$name-$n") {
            val random = Random(n)
            while (!over.get()) mine += pay("$name-$n-${mine.size}", random.nextLong(people.first, people.last + 1))
        }
    }

    private fun pay(key: String, wallet: Long): Payment {
        val from = System.nanoTime()
        val failed = try {
            bank.wallets.pay(key, wallet, amount)
            false
        } catch (_: Rejected) {
            false
        } catch (_: RuntimeException) {
            true
        }
        return Payment(from, System.nanoTime(), failed)
    }

    /** 모두 그만두게 하고 [from]부터 [to]까지에 걸친 결제를 돌려준다. */
    fun leave(from: Long, to: Long): List<Payment> {
        close()
        return payments.flatten().filter { it.to >= from && it.from <= to }
    }

    override fun close() {
        over.set(true)
        shoppers.forEach { it.join() }
    }
}
