package com.pointrecall.demo

import com.pointrecall.wallet.Request.Kind
import com.pointrecall.wallet.Wallets
import com.pointrecall.web.Rejected
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ThreadLocalRandom
import kotlin.concurrent.thread
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.context.SmartLifecycle
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * 시연용 손님들. 아무나 골라 사고, 친구에게 보내고, 가끔 취소한다. 지급을 만든 지 10분이 지나면 쉰다. recall.demo가 true일 때만 뜬다.
 */
@Component
@ConditionalOnBooleanProperty("recall.demo")
class Shoppers(private val db: JdbcClient, private val wallets: Wallets) : SmartLifecycle {

    /** 손님이 한 일. [refused]는 거절된 까닭이다. 거절된 것은 DB에 남지 않아서 여기에서만 볼 수 있다. */
    data class Deed(val key: String, val at: Instant, val kind: Kind, val wallet: Long, val to: Long?, val amount: Long, val refused: String?)

    private val deeds = ConcurrentLinkedDeque<Deed>()

    @Volatile
    private var running = false

    /** 방금 한 일. 새것이 앞에 온다. 서버마다 제 손님이 한 일만 안다. */
    fun recent(): List<Deed> = deeds.toList()

    override fun start() {
        running = true
        repeat(SHOPPERS) { n ->
            thread(name = "shopper-$n", isDaemon = true) {
                while (running) {
                    // 연결이 끊기는 것까지 시연의 일부다. 조금 쉬고 다시 나온다.
                    val open = runCatching { open().also { if (it) repeat(20) { shop() } } }.getOrDefault(false)
                    if (!open) Thread.sleep(1_000)
                }
            }
        }
    }

    override fun stop() {
        running = false
    }

    override fun isRunning() = running

    private fun open(): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM payout WHERE created_at > now() - interval '10 minutes')").query(Boolean::class.java).single()

    private fun shop() {
        val random = ThreadLocalRandom.current()
        Thread.sleep(random.nextLong(20, 60))
        val key = UUID.randomUUID().toString()
        val wallet = random.nextLong(FIRST, PEOPLE + 1)
        val amount = random.nextLong(1, 10) * 1_000
        when (random.nextInt(10)) {
            in 0..6 -> {
                val paid = deed(key, Kind.PAY, wallet, null, amount) { wallets.pay(key, wallet, amount) }
                if (paid && random.nextInt(10) == 0) UUID.randomUUID().toString().let { deed(it, Kind.CANCEL, wallet, null, amount) { wallets.cancel(it, key) } }
            }
            else -> {
                val friend = random.nextLong(FIRST, PEOPLE + 1)
                if (friend != wallet) deed(key, Kind.SEND, wallet, friend, amount) { wallets.send(key, wallet, friend, amount) }
            }
        }
    }

    private fun deed(key: String, kind: Kind, wallet: Long, to: Long?, amount: Long, act: () -> Unit): Boolean {
        val refused = try {
            act()
            null
        } catch (e: Rejected) {
            e.message
        }
        deeds.addFirst(Deed(key, Instant.now(), kind, wallet, to, amount, refused))
        if (deeds.size > KEPT) deeds.pollLast()
        return refused == null
    }

    private companion object {
        const val SHOPPERS = 6
        const val KEPT = 12

        /** 7번은 화면에서 보는 사람이 직접 움직이므로 건드리지 않는다. */
        const val FIRST = 11L
        const val PEOPLE = 100_000L
    }
}
