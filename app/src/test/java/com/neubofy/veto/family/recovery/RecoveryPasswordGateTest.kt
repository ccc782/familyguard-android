package com.neubofy.veto.family.recovery

import com.neubofy.veto.family.core.PasscodeGate
import com.neubofy.veto.family.crypto.CryptoBox
import org.junit.Assert.*
import org.junit.Test

class RecoveryPasswordGateTest {
    private fun chain(o: GateOutcome): RecoveryPasswordGate {
        return RecoveryPasswordGate(o.saltB64, o.hashB64, o.iterations, o.failCount, o.lockedUntilMs)
    }

    @Test
    fun create_length_rules_and_defaults() {
        assertThrows(IllegalArgumentException::class.java) { RecoveryPasswordGate.create("1234567") }
        assertThrows(IllegalArgumentException::class.java) { RecoveryPasswordGate.create("a".repeat(65)) }

        val g8 = RecoveryPasswordGate.create("12345678")
        assertEquals(16, CryptoBox.unb64(g8.saltB64).size)
        assertEquals(120_000, g8.iterations)
        assertEquals(0, g8.failCount)
        assertEquals(0L, g8.lockedUntilMs)

        val g64 = RecoveryPasswordGate.create("a".repeat(64))
        assertEquals(120_000, g64.iterations)
    }

    @Test
    fun verify_fiveFailsFreeze60s_frozenNoIncrement_andSuccessResets() {
        val plain = "correctHorseBattery88"
        var gate = RecoveryPasswordGate.create(plain)
        val t = 1_000_000L
        var o = gate.verify("badPass111", t)
        assertTrue(o.result is PasscodeGate.Result.Wrong)
        assertEquals(1, o.failCount)
        assertFalse(o.success)
        assertEquals(4, (o.result as PasscodeGate.Result.Wrong).remainingUntilFreeze)

        // 长度不足 8 位同样计一次失败（仍跑或不跑哈希均不影响结果语义）
        val shortOut = gate.verify("123", t)
        assertEquals(1, shortOut.failCount)

        for (i in 2..4) {
            o = chain(o).verify("badPass$i$i", t)
            assertTrue(o.result is PasscodeGate.Result.Wrong)
            assertEquals(i, o.failCount)
        }
        o = chain(o).verify("badPass55", t)
        assertEquals(5, o.failCount)
        assertEquals(t + 60_000L, o.lockedUntilMs)
        assertTrue(o.result is PasscodeGate.Result.Frozen)
        assertEquals(60L, (o.result as PasscodeGate.Result.Frozen).remainSeconds)

        // 冻结期内连正确密码也拒绝，且不增加失败计数
        val frozenCheck = chain(o).verify(plain, t + 1000L)
        assertFalse(frozenCheck.success)
        assertEquals(5, frozenCheck.failCount)
        assertEquals(o.lockedUntilMs, frozenCheck.lockedUntilMs)
        assertTrue(frozenCheck.result is PasscodeGate.Result.Frozen)
        assertEquals(59L, (frozenCheck.result as PasscodeGate.Result.Frozen).remainSeconds)

        // 冻结到期后正确密码通过并清零计数
        val ok = chain(o).verify(plain, t + 60_000L)
        assertTrue(ok.success)
        assertTrue(ok.result is PasscodeGate.Result.Success)
        assertEquals(0, ok.failCount)
        assertEquals(0L, ok.lockedUntilMs)
    }

    @Test
    fun freeze_progression_120_240_and_cap1800() {
        val base = RecoveryPasswordGate.create("pass12345")
        val t = 2_000_000L

        val at10 = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 9, 0L).verify("wrong12345", t)
        assertEquals(10, at10.failCount)
        assertEquals(120L, (at10.result as PasscodeGate.Result.Frozen).remainSeconds)

