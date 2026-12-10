package dev.pocketagent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsOutcomeTest {
    private val ok = -1 // Activity.RESULT_OK
    private val radioOff = 2 // SmsManager.RESULT_ERROR_RADIO_OFF

    @Test
    fun everyPartConfirmedIsSent() {
        val out = SendSmsTool.smsOutcome("+15550100", 2, mapOf(0 to ok, 1 to ok))
        assertFalse(out.isError)
        assertTrue(out.text, out.text.startsWith("SMS sent to +15550100"))
    }

    @Test
    fun aFailedSendIsAnErrorWithTheReason() {
        val out = SendSmsTool.smsOutcome("+15550100", 1, mapOf(0 to radioOff))
        assertTrue(out.isError)
        assertTrue(out.text, out.text.contains("was not sent") && out.text.contains("radio is off"))
    }

    @Test
    fun aPartialSendSaysWhichPartsWentOut() {
        val out = SendSmsTool.smsOutcome("+15550100", 3, mapOf(0 to ok, 1 to radioOff))
        assertTrue(out.isError)
        assertTrue(out.text, out.text.contains("Part(s) 2 of 3"))
        assertTrue(out.text, out.text.contains("Part(s) 1 did go out; do not send them again."))
        assertTrue(out.text, out.text.contains("No report yet for part(s) 3."))
    }

    @Test
    fun noReportInTimeIsNotCalledSentOrFailed() {
        val out = SendSmsTool.smsOutcome("+15550100", 1, emptyMap())
        assertFalse(out.isError)
        assertTrue(out.text, out.text.contains("has not confirmed"))
    }
}
