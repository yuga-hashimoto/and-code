package com.yugahashimoto.andcode.feature.androidcontrol.agentdisplay

import java.io.OutputStream

/** A frame over plain ARGB ints, row by row. Its "JPEG" is [encoded], or a failure when that is null. */
class FakeFrame(
    override val width: Int,
    override val height: Int,
    private val pixels: IntArray,
    private val encoded: String? = "jpeg",
    private val beforeWrite: () -> Unit = {},
) : CapturedFrame {
    var closed = false
        private set

    override fun argb(
        x: Int,
        y: Int,
    ): Int = pixels[y * width + x]

    override fun writeJpeg(output: OutputStream): Boolean {
        check(!closed) { "the frame was closed before it was written" }
        beforeWrite()
        encoded?.let { output.write(it.toByteArray()) }
        return encoded != null
    }

    override fun close() {
        closed = true
    }
}
