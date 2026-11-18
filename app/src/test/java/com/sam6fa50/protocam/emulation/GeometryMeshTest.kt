package com.sam6fa50.protocam.emulation

import com.sam6fa50.protocam.Affine2
import com.sam6fa50.protocam.CaptureResolution
import com.sam6fa50.protocam.FieldOfViewDegrees
import com.sam6fa50.protocam.OutputSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan

class GeometryMeshTest {
    // The phone's 1280x720 high-speed stream: 72.5 x 44.8 deg (3a measurement).
    private val phone = CameraModel.pinhole(1280, 720, 72.5, 44.8)

    private fun GeometryMesh.image(i: Int, j: Int): Pair<Float, Float> {
        val index = j * (columns + 1) + i
        return Pair(imagePositions[index * 2], imagePositions[index * 2 + 1])
    }

    @Test
    fun affineMeshIsOneExactCell() {
        val mesh = GeometryMesh.affine(Affine2(0.5, 0.0, 0.0, 0.5, 0.25, 0.25))
        assertEquals(4, mesh.vertexCount)
        assertEquals(6, mesh.indices.size)
        assertEquals(Pair(0.25f, 0.25f), mesh.image(0, 0))
        assertEquals(Pair(0.75f, 0.75f), mesh.image(1, 1))
        assertEquals(1.0, mesh.coverage, 0.0)
    }

    @Test
    fun identicalCamerasMapOntoThemselves() {
        val mesh = GeometryMesh.camera(phone, phone, 8, 4)
        for (index in 0 until mesh.vertexCount * 2) {
            assertEquals(mesh.positions[index], mesh.imagePositions[index], 1e-5f)
        }
    }

    @Test
    fun undistortInvertsDistort() {
        val lens = phone.copy(k1 = -0.10, k2 = 0.02, p1 = 0.001, p2 = -0.001)
        for ((x, y) in listOf(0.0 to 0.0, 0.3 to -0.2, 0.7 to 0.4, -0.65 to -0.45)) {
            val (xd, yd) = lens.distort(x, y)
            val (xu, yu) = lens.undistort(xd, yd)
            assertEquals(x, xu, 1e-9)
            assertEquals(y, yu, 1e-9)
        }
    }

    @Test
    fun ov9281ProfileTargetFromThePhone() {
        val target = CameraModel.target(EmulationProfiles.OV9281_B0332, 1280, 720)
        assertEquals(914.0, target.fx, 0.5) // 70 deg across 1280 px
        assertEquals(640.0, target.cx, 0.0)
        assertEquals(392.0, target.cy, 0.0) // principal row 400 minus the top-crop offset 8

        // The principal point looks straight ahead: the phone's centre.
        val (aheadX, aheadY) = GeometryMesh.sourcePoint(target, phone, 640.0 / 1280, 392.0 / 720)
        assertEquals(0.5, aheadX, 1e-12)
        assertEquals(0.5, aheadY, 1e-12)

        // Without distortion the side edges (35 deg) sit inside the phone's 36.25 deg.
        val pinhole = target.copy(k1 = 0.0)
        val (left, _) = GeometryMesh.sourcePoint(pinhole, phone, 0.0, 392.0 / 720)
        assertEquals(0.5 - (640.0 / target.fx) * phone.fx / 1280, left, 1e-9)
        assertTrue(left > 0.0)

        // A half-size output scales both principal coordinates.
        val half = CameraModel.target(EmulationProfiles.OV9281_B0332, 640, 360)
        assertEquals(320.0, half.cx, 0.0)
        assertEquals(196.0, half.cy, 0.0)

        // Barrel distortion pushes the corners past the phone's view.
        val (cornerX, cornerY) = GeometryMesh.sourcePoint(target, phone, 0.0, 0.0)
        assertTrue(cornerX < 0.0 || cornerY < 0.0)
        val mesh = GeometryMesh.camera(target, phone, 64, 36)
        assertEquals(65 * 37, mesh.vertexCount)
        assertTrue(mesh.coverage < 1.0)
        assertTrue(mesh.coverage > 0.8)
    }

    @Test
    fun outputChoosesCameraModelOnlyWithProfileAndFieldOfView() {
        val source = CaptureResolution(1280, 720)
        val fov = FieldOfViewDegrees(72.5, 44.8)
        val plain = OutputSpec(source)
        val emulated = OutputSpec(source, profile = EmulationProfiles.OV9281_B0332)

        assertEquals(4, GeometryMesh.forOutput(source, plain, fov).vertexCount)
        val camera = GeometryMesh.forOutput(source, emulated, fov)
        assertEquals(65 * 37, camera.vertexCount)
        assertTrue(camera.description.startsWith("camera("))

        val noFov = GeometryMesh.forOutput(source, emulated, null)
        assertEquals(4, noFov.vertexCount)
        assertTrue(noFov.description.contains("field of view unknown"))
        val rotated = GeometryMesh.forOutput(source, emulated.copy(rotationDegrees = 90), fov)
        assertTrue(rotated.description.contains("rotation 0"))
    }

    @Test
    fun pinholeFieldOfViewMatchesTheRequest() {
        val half = Math.toDegrees(atan(phone.width / 2.0 / phone.fx))
        assertEquals(36.25, half, 1e-9)
    }
}
