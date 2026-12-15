package com.example.bokehcamera

import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class BokehRenderer : GLSurfaceView.Renderer {

    @Volatile var bokehStyle = 2 // 0=Off, 1=Natural, 2=Creamy, 3=Swirly
    @Volatile var blurAmount = 0.6f // 0.0f to 1.0f
    @Volatile var filterType = 0 // 0=Normal, 1=B&W, 2=Vintage, 3=Warm

    private var pendingCameraBitmap: Bitmap? = null
    private var pendingMaskBitmap: Bitmap? = null
    private val lock = Any()

    private var onCaptureCallback: ((Bitmap) -> Unit)? = null
    private var viewWidth = 1
    private var viewHeight = 1

    private var program = 0
    private val textures = IntArray(2)

    private val vertexData = floatArrayOf(
        -1f, -1f, 0f, 1f,
         1f, -1f, 1f, 1f,
        -1f,  1f, 0f, 0f,
         1f,  1f, 1f, 0f
    )
    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(vertexData.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(vertexData); position(0)
        }

    fun updateFrame(cameraBitmap: Bitmap, maskBitmap: Bitmap) {
        synchronized(lock) {
            pendingCameraBitmap?.recycle()
            pendingMaskBitmap?.recycle()
            pendingCameraBitmap = cameraBitmap
            pendingMaskBitmap = maskBitmap
        }
    }

    fun captureNextFrame(callback: (Bitmap) -> Unit) {
        onCaptureCallback = callback
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val vShader = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """.trimIndent()

        val fShader = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uCameraTex;
            uniform sampler2D uMaskTex;
            uniform int uBokehStyle;
            uniform float uBlurAmount;
            uniform int uFilterType;

            vec3 applyColorFilter(vec3 col, int fType) {
                if (fType == 1) {
                    float g = dot(col, vec3(0.299, 0.587, 0.114));
                    return vec3(g);
                } else if (fType == 2) {
                    vec3 sepia;
                    sepia.r = dot(col, vec3(0.393, 0.769, 0.189));
                    sepia.g = dot(col, vec3(0.349, 0.686, 0.168));
                    sepia.b = dot(col, vec3(0.272, 0.534, 0.131));
                    return mix(col, sepia, 0.8);
                } else if (fType == 3) {
                    return clamp(col * vec3(1.12, 1.03, 0.88), 0.0, 1.0);
                }
                return col;
            }

            void main() {
                vec4 sharp = texture2D(uCameraTex, vTexCoord);

                float m0 = texture2D(uMaskTex, vTexCoord).a;
                float m1 = texture2D(uMaskTex, vTexCoord + vec2(0.003, 0.0)).a;
                float m2 = texture2D(uMaskTex, vTexCoord - vec2(0.003, 0.0)).a;
                float m3 = texture2D(uMaskTex, vTexCoord + vec2(0.0, 0.003)).a;
                float m4 = texture2D(uMaskTex, vTexCoord - vec2(0.0, 0.003)).a;
                float mask = max(m0, (m0 * 2.0 + m1 + m2 + m3 + m4) / 6.0);

                float bgWeight = 1.0 - smoothstep(0.25, 0.65, mask);
                vec3 finalColor = sharp.rgb;

                if (uBokehStyle > 0 && uBlurAmount > 0.02 && bgWeight > 0.01) {
                    vec3 accum = vec3(0.0);
                    float totalWeight = 0.0;
                    float radius = uBlurAmount * 0.025;

                    for (int i = 0; i < 16; i++) {
                        float angle = float(i) * 0.392699;
                        vec2 offset = vec2(cos(angle), sin(angle)) * radius;

                        vec2 sampleUV = vTexCoord + offset;
                        if (uBokehStyle == 1) {
                            sampleUV = vTexCoord + offset * 0.6;
                        } else if (uBokehStyle == 2) {
                            sampleUV = vTexCoord + offset * (0.5 + 0.5 * mod(float(i), 2.0));
                        } else if (uBokehStyle == 3) {
                            vec2 centerVec = vTexCoord - vec2(0.5);
                            vec2 tangent = vec2(-centerVec.y, centerVec.x) * 2.0;
                            sampleUV = vTexCoord + offset + tangent * radius * 1.5;
                        }

                        float sMask = texture2D(uMaskTex, sampleUV).a;
                        float sBgWeight = 1.0 - smoothstep(0.25, 0.65, sMask);

                        if (sBgWeight > 0.05) {
                            vec3 s = texture2D(uCameraTex, sampleUV).rgb;
                            float w = sBgWeight;
                            if (uBokehStyle == 2) {
                                float luma = dot(s, vec3(0.299, 0.587, 0.114));
                                w *= (1.0 + smoothstep(0.65, 1.0, luma) * 2.5);
                            }
                            accum += s * w;
                            totalWeight += w;
                        }
                    }

                    if (totalWeight > 0.001) {
                        vec3 blurred = accum / totalWeight;
                        finalColor = mix(sharp.rgb, blurred, bgWeight);
                    }
                }

                finalColor = applyColorFilter(finalColor, uFilterType);
                gl_FragColor = vec4(finalColor, 1.0);
            }
        """.trimIndent()

        val vs = loadShader(GLES20.GL_VERTEX_SHADER, vShader)
        val fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fShader)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        GLES20.glGenTextures(2, textures, 0)
        for (t in textures) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        var camBmp: Bitmap? = null
        var maskBmp: Bitmap? = null
        synchronized(lock) {
            camBmp = pendingCameraBitmap; pendingCameraBitmap = null
            maskBmp = pendingMaskBitmap; pendingMaskBitmap = null
        }

        if (camBmp != null && maskBmp != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, camBmp, 0)
            camBmp?.recycle()

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1])
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, maskBmp, 0)
            maskBmp?.recycle()
        }

        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        vertexBuffer.position(0)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
        GLES20.glEnableVertexAttribArray(posLoc)
        vertexBuffer.position(2)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
        GLES20.glEnableVertexAttribArray(texLoc)

        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uCameraTex"), 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uMaskTex"), 1)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uBokehStyle"), bokehStyle)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uBlurAmount"), blurAmount)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uFilterType"), filterType)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        onCaptureCallback?.let { cb ->
            onCaptureCallback = null
            cb(readPixelsToBitmap(viewWidth, viewHeight))
        }
    }

    private fun readPixelsToBitmap(w: Int, h: Int): Bitmap {
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        val matrix = Matrix().apply { postScale(1f, -1f, w / 2f, h / 2f) }
        return Bitmap.createBitmap(bmp, 0, 0, w, h, matrix, true)
    }

    private fun loadShader(type: Int, code: String): Int {
        return GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, code)
            GLES20.glCompileShader(it)
        }
    }
}
