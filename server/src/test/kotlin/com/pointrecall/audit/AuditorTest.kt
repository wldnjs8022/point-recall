package com.pointrecall.audit

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.payout.Holds
import com.pointrecall.payout.StopPool
import com.pointrecall.web.Rejected
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** 대사가 어긋나게 하려면 코드를 거치지 않고 DB를 직접 고쳐야 한다. */
class AuditorTest {

    @Test
    fun `봉투가 원장과 다르면 그 지급만 멈춘다`() {
        val bank = bank("audit_ledger", 4)
        val (fine, broken) = bank.paid(1L to 1_000, 2L to 1_000) to bank.paid(1L to 1_000, 2L to 1_000)
        bank.auditor.audit()
        assertThat(bank.holds.active(fine) + bank.holds.active(broken)).isEmpty()

        // 62만 원 대신 62만 BTC. 원장에는 1,000원이라고 적혔는데 지갑에는 훨씬 많이 들어갔다.
        bank.db.sql("UPDATE envelope SET given = given + 60_000_000, due = due + 60_000_000 WHERE payout = ? AND wallet = 2").param(broken).update()
        bank.auditor.audit()
        bank.holds.confirmLeft()
        assertThat(bank.holds.active(fine)).isEmpty()
        val hold = bank.holds.active(broken).single()
        assertThat(hold.placedBy).isEqualTo("대사")
        assertThat(hold.reason).contains("1명의 봉투", "2번 지갑")
        assertThat(hold.quietAt).isNotNull()

        bank.auditor.audit()
        assertThat(bank.holds.active(broken)).describedAs("이미 멈춘 것을 또 멈추지 않는다").hasSize(1)
    }

    @Test
    fun `사람이 멈춰 둔 지급이 어긋나면 멈춤을 하나 더 걸어 알린다`() {
        val bank = bank("audit_held", 1)
        val payout = bank.paid(1L to 1_000)
        val seen = bank.holds.place(payout, "이상하다", "담당")
        bank.db.sql("UPDATE envelope SET given = given + 1, due = due + 1 WHERE payout = ?").param(payout).update()
        bank.auditor.audit()
        bank.payouts.release(payout, setOf(seen.id), "승인")
        assertThat(bank.holds.active(payout).map { it.placedBy }).containsExactly("대사")
    }

