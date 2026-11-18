package com.sam6fa50.protocam.emulation

import com.sam6fa50.protocam.Affine2
import com.sam6fa50.protocam.CaptureResolution
import com.sam6fa50.protocam.FieldOfViewDegrees
import com.sam6fa50.protocam.OutputSpec
import com.sam6fa50.protocam.OutputTransforms
import kotlin.math.tan

/**
 * Pinhole camera with Brown–Conrady distortion, in pixels of its own image.
 * Normalized coordinates are `((u - cx) / fx, (v - cy) / fy)`.
 */
internal data class CameraModel(
    val width: Int,
    val height: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val k1: Double = 0.0,
    val k2: Double = 0.0,
    val p1: Double = 0.0,
    val p2: Double = 0.0
) {
    /** Undistorted (ideal ray) normalized point -> distorted normalized point. */
    fun distort(x: Double, y: Double): Pair<Double, Double> {
        val r2 = x * x + y * y
        val radial = 1.0 + k1 * r2 + k2 * r2 * r2
        return Pair(
            x * radial + 2.0 * p1 * x * y + p2 * (r2 + 2.0 * x * x),
            y * radial + p1 * (r2 + 2.0 * y * y) + 2.0 * p2 * x * y
        )
    }

    /** Inverse of [distort] by fixed-point iteration; exact enough for |k| ≲ 0.3 in frame. */
    fun undistort(xd: Double, yd: Double): Pair<Double, Double> {
        var x = xd
        var y = yd
        repeat(UNDISTORT_ITERATIONS) {
            val (dx, dy) = distort(x, y)
            x += xd - dx
            y += yd - dy
        }
        return Pair(x, y)
    }

    companion object {
        private const val UNDISTORT_ITERATIONS = 20

        /** Centred, undistorted pinhole with the given fields of view. */
        fun pinhole(width: Int, height: Int, horizontalDeg: Double, verticalDeg: Double) = CameraModel(
            width = width,
            height = height,
            fx = width / 2.0 / tan(Math.toRadians(horizontalDeg) / 2.0),
            fy = height / 2.0 / tan(Math.toRadians(verticalDeg) / 2.0),
            cx = width / 2.0,
            cy = height / 2.0
        )

        /**
         * The emulated camera from a profile. Square pixels (fy = fx from the
         * horizontal FOV); [Param.PRINCIPAL_Y] is in the full sensor array, so
         * the 720-row crop shifts it by [Param.CROP_OFFSET_ROWS]. Both principal
         * coordinates are in profile-output pixels and scale with the output
         * width (square pixels: one scale for both axes).
         */
        fun target(profile: EmulationProfile, width: Int, height: Int): CameraModel {
            val fx = width / 2.0 / tan(Math.toRadians(profile[Param.HORIZONTAL_FOV]) / 2.0)
            val scale = width / profile[Param.OUTPUT_WIDTH]
            return CameraModel(
                width = width,
                height = height,
                fx = fx,
                fy = fx,
                cx = profile[Param.PRINCIPAL_X] * scale,
                cy = (profile[Param.PRINCIPAL_Y] - profile[Param.CROP_OFFSET_ROWS]) * scale,
                k1 = profile[Param.K1],
                k2 = profile[Param.K2],
                p1 = profile[Param.P1],
                p2 = profile[Param.P2]
            )
        }
    }
}

/**
 * Triangle grid for the GPU geometry pass. [positions] are output-image
 * coordinates and [imagePositions] source-image coordinates, both normalized
 * to [0,1] with a top-left origin; source positions outside [0,1] render
 * black. [coverage] is the fraction of vertices that land inside the source.
 */
