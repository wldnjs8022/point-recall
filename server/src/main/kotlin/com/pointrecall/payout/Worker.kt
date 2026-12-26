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

    /** 멈추지 않은 지급을 한 바퀴 돌고, 몇 밀리초를 쉬면 되는지 돌려준다. */
    private fun round(): Long {
        val waiting = settler.waiting()
        val settled = waiting.sumOf { payout ->
            settler.step(payout, Unsettled.OVER) + if (turn(payout)) settler.step(payout, Unsettled.SHORT) else 0
        }
        return when {
            waiting.isEmpty() -> 200
            settled == 0 -> 10
            else -> 0
        }
    }

    /** 다음 사람들에게 줄 때가 됐나. 됐으면 그만큼 다음 때를 미룬다. */
    internal fun turn(payout: Long): Boolean =
        db.sql(
            """
            UPDATE payout SET next_at = clock_timestamp() + make_interval(secs => ?::float8 / per_second)
            WHERE id = (SELECT id FROM payout WHERE id = ? AND next_at <= clock_timestamp() FOR NO KEY UPDATE SKIP LOCKED)
            """
        ).params(Settler.BATCH, payout).update() == 1
}
