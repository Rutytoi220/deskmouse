package com.cammouse.app

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size

enum class CaptureModeKind {
    STANDARD,
    PHYSICAL_SUBCAM,
    ZOOM_RATIO,
    DIRECT_EXPERIMENTAL,
}

data class CaptureModeOption(
    val label: String,
    val openCameraId: String,
    val physicalCameraId: String?,
    val zoomRatio: Float?,
    val kind: CaptureModeKind,
    val effectiveInfo: RearCameraInfo,
)

data class YuvSizeOption(
    val size: Size,
    val minFrameDurationNs: Long,
) {
    fun label(): String = "${size.width}x${size.height}"
}

data class RearCameraInfo(
    val id: String,
    val sensorOrientationDeg: Int,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val minFocusDistance: Float,
    val isFixedFocus: Boolean,
    val hasOis: Boolean,
    val hasFlash: Boolean,
    val hardwareLevel: String,
    val isLogicalMultiCam: Boolean,
    val physicalCameraIds: Set<String>,
    val zoomRatioRange: Range<Float>?,
    val fpsRanges: List<Range<Int>>,
    val bestFpsRange: Range<Int>?,
    val exposureRangeNs: Range<Long>?,
    val isoRange: Range<Int>?,
    val hasNrOff: Boolean,
    val hasNrFast: Boolean,
    val hasEdgeOff: Boolean,
    val hasEdgeFast: Boolean,
    val hasAeOff: Boolean,
    val captureSize: Size,
    val availableYuvSizes: List<YuvSizeOption>,
    val minFrameDurationNs: Long,
    val hasHighSpeedYuv: Boolean,
    val physicalRequestKeys: Set<CaptureRequest.Key<*>>,
)

object CameraInfoHelper {
    private const val TAG = "CamMouse"

