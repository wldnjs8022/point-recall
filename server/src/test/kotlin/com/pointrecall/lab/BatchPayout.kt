package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.ledger.Ledger.Unsettled
import kotlin.concurrent.thread
import org.springframework.batch.core.configuration.support.MapJobRegistry
import org.springframework.batch.core.job.JobExecution
import org.springframework.batch.core.job.builder.JobBuilder
import org.springframework.batch.core.job.parameters.JobParametersBuilder
import org.springframework.batch.core.launch.support.JobOperatorFactoryBean
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean
import org.springframework.batch.core.step.StepExecution
import org.springframework.batch.core.step.StepInterruptionPolicy
import org.springframework.batch.core.step.ThreadStepInterruptionPolicy
import org.springframework.batch.core.step.builder.StepBuilder
import org.springframework.batch.infrastructure.item.ItemReader
import org.springframework.batch.infrastructure.item.ItemWriter
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.jdbc.datasource.DataSourceTransactionManager

/**
 * 같은 지급을 진짜 Spring Batch로 준다. 기본 설정대로 스레드 하나가 100명씩 한 트랜잭션으로 준다. 주는 SQL은 이 서버의 것과 같고, 언제
 * 멈추는지만 Spring Batch에 맡긴다.
 */
class BatchPayout(bank: Bank, private val payout: Long, private val perSecond: Int) {
    private val transactions = DataSourceTransactionManager(bank.dataSource)
    private val repository = JdbcJobRepositoryFactoryBean().run {
        setDataSource(bank.dataSource)
        setTransactionManager(transactions)
        setDatabaseType("POSTGRES")
        afterPropertiesSet()
        `object`
    }
    private val registry = MapJobRegistry()
    private lateinit var working: Thread
    private val operator = JobOperatorFactoryBean().run {
        setJobRepository(repository)
        setJobRegistry(registry)
        setTransactionManager(transactions)
        setTaskExecutor { work -> working = thread(name = "batch") { work.run() } }
        afterPropertiesSet()
        `object`
    }

    /** 정한 빠르기를 지킨다. 묶음과 묶음 사이, 트랜잭션 밖에서 기다린다. */
    private val pace = object : StepInterruptionPolicy {
        private val started = System.nanoTime()
        private var chunks = 0L

        override fun checkInterrupted(execution: StepExecution) {
            val wait = started + chunks++ * CHUNK * 1_000_000_000L / perSecond - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            ThreadStepInterruptionPolicy().checkInterrupted(execution)
        }
    }
    private val people = generateSequence(1L) { it + 1 }.iterator()
    private val step = StepBuilder("지급", repository).chunk<Long, Long>(CHUNK)
        .transactionManager(transactions)
        .reader(ItemReader { people.next() })
        .writer(ItemWriter { bank.settler.settle(bank.ledger.lockUnsettled(payout, Unsettled.SHORT, it.size())) })
        .interruptionPolicy(pace)
        .build()
    private val job = JobBuilder("지급", repository).start(step).build().also(registry::register)
    private lateinit var execution: JobExecution

    fun start() {
        execution = operator.start(job, JobParametersBuilder().addLong("payout", payout).toJobParameters())
    }

    /** stop()은 부탁만 하고 돌아온다. 하던 묶음이 정말 끝날 때까지 기다렸다가 답한다. */
    fun stop() {
        try {
            operator.stop(execution)
        } catch (_: OptimisticLockingFailureException) {
            // 묶음을 커밋하는 순간에 부르면 이렇게 실패하기도 한다. 작업에는 이미 멈추라고 적혀 있어서 이 묶음까지만 하고 끝난다.
        }
        working.join()
    }

    private companion object {
        const val CHUNK = 100
    }
}
