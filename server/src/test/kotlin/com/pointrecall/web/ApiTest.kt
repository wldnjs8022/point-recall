package com.pointrecall.web

import com.pointrecall.LongTransaction
import com.pointrecall.TestPostgres
import com.zaxxer.hikari.HikariDataSource
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** 서버를 띄워 HTTP로만 이야기한다. 일꾼과 대사도 실제로 돈다. SQL의 답은 60초가 아니라 3초만 기다린다. 긴 일은 그래도 끊기지 않아야 한다. */
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = ["recall.audit-every=200ms", "spring.datasource.hikari.data-source-properties.socketTimeout=3"])
class ApiTest @Autowired constructor(
    private val db: JdbcClient,
    private val tx: TransactionTemplate,
    private val long: LongTransaction,
    private val json: JsonMapper,
    private val pool: HikariDataSource,
    @LocalServerPort private val port: Int,
) {
    private val http = HttpClient.newHttpClient()

    @Test
    fun `사고부터 되찾기까지`() {
        wallets(1L..20)
        val plan = mapOf("title" to "첫 구매 고객 만 원", "people" to 20, "total" to 200_000, "each" to 10_000, "perSecond" to 100_000, "by" to "담당")
        val payout = post("/payouts", plan).ok(201)["id"].asLong()

        val short = upload(payout, (1L..19).joinToString("\n") { "$it,10000" }).ok(201)
        assertThat(short["problems"].all("kind")).containsExactly("PEOPLE", "TOTAL")
        assertThat(post("/payouts/$payout/rosters/1/apply", mapOf("by" to "승인")).ok(422)["problems"].size()).isEqualTo(2)

        val list = upload(payout, (1L..20).joinToString("\r\n") { "$it, 10000" }).ok(201)
        assertThat(list["problems"].size()).isZero()
        assertThat(list["preview"]["give"]["amount"].asLong()).isEqualTo(200_000)
        assertThat(post("/payouts/$payout/rosters/2/apply", mapOf("by" to "담당")).ok(400)["message"].asString()).contains("올린 사람은 승인할 수 없습니다")
        val birth = post("/payouts/$payout/rosters/2/apply", mapOf("by" to "승인")).ok(200)["holds"][0]["id"].asLong()
        assertThat(post("/payouts/$payout/sample").ok(200).size()).isEqualTo(10)
        assertThat(wallet(1)["frozen"].asLong()).describedAs("처음 열 명도 풀 때까지는 못 쓴다").isEqualTo(10_000)
        post("/payouts/$payout/release", mapOf("by" to "승인", "holds" to listOf(birth))).ok(200)
        until { payout(payout)["given"].asLong() == 200_000L && payout(payout)["unsettled"].asInt() == 0 }

        post("/wallets/1/payments", mapOf("amount" to 7_000), key = "shoes").ok(201)
        post("/wallets/2/transfers", mapOf("to" to 3, "amount" to 4_000), key = "lunch").ok(201)

        val hold = post("/payouts/$payout/holds", mapOf("reason" to "처음 산 사람이 아니다", "by" to "당직")).ok(200)
        assertThat(hold["quietAt"].asString()).isNotEmpty()
        val refused = post("/wallets/1/payments", mapOf("amount" to 6_000), key = "hat").ok(409)
        assertThat(refused["message"].asString()).isEqualTo("쓸 수 있는 돈은 5,000원입니다. 3,000원은 확인하는 중이라 쓸 수 없습니다")
        post("/wallets/1/payments", mapOf("amount" to 1_000), key = "coffee").ok(201)

        val fixed = upload(payout, (1L..20).joinToString("\n") { "$it,${if (it > 15) 10_000 else 0}" }).ok(201)
        assertThat(fixed["preview"].toString()).isEqualTo("""{"takeBack":{"people":15,"amount":139000},"give":{"people":0,"amount":0},"refund":{"people":0,"amount":0},"owing":{"people":2,"amount":11000},"same":5}""")
        val applied = post("/payouts/$payout/rosters/3/apply", mapOf("by" to "승인", "holds" to listOf(hold["id"].asLong()))).ok(200)
        assertThat(applied["wrong"].asLong()).isEqualTo(150_000)
        assertThat(applied["holds"].size()).isZero()
        until { payout(payout)["unsettled"].asInt() == 0 }

        val settled = payout(payout)
        assertThat(listOf("taken", "repaid", "owed").map { settled[it].asLong() }).containsExactly(139_000, 0, 11_000)
        assertThat(get("/payouts/$payout/owing").body).isEqualTo("1,7000\n2,4000\n")
        assertThat(wallet(1)["owed"].asLong()).isEqualTo(7_000)
        assertThat(wallet(3)["usable"].asLong()).describedAs("돈을 받은 친구는 그대로다").isEqualTo(9_000)

        post("/wallets/2/repayments", mapOf("payout" to payout, "amount" to 4_000), key = "repay").ok(201)
        post("/payouts/$payout/people/4", mapOf("due" to 10_000, "reason" to "처음 산 것이 맞다", "by" to "상담")).ok(204)
        until { wallet(4)["usable"].asLong() == 15_000L }
        val check = get("/check").json()
        assertThat(listOf("different", "mismatched", "leaked").map { check[it].asInt() }).containsExactly(0, 0, 0)
        assertThat(payout(payout)["events"].all("what")).startsWith("지급을 만들었다", "1번 명단을 올렸다", "2번 명단을 올렸다", "2번 명단을 적용했다", "시작했다")
    }

    @Test
    fun `같은 요청을 두 번 보내면 한 번만 한다`() {
        wallets(101L..102)
        val first = post("/wallets/101/payments", mapOf("amount" to 1_000), key = "twice").ok(201)
        assertThat(post("/wallets/101/payments", mapOf("amount" to 1_000), key = "twice").ok(201)).isEqualTo(first)
        assertThat(post("/wallets/101/payments", mapOf("amount" to 2_000), key = "twice").ok(409)["reason"].asString()).isEqualTo("KEY_REUSED")
        repeat(2) { post("/payments/twice/cancel", key = "cancel").ok(201) }
        assertThat(post("/payments/twice/cancel", key = "cancel-again").ok(409)["reason"].asString()).isEqualTo("ALREADY_DONE")
        assertThat(wallet(101)["usable"].asLong()).isEqualTo(5_000)
    }

    @Test
    fun `받아들일 수 없는 요청에는 까닭을 답한다`() {
        wallets(201L..202)
        assertThat(get("/wallets/999999").ok(404)["message"].asString()).isEqualTo("999999번 지갑이 없습니다")
        post("/wallets/201/payments", mapOf("amount" to 0), key = "zero").ok(400)
        post("/wallets/201/payments", mapOf("amount" to 1)).ok(400)
        post("/wallets/201/payments", mapOf("amount" to 1), key = "k".repeat(101)).ok(400)
        post("/wallets/201/payments", mapOf("amount" to 1), key = "a/b").ok(400)
        post("/wallets/201/transfers", mapOf("to" to 201, "amount" to 1), key = "myself").ok(400)
        post("/payments/nothing/cancel", key = "cancel-nothing").ok(404)
        get("/payouts/999999").ok(404)
        get("/payouts/999999/owing").ok(404)
        post("/payouts/999999/holds", mapOf("reason" to "?", "by" to "당직")).ok(404)

        post("/wallets/201/payments", mapOf("amount" to 1.9), key = "half").ok(400)

        val payout = post("/payouts", mapOf("title" to "작은 지급", "people" to 1, "total" to 1, "each" to 1, "perSecond" to 1, "by" to "담당")).ok(201)["id"].asLong()
        post("/payouts/$payout/holds", mapOf("reason" to " \n", "by" to "당직")).ok(400)
        val twoLines = post("/payouts/$payout/holds", mapOf("reason" to "이상하다\n7번 지갑\u0000", "by" to "당직")).ok(200)
        assertThat(twoLines["reason"].asString()).describedAs("까닭을 두 줄로 적어도 멈춘다").isEqualTo("이상하다 7번 지갑")
        get("/payouts/$payout/rosters/7").ok(404)
        assertThat(upload(payout, "\uFEFF201,1").ok(201)["problems"].size()).describedAs("엑셀이 저장한 CSV").isZero()
        assertThat(upload(payout, "201,1\n202;1").ok(400)["message"].asString()).startsWith("2번째 줄")
        assertThat(upload(payout, "201,-1").ok(400)["message"].asString()).startsWith("1번째 줄")
        assertThat(upload(payout, "201,1000000000001").ok(400)["message"].asString()).contains("1조 원까지")
        assertThat(upload(payout, "201,1\n201,1").ok(422)["message"].asString()).startsWith("201번이 2줄")
        listOf(-1, 1_000_000_000_001, Long.MAX_VALUE).forEach {
            post("/payouts/$payout/people/201", mapOf("due" to it, "reason" to "잘못 적었다", "by" to "상담")).ok(400)
        }
    }

    @Test
    fun `지갑이 오래 잠겨 있으면 503으로 답하고, 같은 번호로 다시 보내면 된다`() {
        wallets(301L..301)
        tx.execute {
            db.sql("SELECT id FROM wallet WHERE id = 301 FOR UPDATE").query(Long::class.java).single()
            val busy = post("/wallets/301/payments", mapOf("amount" to 1_000), key = "busy")
            assertThat(busy.ok(503)["reason"].asString()).isEqualTo("TRY_AGAIN")
            assertThat(busy.headers().firstValue("Retry-After")).hasValue("1")
        }
        post("/wallets/301/payments", mapOf("amount" to 1_000), key = "busy").ok(201)
        assertThat(wallet(301)["usable"].asLong()).isEqualTo(4_000)
    }

    @Test
    fun `결제가 몰려 남은 연결이 없어도 멈출 수 있다`() {
        wallets(401L..401)
        val plan = mapOf("title" to "몰리는 지급", "people" to 1, "total" to 1, "each" to 1, "perSecond" to 1, "by" to "담당")
        val payout = post("/payouts", plan).ok(201)["id"].asLong()
        val taken = List(pool.maximumPoolSize) { pool.connection }
        try {
            post("/wallets/401/payments", mapOf("amount" to 1_000), key = "crowded").ok(503)
            assertThat(post("/payouts/$payout/holds", mapOf("reason" to "몰리는 중에", "by" to "당직")).ok(200)["quietAt"].asString()).isNotEmpty()
        } finally {
            taken.forEach { it.close() }
        }
        post("/wallets/401/payments", mapOf("amount" to 1_000), key = "crowded").ok(201)
    }

    @Test
    fun `굳어 버린 트랜잭션은 결제면 2초, 명단을 적용하는 긴 일이면 3초 뒤에 끊는다`() {
        fun frozen(seconds: Double) {
            db.sql("SELECT 1").query(Int::class.java).single()
            Thread.sleep((seconds * 1_000).toLong())
            db.sql("SELECT 1").query(Int::class.java).single()
        }
        val ends = listOf<() -> Unit>(
            { tx.execute { frozen(2.3) } },
            { long { db.sql("SELECT pg_sleep(3.3)").query { _, _ -> }.list() } },
            { long { frozen(2.3) } },
            { long { frozen(3.3) } },
        ).map { work -> CompletableFuture.supplyAsync({ runCatching(work).isSuccess }, Executors.newVirtualThreadPerTaskExecutor()) }
        assertThat(ends.map { it.get() }).describedAs("굳은 결제, 오래 걸리는 긴 일, 잠깐 굳은 긴 일, 굳은 긴 일").containsExactly(false, true, true, false)
    }

    /** 데이터베이스의 기본값은 REPEATABLE READ로 바꿔 놓았다([database]). */
    @Test
    fun `DB의 기본값이 무엇이든 정한 제한과 격리 수준으로 돈다`() {
        val settings = listOf("lock_timeout", "transaction_timeout", "idle_in_transaction_session_timeout", "transaction_isolation")
        fun now() = tx.execute { settings.map { db.sql("SHOW $it").query(String::class.java).single() } }
        long { db.sql("SELECT 1").query(Int::class.java).single() }
        assertThat(List(pool.maximumPoolSize) { CompletableFuture.supplyAsync(::now) }.map { it.get() })
            .describedAs("긴 일을 하고 돌려준 연결도 그대로다").containsOnly(listOf("1s", "2s", "0", "read committed"))
        val connections = List(pool.maximumPoolSize) { pool.connection }
        try {
            assertThat(connections.map { it.networkTimeout }).containsOnly(3_000)
        } finally {
            connections.forEach { it.close() }
        }
    }

    @Test
    fun `통계가 낡았을 때 큰 명단을 넣어도 제때 견준다`() {
        val people = 100_001L..130_000
        wallets(people)
        fun create(title: String) = post("/payouts", mapOf("title" to title, "people" to 30_000, "total" to 30_000_000, "each" to 1_000, "perSecond" to 1, "by" to "담당"))
            .ok(201)["id"].asLong()
        create("앞선 지급")
        // 지급에서 받은 봉투가 하나도 없을 때의 통계가 남는다. PostgreSQL은 그 뒤에 들어온 봉투 3만 개를 모른다.
        db.sql("ANALYZE").update()

        // 한 줄마다 짝을 찾아다니면 여기서 한 번 견줄 때마다 30초쯤 걸린다.
        val took = measureTime {
            val payout = create("큰 지급")
            assertThat(upload(payout, people.joinToString("\n") { "$it,1000" }).ok(201)["problems"].size()).isZero()
            post("/payouts/$payout/rosters/1/apply", mapOf("by" to "승인")).ok(200)
            val fixed = upload(payout, people.joinToString("\n") { "$it,${it % 2 * 1000}" }).ok(201)
            assertThat(fixed["preview"]["give"]["people"].asInt()).isEqualTo(15_000)
            assertThat(get("/check").ok(200)["mismatched"].asInt()).isZero()
        }
        assertThat(took).isLessThan(10.seconds)
    }

    private fun wallets(ids: LongRange) = db.sql(
        """
        WITH w AS (INSERT INTO wallet SELECT generate_series(?::bigint, ?::bigint) RETURNING id),
             e AS (INSERT INTO envelope (wallet, due, given) SELECT id, 5000, 5000 FROM w RETURNING id)
        INSERT INTO transfer (kind, dst, amount) SELECT 'OPEN', id, 5000 FROM e
        """
    ).params(ids.first, ids.last).update()

    private fun payout(id: Long) = get("/payouts/$id").ok(200)
    private fun wallet(id: Long) = get("/wallets/$id").ok(200)
    private fun get(path: String) = send(request(path).GET())
    private fun upload(payout: Long, csv: String) =
        send(request("/payouts/$payout/rosters?by=${URLEncoder.encode("담당", Charsets.UTF_8)}").header("Content-Type", "text/csv").POST(HttpRequest.BodyPublishers.ofString(csv)))

    private fun post(path: String, body: Any = emptyMap<String, Any>(), key: String? = null) = send(
        request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
            .apply { key?.let { header("Idempotency-Key", it) } }
    )

    private fun request(path: String) = HttpRequest.newBuilder(URI("http://localhost:$port/api$path"))
    private fun send(request: HttpRequest.Builder) = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    private fun HttpResponse<String>.json(): JsonNode = json.readTree(body())
    private val HttpResponse<String>.body get() = body()

    private fun HttpResponse<String>.ok(status: Int): JsonNode {
        assertThat(statusCode()).describedAs("${request().uri()} ${body()}").isEqualTo(status)
        return json.readTree(body().ifEmpty { "null" })
    }

    private fun JsonNode.all(name: String): List<String> = values().map { it[name].asString() }

    private fun until(done: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!done()) {
            check(System.nanoTime() < end) { "10초를 기다려도 끝나지 않는다" }
            Thread.sleep(20)
        }
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun database(properties: DynamicPropertyRegistry) {
            val fresh = TestPostgres.fresh("api", connections = 1)
            JdbcClient.create(fresh).sql("ALTER DATABASE api SET default_transaction_isolation = 'repeatable read'").update()
            properties.add("spring.datasource.url") { fresh.jdbcUrl }
            properties.add("spring.datasource.username") { fresh.username }
            properties.add("spring.datasource.password") { fresh.password }
        }
    }
}
