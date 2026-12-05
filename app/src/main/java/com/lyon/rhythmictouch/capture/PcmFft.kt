package com.lyon.rhythmictouch.capture

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal 16-bit stereo PCM → FFT converter used by the MediaProjection playback-capture
 * fallback.
 *
 * The output deliberately matches the byte layout of Android's
 * [`Visualizer.getFft()`]: `out[0]` is the DC component, `out[1]` the Nyquist component, then
 * `out[2k]` / `out[2k+1]` are the real / imaginary parts of bin `k` for `k in 1..N/2-1`.
 * This lets [com.lyon.rhythmictouch.systemui.BeatAnalyzer] consume the frames unchanged (it
 * reads `fft[k*2]` / `fft[k*2+1]` as a complex pair).
 */
object PcmFft {

    private const val FFT_SIZE = 1024

    fun compute(pcm: ByteArray, offset: Int = 0, size: Int = pcm.size): ByteArray? {
        return try {
            val usable = size and 0xFFFFFFFE.toInt() // even number of bytes
            if (usable < 4) return null

            val shortBuffer = ByteBuffer.wrap(pcm, offset, usable).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            // Playback capture is requested as stereo 16-bit; down-mix each frame to mono so a
            // tone in both channels does not alias against itself.
            val frames = shortBuffer.capacity() / 2
            if (frames < 2) return null

            val samples = FloatArray(FFT_SIZE)
            val count = minOf(FFT_SIZE, frames)
            for (i in 0 until count) {
                val left = shortBuffer.get(i * 2).toFloat()
                val right = shortBuffer.get(i * 2 + 1).toFloat()
                samples[i] = ((left + right) * 0.5f) / 32768f
            }

            val real = FloatArray(FFT_SIZE)
            val imag = FloatArray(FFT_SIZE)
            System.arraycopy(samples, 0, real, 0, FFT_SIZE)
            applyHanningWindow(real)
            fft(real, imag)

            val result = ByteArray(FFT_SIZE)
            result[0] = encode(magnitude(real[0], imag[0]))
            result[1] = encode(magnitude(real[FFT_SIZE / 2], imag[FFT_SIZE / 2]))
            for (k in 1 until FFT_SIZE / 2) {
                result[2 * k] = encode(magnitude(real[k], imag[k]))
                result[2 * k + 1] = 0
            }
            result
        } catch (_: Throwable) {
            null
        }
    }

    private fun magnitude(re: Float, im: Float): Float =
        kotlin.math.sqrt(re.toDouble() * re.toDouble() + im.toDouble() * im.toDouble()).toFloat()

    private fun encode(magnitude: Float): Byte {
        val normalized = (kotlin.math.log10(magnitude + 1.0f) * 50.0f).coerceIn(0.0f, 127.0f)
        return normalized.toInt().toByte()
    }

    private fun applyHanningWindow(data: FloatArray) {
        val denom = (data.size - 1).coerceAtLeast(1)
        for (i in data.indices) {
            val window = 0.5f * (1 - Math.cos(2 * Math.PI * i / denom)).toFloat()
            data[i] *= window
        }
    }

    private fun fft(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0

        for (i in 0 until n - 1) {
            if (i < j) {
                val tr = real[i]; val ti = imag[i]
                real[i] = real[j]; imag[i] = imag[j]
                real[j] = tr; imag[j] = ti
            }
            var k = n shr 1
            while (k <= j) {
                j -= k
                k = k shr 1
            }
            j += k
        }

        var len = 2
        while (len <= n) {
            val len2 = len shr 1
            val angle = (-2 * Math.PI / len).toFloat()
            val wReal = kotlin.math.cos(angle.toDouble()).toFloat()
            val wImag = kotlin.math.sin(angle.toDouble()).toFloat()

            var i = 0
            while (i < n) {
                var curReal = 1.0f
                var curImag = 0.0f
                for (k in 0 until len2) {
                    val tReal = curReal * real[i + k + len2] - curImag * imag[i + k + len2]
                    val tImag = curReal * imag[i + k + len2] + curImag * real[i + k + len2]

                    real[i + k + len2] = real[i + k] - tReal
                    imag[i + k + len2] = imag[i + k] - tImag
                    real[i + k] += tReal
                    imag[i + k] += tImag

                    val nextReal = curReal * wReal - curImag * wImag
                    curImag = curReal * wImag + curImag * wReal
                    curReal = nextReal
                }
                i += len
            }
            len = len shl 1
        }
    }
}
