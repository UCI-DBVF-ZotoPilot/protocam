package com.sam6fa50.protocam.gpu

import android.opengl.GLES20

/**
 * GLSL sources for the two passes, and program building. The geometry pass
 * maps the camera texture onto the output raster (crop, scale, rotation,
 * mirror, lens model); the photometric pass works in output-pixel space so
 * the encoder, preview and snapshot targets stay identical.
 */
internal object Shaders {
    // Mesh vertices carry their output position and the source position
    // that lands there (GeometryMesh): affine crop/scale or a camera model.
    const val GEOMETRY_VERTEX = """
        attribute vec2 aPos;
        attribute vec2 aImg;
        varying vec2 vOut;
        varying vec2 vImg;
        void main() {
            vOut = aPos;
            vImg = aImg;
            gl_Position = vec4(aPos.x * 2.0 - 1.0, 1.0 - aPos.y * 2.0, 0.0, 1.0);
        }
    """

    const val GEOMETRY_FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        varying vec2 vOut;
        varying vec2 vImg;
        uniform samplerExternalOES uTex;
        uniform vec4 uCrop;
        uniform vec2 uSrcSize;
        uniform float uPattern;

        // Generated in source-pixel space so any non-uniform scale in the
        // transform chain turns the disc into a measurable ellipse.
        vec3 pattern(vec2 px) {
            float h = uSrcSize.y;
            vec2 d = px - uSrcSize * 0.5;
            vec3 col = vec3(0.12);
            vec2 g = mod(px, 80.0);
            if (g.x < 2.0 || g.y < 2.0) col = vec3(0.45);
            float r = length(d);
            if (abs(r - 0.40 * h) < 0.01 * h) col = vec3(1.0, 0.0, 1.0);
            if (r < 0.20 * h) col = vec3(1.0, 1.0, 0.0);
            if (abs(d.x) < 0.02 * h && d.y < 0.0 && d.y > -0.18 * h) col = vec3(1.0, 0.0, 0.0);
            if (abs(d.y) < 0.02 * h && d.x > 0.0 && d.x < 0.18 * h) col = vec3(0.0, 0.0, 1.0);
            float m = 0.08 * h;
            if (px.x < m && px.y < m) col = vec3(1.0, 0.0, 0.0);
            if (px.x > uSrcSize.x - m && px.y < m) col = vec3(0.0, 1.0, 0.0);
            if (px.x < m && px.y > h - m) col = vec3(0.0, 0.0, 1.0);
            if (px.x > uSrcSize.x - m && px.y > h - m) col = vec3(1.0);
            return col;
        }

        void main() {
            if (vOut.x < 0.0 || vOut.x > 1.0 || vOut.y < 0.0 || vOut.y > 1.0 ||
                vImg.x < 0.0 || vImg.x > 1.0 || vImg.y < 0.0 || vImg.y > 1.0) {
                gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }
            vec3 color;
            if (uPattern > 0.5) {
                color = pattern(vImg * uSrcSize);
            } else {
                color = texture2D(uTex, uCrop.xy + vImg * uCrop.zw).rgb;
            }
            gl_FragColor = vec4(color, 1.0);
        }
    """

    const val PHOTOMETRIC_VERTEX = """
        attribute vec2 aPos;
        uniform mat3 uOutFromTarget;
        uniform float uFlipY;
        varying vec2 vOut;
        void main() {
            vOut = (uOutFromTarget * vec3(aPos, 1.0)).xy;
            gl_Position = vec4(aPos.x * 2.0 - 1.0, (1.0 - aPos.y * 2.0) * uFlipY, 0.0, 1.0);
        }
    """

    // Reads the geometry pass's texture (rows stored bottom-up, hence the
    // y flip). Per-pixel work must depend only on vOut so the encoder,
    // preview, and snapshot targets stay identical.
    const val PHOTOMETRIC_FRAGMENT = """
        precision highp float;
        varying vec2 vOut;
        uniform sampler2D uImage;
        uniform float uMono;
        uniform vec3 uMonoWeights;
        void main() {
            if (vOut.x < 0.0 || vOut.x > 1.0 || vOut.y < 0.0 || vOut.y > 1.0) {
                gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }
            vec3 color = texture2D(uImage, vec2(vOut.x, 1.0 - vOut.y)).rgb;
            if (uMono > 0.5) {
                color = vec3(dot(color, uMonoWeights));
            }
            gl_FragColor = vec4(color, 1.0);
        }
    """

    /** Compiles and links a program; throws with the driver log on failure. */
    fun program(vertexSource: String, fragmentSource: String): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source.trimIndent())
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] == GLES20.GL_TRUE) {
                "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}"
            }
            return shader
        }
        val vertex = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val linked = GLES20.glCreateProgram()
        GLES20.glAttachShader(linked, vertex)
        GLES20.glAttachShader(linked, fragment)
        GLES20.glLinkProgram(linked)
        val status = IntArray(1)
        GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Program link failed: ${GLES20.glGetProgramInfoLog(linked)}"
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return linked
    }
}
