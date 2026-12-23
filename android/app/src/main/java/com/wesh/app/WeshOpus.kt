package com.wesh.app

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import com.wesh.app.nexus.CallRules
import com.wesh.app.nexus.OpusAudio
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Opus voice for WESH calls, with the codecs Android ships (API 29+): about 2 KB/s instead of the
 * 32 KB/s of raw audio, which is what lets a call travel over Bluetooth. Nothing is stored.
 */
internal object WeshOpus {
    /** Whether this phone can encode, and decode, Opus. */
    val available: Boolean by lazy {
        Build.VERSION.SDK_INT >= 29 && runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, CallRules.SAMPLE_RATE, 1)
            list.findEncoderForFormat(format) != null && list.findDecoderForFormat(format.apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(OpusAudio.head()))
                setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).flip() as ByteBuffer)
                setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).flip() as ByteBuffer)
            }) != null
        }.getOrDefault(false)
    }

    /** Encodes 16 kHz mono PCM; [encode] takes any amount and returns the Opus frames ready. */
    class Encoder : AutoCloseable {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, CallRules.SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, CallRules.OPUS_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CallRules.FRAME_BYTES * 2)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        private val info = MediaCodec.BufferInfo()
        private var time = 0L

        fun encode(pcm: ByteArray): List<ByteArray> {
            val index = codec.dequeueInputBuffer(20_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)!!
                buffer.clear()
                buffer.put(pcm, 0, minOf(pcm.size, buffer.remaining()))
                codec.queueInputBuffer(index, 0, buffer.position(), time, 0)
                time += pcm.size / 2 * 1_000_000L / CallRules.SAMPLE_RATE
            }
            return drain(codec, info, 0).filter { (flags, _) -> flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 }
                .map { it.second }.filter { it.size in 1..CallRules.MAX_OPUS_FRAME }
        }

        override fun close() { runCatching { codec.stop() }; runCatching { codec.release() } }
    }

    /** Decodes Opus frames to 16 kHz mono PCM, whatever rate the phone's decoder gives out. */
    class Decoder : AutoCloseable {
        private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
            configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, CallRules.SAMPLE_RATE, 1).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(OpusAudio.head()))
                setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).flip() as ByteBuffer)
                setByteBuffer("csd-2", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000).flip() as ByteBuffer)
            }, null, null, 0)
            start()
        }
        private val info = MediaCodec.BufferInfo()
        private var rate = CallRules.SAMPLE_RATE
        private var channels = 1
        private var time = 0L

        fun decode(frame: ByteArray): ByteArray {
            val index = codec.dequeueInputBuffer(20_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)!!
                buffer.clear()
                buffer.put(frame)
                codec.queueInputBuffer(index, 0, frame.size, time, 0)
                time += CallRules.OPUS_FRAME_MS * 1000L
            }
            val out = java.io.ByteArrayOutputStream()
            drain(codec, info, 5_000) { format ->
                rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }.forEach { (_, pcm) -> out.write(pcm) }
            val pcm = if (channels == 2) mono(out.toByteArray()) else out.toByteArray()
            return OpusAudio.resample(pcm, rate, CallRules.SAMPLE_RATE)
        }

        override fun close() { runCatching { codec.stop() }; runCatching { codec.release() } }
    }

    private fun mono(stereo: ByteArray): ByteArray {
        val input = ByteBuffer.wrap(stereo).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteBuffer.allocate(stereo.size / 2).order(ByteOrder.LITTLE_ENDIAN)
        while (input.remaining() >= 4) out.putShort(((input.short + input.short) / 2).toShort())
        return out.array()
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, timeout: Long,
        onFormat: (MediaFormat) -> Unit = {}): List<Pair<Int, ByteArray>> {
        val out = mutableListOf<Pair<Int, ByteArray>>()
        var wait = timeout
        while (true) {
            val index = codec.dequeueOutputBuffer(info, wait)
            wait = 0
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(codec.outputFormat)
                index >= 0 -> {
                    val buffer = codec.getOutputBuffer(index)!!
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(bytes)
                    out += info.flags to bytes
                    codec.releaseOutputBuffer(index, false)
                }
                else -> return out
            }
        }
    }
}
