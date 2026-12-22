package com.cadlite.viewer;

import android.opengl.GLSurfaceView;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;

/** Prefers 4x MSAA (smooth lines) with a stencil buffer; falls back gracefully. */
public final class GlConfig implements GLSurfaceView.EGLConfigChooser {
    private static final int EGL_OPENGL_ES2_BIT = 4;
    private final boolean msaa;

    public GlConfig(boolean msaa) { this.msaa = msaa; }

    @Override public EGLConfig chooseConfig(EGL10 egl, EGLDisplay display) {
        int[][] attempts = {
                {EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                        EGL10.EGL_STENCIL_SIZE, 8, EGL10.EGL_SAMPLE_BUFFERS, 1, EGL10.EGL_SAMPLES, 4,
                        EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
                {EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                        EGL10.EGL_STENCIL_SIZE, 8, EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
                {EGL10.EGL_STENCIL_SIZE, 1, EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
                {EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
        };
        for (int i = msaa ? 0 : 1; i < attempts.length; i++) {
            int[] attr = attempts[i];
            int[] num = new int[1];
            EGLConfig[] cfgs = new EGLConfig[1];
            if (egl.eglChooseConfig(display, attr, cfgs, 1, num) && num[0] > 0) return cfgs[0];
        }
        throw new IllegalStateException("No OpenGL ES 2 configuration available");
    }
}
