package com.pointrecall.payout

import com.pointrecall.ledger.Ledger.Unsettled
import kotlin.concurrent.thread
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.SmartLifecycle
import org.springframework.core.NestedExceptionUtils
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * 서버마다 도는 일꾼. 되찾기는 쉬지 않고 한다. 주기는 지급마다 정한 빠르기를 넘지 않는다. 사람이 알아채기 전에 나가는 돈이 그 빠르기에 달렸기
 * 때문이다. 여러 서버가 함께 돌아도 서로를 몰라도 된다. 할 일은 DB에 있고, 남이 잠근 지갑은 건너뛴다.
 */
@Component
class Worker(
    private val db: JdbcClient,
    private val settler: Settler,
    @Value("\${recall.workers}") private val workers: Int,
) : SmartLifecycle {
    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var running = false
    private var threads = emptyList<Thread>()

    override fun start() {
        running = true
        threads = List(workers) { n -> thread(name = "worker-$n", isDaemon = true) { run() } }
    }

    override fun stop() {
        running = false
        threads.forEach { it.join(3_000) }
    }

    override fun isRunning() = running

    private fun run() {
        while (running) {
            val rest = try {
                round()
            } catch (e: RuntimeException) {
                // DB가 끊기든 무엇이든 여기서 스레드가 죽으면 안 된다. 맞추지 못한 봉투는 그대로 남아 있으니 다음에 다시 집으면 된다.
                log.warn("봉투를 맞추지 못했다. 다시 한다: {}", NestedExceptionUtils.getMostSpecificCause(e).message)
                1_000
            }
            if (rest > 0) Thread.sleep(rest)
        }
    }

    /** 한 바퀴 돌고, 몇 밀리초를 쉬면 되는지 돌려준다. 되찾을 것이 있으면 그것부터 한다. 나가는 지급이 아무리 많아도 되찾기는 줄을 서지 않는다. */
    internal fun round(): Long {
        if (settler.waiting(Unsettled.OVER).sumOf { settler.step(it.payout, Unsettled.OVER) } > 0) return 0
        val short = settler.waiting(Unsettled.SHORT)
        val given = short.filter { it.rest <= 0 }.sumOf { (payout) ->
            val people = turn(payout)
            if (people > 0) settler.step(payout, Unsettled.SHORT, people) else 0
        }
        return if (given > 0) 0 else short.firstOrNull()?.rest?.coerceIn(10, 200) ?: 200
    }

    /** 지금 몇 명에게 줘도 되나. 그만큼 다음 때를 미룬다. 아직 때가 아니면 0이다. 1초에 100명보다 천천히 주는 지급은 한 번에 1초어치만 준다. */
    internal fun turn(payout: Long): Int =
        db.sql(
            """
            UPDATE payout SET next_at = clock_timestamp() + make_interval(secs => least(per_second, :batch)::float8 / per_second)
            WHERE id = (SELECT id FROM payout WHERE id = :payout AND next_at <= clock_timestamp() FOR NO KEY UPDATE SKIP LOCKED)
            RETURNING least(per_second, :batch)
            """
        ).param("batch", Settler.BATCH).param("payout", payout).query { row, _ -> row.getInt(1) }.list().firstOrNull() ?: 0
}