        val at15 = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 14, 0L).verify("wrong12345", t)
        assertEquals(15, at15.failCount)
        assertEquals(240L, (at15.result as PasscodeGate.Result.Frozen).remainSeconds)

        val at25 = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 24, 0L).verify("wrong12345", t)
        assertEquals(960L, (at25.result as PasscodeGate.Result.Frozen).remainSeconds)

        val at30 = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 29, 0L).verify("wrong12345", t)
        assertEquals(1800L, (at30.result as PasscodeGate.Result.Frozen).remainSeconds)
        assertEquals(t + 1_800_000L, at30.lockedUntilMs)
    }

    @Test
    fun concurrentMerge_staleSnapshotsDoNotLoseFails_andNeverShortenFreeze() {
        val base = RecoveryPasswordGate.create("correctHorse88")
        val t = 5_000_000L
        // 10 个并发请求在锁外基于旧快照(fail=4 及更早)完成失败哈希比对，各自带有旧 outcome 的 lockedUntilMs
        val staleOutcomes = listOf(0, 1, 2, 3, 4, 1, 2, 3, 4, 5).map { oldFail ->
            RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, oldFail, 0L).verify("wrongPass" + oldFail, t)
        }
        var fresh = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 4, 0L)
        val frozenHits = ArrayList<Long>()
        for (o in staleOutcomes) {
            assertFalse(o.success)
            // 合并到最新 fresh：不直接采用锁外 outcome 的 failCount/lockedUntilMs
            val merged = RecoveryPasswordGate.mergeConcurrentOutcome(fresh, o.success, t)
            if (merged.result is PasscodeGate.Result.Frozen && fresh.failCount + 1 in listOf(5, 10)) {
                frozenHits.add((merged.result as PasscodeGate.Result.Frozen).remainSeconds)
            }
            fresh = RecoveryPasswordGate(merged.saltB64, merged.hashB64, merged.iterations, merged.failCount, merged.lockedUntilMs)
        }
        assertEquals(14, fresh.failCount)
        assertEquals(listOf(60L, 120L), frozenHits)
        assertEquals(t + 120_000L, fresh.lockedUntilMs)

        // 模拟较早 60s 冻结的 outcome 在更晚的 120s 冻结之后才写回：绝不把已延长的冻结期缩短
        val earlierShortFreeze = RecoveryPasswordGate.mergeConcurrentOutcome(
            RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 4, 0L), false, t - 1_000L
        )
        val lateMerge = RecoveryPasswordGate.mergeConcurrentOutcome(
            RecoveryPasswordGate(earlierShortFreeze.saltB64, earlierShortFreeze.hashB64, 120_000, 10, fresh.lockedUntilMs), false, t - 1_000L
        )
        assertEquals(fresh.lockedUntilMs, lateMerge.lockedUntilMs)
    }

    @Test
    fun concurrentMerge_correctPasswordClearsExistingFails() {
        val base = RecoveryPasswordGate.create("correctHorse88")
        val dirty = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 3, 0L)
        val ok = RecoveryPasswordGate.mergeConcurrentOutcome(dirty, true, 9_000_000L)
        assertTrue(ok.success)
        assertTrue(ok.result is PasscodeGate.Result.Success)
        assertEquals(0, ok.failCount)
        assertEquals(0L, ok.lockedUntilMs)

        // 若锁内 fresh 已被并发失败触发冻结，则正确密码也不绕过当前冻结窗口
        val frozen = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 5, 9_060_000L)
        val rejected = RecoveryPasswordGate.mergeConcurrentOutcome(frozen, true, 9_010_000L)
        assertFalse(rejected.success)
        assertEquals(5, rejected.failCount)
        assertEquals(9_060_000L, rejected.lockedUntilMs)
    }

    @Test
    fun concurrentMerge_cas16Threads_exactFailCountNoLoss() {
        val base = RecoveryPasswordGate.create("correctHorse88")
        val ref = java.util.concurrent.atomic.AtomicReference<RecoveryPasswordGate>(base)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
        val start = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(16)
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        repeat(16) {
            pool.submit {
                try {
                    start.await()
                    while (true) {
                        val cur = ref.get()
                        val out = RecoveryPasswordGate.mergeConcurrentOutcome(cur, false, 7_000_000L)
                        val next = RecoveryPasswordGate(out.saltB64, out.hashB64, out.iterations, out.failCount, out.lockedUntilMs)
                        if (ref.compareAndSet(cur, next)) break
                    }
                } catch (e: Throwable) {
                    errors.add(e)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(15, java.util.concurrent.TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(0, errors.size)
        assertEquals(16, ref.get().failCount)
    }

    @Test
    fun concurrentMerge_frozenAtEntryShortCircuitDoesNotIncrementFailCount() {
        val base = RecoveryPasswordGate.create("correctHorse88")
        val t = 8_000_000L
        val fresh = RecoveryPasswordGate(base.saltB64, base.hashB64, base.iterations, 5, t + 60_000L)

        // 冻结中才点进来（未跑 PBKDF2）：无论短路返回的 success 是 false 还是 true，计数与冻结截止都不变
        val wrongShort = RecoveryPasswordGate.mergeConcurrentOutcome(fresh, false, t, countFailure = false)
        assertFalse(wrongShort.success)
        assertTrue(wrongShort.result is PasscodeGate.Result.Frozen)
        assertEquals(fresh.failCount, wrongShort.failCount)
        assertEquals(fresh.lockedUntilMs, wrongShort.lockedUntilMs)
        assertEquals(60L, (wrongShort.result as PasscodeGate.Result.Frozen).remainSeconds)

        val rightShort = RecoveryPasswordGate.mergeConcurrentOutcome(fresh, true, t + 30_000L, countFailure = false)
        assertFalse(rightShort.success)
        assertTrue(rightShort.result is PasscodeGate.Result.Frozen)
        assertEquals(fresh.failCount, rightShort.failCount)
        assertEquals(fresh.lockedUntilMs, rightShort.lockedUntilMs)

        // 冻结恰好到期后 countFailure=false 也正常计入下一次真实失败（5 -> 6）
        val afterExpiry = RecoveryPasswordGate.mergeConcurrentOutcome(fresh, false, fresh.lockedUntilMs, countFailure = false)
        assertFalse(afterExpiry.success)
        assertTrue(afterExpiry.result is PasscodeGate.Result.Wrong)
        assertEquals(6, afterExpiry.failCount)
        assertEquals(0L, afterExpiry.lockedUntilMs)
    }
}
