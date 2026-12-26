package com.pointrecall.order

import java.sql.Connection
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.concurrent.thread
import org.springframework.jdbc.datasource.DelegatingDataSource

/**
 * 일 여럿이 한 DB에 SQL을 보낼 때, SQL이 끼어드는 순서를 빠짐없이 돌린다.
 *
 * 일마다 스레드를 하나씩 주고, SQL 하나를 보내기 직전에 세운다. 누가 다음 SQL을 보낼지는 여기서 정한다. 두 일이 모두 보낼 수 있을 때마다 갈림길이
 * 생기고, 가지 않은 길은 적어 두었다가 처음부터 다시 돌며 간다. 남의 잠금 앞에서 기다리는 일은 보낼 수 있는 일로 치지 않는다. 기다리는지는
 * PostgreSQL에 묻는다(`pg_blocking_pids`).
 *
 * 무작위로 겹치게 하는 테스트는 0이 나와도 맞은 것인지 운이 좋았던 것인지 알 수 없다. 여기서 0이 나오면, SQL 한 문장씩 끼어드는 순서 가운데 틀리는 것은 없다.
 *
 * @param quiet 앞의 SQL에 붙여 한 걸음으로 치는 SQL. 남이 읽지도 잠그지도 않는 줄만 다루는 것이라야 한다
 * @param asking 될 때까지 되풀이해 묻는 SQL. 갈림길로 치지 않고, 누가 한 걸음 나아갈 때마다 곧바로 한 번 묻는다. 답을 가장 빨리 얻는 셈이다
 */
