package com.pointrecall.order

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import javax.sql.DataSource
import org.postgresql.PGConnection
import org.springframework.jdbc.datasource.DelegatingDataSource

/**
 * SQL 하나를 보내기 직전마다 [before]를 부르는 DataSource. 커밋과 롤백은 "COMMIT", "ROLLBACK"으로 알린다.
 *
 * @param opened 연결을 얻을 때마다 그 연결을 맡은 PostgreSQL 프로세스의 번호를 알린다
 * @param rewrite 보낼 SQL을 바꾼다. 일부러 틀리게 해 볼 때 쓴다
 * @param after SQL이 끝나고 그 답을 돌려주기 직전마다 불린다
 */
class SteppedDataSource(
    target: DataSource,
    private val opened: (Int) -> Unit = {},
    private val rewrite: (String) -> String = { it },
    private val after: (String) -> Unit = {},
    private val before: (String) -> Unit = {},
) : DelegatingDataSource(target) {

    override fun getConnection(): Connection {
        val connection = super.getConnection()
        opened(connection.unwrap(PGConnection::class.java).backendPID)
        return proxy(connection, Connection::class.java) { method, args, call ->
            when (method) {
                "commit", "rollback" -> around(method.uppercase()) { call(args) }
                "prepareStatement" -> {
                    val sql = rewrite(args[0] as String)
                    stepped(call(arrayOf<Any?>(sql, *args.drop(1).toTypedArray())) as PreparedStatement, PreparedStatement::class.java, sql)
                }
                "createStatement" -> stepped(call(args) as Statement, Statement::class.java, null)
                else -> call(args)
            }
        }
    }

    private fun <T : Statement> stepped(statement: T, type: Class<T>, prepared: String?): T =
        proxy(statement, type) { method, args, call ->
            if (method.startsWith("execute")) around((prepared ?: args.firstOrNull()?.toString() ?: method).trim()) { call(args) }
            else call(args)
        }

    private fun around(sql: String, call: () -> Any?): Any? {
        before(sql)
        return call().also { after(sql) }
    }

    private fun <T : Any> proxy(target: T, type: Class<T>, handle: (String, Array<Any?>, (Array<Any?>) -> Any?) -> Any?): T {
        val handler = InvocationHandler { _, method, args ->
            handle(method.name, args ?: emptyArray()) { actual ->
                try {
                    method.invoke(target, *actual)
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        }
        return type.cast(Proxy.newProxyInstance(type.classLoader ?: javaClass.classLoader, arrayOf(type), handler))
    }
}
