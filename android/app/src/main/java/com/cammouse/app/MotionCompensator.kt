package com.cammouse.app

/**
 * Clean seam for v2 IMU fusion (gyro rotation compensation and accelerometer flick bridging).
 * v1 uses [NoOpMotionCompensator] while M0/M1 optical tracking numbers are verified.
 */
data class MotionSample(
    val dx: Float,
    val dy: Float,
    val confidence: Float,
    val timestampNs: Long,
)

interface MotionCompensator {
    fun compensate(sample: MotionSample): MotionSample
    fun reset() {}
}

class NoOpMotionCompensator : MotionCompensator {
    override fun compensate(sample: MotionSample): MotionSample = sample
}
