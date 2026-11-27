package io.rebble.libpebblecommon.services

import TestPebbleProtocolHandler
import io.rebble.libpebblecommon.connection.endpointmanager.audio.dictationServiceRetry
import io.rebble.libpebblecommon.packets.Result
import io.rebble.libpebblecommon.packets.ServiceRetryMessage
import io.rebble.libpebblecommon.packets.SessionSetupCommand
import io.rebble.libpebblecommon.packets.SessionSetupResult
import io.rebble.libpebblecommon.packets.SessionType
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.voice.DictationServiceRetry
import io.rebble.libpebblecommon.voice.TranscriptionProvider
import io.rebble.libpebblecommon.voice.TranscriptionResult
import io.rebble.libpebblecommon.voice.VoiceEncoderInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** stoandl: the dictation service retry of PebbleOS 4.47 and session types this library can't serve. */
class VoiceServiceRetryTest {
    private fun setup(type: UByte, sessionId: UShort, flags: UInt = 0u) = SessionSetupCommand().apply {
        command.set(0x01u)
        this.flags.set(flags)
        sessionType.set(type)
        this.sessionId.set(sessionId)
    }

    @Test
    fun serviceRetryMessageLayout() {
        val packet = ServiceRetryMessage(0x1234u, 1u)
        // command, flags (LE), audio endpoint session id (LE), service (1: offline)
        assertEquals(
            listOf<UByte>(0x04u, 0x00u, 0x00u, 0x00u, 0x00u, 0x34u, 0x12u, 0x01u),
            packet.serialize().toList().takeLast(8),
        )
        assertEquals(12, packet.serialize().size)
    }

    @Test
    fun setupFlagsBitOneMeansTheWatchAcceptsARetry() = runTest {
        val handler = TestPebbleProtocolHandler {}
        val service = VoiceService(handler)
        val requests = mutableListOf<VoiceService.SessionSetupRequest>()
        backgroundScope.launch { service.sessionSetupRequests.collect { requests += it } }
        runCurrent()

        handler.receivePacket(setup(0x01u, 7u, flags = 0x2u))
        handler.receivePacket(setup(0x01u, 8u, flags = 0x1u))
        runCurrent()

        assertEquals(listOf(true, false), requests.map { it.serviceRetry })
        assertEquals(listOf(7, 8), requests.map { it.sessionId })
    }

    @Test
    fun anUnknownSessionTypeIsRefusedAndLaterSessionsStillWork() = runTest {
        val sent = mutableListOf<PebblePacket>()
        val handler = TestPebbleProtocolHandler { sent += it }
        val service = VoiceService(handler)
        val requests = mutableListOf<VoiceService.SessionSetupRequest>()
        backgroundScope.launch { service.sessionSetupRequests.collect { requests += it } }
        runCurrent()

        // 0x03 is NLP, sent by the watch's Reminders app.
        handler.receivePacket(setup(0x03u, 5u, flags = 0x1u))
        runCurrent()
        assertTrue(requests.isEmpty())
        val refusal = assertIs<SessionSetupResult>(sent.single())
        assertEquals(0x03u.toUByte(), refusal.sessionType.get())
        assertEquals(Result.FailDisabled.value, refusal.result.get())
        assertEquals(1u, refusal.flags.get(), "app-initiated, as asked")

        handler.receivePacket(setup(0x01u, 6u))
        runCurrent()
        assertEquals(listOf(SessionType.Dictation), requests.map { it.sessionType })
        assertEquals(1, sent.size)
    }

    /** Records the retry element it was called with, and announces through it. */
    private class FakeProvider : TranscriptionProvider {
        var retry: DictationServiceRetry? = null
        override suspend fun transcribe(
            encoderInfo: VoiceEncoderInfo,
            audioFrames: Flow<UByteArray>,
            isNotificationReply: Boolean,
        ): TranscriptionResult {
            retry = currentCoroutineContext()[DictationServiceRetry]
            retry?.announce(offline = true)
            return TranscriptionResult.Success(emptyList())
        }
        override suspend fun canServeSession() = true
    }

    private suspend fun transcribeWith(request: VoiceService.SessionSetupRequest, service: VoiceService): FakeProvider {
        val provider = FakeProvider()
        val speex = VoiceEncoderInfo.Speex(16_000, "1.2", 12_800, 4, 320)
        withContext(dictationServiceRetry(request, service)) { provider.transcribe(speex, emptyFlow(), false) }
        return provider
    }

    @Test
    fun theRetryElementIsThereOnlyForADictationThatAcceptsIt() = runTest {
        val sent = mutableListOf<PebblePacket>()
        val service = VoiceService(TestPebbleProtocolHandler { sent += it })
        fun request(type: SessionType, retry: Boolean) =
            VoiceService.SessionSetupRequest(Uuid.NIL, 0x0102, type, null, serviceRetry = retry)

        assertNotNull(transcribeWith(request(SessionType.Dictation, retry = true), service).retry)
        val announced = assertIs<ServiceRetryMessage>(sent.single())
        assertEquals(0x0102u.toUShort(), announced.sessionId.get())
        assertEquals(1u.toUByte(), announced.service.get())

        assertNull(transcribeWith(request(SessionType.Dictation, retry = false), service).retry)
        assertNull(transcribeWith(request(SessionType.Command, retry = true), service).retry)
        assertFalse(sent.size > 1)
    }
}