internal class GeometryMesh(
    val columns: Int,
    val rows: Int,
    val positions: FloatArray,
    val imagePositions: FloatArray,
    val indices: ShortArray,
    val coverage: Double,
    val description: String
) {
    val vertexCount: Int get() = (columns + 1) * (rows + 1)

    fun withNote(note: String) =
        GeometryMesh(columns, rows, positions, imagePositions, indices, coverage, "$description ($note)")

    companion object {
        /** Camera-model grid density: fine enough for M12-class distortion. */
        const val CAMERA_COLUMNS = 64
        const val CAMERA_ROWS = 36

        /**
         * The geometry for an output: the emulated camera when a profile is
         * set and the phone's field of view is known, otherwise the plain
         * crop/scale/rotate/mirror. The camera model needs an upright,
         * unmirrored output (the emulated sensor's own frame).
         */
        fun forOutput(
            source: CaptureResolution,
            output: OutputSpec,
            sourceFov: FieldOfViewDegrees?
        ): GeometryMesh {
            val affine by lazy {
                affine(
                    OutputTransforms.imageFromTarget(
                        source.width,
                        source.height,
                        output.resolution.width,
                        output.resolution.height,
                        output.transformSpec
                    )
                )
            }
            val profile = output.profile ?: return affine
            val reason = when {
                sourceFov == null -> "phone field of view unknown"
                output.rotationDegrees != 0 || output.mirror -> "camera model needs rotation 0, no mirror"
                else -> null
            }
            if (reason != null) return affine.withNote("camera model off: $reason")
            val target = CameraModel.target(profile, output.resolution.width, output.resolution.height)
            val phone = CameraModel.pinhole(
                source.width,
                source.height,
                requireNotNull(sourceFov).horizontal,
                sourceFov.vertical
            )
            return camera(target, phone, CAMERA_COLUMNS, CAMERA_ROWS)
        }

        /** An affine map is linear, so one cell interpolates it exactly. */
        fun affine(imageFromOutput: Affine2): GeometryMesh =
            grid(1, 1, "affine") { x, y -> Pair(imageFromOutput.mapX(x, y), imageFromOutput.mapY(x, y)) }

        /**
         * Renders what [target] would see, from a [source] image taken along
         * the same optical axis: output pixel -> target distortion inverted ->
         * ray -> source pixel. The source is treated as distortion-free (the
         * phone ISP corrects most of it).
         */
        fun camera(target: CameraModel, source: CameraModel, columns: Int, rows: Int): GeometryMesh =
            grid(
                columns,
                rows,
                "camera(fx=%.1f, cx=%.1f, cy=%.1f, k1=%.3f, k2=%.3f, p1=%.3f, p2=%.3f, sourceFx=%.1f)"
                    .format(target.fx, target.cx, target.cy, target.k1, target.k2, target.p1, target.p2, source.fx)
            ) { u, v -> sourcePoint(target, source, u, v) }

        /** Normalized output position (u, v) in [target] -> normalized position in [source]. */
        fun sourcePoint(target: CameraModel, source: CameraModel, u: Double, v: Double): Pair<Double, Double> {
            val (x, y) = target.undistort(
                (u * target.width - target.cx) / target.fx,
                (v * target.height - target.cy) / target.fy
            )
            val (sx, sy) = source.distort(x, y)
            return Pair(
                (sx * source.fx + source.cx) / source.width,
                (sy * source.fy + source.cy) / source.height
            )
        }

        private fun grid(
            columns: Int,
            rows: Int,
            kind: String,
            map: (Double, Double) -> Pair<Double, Double>
        ): GeometryMesh {
            require(columns >= 1 && rows >= 1 && (columns + 1) * (rows + 1) <= 65_535)
            val count = (columns + 1) * (rows + 1)
            val positions = FloatArray(count * 2)
            val image = FloatArray(count * 2)
            var inside = 0
            for (j in 0..rows) {
                for (i in 0..columns) {
                    val index = j * (columns + 1) + i
                    val u = i.toDouble() / columns
                    val v = j.toDouble() / rows
                    val (sx, sy) = map(u, v)
                    positions[index * 2] = u.toFloat()
                    positions[index * 2 + 1] = v.toFloat()
                    image[index * 2] = sx.toFloat()
                    image[index * 2 + 1] = sy.toFloat()
                    if (sx in 0.0..1.0 && sy in 0.0..1.0) inside++
                }
            }
            val indices = ShortArray(columns * rows * 6)
            var k = 0
            for (j in 0 until rows) {
                for (i in 0 until columns) {
                    val topLeft = j * (columns + 1) + i
                    val bottomLeft = topLeft + columns + 1
                    for (vertex in intArrayOf(
                        topLeft, bottomLeft, topLeft + 1,
                        topLeft + 1, bottomLeft, bottomLeft + 1
                    )) {
                        indices[k++] = vertex.toShort()
                    }
                }
            }
            val coverage = inside.toDouble() / count
            return GeometryMesh(
                columns,
                rows,
                positions,
                image,
                indices,
                coverage,
                "$kind grid=${columns}x$rows coverage=${"%.3f".format(coverage)}"
            )
        }
    }
}
