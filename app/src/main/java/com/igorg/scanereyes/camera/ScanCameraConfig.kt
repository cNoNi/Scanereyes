package com.igorg.scanereyes.camera

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.util.Log
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview

/**
 * Konfiguracja aparatu pod fotogrametrię (Agisoft Metashape).
 *
 * Założenia:
 * - geometria optyki ma być identyczna na wszystkich zdjęciach sesji
 *   (stała ostrość, brak OIS, brak programowej korekcji dystorsji — Metashape
 *   sam kalibruje obiektyw),
 * - telefon ma jak najmniej "upiększać" obraz (bez wyostrzania, minimalne
 *   odszumianie), bo artefakty przetwarzania psują dopasowanie punktów,
 * - jasność i kolory mają być stałe między ujęciami (blokada AE/AWB).
 */
@OptIn(ExperimentalCamera2Interop::class)
object ScanCameraConfig {

    private const val TAG = "ScanCameraConfig"

    /** Maksymalny czas naświetlania po blokadzie — telefon stoi na statywie. */
    private const val MAX_LOCKED_EXPOSURE_NS = 100_000_000L // 1/10 s

    data class Capabilities(
        val oisOff: Boolean,
        val edgeOff: Boolean,
        val noiseReductionMode: Int?,
        val distortionOff: Boolean,
        val manualSensor: Boolean,
        val manualFocus: Boolean,
        val exposureRange: Range<Long>?,
        val isoRange: Range<Int>?,
    )

    /** Ustawienia zamrożone na czas sesji skanowania. */
    data class LockedSettings(
        val exposureTimeNs: Long?,
        val iso: Int?,
        val focusDistance: Float?,
    ) {
        fun describe(): String = buildList {
            if (iso != null) add("ISO $iso")
            if (exposureTimeNs != null) add(formatExposure(exposureTimeNs))
            if (focusDistance != null) {
                add(
                    if (focusDistance > 0f) "ostrość %.2f m".format(1f / focusDistance)
                    else "ostrość ∞"
                )
            }
        }.joinToString(", ")
    }

