package com.pointrecall

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer

/** 테스트용 PostgreSQL. [fresh]를 부를 때마다 그 안에 새 데이터베이스를 하나 만든다. [settings]는 "이름=값"으로 적는다. */
class TestPostgres(vararg settings: String) {
    val server: PostgreSQLContainer = PostgreSQLContainer(IMAGE)
        // 커밋한 때를 남기게 한다. "멈췄다"고 답한 뒤에 커밋한 돈이 없는지를 이것으로 본다(Bank.leaks).
        .withCommand("postgres", *listOf("fsync=off", "track_commit_timestamp=on", "max_connections=300", *settings).flatMap { listOf("-c", it) }.toTypedArray())
        .apply { start() }

    private val admin = JdbcClient.create(DriverManagerDataSource(server.jdbcUrl, server.username, server.password))

    init {
        admin.sql("CREATE DATABASE migrated").update()
        Flyway.configure().dataSource(url("migrated"), server.username, server.password).load().migrate()
    }

    /**
     * 실제 서버처럼 연결 풀을 쓴다.
     *
     * @param template 이 데이터베이스를 그대로 베낀다. 아무도 붙어 있지 않아야 한다
     * @param options 연결마다 줄 설정. 서버의 제한 시간(application.yml)을 걸 때 쓴다
     */
    fun fresh(name: String, connections: Int = 20, template: String = "migrated", options: String? = null): HikariDataSource {
        synchronized(this) { admin.sql("CREATE DATABASE $name TEMPLATE $template").update() }
        return HikariDataSource(HikariConfig().also {
            it.jdbcUrl = url(name)
            it.username = server.username
            it.password = server.password
            it.maximumPoolSize = connections
            options?.let { value -> it.addDataSourceProperty("options", value) }
            // 연결은 쓸 때만 연다. 테스트마다 풀이 있어서 모두 미리 열어 두면 서버의 연결이 모자란다.
            it.minimumIdle = 0
        })
    }

    fun drop(name: String) {
        admin.sql("DROP DATABASE $name WITH (FORCE)").update()
    }

    private fun url(database: String) = server.jdbcUrl.replaceFirst(Regex("/[^/?]+(\\?.*)?$"), "/$database")

    companion object {
        /** compose.yaml과 같은 이미지. */
        const val IMAGE = "postgres:18.4"

        /** 대부분의 테스트가 함께 쓰는 하나. */
        val shared by lazy { TestPostgres() }

        fun fresh(name: String, connections: Int = 20): HikariDataSource = shared.fresh(name, connections)
    }
}
