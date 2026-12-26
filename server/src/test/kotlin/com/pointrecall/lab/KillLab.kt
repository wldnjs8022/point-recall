package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * 실험 3. 서버를 되풀이해 죽인다.
 *
 * 진짜 서버 두 대를 띄우고, 저마다 되살아나는 대로 `kill -9`로 다시 죽인다. 그동안 손님들은 HTTP로 결제, 취소, 송금을 하고 답을 못 받으면 같은 번호로
 * 다시 보낸다. 담당자는 멈추고 명단을 고치기를 되풀이한다. 끝나면 손님과 담당자가 따로 적어 둔 장부만으로 셈한 돈과 서버가 말하는 돈을 견준다.
 */
@Tag("lab")
class KillLab {

    @Test
    @Timeout(20, unit = TimeUnit.MINUTES)
    fun `서버를 되풀이해 죽인다`() {
        val results = Results(
            "kill", "판", "죽인 횟수", "끝낸 요청", "답을 못 받거나 503을 받아 다시 보낸 요청", "그 가운데 이미 처리돼 있던 요청", "고쳐서 적용한 명단",
            "장부와 다른 사람", "원장과 다른 봉투", "멈췄다고 답한 뒤 나가거나 쓰인 돈(원)",
        )
        repeat(RUNS) { results.add(it + 1, *run(it + 1)) }
    }

    private fun run(run: Int): Array<Any> = postgres.fresh("kill_$run").use { database ->
        val bank = Bank(database)
        bank.people((1L..PEOPLE).toList(), OWN)
        val payout = bank.started(*(1L..PEOPLE).map { it to 10_000L }.toTypedArray())
        val servers = List(2) { Server(18_101 + it, database.jdbcUrl) }
        val threads = Executors.newCachedThreadPool()
        try {
            servers.forEach { it.start() }
            servers.forEach { it.awaitReady() }
            val api = Api(servers.map { it.port })
            val over = AtomicBoolean()
            val books = List(12) { Book(api, bank, "$run-$it") }
            val operator = Operator(api, payout)
            fun untilOver(work: () -> Unit) = threads.submit { while (!over.get()) work() }
            // 서버부터 본다. 둘 다 굳었으면 손님과 담당자는 답을 받을 때까지 끝없이 다시 보내고 있다.
            val working = servers.mapIndexed { n, server -> Random(run * 10 + n).let { untilOver { server.dieAndRise(it.nextLong(200, 1_000)) } } } +
                untilOver(operator::act) + books.map { untilOver(it::act) }
            Thread.sleep(40_000)
            over.set(true)
            working.forEach { it.get() }

            while (api.get("/payouts/$payout").path("unsettled").asInt(-1) != 0) Thread.sleep(100)
            val different = (1L..PEOPLE).count { wallet ->
                val expected = OWN + books.sumOf { it.balance[wallet.toInt()] } + operator.due(wallet)
                val view = api.get("/wallets/$wallet")
                expected != view.path("usable").asLong() + view.path("frozen").asLong() - view.path("owed").asLong()
            }
            val check = api.get("/check")
            assertThat(books.map { it.keys }.flatten()).hasSize(bank.db.sql("SELECT count(*) FROM request").query(Int::class.java).single())
            arrayOf(
                servers.sumOf { it.deaths }, books.sumOf { it.done }, books.sumOf { it.unanswered }, books.sumOf { it.alreadyDone }, operator.applied,
                different, check.path("mismatched").asInt(), check.path("leaked").asLong(),
            )
        } finally {
            threads.shutdownNow()
            servers.forEach { it.kill() }
        }
    }

    /** 손님 한 무리의 장부. 서버가 해 줬다고 답한 것만 적는다. */
    private class Book(private val api: Api, private val bank: Bank, private val name: String) {
        /** 지갑마다 제 돈이 얼마나 늘고 줄었나 */
        val balance = LongArray(PEOPLE.toInt() + 1)
        val keys = ArrayList<String>()
        var done = 0
        var unanswered = 0
        var alreadyDone = 0

        private var turn = 0
        private val random = Random(name.hashCode())
        private val payments = ArrayDeque<Triple<String, Long, Long>>()

        fun act() {
            val key = "$name-${turn++}"
            val wallet = random.nextLong(1, PEOPLE + 1)
            val amount = random.nextLong(1, 100) * 100
            when (random.nextInt(10)) {
                in 0..5 -> if (ask(key, "/wallets/$wallet/payments", """{"amount": $amount}""")) {
                    balance[wallet.toInt()] -= amount
                    payments += Triple(key, wallet, amount)
                }
                in 6..7 -> payments.removeFirstOrNull()?.let { (payment, payer, paid) ->
                    if (ask(key, "/payments/$payment/cancel", "{}")) balance[payer.toInt()] += paid else error("한 번뿐인 취소가 거절됐다")
                }
                else -> (wallet % PEOPLE + 1).let { to ->
                    if (ask(key, "/wallets/$wallet/transfers", """{"to": $to, "amount": $amount}""")) {
                        balance[wallet.toInt()] -= amount
                        balance[to.toInt()] += amount
                    }
                }
            }
        }

