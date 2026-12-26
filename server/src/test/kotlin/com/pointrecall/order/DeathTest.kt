package com.pointrecall.order

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.web.Rejected
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.transaction.TransactionException

/**
 * 서버가 아무 SQL에서나 죽는다. 이용자는 답을 받지 못했으니 같은 번호로 다시 보내고, 일꾼과 담당자는 그 일을 처음부터 다시 한다. 그러면 한 번에
 * 끝난 것과 같아야 한다.
 */
@Execution(ExecutionMode.CONCURRENT)
class DeathTest {

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("works")
    fun `어느 SQL의 앞이나 뒤에서 죽어도 다시 하면 된다`(setting: Setting, work: Work) {
        TestPostgres.fresh("death_${setting}_$work".lowercase(), connections = 3).use { database ->
            val bank = Bank(database)
            val scenes = Scenes(bank, setting)
            var n = 0
            do {
                val scene = scenes[n]
                // 짝수면 SQL을 보내기 직전에, 홀수면 SQL은 끝났는데 답을 받기 직전에 죽는다.
                val dying = Dying(database, sql = n / 2, sent = n % 2 == 1)
                try {
                    work.run(Bank(dying), scene, "$n")
                } catch (_: Rejected) {
                } catch (_: DataAccessException) {
                } catch (_: TransactionException) {
                }
                bank.holds.confirmLeft()
                try {
                    work.run(bank, scene, "$n")
                } catch (_: Rejected) {
                }
                n++
            } while (dying.died)

            assertThat(n).describedAs("적어도 한 번은 죽었다").isGreaterThan(2)
            assertThat(bank.leaks()).isEmpty()
            assertThat(bank.mismatches()).isEmpty()
            assertThat(bank.db.sql("SELECT count(*) FROM hold WHERE quiet_at IS NULL").query(Int::class.java).single()).isZero()
            bank.db.sql("UPDATE hold SET released_by = '검사', released_at = clock_timestamp() WHERE released_at IS NULL").update()
            bank.assertRight()
            // 결제나 송금은 몇 번을 죽었다 살아나도 순서마다 꼭 한 번씩만 됐다.
            val keys = bank.db.sql("SELECT count(*) FROM request WHERE kind IN ('PAY', 'SEND') AND key NOT LIKE '산 것-%'").query(Int::class.java).single()
            assertThat(keys).isEqualTo(if (work in setOf(Work.PAY, Work.PAY_AGAIN, Work.SEND, Work.RECEIVE)) n else 0)
        }
    }

    /** [sql]번째 SQL에서 연결을 끊는다. 끊긴 뒤에는 롤백도 보내지 못한다. PostgreSQL이 보기에는 서버가 죽은 것과 같다. */
    private class Dying(target: DataSource, private val sql: Int, private val sent: Boolean) : DelegatingDataSource(target) {
        private var count = 0
        private var current: Connection? = null
        var died = false
            private set

        private val stepped = SteppedDataSource(
            object : DelegatingDataSource(target) {
                override fun getConnection(): Connection {
                    if (died) throw SQLException("죽었다")
                    return super.getConnection().also { current = it }
                }
            },
            after = { if (sent && !died && count++ == sql) die() },
            before = { if (!sent && !died && count++ == sql) die() },
        )

        override fun getConnection(): Connection = stepped.connection

        private fun die() {
            died = true
            current!!.unwrap(org.postgresql.jdbc.PgConnection::class.java).abort(Runnable::run)
            throw SQLException("죽었다")
        }
    }

    private companion object {
        @JvmStatic
        fun works() = Setting.entries.flatMap { setting -> setting.works.map { arrayOf(setting, it) } }
    }
}