    /** 하나를 멈출 때마다 하던 일이 끝나기를 기다리면 뒤의 것이 그만큼 늦게 멈춘다. */
    @Test
    fun `여럿이 어긋나 있으면 하던 일을 기다리지 않고 모두 멈춘다`() {
        val bank = bank("audit_many", 3)
        val broken = List(3) { bank.paid(1L to 1_000, 2L to 1_000) }
        bank.db.sql("UPDATE envelope SET given = given + 1, due = due + 1 WHERE payout IS NOT NULL AND wallet = 2").update()
        bank.dataSource.connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("SELECT id FROM wallet WHERE id = 3 FOR NO KEY UPDATE") }
            val started = System.nanoTime()
            bank.auditor.audit()
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2))
            assertThat(broken.map { bank.holds.active(it).single().quietAt }).describedAs("막았지만 아직 확인하지 못했다").containsOnlyNulls()
            other.rollback()
        }
        bank.holds.confirmLeft()
        assertThat(broken.map { bank.holds.active(it).single().quietAt }).doesNotContainNull()
    }

    @Test
    fun `결제가 몰려 남은 연결이 없어도 어긋난 지급을 찾아 멈춘다`() {
        val everyone = TestPostgres.fresh("audit_crowd", connections = 3)
        val bank = Bank(everyone).apply { people(listOf(1), 0) }
        val payout = bank.paid(1L to 1_000)
        bank.db.sql("UPDATE envelope SET given = given + 1, due = due + 1 WHERE payout = ?").param(payout).update()

        StopPool().stopDataSource(everyone).use { aside ->
            val taken = List(3) { everyone.connection }
            try {
                Auditor(aside, Holds(bank.db, aside)).audit()
            } finally {
                taken.forEach { it.close() }
            }
        }
        assertThat(bank.holds.active(payout).map { it.placedBy }).containsExactly("대사")
    }

    @Test
    fun `맞는 돈이 명단과 다르거나 명단에 없는 사람이 받았으면 멈춘다`() {
        val bank = bank("audit_roster", 4)
        val changed = bank.paid(1L to 1_000)
        val stranger = bank.paid(2L to 1_000)
        val missing = bank.applied(3L to 1_000)
        val fine = bank.paid(1L to 500)
        bank.payouts.correct(fine, 1, 400, "제대로 고친 것", "상담")

        bank.db.sql("UPDATE envelope SET due = 500 WHERE payout = ?").param(changed).update()
        bank.db.sql("INSERT INTO envelope (wallet, payout, due) VALUES (4, ?, 0)").param(stranger).update()
        bank.db.sql("DELETE FROM envelope WHERE payout = ?").param(missing).update()
        bank.releaseAll()
        bank.auditor.audit()

        assertThat(listOf(changed, stranger, missing).map { bank.holds.active(it).single().placedBy }).containsOnly("대사")
        assertThat(bank.holds.active(fine)).isEmpty()
    }

    /** 모두 맞을 때 0이라고 답하는 것만으로는, 정말 세고 있는지 알 수 없다. */
    @Test
    fun `검산은 어긋난 것을 센다`() {
        val bank = bank("audit_check", 3)
        val payout = bank.paid(1L to 1_000, 2L to 1_000, 3L to 1_000)
        val check = CheckController(bank.db, bank.long)
        assertThat(check.check()).isEqualTo(Check(people = 3, different = 0, mismatched = 0, leaked = 0))

        // 한 봉투가 원장과도 명단과도 다르다. 또 한 봉투는 없어졌다.
        bank.db.sql("UPDATE envelope SET given = given + 1, due = due + 1 WHERE payout = ? AND wallet = 1").param(payout).update()
        val gone = bank.applied(2L to 500)
        bank.db.sql("DELETE FROM envelope WHERE payout = ?").param(gone).update()
        assertThat(check.check()).isEqualTo(Check(people = 3, different = 2, mismatched = 2, leaked = 0))

        bank.holds.place(payout, "이상하다", "담당")
        bank.db.sql("INSERT INTO transfer (kind, src, amount) SELECT 'PAY', id, 300 FROM envelope WHERE payout = ? AND wallet = 3").param(payout).update()
        assertThat(check.check()).isEqualTo(Check(people = 3, different = 2, mismatched = 3, leaked = 300))
    }

    @Test
    fun `다른 서버가 세고 있으면 쉬고, 끝나면 다시 센다`() {
        val bank = bank("audit_alone", 1)
        val payout = bank.paid(1L to 1_000)
        bank.db.sql("UPDATE envelope SET given = given + 1, due = due + 1 WHERE payout = ?").param(payout).update()
        bank.dataSource.connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(hashtext('대사'))") }
            bank.auditor.audit()
            assertThat(bank.holds.active(payout)).isEmpty()
            other.rollback()
        }
        bank.auditor.audit()
        assertThat(bank.holds.active(payout).map { it.placedBy }).containsExactly("대사")
    }

    @Test
    fun `돈이 바쁘게 오가는 중에도 헛되이 멈추지 않는다`() {
        val bank = bank("audit_busy", 40)
        val people = (1L..40).toList()
        val payout = bank.started(*people.map { it to 5_000L }.toTypedArray())
        val over = AtomicBoolean()
        fun untilOver(work: (Int) -> Unit) = CompletableFuture.runAsync({
            for (n in generateSequence(0) { it + 1 }.takeWhile { !over.get() }) {
                try {
                    work(n)
                } catch (_: Rejected) {
                }
            }
        }, Executors.newVirtualThreadPerTaskExecutor())

        val works = List(4) { me ->
            untilOver { n ->
                bank.wallets.pay("바쁨-$me-$n", people[(n + me) % 40], 10)
                bank.wallets.cancel("취소-$me-$n", "바쁨-$me-$n")
                bank.wallets.send("송금-$me-$n", people[n % 40], people[(n + 1) % 40], 7)
            }
        } + untilOver { n -> bank.payouts.correct(payout, people[n % 40], 5_000L * (n / 40 % 2), "고침", "상담") } + untilOver { bank.settleAll() }
        repeat(200) { bank.auditor.audit() }
        over.set(true)
        works.forEach { it.get() }

        val moved = bank.db.sql("SELECT kind FROM transfer GROUP BY kind HAVING count(*) > 20").query(String::class.java).list()
        assertThat(moved).describedAs("그동안 많이 움직인 돈").contains("PAY", "CANCEL", "SEND", "GIVE", "TAKE")
        assertThat(bank.holds.all(payout)).describedAs("'시작 전' 말고는 멈춘 적이 없다").hasSize(1)
        bank.assertRight()
    }

    private fun bank(name: String, people: Int) = Bank(TestPostgres.fresh(name)).apply { people((1L..people).toList(), 10_000) }
}