        /** 받아들였으면 true, 거절했으면 false. 답을 못 받거나 503을 받으면 같은 번호로 답을 받을 때까지 다시 보낸다. */
        private fun ask(key: String, path: String, body: String): Boolean {
            var answer = api.post(path, body, key)
            if (answer == null) {
                unanswered++
                if (bank.db.sql("SELECT EXISTS (SELECT 1 FROM request WHERE key = ?)").param(key).query(Boolean::class.java).single()) alreadyDone++
                while (answer == null) {
                    Thread.sleep(20)
                    answer = api.post(path, body, key)
                }
            }
            val accepted = answer.first == 201
            check(accepted || answer.first == 409) { "$key: $answer" }
            if (accepted) keys += key
            done++
            return accepted
        }
    }

    /** 담당자. 멈추고, 아무렇게나 고친 명단을 올려 적용하기를 되풀이한다. */
    private class Operator(private val api: Api, private val payout: Long) {
        var applied = 0
        private var roster: (Long) -> Long = { 10_000 }
        private val random = Random(5)

        fun due(wallet: Long) = roster(wallet)

        fun act() {
            until { api.post("/payouts/$payout/holds", """{"reason": "고친다", "by": "담당"}""")?.takeIf { it.second.path("quietAt").isString } }
            val salt = random.nextLong(1, 1_000)
            val next = { wallet: Long -> (wallet * salt % 11) * 1_000 }
            val no = until { api.post("/payouts/$payout/rosters?by=담당", (1L..PEOPLE).joinToString("\n") { "$it,${next(it)}" }, type = "text/csv") }
                .second.path("no").asInt()
            until {
                val holds = api.get("/payouts/$payout").path("holds").values().map { it.path("id").asLong() }
                api.post("/payouts/$payout/rosters/$no/apply", """{"by": "승인", "holds": $holds}""")
                    ?.takeIf { it.first == 200 || it.second.path("reason").asString("") == "ALREADY_DONE" }
            }
            roster = next
            applied++
            Thread.sleep(random.nextLong(500))
        }

        private fun <T : Any> until(ask: () -> T?): T {
            while (true) ask()?.let { return it } ?: Thread.sleep(20)
        }
    }

    /** 살아 있는 서버 아무 데나 묻는다. 답을 못 받았거나 503이면 null이다. */
    private class Api(private val ports: List<Int>) {
        private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build()
        private val json = JsonMapper()
        private val turn = AtomicInteger()

        fun post(path: String, body: String, key: String? = null, type: String = "application/json"): Pair<Int, JsonNode>? =
            send(path) { it.header("Content-Type", type).apply { key?.let { header("Idempotency-Key", key) } }.POST(BodyPublishers.ofString(body)) }

        fun get(path: String): JsonNode {
            while (true) send(path) { it.GET() }?.let { return it.second } ?: Thread.sleep(20)
        }

        private fun send(path: String, request: (HttpRequest.Builder) -> HttpRequest.Builder): Pair<Int, JsonNode>? {
            val uri = URI("http", null, "127.0.0.1", ports[turn.getAndIncrement().mod(ports.size)], "/api" + path.substringBefore('?'), path.substringAfter('?', "").ifEmpty { null }, null)
            return try {
                http.send(request(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))).build(), BodyHandlers.ofString())
                    .let { if (it.statusCode() == 503) null else it.statusCode() to json.readTree(it.body()) }
            } catch (_: IOException) {
                null
            }
        }
    }

    private class Server(val port: Int, private val database: String) {
        var deaths = 0
        private lateinit var process: Process

        fun start() {
            process = ProcessBuilder(
                "${System.getProperty("java.home")}/bin/java", "-Xmx256m", "-XX:TieredStopAtLevel=1", "-jar", System.getProperty("recall.jar"),
                "--server.port=$port", "--spring.datasource.url=$database",
                "--spring.datasource.username=${postgres.server.username}", "--spring.datasource.password=${postgres.server.password}",
            ).redirectErrorStream(true).redirectOutput(File("build/kill-$port.log")).start()
        }

        /** 떴는데 답하지 않는 서버도 있다. JDK 21에서 그랬다(docs/design.md 5번). 그런 서버를 하염없이 기다리지 않는다. */
        fun awaitReady() {
            val deadline = System.nanoTime() + 30_000_000_000
            while (true) {
                try {
                    URI("http://127.0.0.1:$port/actuator/health").toURL().openConnection().apply { readTimeout = 5_000 }.getInputStream().close()
                    return
                } catch (_: IOException) {
                    check(process.isAlive) { "서버가 뜨지 못했다. build/kill-$port.log를 본다" }
                    check(System.nanoTime() < deadline) { "서버가 떴는데 답하지 않는다. build/kill-$port.log를 본다" }
                    Thread.sleep(20)
                }
            }
        }

        /** SIGKILL. 서버는 아무것도 정리하지 못하고 죽는다. */
        fun kill() {
            process.destroyForcibly().waitFor()
        }

        fun dieAndRise(life: Long) {
            Thread.sleep(life)
            kill()
            deaths++
            start()
            awaitReady()
        }
    }

    private companion object {
        const val PEOPLE = 2_000L
        const val OWN = 50_000L
        val postgres = TestPostgres("fsync=on")
    }
}
