package id.rovadap.core.audio.pipeline

import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import id.rovadap.core.model.DspConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class AudiophileAudioSinkTest {

    private class FakeAudioSink : AudioSink {
        var playing = false
        var ended = false
        var pending = false
        var lastHandledBytes = 0

        override fun setListener(listener: AudioSink.Listener) {}
        override fun supportsFormat(format: Format): Boolean = true
        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = 0L
        override fun configure(format: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {}
        override fun play() { playing = true }
        override fun handleDiscontinuity() {}
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            lastHandledBytes = buffer.remaining()
            buffer.position(buffer.limit())
            return true
        }
        override fun playToEndOfStream() {
            ended = true
            pending = false
        }
        override fun isEnded(): Boolean = ended
        override fun hasPendingData(): Boolean = pending
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {}
        override fun getSkipSilenceEnabled(): Boolean = false
        override fun setAudioAttributes(audioAttributes: AudioAttributes) {}
        override fun getAudioAttributes(): AudioAttributes = AudioAttributes.DEFAULT
        override fun setAudioSessionId(audioSessionId: Int) {}
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) {}
        override fun setVolume(volume: Float) {}
        override fun pause() { playing = false }
        override fun flush() { pending = false }
        override fun reset() {
            playing = false
            ended = false
            pending = false
        }
        override fun enableTunnelingV21() {}
        override fun disableTunneling() {}
    }

    @Test
    fun track1Eof_thenTrack2Start_withoutExtraPlay_keepsDelegatePlayingAndFlowsBuffer() {
        val processor = AudiophileFloatAudioProcessor()
        processor.updateDspConfig(DspConfig(bypass = true))
        val delegate = FakeAudioSink()
        val sink = AudiophileAudioSink(
            context = null,
            delegate = delegate,
            processor = processor,
            isDirectPcmPreferred = { false }
        )

        val track1 = Format.Builder()
            .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_RAW)
            .setSampleRate(48000)
            .setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
        sink.configure(track1, Format.NO_VALUE, null)
        sink.play()
        assertTrue(delegate.playing)

        val input1 = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        input1.putShort(1000)
        input1.putShort(-1000)
        input1.flip()
        assertTrue(sink.handleBuffer(input1, 0L, 1))

        sink.playToEndOfStream()
        assertTrue(sink.isEnded())

        val track2 = Format.Builder()
            .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_RAW)
            .setSampleRate(44100)
            .setChannelCount(2)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
        sink.configure(track2, Format.NO_VALUE, null)

        val input2 = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        input2.putShort(2000)
        input2.putShort(-2000)
        input2.flip()
        assertTrue(sink.handleBuffer(input2, 0L, 1))

        assertTrue("delegate must stay playing after track transition", delegate.playing)
        assertTrue("track 2 buffer must flow to delegate", delegate.lastHandledBytes > 0)
        assertFalse("processor must not hold ended state", processor.isEnded)
    }
}
