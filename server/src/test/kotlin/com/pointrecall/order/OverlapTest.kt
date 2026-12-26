package com.pointrecall.order

import java.io.File
import java.util.concurrent.ConcurrentSkipListSet
import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource

/**
 * 두 일이 겹칠 때 SQL이 끼어드는 순서를 빠짐없이 돌리고, 순서마다 네 가지를 본다.
 *
 * 1. 봉투와 요청이 원장, 명단과 같다.
 * 2. "멈췄다"고 답한 뒤에는 그 지급의 돈이 움직이지 않는다.
 * 3. 아무도 보지 않은 멈춤이 저절로 풀리지 않는다.
 * 4. 다 맞추고 나면 모든 사람이 처음부터 맞게 받은 것과 같다.
 */
@Execution(ExecutionMode.CONCURRENT)
class OverlapTest {

    @ParameterizedTest(name = "{0}: {1} ‖ {2}")
    @MethodSource("pairs")
    fun `두 일이 어떤 순서로 겹쳐도 맞는다`(setting: Setting, first: Work, second: Work) {
        val overlap = Overlap.on { overlap -> overlap.every(setting, listOf(first, second)) }

        assertThat(overlap.wrong).describedAs("${setting.title}: ${first.title}, ${second.title}").isEmpty()
        counted += "${setting.title},${first.title},${second.title},${overlap.orders},${overlap.waited},${overlap.refused}"
    }

    /** 셋이 넘으면 순서가 너무 많아 다 돌릴 수 없다. 일도 순서도 무작위로 고른다. */
    @ParameterizedTest(name = "{0}")
    @EnumSource
    fun `넷이 겹쳐도 맞는다`(setting: Setting) {
        val random = Random(setting.ordinal)
        val overlap = Overlap.on { overlap -> overlap.some(setting, times = 200, random) { List(4) { setting.works.random(random) } } }

        assertThat(overlap.wrong).describedAs(setting.title).isEmpty()
    }

    private companion object {
        val counted: MutableSet<String> = ConcurrentSkipListSet()

        @JvmStatic
        @AfterAll
        fun `몇 가지를 돌렸는지 적는다`() {
            File("build/orders.csv").writeText("상태,일 하나,일 둘,순서,기다린 순서,거절이 있던 순서\n" + counted.joinToString("\n", postfix = "\n"))
        }

        @JvmStatic
        fun pairs() = Setting.entries.flatMap { setting ->
            setting.works.indices.flatMap { i -> (i..<setting.works.size).map { j -> arrayOf(setting, setting.works[i], setting.works[j]) } }
        }
    }
}
