package app.livelingo.app

import java.nio.ByteBuffer
import kotlin.test.*

class AndroidFrameTextTest {
    @Test fun paddedPlanesArePackedInUnmirroredNv21OrderWithoutTouchingSourcePositions() {
        val y = ByteBuffer.allocateDirect(22).apply {
            put(byteArrayOf(1,2,3,4,99,99,5,6,7,8,99,99,9,10,11,12,99,99,13,14,15,16))
            rewind()
        }
        val u = ByteBuffer.wrap(byteArrayOf(21,22,99,23,24))
        val v = ByteBuffer.wrap(byteArrayOf(31,32,99,99,33,34))
        val frame = packFrameNv21(4, 4, y, 6, u, 3, v, 4)
        assertContentEquals(byteArrayOf(1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,
            31,21,32,22,33,23,34,24), frame)
        assertTrue(listOf(y, u, v).all { it.position() == 0 })
    }

    @Test fun portraitPlaneUsesIndependentWidthAndHeightAndOwnsTheCopy() {
        val y = ByteBuffer.wrap(byteArrayOf(1,2,3,4,5,6,7,8))
        val u = ByteBuffer.wrap(byteArrayOf(21,22))
        val v = ByteBuffer.wrap(byteArrayOf(31,32))
        val frame = packFrameNv21(2, 4, y, 2, u, 1, v, 1)
        y.put(0, 0.toByte())
        assertContentEquals(byteArrayOf(1,2,3,4,5,6,7,8,31,21,32,22), frame)
    }

    @Test fun invalidPlaneSizesCannotProduceIncorrectText() {
        val plane = ByteBuffer.allocate(16)
        assertFailsWith<IllegalArgumentException> { packFrameNv21(3, 4, plane, 4, plane, 2, plane, 2) }
        assertFailsWith<IllegalArgumentException> { packFrameNv21(4, 4, plane, 3, plane, 2, plane, 2) }
        assertFailsWith<IllegalArgumentException> { packFrameNv21(4, 4, plane, 4, plane, 2, ByteBuffer.allocate(3), 2) }
    }
}