    /** Ostatnie parametry raportowane przez aparat (z klatek podglądu). */
    class CaptureStats : CameraCaptureSession.CaptureCallback() {
        @Volatile var exposureTimeNs: Long? = null
        @Volatile var iso: Int? = null
        @Volatile var focusDistance: Float? = null

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)?.let { exposureTimeNs = it }
            result.get(TotalCaptureResult.SENSOR_SENSITIVITY)?.let { iso = it }
            result.get(TotalCaptureResult.LENS_FOCUS_DISTANCE)?.let { focusDistance = it }
        }
    }

    fun capabilities(info: CameraInfo): Capabilities {
        val c = Camera2CameraInfo.from(info)

        val ois = c.getCameraCharacteristic(
            CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
        )
        val edge = c.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val nr = c.getCameraCharacteristic(
            CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
        )
        val distortion = c.getCameraCharacteristic(
            CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES
        )
        val caps = c.getCameraCharacteristic(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
        )
        val afModes = c.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        val minFocus = c.getCameraCharacteristic(
            CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
        ) ?: 0f

        val manualSensor = caps?.contains(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        ) == true

        // Preferujemy MINIMAL (zaprojektowany dokładnie pod taki przypadek), potem OFF.
        val nrMode = when {
            nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL) == true ->
                CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL
            nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true ->
                CameraMetadata.NOISE_REDUCTION_MODE_OFF
            else -> null
        }

        return Capabilities(
            oisOff = ois?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true,
            edgeOff = edge?.contains(CameraMetadata.EDGE_MODE_OFF) == true,
            noiseReductionMode = nrMode,
            distortionOff = distortion?.contains(CameraMetadata.DISTORTION_CORRECTION_MODE_OFF) == true,
            manualSensor = manualSensor,
            manualFocus = manualSensor && minFocus > 0f &&
                afModes?.contains(CameraMetadata.CONTROL_AF_MODE_OFF) == true,
            exposureRange = c.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
            ),
            isoRange = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
        ).also { Log.i(TAG, "Możliwości aparatu: $it") }
    }

    /** Opcje wspólne dla podglądu i zdjęć — muszą być spójne, by kadr podglądu = kadr zdjęcia. */
    private fun <T> Camera2Interop.Extender<T>.applyGeometryOptions(caps: Capabilities) {
        if (caps.oisOff) {
            setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        setCaptureRequestOption(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )
        if (caps.distortionOff) {
            setCaptureRequestOption(
                CaptureRequest.DISTORTION_CORRECTION_MODE,
                CameraMetadata.DISTORTION_CORRECTION_MODE_OFF
            )
        }
    }

    fun configurePreview(builder: Preview.Builder, caps: Capabilities, stats: CaptureStats) {
        Camera2Interop.Extender(builder).apply {
            applyGeometryOptions(caps)
            setSessionCaptureCallback(stats)
        }
    }

    fun configureCapture(builder: ImageCapture.Builder, caps: Capabilities) {
        Camera2Interop.Extender(builder).apply {
            applyGeometryOptions(caps)
            if (caps.edgeOff) {
                setCaptureRequestOption(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            }
            caps.noiseReductionMode?.let {
                setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it)
            }
            // ZSL bierze klatkę z bufora (sprzed wywołania) — chcemy klatkę "teraz".
            setCaptureRequestOption(CaptureRequest.CONTROL_ENABLE_ZSL, false)
        }
    }

    /**
     * Wyznacza ustawienia do zablokowania na podstawie bieżących parametrów.
     * Jeśli aparat pozwala na ręczną ekspozycję, obniża ISO (mniej szumu),
     * wydłużając proporcjonalnie czas naświetlania — przy zachowaniu tej samej jasności.
     */
    fun computeLockedSettings(caps: Capabilities, stats: CaptureStats): LockedSettings {
        val focus = if (caps.manualFocus) stats.focusDistance else null

        val exp = stats.exposureTimeNs
        val iso = stats.iso
        val expRange = caps.exposureRange
        val isoRange = caps.isoRange
        if (!caps.manualSensor || exp == null || iso == null || expRange == null || isoRange == null) {
            return LockedSettings(null, null, focus)
        }

        val exposureValue = exp.toDouble() * iso // stała jasność: czas × ISO
        val maxExp = minOf(MAX_LOCKED_EXPOSURE_NS, expRange.upper)
        val idealExp = (exposureValue / isoRange.lower).toLong()
        val newExp = maxOf(exp, minOf(idealExp, maxExp)).coerceIn(expRange.lower, expRange.upper)
        val newIso = (exposureValue / newExp).toInt().coerceIn(isoRange.lower, isoRange.upper)

        return LockedSettings(newExp, newIso, focus)
    }

    fun applyLock(camera: Camera, settings: LockedSettings) {
        val options = CaptureRequestOptions.Builder().apply {
            setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)

            if (settings.exposureTimeNs != null && settings.iso != null) {
                setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF
                )
                setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, settings.exposureTimeNs)
                setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, settings.iso)
                setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, settings.exposureTimeNs)
            } else {
                setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
            }

            if (settings.focusDistance != null) {
                setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF
                )
                setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, settings.focusDistance)
            }
            // Bez ręcznej ostrości zostaje blokada AF z CameraX (FocusMeteringAction
            // z disableAutoCancel), wykonana przed wywołaniem tej funkcji.
        }.build()

        Camera2CameraControl.from(camera.cameraControl).setCaptureRequestOptions(options)
    }

    fun clearLock(camera: Camera) {
        Camera2CameraControl.from(camera.cameraControl).clearCaptureRequestOptions()
        camera.cameraControl.cancelFocusAndMetering()
    }

    private fun formatExposure(ns: Long): String {
        val seconds = ns / 1_000_000_000.0
        return if (seconds >= 0.3) "%.1f s".format(seconds) else "1/${(1 / seconds).toInt()} s"
    }
}