class EveryOrder(
    private val dataSource: DataSource,
    private val quiet: (String) -> Boolean = { false },
    private val asking: (String) -> Boolean = { false },
) {

    /**
     * 순서 하나.
     *
     * @property path SQL을 보낸 일의 번호를 보낸 차례대로 적은 것
     * @property ends 일마다 어떻게 끝났나. 예외 없이 끝났으면 null
     * @property waited 남의 잠금을 기다린 일이 있었나
     */
    class Order(val path: List<Int>, private val sqls: List<String>, val ends: List<Throwable?>, val waited: Boolean) {
        override fun toString() = path.zip(sqls).joinToString("\n") { (work, sql) ->
            "    ${'A' + work}  ${sql.replace(Regex("\\s+"), " ").take(110)}"
        } + ends.withIndex().filter { it.value != null }.joinToString("") { "\n    ${'A' + it.index} 끝: ${it.value}" }
    }

    /**
     * @param works 순서마다 한 번씩 불린다. 처음 상태를 새로 만들고 겹칠 일을 돌려준다. 일은 받은 DataSource로만 DB에 닿아야 한다
     */
    fun run(works: (Int) -> List<(DataSource) -> Unit>): List<Order> {
        val orders = mutableListOf<Order>()
        val paths = ArrayDeque(listOf(emptyList<Int>()))
        while (paths.isNotEmpty()) {
            check(orders.size < LIMIT) { "순서가 ${LIMIT}가지를 넘는다. 되풀이하는 SQL이 갈림길로 세어졌거나 일이 너무 길다" }
            val plan = paths.removeLast()
            orders += walk(works(orders.size)) { path, ready ->
                if (path.size < plan.size) plan[path.size]
                else ready.first().also { ready.drop(1).forEach { other -> paths.addLast(path + other) } }
            }
        }
        return orders
    }

    /** 순서가 너무 많을 때 쓴다. 갈림길마다 [choose]가 고른 길로 한 번만 간다. */
    fun walk(works: List<(DataSource) -> Unit>, choose: (path: List<Int>, ready: List<Int>) -> Int): Order =
        dataSource.connection.use { watcher ->
            val walkers = works.mapIndexed(::Walker)
            val path = mutableListOf<Int>()
            val sqls = mutableListOf<String>()
            var waited = false
            settle(walkers, watcher)
            while (walkers.any { !it.done }) {
                val ready = walkers.indices.filter { walkers[it].ready && !walkers[it].asks }
                if (ready.isNotEmpty()) {
                    val next = choose(path, ready)
                    check(next in ready) { "같은 길을 다시 갔는데 앞에서와 다르다. 밖에서 끼어든 것이 있다\n${Order(path, sqls, walkers.map { it.end }, waited)}" }
                    path += next
                    sqls += walkers[next].at
                    walkers[next].step()
                } else if (walkers.none { it.asks }) {
                    // 모두 서로 기다린다. 교착이면 PostgreSQL이 하나를 끊어 준다(deadlock_timeout).
                    Thread.sleep(20)
                }
                settle(walkers, watcher)
                waited = waited || walkers.any { it.blocked }
            }
            Order(path, sqls, walkers.map { it.end }, waited)
        }

    private fun settle(walkers: List<Walker>, watcher: Connection) {
        settleAll(walkers, watcher)
        for (walker in walkers.filter { it.asks }) {
            walker.step()
            settleAll(walkers, watcher)
        }
    }

    /** 뒤에 본 일이 커밋하면서 앞에서 본 일을 풀어 주기도 한다. 그래서 달라지는 일이 없을 때까지 모두를 다시 본다. */
    private fun settleAll(walkers: List<Walker>, watcher: Connection) {
        do {
            val changed = walkers.count { it.settle(watcher) }
        } while (changed > 0)
    }

    private inner class Walker(n: Int, work: (DataSource) -> Unit) {
        private val go = SynchronousQueue<Unit>()
        private val news = LinkedBlockingQueue<Any>()

        @Volatile
        private var backend = 0

        /** 다음에 보낼 SQL */
        var at = ""
            private set
        var ready = false
            private set
        var done = false
            private set
        var blocked = false
            private set
        var end: Throwable? = null
            private set
        val asks get() = ready && asking(at)

        init {
            thread(isDaemon = true, name = "every-order") {
                val stepped = SteppedDataSource(Victim(dataSource, n), opened = { backend = it }) { sql ->
                    if (!quiet(sql)) {
                        news.put(sql)
                        go.take()
                    }
                }
                news.put(End(runCatching { work(stepped) }.exceptionOrNull()))
            }
        }

        fun step() {
            ready = false
            go.put(Unit)
        }

        /** 다음 SQL 앞에 서거나, 끝나거나, 남의 잠금 앞에서 기다릴 때까지 본다. 지난번에 본 것과 달라졌으면 true다. */
        fun settle(watcher: Connection): Boolean {
            if (ready || done) return false
            val waiting = blocked
            blocked = false
            while (!ready && !done && !blocked) {
                when (val heard = news.poll(2, TimeUnit.MILLISECONDS)) {
                    null -> blocked = isBlocked(watcher)
                    is End -> {
                        end = heard.failure
                        done = true
                    }
                    else -> {
                        at = heard as String
                        ready = true
                    }
                }
            }
            return !(waiting && blocked)
        }

        private fun isBlocked(watcher: Connection): Boolean =
            watcher.prepareStatement("SELECT cardinality(pg_blocking_pids(?))").use { query ->
                query.setInt(1, backend)
                query.executeQuery().use { it.next() && it.getInt(1) > 0 }
            }
    }

    private class End(val failure: Throwable?)

    /**
     * 교착이 나면 늘 번호가 앞선 일이 먼저 알아채고 끊기게 한다. PostgreSQL은 정해진 시간을 기다린 쪽을 끊는데, 그 시간이 모두 같으면 누가 끊길지가
     * 그때그때 달라서 같은 길을 다시 갈 수 없다.
     */
    private class Victim(target: DataSource, private val n: Int) : DelegatingDataSource(target) {
        override fun getConnection(): Connection = super.getConnection().also { connection ->
            connection.createStatement().use { it.execute("SET deadlock_timeout = '${300 + 700 * n}ms'") }
        }
    }

    private companion object {
        const val LIMIT = 5_000
    }
}
