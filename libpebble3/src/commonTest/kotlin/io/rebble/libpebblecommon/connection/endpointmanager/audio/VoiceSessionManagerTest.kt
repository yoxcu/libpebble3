package io.rebble.libpebblecommon.connection.endpointmanager.audio

import io.rebble.libpebblecommon.PacketPriority
import io.rebble.libpebblecommon.WatchConfig
import io.rebble.libpebblecommon.asFlow
import io.rebble.libpebblecommon.connection.CompanionApp
import io.rebble.libpebblecommon.connection.ConnectedPebble
import io.rebble.libpebblecommon.connection.PebbleProtocolHandler
import io.rebble.libpebblecommon.di.ConnectionCoroutineScope
import io.rebble.libpebblecommon.packets.DictationResult
import io.rebble.libpebblecommon.packets.Result
import io.rebble.libpebblecommon.packets.ServiceRetryMessage
import io.rebble.libpebblecommon.packets.SessionSetupCommand
import io.rebble.libpebblecommon.packets.SessionSetupResult
import io.rebble.libpebblecommon.packets.VoiceAttribute
import io.rebble.libpebblecommon.packets.VoiceAttributeType
import io.rebble.libpebblecommon.permissions.FakePermissionDao
import io.rebble.libpebblecommon.permissions.permissions
import io.rebble.libpebblecommon.protocolhelpers.PebblePacket
import io.rebble.libpebblecommon.services.AudioStreamService
import io.rebble.libpebblecommon.services.VoiceService
import io.rebble.libpebblecommon.voice.AudioFrameDecoder
import io.rebble.libpebblecommon.voice.DictationServiceRetry
import io.rebble.libpebblecommon.voice.TranscriptionProvider
import io.rebble.libpebblecommon.voice.TranscriptionResult
import io.rebble.libpebblecommon.voice.TranscriptionWord
import io.rebble.libpebblecommon.voice.VoiceEncoderInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * stoandl: [VoiceSessionManager] runs [TranscriptionProvider.transcribe] inside [dictationServiceRetry], so
 * an engine with a fallback (the daemon's FallbackStt) can tell a PebbleOS 4.47 watch that it retries. A
 * bump that rebases the manager and loses that wrapper keeps every other test green; this one fails.
 */
class VoiceSessionManagerTest {
    /** A watch link that keeps what it was sent and replays what the watch sent (its reader starts on IO). */
    private class Link : PebbleProtocolHandler {
        val fromWatch = MutableSharedFlow<PebblePacket>(replay = 8)
        override val inboundMessages: SharedFlow<PebblePacket> = fromWatch.asSharedFlow()
        override val rawInboundMessages: Flow<ByteArray> get() = TODO()
        val sent = MutableStateFlow(emptyList<PebblePacket>())
        override suspend fun send(message: PebblePacket, priority: PacketPriority) = sent.update { it + message }
        override suspend fun send(message: ByteArray, priority: PacketPriority) = TODO()
    }

    /** Records the retry element and what had been sent when it ran; announces through the element. */
    private class Provider(private val sent: StateFlow<List<PebblePacket>>) : TranscriptionProvider {
        var retry: DictationServiceRetry? = null
        var sentBefore: List<PebblePacket>? = null
        override suspend fun transcribe(
            encoderInfo: VoiceEncoderInfo,
            audioFrames: Flow<UByteArray>,
            isNotificationReply: Boolean,
        ): TranscriptionResult {
            sentBefore = sent.value
            retry = currentCoroutineContext()[DictationServiceRetry]
            retry?.announce(offline = true)
            return TranscriptionResult.Success(listOf(TranscriptionWord("hello", 1f)))
        }
        override suspend fun canServeSession() = true
    }

    private object NoCompanions : ConnectedPebble.CompanionAppControl {
        override val currentCompanionAppSessions = MutableStateFlow(emptyList<CompanionApp>())
    }

    private object NoDecoder : AudioFrameDecoder {
        override fun open(encoderInfo: VoiceEncoderInfo) = null
    }

    private fun UInt.le32() = ubyteArrayOf(toUByte(), (this shr 8).toUByte(), (this shr 16).toUByte(), (this shr 24).toUByte())
    private fun UShort.le16() = ubyteArrayOf(toUByte(), (toUInt() shr 8).toUByte())

    /** A dictation session setup from the watch, with its Speex encoder info, as it arrives on the link. */
    private fun dictationSetup(sessionId: UShort, flags: UInt): SessionSetupCommand {
        val speex = VoiceAttribute.SpeexEncoderInfo().apply {
            version.set("1.2rc1")
            sampleRate.set(16_000u)
            bitRate.set(12_800u)
            bitstreamVersion.set(4u)
            frameSize.set(320u)
        }
        val attribute = VoiceAttribute(VoiceAttributeType.SpeexEncoderInfo.value, speex)
        // command (session setup), flags, session type (dictation), session id, attribute count, attributes
        val content = ubyteArrayOf(0x01u) + flags.le32() + ubyteArrayOf(0x01u) + sessionId.le16() +
            ubyteArrayOf(1u) + attribute.toBytes()
        return SessionSetupCommand().also { PebblePacket.deserialize(content, it) }
    }

    /** Runs one dictation through a fresh manager; returns the provider and everything sent to the watch. */
    private suspend fun TestScope.dictate(sessionId: UShort, flags: UInt): Pair<Provider, List<PebblePacket>> {
        val link = Link()
        val provider = Provider(link.sent)
        VoiceSessionManager(
            voiceService = VoiceService(link),
            audioStreamService = AudioStreamService(link),
            watchScope = ConnectionCoroutineScope(backgroundScope.coroutineContext),
            transcriptionProvider = provider,
            companionAppLifecycleManager = NoCompanions,
            audioFrameDecoder = NoDecoder,
            permissions = permissions(FakePermissionDao()),
            watchConfig = WatchConfig().asFlow(),
        ).init()
        link.fromWatch.emit(dictationSetup(sessionId, flags))
        val sent = link.sent.first { packets -> packets.any { it is DictationResult } }
        return provider to sent
    }

    @Test
    fun aDictationThatAcceptsARetryTranscribesWithTheRetryElement() = runTest {
        val (provider, sent) = dictate(0x0102u, flags = 0x2u)

        assertNotNull(provider.retry, "transcribe ran without DictationServiceRetry")
        val accepted = assertIs<SessionSetupResult>(assertNotNull(provider.sentBefore).single())
        assertEquals(Result.Success.value, accepted.result.get())
        val retry = sent.filterIsInstance<ServiceRetryMessage>().single()
        assertEquals(0x0102u.toUShort(), retry.sessionId.get())
        assertEquals(1u.toUByte(), retry.service.get())
        assertTrue(sent.indexOf(retry) < sent.indexOfFirst { it is DictationResult }, "the retry must precede the result")
        assertEquals(Result.Success.value, sent.filterIsInstance<DictationResult>().single().result.get())
    }

    @Test
    fun aDictationWithoutTheRetryFlagTranscribesWithoutIt() = runTest {
        val (provider, sent) = dictate(0x0103u, flags = 0x0u)

        assertNull(provider.retry)
        assertTrue(sent.none { it is ServiceRetryMessage })
        assertEquals(Result.Success.value, sent.filterIsInstance<DictationResult>().single().result.get())
    }
}
