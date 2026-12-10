package com.example.myapplication

import java.io.File
import org.junit.runner.JUnitCore

object CruiseSpeedVectors {
    @JvmStatic fun main(args: Array<String>) {
        val tests = JUnitCore.runClasses(CruiseSpeedPolicyTest::class.java)
        if (!tests.wasSuccessful()) {
            tests.failures.forEach { System.err.println(it.toString() + "\n" + it.trace) }
            throw IllegalStateException("Cruise speed tests failed")
        }
        fun read(value: CruiseSpeedReading?): String = if (value == null) "null" else
            "{\"tenths_kph\":${value.tenthsKph},\"remaining_ttl_ms\":${value.remainingTtlMs}}"
        fun scenario(id: String, title: String, action: (CruiseSpeedPolicy) -> Unit): String {
            val policy = CruiseSpeedPolicy()
            action(policy)
            val frames = listOf(0L, 500L, 1000L, 2000L, 2999L, 3000L, 4000L).joinToString(",") { delta ->
                "{\"atMs\":$delta,\"speed\":${read(policy.current(10_000 + delta))}}"
            }
            return "{\"id\":\"$id\",\"title\":\"$title\",\"frames\":[$frames]}"
        }
        val scenarios = listOf(
            scenario("speed45", "有效GPS车速45km/h") { it.accept(10_000, 12.5, 5.0, 0.5, false, 10_000) },
            scenario("stationary", "有效零车速") { it.accept(10_000, 0.0, 5.0, 0.5, false, 10_000) },
            scenario("missing-gps", "没有GPS车速") { },
            scenario("stale", "过期样本不补零") { it.accept(6_000, 12.5, 5.0, 0.5, false, 10_000) },
            scenario("poor-accuracy", "精度差的数据隐藏") { it.accept(10_000, 12.5, 75.0, 0.5, false, 10_000) },
            scenario("mock", "模拟定位不作为真实车速") { it.accept(10_000, 12.5, 5.0, 0.5, true, 10_000) }
        )
        val result = """{"synthetic_inputs":true,"runtime":"Actual pure production policy on host JVM, not device GPS","tests":{"run":${tests.runCount},"failures":${tests.failureCount}},"production_policy_sha256":"${args[1]}","scenarios":[${scenarios.joinToString(",")}]}"""
        File(args[0]).writeText(result)
        println("Cruise speed policy tests passed: ${tests.runCount}; vectors: ${scenarios.size}")
    }
}