    fun probeAllAndBuildModes(manager: CameraManager): List<CaptureModeOption> {
        val publicIds = manager.cameraIdList.toList()
        Log.i(TAG, "Public cameraIdList=$publicIds")

        val infoById = linkedMapOf<String, RearCameraInfo>()
        val probeIds = (publicIds + listOf("2", "3", "4")).distinct()

        for (id in probeIds) {
            val isPublic = id in publicIds
            val c = try {
                manager.getCameraCharacteristics(id)
            } catch (e: Exception) {
                Log.w(TAG, "getCameraCharacteristics($id) [public=$isPublic] failed: ${e.javaClass.simpleName}: ${e.message}")
                continue
            }

            val facing = c.get(CameraCharacteristics.LENS_FACING)
            val facingStr = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXT"
                else -> "UNK($facing)"
            }

            val sensorOrient = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 99f
            val physSize = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val isFixedFocus = minFocus <= 0f
            val oisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hasOis = oisModes?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            val hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            val hwInt = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
            val hwStr = when (hwInt) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN($hwInt)"
            }

            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val isLogical = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val physIds = c.physicalCameraIds ?: emptySet()
            val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            } else {
                null
            }

            val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
            val bestFps = pickBestFpsRange(fpsRanges)
            val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)

            val nrModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
            val hasNrOff = nrModes.contains(CameraCharacteristics.NOISE_REDUCTION_MODE_OFF)
            val hasNrFast = nrModes.contains(CameraCharacteristics.NOISE_REDUCTION_MODE_FAST)

            val edgeModes = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
            val hasEdgeOff = edgeModes.contains(CameraCharacteristics.EDGE_MODE_OFF)
            val hasEdgeFast = edgeModes.contains(CameraCharacteristics.EDGE_MODE_FAST)

            val aeModes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: IntArray(0)
            val hasAeOff = aeModes.contains(CameraCharacteristics.CONTROL_AE_MODE_OFF)

            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()

            // Collect preferred selectable YUV sizes: 320x240, 640x480, and 1280x720 (if <= 34ms)
            val desiredTargets = listOf(Size(320, 240), Size(640, 480), Size(1280, 720))
            val selectableSizes = mutableListOf<YuvSizeOption>()
            for (target in desiredTargets) {
                val match = yuvSizes.firstOrNull { it.width == target.width && it.height == target.height } ?: continue
                val durNs = try {
                    map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, match) ?: 0L
                } catch (_: Exception) {
                    0L
                }
                if (target.width <= 640 || durNs in 0L..34_000_000L) {
                    selectableSizes.add(YuvSizeOption(match, durNs))
                }
            }
            if (selectableSizes.isEmpty() && yuvSizes.isNotEmpty()) {
                val fb = yuvSizes.minByOrNull { it.width * it.height }!!
                val durNs = try {
                    map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, fb) ?: 0L
                } catch (_: Exception) {
                    0L
                }
                selectableSizes.add(YuvSizeOption(fb, durNs))
            }

            var anyFast = false
            for (s in yuvSizes.filter { it.width <= 1920 && it.height <= 1080 }) {
                val durNs = try {
                    map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, s) ?: 0L
                } catch (_: Exception) {
                    0L
                }
                if (durNs in 1 until 33_333_333L) {
                    anyFast = true
                }
            }

            val defaultOpt = selectableSizes.firstOrNull { it.size.width == 640 && it.size.height == 480 }
                ?: selectableSizes.firstOrNull()
                ?: YuvSizeOption(Size(640, 480), 0L)

            val physReqKeys = c.availablePhysicalCameraRequestKeys?.toSet().orEmpty()

            Log.i(
                TAG,
                "Probe id=$id public=$isPublic facing=$facingStr sensorOrient=${sensorOrient}deg focal=${focal}mm " +
                    "minFocus=$minFocus fixedFocus=$isFixedFocus ois=$hasOis flash=$hasFlash hw=$hwStr " +
                    "logical=$isLogical physIds=$physIds zoomRange=$zoomRange " +
                    "isoRange=$isoRange expRange=$expRange bestFps=$bestFps " +
                    "yuvOptions=${selectableSizes.map { "${it.label()}(${it.minFrameDurationNs / 1_000_000f}ms)" }} " +
                    "defaultYuv=${defaultOpt.label()}"
            )

            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                infoById[id] = RearCameraInfo(
                    id = id,
                    sensorOrientationDeg = sensorOrient,
                    focalLengthMm = focal,
                    sensorWidthMm = physSize?.width ?: 0f,
                    sensorHeightMm = physSize?.height ?: 0f,
                    minFocusDistance = minFocus,
                    isFixedFocus = isFixedFocus,
                    hasOis = hasOis,
                    hasFlash = hasFlash,
                    hardwareLevel = hwStr,
                    isLogicalMultiCam = isLogical,
                    physicalCameraIds = physIds,
                    zoomRatioRange = zoomRange,
                    fpsRanges = fpsRanges,
                    bestFpsRange = bestFps,
                    exposureRangeNs = expRange,
                    isoRange = isoRange,
                    hasNrOff = hasNrOff,
                    hasNrFast = hasNrFast,
                    hasEdgeOff = hasEdgeOff,
                    hasEdgeFast = hasEdgeFast,
                    hasAeOff = hasAeOff,
                    captureSize = defaultOpt.size,
                    availableYuvSizes = selectableSizes,
                    minFrameDurationNs = defaultOpt.minFrameDurationNs,
                    hasHighSpeedYuv = anyFast,
                    physicalRequestKeys = physReqKeys,
                )
            }
        }

        val modes = mutableListOf<CaptureModeOption>()
        for ((id, info) in infoById) {
            if (id in publicIds) {
                val ff = if (info.isFixedFocus) "FF" else "AF"
                modes.add(
                    CaptureModeOption(
                        label = "Cam $id (${String.format("%.2f", info.focalLengthMm)}mm, $ff, std)",
                        openCameraId = id,
                        physicalCameraId = null,
                        zoomRatio = null,
                        kind = CaptureModeKind.STANDARD,
                        effectiveInfo = info,
                    )
                )

                for (pid in info.physicalCameraIds) {
                    val pInfo = infoById[pid] ?: info
                    val pff = if (pInfo.isFixedFocus) "FF" else "AF"
                    modes.add(
                        CaptureModeOption(
                            label = "Phys $pid via $id (${String.format("%.2f", pInfo.focalLengthMm)}mm, $pff)",
                            openCameraId = id,
                            physicalCameraId = pid,
                            zoomRatio = null,
                            kind = CaptureModeKind.PHYSICAL_SUBCAM,
                            effectiveInfo = pInfo,
                        )
                    )
                }

                val zr = info.zoomRatioRange
                if (zr != null && zr.lower < 0.99f) {
                    val z = zr.lower
                    modes.add(
                        CaptureModeOption(
                            label = "Cam $id Zoom ${String.format("%.2f", z)}x (UW)",
                            openCameraId = id,
                            physicalCameraId = null,
                            zoomRatio = z,
                            kind = CaptureModeKind.ZOOM_RATIO,
                            effectiveInfo = info,
                        )
                    )
                }
            }
        }

        if ("2" !in publicIds) {
            val baseInfo = infoById["2"] ?: infoById["0"]
            if (baseInfo != null) {
                modes.add(
                    CaptureModeOption(
                        label = "Direct openCamera(\"2\") [EXP]",
                        openCameraId = "2",
                        physicalCameraId = null,
                        zoomRatio = null,
                        kind = CaptureModeKind.DIRECT_EXPERIMENTAL,
                        effectiveInfo = baseInfo.copy(id = "2"),
                    )
                )
            }
        }

        return modes
    }

    private fun pickBestFpsRange(ranges: List<Range<Int>>): Range<Int>? {
        val upTo60 = ranges.filter { it.upper <= 60 }
        val candidates = if (upTo60.isNotEmpty()) upTo60 else ranges
        return candidates.maxWithOrNull(
            compareBy<Range<Int>> { it.upper }
                .thenBy { it.lower }
        )
    }
}
