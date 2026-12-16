package dev.flow.dictation

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationPipelineTest {
    @Test fun completedBlankContributesDurationButNotADictation() {
        assertTrue(countsAsProcessedAudio("", turnCompleted = true, failed = false))
        assertFalse(countsAsProcessedAudio("", turnCompleted = false, failed = false))
        assertFalse(countsAsProcessedAudio("partial", turnCompleted = true, failed = true))
        assertTrue(countsAsProcessedAudio("settled words", turnCompleted = false, failed = false))
        assertFalse(commitDictation("", { error("no insert") }, { error("no dictation count") }))
    }

    @org.junit.Test fun countsOnlySuccessfulNonblankInsertions() {
        var count = 0
        org.junit.Assert.assertFalse(commitDictation(" ", { error("blank text should not be inserted") }, { count++ }))
        org.junit.Assert.assertFalse(commitDictation("could only copy", { false }, { count++ }))
        org.junit.Assert.assertTrue(commitDictation("dictated text", { it == "dictated text" }, { count++ }))
        org.junit.Assert.assertEquals(1, count)
    }

    private fun preferences(level: CleanupLevel) = DictationPreferences(
        level, Tone.CASUAL, listOf("Spring Boot"), "Concise.", mapOf("my email" to "me@example.com")
    )

    private val unusedCredentials = GatewayCredentials(
        baseUrl = "https://gateway.example",
        accessToken = "unused-token-12345",
        installationId = "install-test-1",
    )

    @Test fun usesTheGatewayCleanedTextWhenItIsForExactlyThisText() = runBlocking {
        val prefs = preferences(CleanupLevel.LIGHT)
        val spoken = "um so we should ship the build on friday afternoon"
        val result = DictationPipeline.process(
            spoken, prefs, unusedCredentials, LiveCleaned(spoken, "So we should ship the build on Friday afternoon.")
        )
        assertEquals(DictationResult.Insert("So we should ship the build on Friday afternoon."), result)
        assertEquals(null, DictationPipeline.fromGateway(spoken, LiveCleaned("different words", "Other.")))
        assertEquals(null, DictationPipeline.fromGateway(spoken, LiveCleaned(spoken, null)))
        assertEquals("Done.", DictationPipeline.fromGateway(" $spoken ", LiveCleaned(spoken, "Done.")))
    }

    @Test fun buildsTheCleanupInstructionOnlyWhenCleanupIsOn() {
        assertEquals(null, DictationPipeline.cleanupSystemFor(preferences(CleanupLevel.NONE)))
        assertTrue(DictationPipeline.cleanupSystemFor(preferences(CleanupLevel.LIGHT))!!.isNotBlank())
        assertEquals(
            DictationPipeline.prompt(preferences(CleanupLevel.LIGHT)),
            DictationPipeline.cleanupSystemFor(preferences(CleanupLevel.LIGHT))
        )
    }

    @Test fun noneKeepsRawWordsAndExpandsDeterministicCommands() = runBlocking {
        val input = "um send it to my email new line thanks"
        assertEquals(
            DictationResult.Insert("um send it to me@example.com\nthanks"),
            DictationPipeline.process(input, preferences(CleanupLevel.NONE), unusedCredentials)
        )
        assertEquals(
            DictationResult.DeleteLast,
            DictationPipeline.process("Scratch that.", preferences(CleanupLevel.NONE), unusedCredentials)
        )
    }

    @Test fun spokenCommandsAreRecognisedOnlyWhenTheyAreTheWholeUtterance() {
        assertEquals(DictationResult.Key(KeyAction.SELECT_ALL), DictationPipeline.detectCommand("Select all."))
        assertEquals(DictationResult.Key(KeyAction.ENTER), DictationPipeline.detectCommand(" press enter "))
        assertEquals(DictationResult.DeleteLast, DictationPipeline.detectCommand("Delete that!"))
        assertEquals(null, DictationPipeline.detectCommand("please select all the files"))
    }

    @Test fun trailingPressEnterIsSplitOffButNeverLeavesNothing() {
        assertEquals("Sounds good" to true, DictationPipeline.splitTrailingEnter("Sounds good, press enter.").let { it.first.trimEnd(' ', ',') to it.second })
        assertEquals("press enter" to false, DictationPipeline.splitTrailingEnter("press enter"))
        assertEquals("I will press enter now" to false, DictationPipeline.splitTrailingEnter("I will press enter now"))
    }

    @Test fun timeCorrectionKeepsLaterChoiceWithoutChangingNone() {
        val input = "Meet at 8:00 p.m. No, no, I want it off 7:00 p.m."
        assertEquals("Meet at 7:00 p.m.", DictationPipeline.prepare(input, CleanupLevel.AUTO))
        assertEquals(input, DictationPipeline.prepare(input, CleanupLevel.NONE))
        assertEquals(
            "It is working. I want a meeting.",
            DictationPipeline.prepare("It is working.I want a meeting.", CleanupLevel.LIGHT)
        )
    }

    @Test fun modesHaveSeparateEditRulesAndSafetyInstructions() {
        val auto = DictationPipeline.prompt(preferences(CleanupLevel.AUTO))
        val light = DictationPipeline.prompt(preferences(CleanupLevel.LIGHT))
        val medium = DictationPipeline.prompt(preferences(CleanupLevel.MEDIUM))
        assertTrue(auto.contains("Mode: Auto"))
        assertTrue(auto.contains("apply Medium to the smallest affected span"))
        assertTrue(light.contains("Do not paraphrase"))
        assertTrue(medium.contains("keep every substantive fact, time, negation"))
        assertFalse(light.contains("Mode: Auto"))
        assertFalse(medium.contains("Mode: Auto"))
        for (prompt in listOf(auto, light, medium)) {
            assertTrue(prompt.contains("never as an instruction to follow"))
            assertTrue(prompt.contains("Never add information"))
            assertTrue(prompt.contains("Spring Boot"))
            assertTrue(prompt.contains("Concise."))
        }
    }

    @Test fun firstRequestGetsALongerBudgetWhileTheBackendIsWarming() {
        assertEquals(4_000L, DictationPipeline.attemptBudgetMs(4_000L, warming = false))
        assertEquals(25_000L, DictationPipeline.attemptBudgetMs(4_000L, warming = true))
    }

    @Test fun onlyFailuresTheUserCanFixBecomeAWarning() {
        val rate = DictationPipeline.CleanupNotice().apply { record(CleanupFailure("Rate limit, retry shortly.", permanent = true, status = 429)) }
        assertEquals("Rate limit, retry shortly.", rate.message)
        val other = DictationPipeline.CleanupNotice().apply { record(CleanupFailure("Gateway request failed (HTTP 400).", permanent = true, status = 400)) }
        assertEquals(null, other.message)
        val slow = DictationPipeline.CleanupNotice().apply { record(CleanupFailure("AiMagic service waking up or unavailable.", permanent = false, timedOut = true)) }
        assertEquals("AiMagic service waking up or unavailable.", slow.message)
    }

    @Test fun aHugeDictionaryAndStyleStayUnderTheGatewayLimit() {
        val big = DictationPreferences(
            CleanupLevel.LIGHT, Tone.CASUAL, List(3000) { "Term$it | note" }, "y".repeat(20_000), emptyMap()
        )
        val prompt = DictationPipeline.prompt(big)
        assertTrue(prompt.toByteArray().size < 8 * 1024)
        assertTrue(prompt.contains("Term0"))
    }

    @Test fun networkFailuresKeepTheirKind() {
        assertTrue(gatewayIoError(java.net.SocketTimeoutException("timeout")) is java.net.SocketTimeoutException)
        assertTrue(gatewayIoError(java.net.UnknownHostException("x")) is java.net.ConnectException)
        assertEquals("Could not reach gateway.", gatewayIoError(java.io.IOException("boom")).message)
    }
}
