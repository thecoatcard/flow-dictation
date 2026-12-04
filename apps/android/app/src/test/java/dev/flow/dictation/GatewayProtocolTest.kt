package dev.flow.dictation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GatewayProtocolTest {

    @Test fun audioEndCarriesTheCleanupInstructionOnlyWhenGiven() {
        assertEquals("""{"type":"audio_end"}""", GatewayProtocol.buildAudioEndFrame())
        assertEquals("""{"type":"audio_end"}""", GatewayProtocol.buildAudioEndFrame(""))
        val instruction = "Say \"hi\"\nplease"
        val frame = SimpleJson.parseObject(GatewayProtocol.buildAudioEndFrame(instruction))!!
        assertEquals("audio_end", frame["type"])
        assertEquals(instruction, (frame["cleanup"] as Map<*, *>)["system"])
    }

    @Test fun readsTheCleanupAbilityAndTheCleanedText() {
        val ready = GatewayProtocol.parseServerFrame(
            """{"type":"ready","session_id":"s","limits":{},"features":["cleanup"]}"""
        ) as LiveServerFrame.Ready
        assertEquals(setOf("cleanup"), ready.features)
        val plain = GatewayProtocol.parseServerFrame("""{"type":"ready","session_id":"s","limits":{}}""") as LiveServerFrame.Ready
        assertTrue(plain.features.isEmpty())
        assertEquals(LiveServerFrame.CleanupStarted, GatewayProtocol.parseServerFrame("""{"type":"cleanup_started"}"""))
        assertEquals(
            LiveServerFrame.Cleaned("um hi", "Hi."),
            GatewayProtocol.parseServerFrame("""{"type":"cleaned","source":"um hi","text":"Hi."}""")
        )
        assertEquals(
            LiveServerFrame.Cleaned("um hi", null),
            GatewayProtocol.parseServerFrame("""{"type":"cleaned","source":"um hi","text":null}""")
        )
    }

    @Test fun editorReadsScopedStateAfterAcceptedRequest() = kotlinx.coroutines.runBlocking {
        val id = java.util.UUID.randomUUID().toString()
        okhttp3.mockwebserver.MockWebServer().use { server ->
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(202)
                .setBody("""{"request_id":"$id","state":"RESERVED"}"""))
            server.enqueue(okhttp3.mockwebserver.MockResponse()
                .setBody("""{"request_id":"$id","state":"SUCCEEDED"}"""))
            server.start(java.net.InetAddress.getLoopbackAddress(), 0)
            val credentials = GatewayCredentials(server.url("/").toString(), "test-token", "test-inst")
            val error = runCatching { GeminiEditor(credentials).edit("Clean up", "test") }.exceptionOrNull()
            assertTrue(error is CleanupFailure && error.permanent && error.outcomeUnknown)
            assertTrue(error?.message.orEmpty().contains("SUCCEEDED"))
            assertEquals(2, server.requestCount)
            val generate = server.takeRequest()
            assertEquals("POST", generate.method)
            assertEquals("/v1/ai/generate", generate.path)
            val lookup = server.takeRequest()
            assertEquals("GET", lookup.method)
            assertEquals("/v1/ai/requests/$id", lookup.path)
            assertEquals("Bearer test-token", lookup.getHeader("Authorization"))
        }
    }

    @Test fun stateOnlyResponsesCannotBeRetriedAsFreshGeneration() {
        assertTrue(GatewayProtocol.requestWithoutText(202, """{"state":"RESERVED"}"""))
        assertTrue(GatewayProtocol.requestWithoutText(200, """{"state":"SUCCEEDED"}"""))
        assertTrue(GatewayProtocol.requestWithoutText(409, """{"code":"OUTCOME_UNKNOWN"}"""))
        assertFalse(GatewayProtocol.requestWithoutText(200, """{"text":"ready"}"""))
        assertFalse(GatewayProtocol.requestWithoutText(409, """{"code":"CONFLICT"}"""))
    }

    @Test fun discoveryRequiresBothEnabledOperationAndSupportedModel() {
        val raw = """{"operations":[
            {"operation":"dictation_cleanup","models":["text_fast"],"enabled":true},
            {"operation":"dictation_live","models":["text_fast"],"enabled":true},
            {"operation":"dictation_ask","models":["text_fast"],"enabled":false}]}"""
        assertEquals(setOf("dictation_cleanup"), GatewayProtocol.availableOperations(raw))
    }

    @Test fun buildsGenerateRequestBodiesForAllDictationOperations() {
        val cleanup = GatewayProtocol.buildGenerateBody(
            operation = GatewayProtocol.OPERATION_CLEANUP,
            text = "<transcript>\nhello \"world\"\n</transcript>",
            systemInstruction = "Edit transcript.\\nKeep meaning.",
            tools = emptyList(),
        )
        val cleanupObj = SimpleJson.parseObject(cleanup)
        assertNotNull(cleanupObj)
        assertEquals("dictation_cleanup", cleanupObj!!["operation"])
        assertEquals("text_fast", cleanupObj["model"])
        assertEquals(emptyList<Any?>(), cleanupObj["tools"])
        @Suppress("UNCHECKED_CAST")
        val input = cleanupObj["input"] as Map<String, Any?>
        assertEquals("<transcript>\nhello \"world\"\n</transcript>", input["text"])
        assertEquals("Edit transcript.\\nKeep meaning.", input["systemInstruction"])

        val ask = GatewayProtocol.buildGenerateBody(
            operation = GatewayProtocol.OPERATION_ASK,
            text = "What is the weather?",
            systemInstruction = "Answer briefly.",
            tools = listOf(GatewayProtocol.TOOL_GOOGLE_SEARCH),
        )
        val askObj = SimpleJson.parseObject(ask)!!
        assertEquals("dictation_ask", askObj["operation"])
        assertEquals(listOf("google_search"), askObj["tools"])

        val command = GatewayProtocol.buildGenerateBody(
            operation = GatewayProtocol.OPERATION_COMMAND,
            text = "<selection>\nhi\n</selection>\n<instruction>\nshorten\n</instruction>",
            systemInstruction = "Rewrite selection.",
            tools = emptyList(),
        )
        val commandObj = SimpleJson.parseObject(command)!!
        assertEquals("dictation_command", commandObj["operation"])
        assertEquals(emptyList<Any?>(), commandObj["tools"])
    }

    @Test fun buildsLiveSessionBodyAndClientFrames() {
        val sessionBody = SimpleJson.parseObject(GatewayProtocol.buildLiveSessionBody())!!
        assertEquals("dictation_live", sessionBody["operation"])
        assertEquals("live_stt", sessionBody["model"])
        assertEquals(emptyList<Any?>(), sessionBody["tools"])

        val hello = SimpleJson.parseObject(GatewayProtocol.buildHelloFrame("sess-123", "inst-456"))!!
        assertEquals("hello", hello["type"])
        assertEquals("sess-123", hello["session_id"])
        assertEquals("inst-456", hello["installation_id"])

        val audioEnd = SimpleJson.parseObject(GatewayProtocol.buildAudioEndFrame())!!
        assertEquals("audio_end", audioEnd["type"])

        val reauth = SimpleJson.parseObject(GatewayProtocol.buildReauthFrame("fresh-jwt-token"))!!
        assertEquals("reauth", reauth["type"])
        assertEquals("fresh-jwt-token", reauth["access_token"])

        val close = SimpleJson.parseObject(GatewayProtocol.buildCloseFrame())!!
        assertEquals("close", close["type"])
    }

    @Test fun formatsWebSocketProtocolAndAuthHeadersWithoutQueryParams() {
        assertEquals(
            "aimagic-live.v1, ticket.opaque_ticket_123",
            GatewayProtocol.webSocketProtocolHeader("opaque_ticket_123"),
        )
        assertEquals(
            "Bearer token-abc",
            GatewayProtocol.bearerHeader("  token-abc  "),
        )
        assertEquals(
            "wss://api.aimagic.app/v1/ai/live/connect",
            GatewayProtocol.wsConnectUrl("https://api.aimagic.app/", "/v1/ai/live/connect"),
        )
        assertEquals(
            "ws://127.0.0.1:3000/v1/ai/live/connect",
            GatewayProtocol.wsConnectUrl("http://127.0.0.1:3000", "/v1/ai/live/connect"),
        )
        assertEquals(
            "https://api.aimagic.app/v1/ai/generate",
            GatewayProtocol.httpUrl("https://api.aimagic.app/", GatewayProtocol.GENERATE_PATH),
        )
        assertEquals(
            "https://api.aimagic.app/v1/ai/live/sessions/01234567-89ab-cdef-0123-456789abcdef",
            GatewayProtocol.liveSessionUrl(
                "https://api.aimagic.app/",
                "01234567-89ab-cdef-0123-456789abcdef",
            ),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsQueryParametersInBaseUrl() {
        GatewayProtocol.wsConnectUrl("https://api.aimagic.app?key=secret", "/v1/ai/live/connect")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsQueryParametersInConnectPath() {
        GatewayProtocol.wsConnectUrl("https://api.aimagic.app", "/v1/ai/live/connect?ticket=abc")
    }

    @Test fun parsesGenerateStatusAndLiveSessionResponses() {
        val gen = GatewayProtocol.parseGenerateResponse(
            """{"request_id":"req-1","model_used":"text_fast","text":"Cleaned text."}"""
        )
        assertEquals("req-1", gen.requestId)
        assertEquals("text_fast", gen.modelUsed)
        assertEquals("Cleaned text.", gen.text)

        val status = GatewayProtocol.parseStatusResponse("""{"status":"available"}""")
        assertEquals("available", status.status)
        assertNull(status.message)

        val ticket = GatewayProtocol.parseLiveSessionTicket(
            """{
                "session_id":"sess-9",
                "ticket":"tkt-abc",
                "connect_path":"/v1/ai/live/connect",
                "subprotocol":"aimagic-live.v1",
                "limits":{"max_session_ms":600000,"max_audio_frame_bytes":32768,"max_message_bytes":262144,"max_frames_per_second":100}
            }"""
        )
        assertEquals("sess-9", ticket.sessionId)
        assertEquals("tkt-abc", ticket.ticket)
        assertEquals("/v1/ai/live/connect", ticket.connectPath)
        assertEquals("aimagic-live.v1", ticket.subprotocol)
        assertEquals(32_768, ticket.limits.maxAudioFrameBytes)
        assertEquals(600_000L, ticket.limits.maxSessionMs)
    }

    @Test fun parsesAllAimagicLiveServerFrames() {
        val ready = GatewayProtocol.parseServerFrame(
            """{"type":"ready","session_id":"sess-9","expires_at":"2026-12-01T00:10:00Z","auth_expires_at":"2026-12-01T00:05:00Z","limits":{"max_audio_frame_bytes":16384}}"""
        ) as LiveServerFrame.Ready
        assertEquals("sess-9", ready.sessionId)
        assertEquals(16_384, ready.limits.maxAudioFrameBytes)

        val partial = GatewayProtocol.parseServerFrame(
            """{"type":"transcript","role":"input","text":"hello wo","final":false}"""
        ) as LiveServerFrame.Transcript
        assertEquals("input", partial.role)
        assertEquals("hello wo", partial.text)
        assertFalse(partial.final)

        val finalTranscript = GatewayProtocol.parseServerFrame(
            """{"type":"transcript","role":"input","text":"hello world","final":true}"""
        ) as LiveServerFrame.Transcript
        assertEquals("input", finalTranscript.role)
        assertEquals("hello world", finalTranscript.text)
        assertTrue(finalTranscript.final)

        val textFrame = GatewayProtocol.parseServerFrame("""{"type":"text","text":"hi"}""") as LiveServerFrame.Text
        assertEquals("hi", textFrame.text)

        assertEquals(LiveServerFrame.TurnComplete, GatewayProtocol.parseServerFrame("""{"type":"turn_complete"}"""))

        val authExpiring = GatewayProtocol.parseServerFrame(
            """{"type":"auth_expiring","expires_at":"2026-12-01T00:05:00Z","grace_ms":10000}"""
        ) as LiveServerFrame.AuthExpiring
        assertEquals(10_000L, authExpiring.graceMs)

        val warning = GatewayProtocol.parseServerFrame("""{"type":"warning","code":"DRAINING"}""") as LiveServerFrame.Warning
        assertEquals("DRAINING", warning.code)

        val closing = GatewayProtocol.parseServerFrame(
            """{"type":"closing","code":"TOKEN_EXPIRED","message":"Token expired","close_code":4401}"""
        ) as LiveServerFrame.Closing
        assertEquals("TOKEN_EXPIRED", closing.code)
        assertEquals("Token expired", closing.message)
        assertEquals(4401, closing.closeCode)

        val pong = GatewayProtocol.parseServerFrame("""{"type":"pong","id":"p1"}""") as LiveServerFrame.Pong
        assertEquals("p1", pong.id)

        assertNull(GatewayProtocol.parseServerFrame("not-json"))
    }

    @Test fun mainSourcesContainNoDirectGeminiUrlsOrKeyQueryParams() {
        val candidates = listOf(
            File("src/main/java/dev/flow/dictation"),
            File("app/src/main/java/dev/flow/dictation"),
        )
        val sourceDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate Android main source directory from ${File(".").absolutePath}")
        val files = sourceDir.listFiles { f -> f.extension == "kt" }?.toList().orEmpty()
        assertTrue("Expected Kotlin source files", files.isNotEmpty())
        for (file in files) {
            val content = file.readText()
            assertFalse("${file.name} must not reference generativelanguage.googleapis.com", content.contains("generativelanguage.googleapis.com"))
            assertFalse("${file.name} must not pass API keys via ?key=", content.contains("?key="))
            assertFalse("${file.name} must not send x-goog-api-key", content.contains("x-goog-api-key"))
        }
    }

    @Test fun leavesOutABlankSystemInstruction() {
        val body = GatewayProtocol.buildGenerateBody(
            operation = GatewayProtocol.OPERATION_CLEANUP,
            text = "hi",
            systemInstruction = "  ",
        )
        @Suppress("UNCHECKED_CAST")
        val input = SimpleJson.parseObject(body)!!["input"] as Map<String, Any?>
        assertFalse(input.containsKey("systemInstruction"))
        assertEquals("hi", input["text"])
    }

    @Test fun buildsTheSpeakBodyAndReadsTheClip() {
        val body = SimpleJson.parseObject(GatewayProtocol.buildSpeakBody("Say \"hi\""))!!
        assertEquals("dictation_speak", body["operation"])
        assertEquals("tts_default", body["model"])
        assertEquals("Say \"hi\"", (body["input"] as Map<*, *>)["text"])
        val clip = GatewayProtocol.parseSpeakResponse("""{"audio":"UklGRg==","mime_type":"audio/wav"}""")
        assertEquals("RIFF", String(clip))
    }
}
