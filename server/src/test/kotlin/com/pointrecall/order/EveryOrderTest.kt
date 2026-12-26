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
    fun `엇갈려 잠그면 교착을 찾아낸다`() {
        val orders = everyOrder.run { n ->
            val (one, two) = 1_000 + n * 2 to 1_001 + n * 2
            database.send("INSERT INTO wallet VALUES ($one), ($two)")
            fun lock(wallet: Int) = "SELECT FROM wallet WHERE id = $wallet FOR UPDATE"
            listOf({ db -> db.transaction(lock(one), lock(two)) }, { db -> db.transaction(lock(two), lock(one)) })
        }
        val deadlocks = orders.filter { order -> order.ends.any { it?.message.orEmpty().contains("deadlock") } }
        assertThat(deadlocks).isNotEmpty()
        assertThat(orders - deadlocks.toSet()).isNotEmpty()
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
