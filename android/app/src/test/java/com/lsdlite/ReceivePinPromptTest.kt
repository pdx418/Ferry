package com.lsdlite

import com.lsdlite.net.LsException
import com.lsdlite.net.ReceivePinRequired
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReceivePinPromptTest {
    @Test(timeout = 4000)
    fun manualRetryUsesFreshPinForEachChallenge() = runBlocking {
        val gate = ReceivePinPrompt()
        val attempts = mutableListOf<String?>()
        val sent = async {
            gate.send("电脑") { pin ->
                attempts.add(pin)
                if (pin != "09&A") throw ReceivePinRequired()
                "ok"
            }
        }
        val initial = gate.request.filterNotNull().first()
        assertFalse(initial.invalid)
        initial.answer("first")
        gate.request.filterNotNull().first { it.invalid }.answer("09&A")
        assertEquals("ok", sent.await())
        assertEquals(listOf(null, "first", "09&A"), attempts)
        assertNull(gate.request.value)
        assertNull(gate.send("其他电脑") { it })
    }

    @Test(timeout = 4000)
    fun cancellingPinOrRequiringManualPinNeverDeclinesAnOutboxItem() = runBlocking {
        val gate = ReceivePinPrompt()
        val manual = async {
            runCatching { gate.send<Unit>("电脑") { throw ReceivePinRequired() } }.exceptionOrNull()
        }
        gate.request.filterNotNull().first().answer(null)
        val cancelled = manual.await() as LsException
        assertFalse(cancelled.declined)
        val automatic = runCatching { gate.send<Unit>("电脑", true) { throw ReceivePinRequired() } }.exceptionOrNull()
        assertFalse((automatic as LsException).declined)
        assertNull(gate.request.value)
    }
}
