package com.pointrecall.payout

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 멈춤만 쓰는 연결. 결제가 몰리면 서버의 연결을 모두 결제가 쥐고, 새로 온 요청은 줄을 선다. 멈춤이 그 줄 끝에 서면 가장 급할 때 멈추지 못한다.
 * 스스로 멈추는 대사(Auditor)도 이것을 쓴다. 대사가 하나를 몇 초씩 쥐고 세는 동안에도 하나가 남는다.
 */
@Configuration
class StopPool {

    /** 설정은 모두가 쓰는 연결 풀과 같다. */
    @Bean(defaultCandidate = false)
    @Qualifier(NAME)
    fun stopDataSource(everyone: HikariDataSource): HikariDataSource {
        val config = HikariConfig().also(everyone::copyStateTo)
        config.poolName = NAME
        config.maximumPoolSize = 2
        config.minimumIdle = 2
        return HikariDataSource(config)
    }

    companion object {
        const val NAME = "stop"
    }
}
