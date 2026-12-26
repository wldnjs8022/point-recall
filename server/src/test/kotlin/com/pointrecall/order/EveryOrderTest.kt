package com.pointrecall.order

import com.pointrecall.TestPostgres
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** 순서를 빠짐없이 도는지는 답을 미리 아는 작은 일로 확인한다. */
class EveryOrderTest {
    private val everyOrder = EveryOrder(database)

    @Test
    fun `서로 상관없는 세 걸음과 두 걸음은 열 가지로 겹친다`() {
        val sent = CopyOnWriteArrayList<String>()
        val orders = everyOrder.run { n ->
            listOf(
                { db -> repeat(3) { db.send("SELECT 'A$it' AS order_$n"); sent += "$n:A$it" } },
                { db -> repeat(2) { db.send("SELECT 'B$it' AS order_$n"); sent += "$n:B$it" } },
            )
        }
        assertThat(orders).hasSize(10)
        assertThat(orders.map { it.path }.toSet()).hasSize(10)
        assertThat(orders).noneMatch { it.waited }
        // 적어 둔 순서와 실제로 보낸 순서가 같다.
        orders.forEachIndexed { n, order ->
            assertThat(sent.filter { it.startsWith("$n:") }.map { it.substringAfter(":").first() - 'A' }).isEqualTo(order.path)
        }
    }

    @Test
    fun `같은 줄을 잠그는 두 일은 앞의 일이 커밋해야 뒤의 일이 나아간다`() {
        val orders = everyOrder.run { n ->
            database.send("INSERT INTO wallet VALUES ($n)")
            List(2) { { db: DataSource -> db.transaction("SELECT FROM wallet WHERE id = $n FOR UPDATE", "SELECT 1") } }
        }
        // 한 일은 [잠그기, 읽기, 커밋] 세 걸음이다. 뒤의 일은 잠그는 SQL을 앞의 일의 커밋 전에 보내 기다리거나, 커밋 뒤에 보낸다.
        // 먼저 하는 쪽이 둘, 뒤의 일이 잠그는 SQL을 보내는 자리가 셋이다. 모두 여섯이고, 그 가운데 기다리는 것이 넷이다.
        assertThat(orders).hasSize(6)
        assertThat(orders.count { it.waited }).isEqualTo(4)
        assertThat(orders.flatMap { it.ends }).containsOnlyNulls()
    }

    @Test
    fun `앞의 일이 잠금을 천천히 풀어도 기다리던 일이 나설 수 있는 순서를 빠뜨리지 않는다`() {
        val orders = everyOrder.run { n ->
            val wallet = 500 + n
            database.send("INSERT INTO wallet VALUES ($wallet)")
            val lock = "SELECT FROM wallet WHERE id = $wallet FOR UPDATE"
            listOf(
                { db -> db.transaction(lock) },
                // 커밋하는 데 50밀리초가 걸린다. 앞의 일은 그동안 아직 기다리는 것으로 보인다.
                { db -> db.transaction(lock, "SELECT pg_sleep(0.05); COMMIT", "SELECT 1") },
            )
        }
        // A는 [잠그기, 커밋], B는 [잠그기, 커밋, 읽기, 커밋]이다. A가 먼저 잠그면 2가지다. B가 먼저 잠그면, 커밋하기 전에 A가 와서 기다리는
        // 것이 3가지고 커밋한 뒤에 오는 것이 6가지다.
        assertThat(orders).hasSize(11)
        assertThat(orders.count { it.waited }).isEqualTo(4)
    }

    @Test
    fun `엇갈려 잠그면 교착을 찾아낸다`() {
        val orders = everyOrder.run { n ->
            val (one, two) = 1_000 + n * 2 to 1_001 + n * 2
            database.send("INSERT INTO wallet VALUES ($one), ($two)")
            fun lock(wallet: Int) = "SELECT FROM wallet WHERE id = $wallet FOR UPDATE"
            listOf({ db -> db.transaction(lock(one), lock(two)) }, { db -> db.transaction(lock(two), lock(one)) })
        }
        // 한쪽이 둘 다 잠근 다음에 다른 쪽이 오면 끝까지 간다. 먼저 하는 쪽이 둘, 다른 쪽이 오는 때가 커밋하기 전과 뒤로 둘이라 4가지다.
        // 하나씩 잠갔으면 교착이다. 하나씩 잠그는 차례가 둘, 서로 기다리게 되는 차례가 둘, 끊긴 쪽의 롤백과 남은 쪽의 커밋이 끼는 차례가 둘이다.
        val (deadlocks, fine) = orders.partition { order -> order.ends.any { it?.message.orEmpty().contains("deadlock") } }
        assertThat(fine).hasSize(4)
        assertThat(deadlocks).hasSize(8)
        assertThat(deadlocks).describedAs("늘 번호가 앞선 일이 끊긴다").allMatch { it.ends[0] != null && it.ends[1] == null }
    }

    private fun DataSource.send(sql: String) = connection.use { it.prepareStatement(sql).use { query -> query.execute() } }

    private fun DataSource.transaction(vararg sqls: String) = connection.use { connection ->
        connection.autoCommit = false
        try {
            sqls.forEach { sql -> connection.prepareStatement(sql).use { it.execute() } }
            connection.commit()
        } catch (e: SQLException) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    private companion object {
        val database = TestPostgres.fresh("every_order")
    }
}
