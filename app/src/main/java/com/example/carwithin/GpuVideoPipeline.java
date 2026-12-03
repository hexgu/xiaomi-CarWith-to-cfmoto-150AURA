package com.example.carwithin;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * CarLife 画布与仪表协商画布不一致时的 GPU 转码链路（春风 6.2 寸的常态）。
 *
 * <p>小米 CarWith 会把 1024×514 的请求取整成 1024×576，和 150AURA 的 1024×514 对不上，
 * 逐字节直传用不了。旧链路把每帧解成 YUV、逐像素转 ARGB、Bitmap 复制两次、再上传纹理重编码，
 * 实测让本进程常驻约 1.1–1.3 个 CPU 核；而且这段重活跑在 CarLife 的 VIDEO 读取线程上，
 * 读取一慢，手机端 TCP 发送就被回压，CarWith 的渲染与输入跟着排队 —— 点一下要一秒、高德里十秒。
 *
 * <p>这里换成全硬件通路：MediaCodec 解码到 SurfaceTexture，GL 直接缩放绘制进编码器 Surface，
 * CPU 只搬压缩字节。解码/绘制/编码/发送都在本类自己的线程里按仪表拉帧节奏跑，CarLife 读取线程
 * 只把帧放进 8 格队列（队列满时由生产者丢到下一个关键帧），不再被转码背压。
 *
 * <p>填充模式沿用 {@link StreamProfile#rect(int, int)}，设置里的“拉伸/裁切/完整显示”行为不变。
 */
final class GpuVideoPipeline implements AutoCloseable {

    interface Stop { boolean stopped(); }
    interface Sink { void send(byte[] annexB) throws IOException; }
    interface Listener {
        void log(String message);
        void stats(String message);
        void score(int value);
    }

    /** 画面静止时多久补一帧，避免仪表逐帧拉取时等不到画面。 */
    private static final long REPEAT_MS = 500;

    private final StreamProfile profile;
    private final int canvasWidth, canvasHeight;
    private final Sink sink;
    private final Listener listener;
    private final long frameIntervalMs;

    private MediaCodec decoder, encoder;
    private MediaCodec.BufferInfo decoderInfo, encoderInfo;
    private Surface decoderSurface;
    private android.graphics.SurfaceTexture texture;
    private boolean skipUntilKey = true;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglWindow = EGL14.EGL_NO_SURFACE;
    private int program, textureId, aPosition, aTex, uTexMatrix, uTexture;
    private final FloatBuffer positions = ByteBuffer.allocateDirect(4 * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer uvs = ByteBuffer.allocateDirect(4 * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] texMatrix = new float[16];
    private boolean layoutDirty = true, hasTexture;
    private volatile boolean textureDirty;
    private volatile boolean closed;
    private int sourceWidth, sourceHeight;

    private byte[] csd = new byte[0];
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream(64 * 1024);
    private long partialPts = -1;
    private boolean partialKey;

    private boolean warnedConfig;
    private long decoderPts;
    private long decoded, encoded, decodedFps = -1, encodedFps = -1;
    private long sendWaitMs, maxSendWaitMs, lastSendAt, submitCount, droppedInput, droppedQueue;

    GpuVideoPipeline(StreamProfile profile, int canvasWidth, int canvasHeight, Sink sink, Listener listener) {
        this.profile = profile;
        this.canvasWidth = Math.max(16, canvasWidth);
        this.canvasHeight = Math.max(16, canvasHeight);
        this.sink = sink;
        this.listener = listener;
        this.frameIntervalMs = FramePacing.intervalMs(profile.fps());
    }

    /** 转码线程主循环：拉帧 → 解码 → GL 缩放 → 硬件编码 → 逐帧交给仪表。 */
    void run(MirrorSession.AvcTap tap, Stop stop) throws Exception {
        startEncoder();
        listener.log("GPU 转码：CarLife " + canvasWidth + "×" + canvasHeight + " → 仪表 "
            + profile.width() + "×" + profile.height() + "@" + profile.fps()
            + "，解码/缩放/编码全在 GPU，读取线程不再等待转码");
        long began = SystemClock.elapsedRealtime();
        long nextStats = began + 1000, nextDetail = began + 10_000, statsAt = began;
        long startDecoded = 0, startEncoded = 0;
        long nextDue = began, lastSubmit = -1;
        int score = 100;
        try {
            while (!stop.stopped() && !closed) {
                MirrorSession.AvcTap.Frame frame = tap.next(2);
                long now = SystemClock.elapsedRealtime();
                long deadline = now + 8;
                while (frame != null) {
                    accept(frame);
                    if (SystemClock.elapsedRealtime() >= deadline) break;
                    frame = tap.next(0);
                }
                pumpDecoder();
                boolean due = now >= nextDue && hasTexture && (textureDirty || lastSubmit < 0 || now - lastSubmit >= REPEAT_MS);
                if (due) {
                    render((now - began) * 1000L);
                    lastSubmit = now;
                    nextDue = FramePacing.nextDeadline(now, nextDue, profile.fps());
                }
                drainEncoder();
                now = SystemClock.elapsedRealtime();
                if (now >= nextStats) {
                    long elapsed = Math.max(1, now - statsAt);
                    decodedFps = (decoded - startDecoded) * 1000 / elapsed;
                    encodedFps = (encoded - startEncoded) * 1000 / elapsed;
                    score = score();
                    listener.score(score);
                    listener.stats(headline(score));
                    if (now >= nextDetail) {
                        listener.log(String.format(Locale.US,
                            "GPU 转码：解码 %d / 编码 %d FPS，目标 %d FPS；发帧等待 平均 %.1f / 最大 %d ms；队列丢帧 %d，解码器丢帧 %d",
                            decodedFps, encodedFps, profile.fps(),
                            submitCount == 0 ? 0 : (double) sendWaitMs / submitCount, maxSendWaitMs,
                            droppedQueue, droppedInput));
                        nextDetail = now + 10_000;
                    }
                    statsAt = now;
                    nextStats = now + 1000;
                    startDecoded = decoded;
                    startEncoded = encoded;
                    submitCount = 0;
                    sendWaitMs = 0;
                    maxSendWaitMs = 0;
                }
                if (frame == null) sleep(1);
            }
        } finally {
            listener.log("GPU 转码结束：解码 " + decoded + " 帧，编码 " + encoded + " 帧，丢帧 " + (droppedQueue + droppedInput));
        }
    }

    /** 读一帧 CarLife H.264：第一个关键帧上的 SPS/PPS 用来起解码器，之后按序送入。 */
    private void accept(MirrorSession.AvcTap.Frame frame) {
        if (skipUntilKey && !frame.key) {
            droppedQueue++;
            return;
        }
        if (decoder == null) {
            byte[] sps = Avc.parameterSet(frame.data, 7);
            byte[] pps = Avc.parameterSet(frame.data, 8);
            if (sps == null || pps == null) {
                if (!warnedConfig) {
                    warnedConfig = true;
                    listener.log("关键帧缺少 SPS/PPS，等下一个关键帧（直传注入可能没生效）");
                }
                droppedQueue++;
                return;
            }
            try {
                startDecoder(sps, pps);
            } catch (Exception failure) {
                listener.log("GPU 转码解码器启动失败：" + failure);
                throw new IllegalStateException(failure);
            }
        }
        skipUntilKey = false;
        int index = decoder.dequeueInputBuffer(0);
        if (index < 0) {
            // 丢一帧会让参考链失效，只能等下一个关键帧自愈（CarWith 每 2 秒一个）。
            droppedInput++;
            skipUntilKey = true;
            return;
        }
        ByteBuffer buffer = decoder.getInputBuffer(index);
        if (buffer == null || buffer.capacity() < frame.data.length) {
            decoder.queueInputBuffer(index, 0, 0, 0, 0);
            throw new IllegalStateException("CarLife 视频帧大于解码器输入缓冲区");
        }
        buffer.clear();
        buffer.put(frame.data);
        // 解码器输入 PTS 必须单调递增，同一毫秒到的两帧不能撞成一个时间戳。
        decoderPts = Math.max(decoderPts + 1, SystemClock.elapsedRealtimeNanos() / 1000);
        decoder.queueInputBuffer(index, 0, frame.data.length, decoderPts, 0);
    }

    private void pumpDecoder() {
        if (decoder == null) return;
        int index;
        while ((index = decoder.dequeueOutputBuffer(decoderInfo, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                readDecoderSize();
                continue;
            }
            if (index < 0) continue;
            decoder.releaseOutputBuffer(index, true);
            textureDirty = true;
            hasTexture = true;
            decoded++;
        }
    }

    private void readDecoderSize() {
        MediaFormat format = decoder.getOutputFormat();
        int w = format.getInteger(MediaFormat.KEY_WIDTH);
        int h = format.getInteger(MediaFormat.KEY_HEIGHT);
        if (format.containsKey("crop-right") && format.containsKey("crop-bottom")) {
            int left = format.containsKey("crop-left") ? format.getInteger("crop-left") : 0;
            int top = format.containsKey("crop-top") ? format.getInteger("crop-top") : 0;
            w = format.getInteger("crop-right") - left + 1;
            h = format.getInteger("crop-bottom") - top + 1;
        }
        if (w != sourceWidth || h != sourceHeight) {
            sourceWidth = w;
            sourceHeight = h;
            layoutDirty = true;
        }
    }

    private void startDecoder(byte[] sps, byte[] pps) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", canvasWidth, canvasHeight);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);
        if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        decoder = MediaCodec.createDecoderByType("video/avc");
        decoder.configure(format, decoderSurface, null, 0);
        decoder.start();
        decoderInfo = new MediaCodec.BufferInfo();
        sourceWidth = canvasWidth;
        sourceHeight = canvasHeight;
        listener.log("GPU 转码解码器已启动：" + canvasWidth + "×" + canvasHeight);
    }

    // ------------------------------------------------------------ 绘制 + 编码

    private void render(long ptsUs) {
        GLES20.glViewport(0, 0, profile.width(), profile.height());
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (textureDirty) {
            texture.updateTexImage();
            texture.getTransformMatrix(texMatrix);
            textureDirty = false;
        }
        if (layoutDirty) rebuildLayout();
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniform1i(uTexture, 0);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        positions.position(0);
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 8, positions);
        GLES20.glEnableVertexAttribArray(aPosition);
        uvs.position(0);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8, uvs);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (!EGLExt.eglPresentationTimeANDROID(eglDisplay, eglWindow, Math.max(0, ptsUs) * 1000)) {
            throw new IllegalStateException("eglPresentationTimeANDROID 失败");
        }
        if (!EGL14.eglSwapBuffers(eglDisplay, eglWindow)) throw new IllegalStateException("eglSwapBuffers 失败");
    }

    /**
     * 按填充模式把源画面放到仪表画布上。纹理坐标与顶点同向即可：{@link android.graphics.SurfaceTexture#getTransformMatrix}
     * 返回的矩阵已经包含了解码器画面自上而下的翻转，这里再翻一次就会把仪表画面上下颠倒。
     */
    private void rebuildLayout() {
        int w = sourceWidth > 0 ? sourceWidth : canvasWidth;
        int h = sourceHeight > 0 ? sourceHeight : canvasHeight;
        float[] rect = profile.rect(w, h);
        float left = rect[0] / profile.width() * 2f - 1f;
        float right = rect[2] / profile.width() * 2f - 1f;
        float top = 1f - rect[1] / profile.height() * 2f;
        float bottom = 1f - rect[3] / profile.height() * 2f;
        positions.clear();
        positions.put(new float[]{left, bottom, right, bottom, left, top, right, top}).position(0);
        uvs.clear();
        uvs.put(new float[]{0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f}).position(0);
        layoutDirty = false;
    }

    private void drainEncoder() throws IOException {
        if (encoder == null) return;
        int index;
        while ((index = encoder.dequeueOutputBuffer(encoderInfo, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat actual = encoder.getOutputFormat();
                byte[] next = new byte[0];
                for (String key : new String[]{"csd-0", "csd-1"}) {
                    if (actual.containsKey(key)) next = Avc.join(next, Avc.annexB(Avc.bytes(actual.getByteBuffer(key))));
                }
                csd = next;
                continue;
            }
            if (index < 0) continue;
            byte[] data;
            try {
                ByteBuffer buffer = encoder.getOutputBuffer(index);
                if (buffer == null || encoderInfo.size == 0) continue;
                buffer.position(encoderInfo.offset);
                buffer.limit(encoderInfo.offset + encoderInfo.size);
                data = Avc.bytes(buffer);
            } finally {
                encoder.releaseOutputBuffer(index, false);
            }
            if ((encoderInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                csd = Avc.annexB(data);
                continue;
            }
            if (partial.size() > 0 && partialPts != encoderInfo.presentationTimeUs) {
                throw new IllegalStateException("编码器分片 PTS 不一致");
            }
            partialPts = encoderInfo.presentationTimeUs;
            partialKey |= (encoderInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            partial.write(data, 0, data.length);
            if ((encoderInfo.flags & MediaCodec.BUFFER_FLAG_PARTIAL_FRAME) != 0) continue;
            data = Avc.annexB(partial.toByteArray());
            partial.reset();
            boolean key = partialKey || Avc.hasNal(data, 5);
            partialKey = false;
            if (key && (!Avc.hasNal(data, 7) || !Avc.hasNal(data, 8))) data = Avc.join(csd, data);
            if (key && (!Avc.hasNal(data, 7) || !Avc.hasNal(data, 8))) throw new IllegalStateException("关键帧缺少 SPS/PPS");
            long started = SystemClock.elapsedRealtime();
            sink.send(data);
            long wait = SystemClock.elapsedRealtime() - started;
            sendWaitMs += wait;
            maxSendWaitMs = Math.max(maxSendWaitMs, wait);
            submitCount++;
            encoded++;
            lastSendAt = SystemClock.elapsedRealtime();
        }
    }

    private void startEncoder() throws Exception {
        int width = profile.width(), height = profile.height(), fps = profile.fps();
        int bitrate = profile.bitrate() >= 4_000_000 ? profile.bitrate()
            : Math.max(1_500_000, Math.min(5_000_000, 2_500_000 * fps / 25));
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
        format.setInteger(MediaFormat.KEY_LATENCY, 1);
        if (Build.VERSION.SDK_INT >= 29) format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        int level = profile.avcLevel();
        format.setInteger(MediaFormat.KEY_LEVEL, level == 30 ? MediaCodecInfo.CodecProfileLevel.AVCLevel3
            : level == 31 ? MediaCodecInfo.CodecProfileLevel.AVCLevel31 : MediaCodecInfo.CodecProfileLevel.AVCLevel4);
        String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
        if (name == null) throw new IllegalStateException("没有可用的 Surface H.264 编码器");
        encoder = MediaCodec.createByCodecName(name);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        Surface input = encoder.createInputSurface();
        encoder.start();
        encoderInfo = new MediaCodec.BufferInfo();
        try {
            setupGl(input);
        } finally {
            input.release();
        }
        if (Build.VERSION.SDK_INT >= 29) {
            listener.log("GPU 转码编码器 " + name + "，硬件加速=" + encoder.getCodecInfo().isHardwareAccelerated());
        } else {
            listener.log("GPU 转码编码器 " + name);
        }
    }

    private void setupGl(Surface input) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        require(eglDisplay != EGL14.EGL_NO_DISPLAY, "eglGetDisplay");
        int[] versions = new int[2];
        require(EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1), "eglInitialize");
        int[] attributes = {
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            0x3142, 1, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        require(EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0, "eglChooseConfig");
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
            new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        require(eglContext != EGL14.EGL_NO_CONTEXT, "eglCreateContext");
        eglWindow = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], input, new int[]{EGL14.EGL_NONE}, 0);
        require(eglWindow != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(eglDisplay, eglWindow, eglWindow, eglContext), "eglMakeCurrent");

        String vertex = "attribute vec2 aPosition;attribute vec2 aTex;uniform mat4 uTexMatrix;varying vec2 vTex;"
            + "void main(){gl_Position=vec4(aPosition,0.0,1.0);vTex=(uTexMatrix*vec4(aTex,0.0,1.0)).xy;}";
        String fragment = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;uniform samplerExternalOES uTexture;varying vec2 vTex;"
            + "void main(){gl_FragColor=texture2D(uTexture,vTex);}";
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertex);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        require(linked[0] != 0, "GL link: " + GLES20.glGetProgramInfoLog(program));
        aPosition = GLES20.glGetAttribLocation(program, "aPosition");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTexture = GLES20.glGetUniformLocation(program, "uTexture");
        require(aPosition >= 0 && aTex >= 0 && uTexMatrix >= 0 && uTexture >= 0, "GL 定位 shader 参数");

        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        textureId = names[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        texture = new android.graphics.SurfaceTexture(textureId);
        texture.setOnFrameAvailableListener(frame -> textureDirty = true, new Handler(Looper.getMainLooper()));
        decoderSurface = new Surface(texture);
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("GL 初始化失败 0x" + Integer.toHexString(error));
    }

    private static int compile(int kind, String source) {
        int shader = GLES20.glCreateShader(kind);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String reason = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("GL 着色器编译失败：" + reason);
        }
        return shader;
    }

    private static void require(boolean ok, String operation) {
        if (!ok) throw new IllegalStateException(operation + " 失败");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int score() {
        int score = 100;
        if (decodedFps >= 0 && decodedFps < profile.fps() * 0.7) {
            score -= (int) Math.min(20, (profile.fps() * 0.7 - decodedFps) * 4);
        }
        long average = submitCount == 0 ? 0 : sendWaitMs / submitCount;
        if (average > frameIntervalMs * 2) score -= (int) Math.min(25, (average - frameIntervalMs) / 2);
        if (maxSendWaitMs > frameIntervalMs * 4) score -= 10;
        if (droppedQueue > 0) score -= 15;
        if (droppedInput > 0) score -= 10;
        return Math.max(0, Math.min(100, score));
    }

    private String headline(int score) {
        return String.format(Locale.US,
            "GPU 转码中 · 解码 %d / 编码 %d FPS · 响应性能评分 %d\n累计编码 %d 帧 · 发帧等待 平均 %.1f / 最大 %d ms · 丢帧 %d",
            decodedFps, encodedFps, score, encoded,
            submitCount == 0 ? 0 : (double) sendWaitMs / submitCount, maxSendWaitMs, droppedQueue + droppedInput);
    }

    /** 投屏快照：诊断导出与仪表盘用。 */
    Map<String, Object> snapshot() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("mode", "gpu-transcode");
        map.put("decodedFps", decodedFps);
        map.put("encodedFps", encodedFps);
        map.put("decodedFrames", decoded);
        map.put("encodedFrames", encoded);
        map.put("queueDrops", droppedQueue);
        map.put("decoderDrops", droppedInput);
        map.put("lastSendAgeMs", lastSendAgeMs() == Long.MAX_VALUE ? -1 : lastSendAgeMs());
        map.put("sourceWidth", sourceWidth);
        map.put("sourceHeight", sourceHeight);
        map.put("targetWidth", profile.width());
        map.put("targetHeight", profile.height());
        return map;
    }

    long lastSendAgeMs() {
        long at = lastSendAt;
        return at == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - at;
    }

    @Override
    public void close() {
        closed = true;
        if (decoder != null) {
            try { decoder.stop(); } catch (Exception ignored) {}
            try { decoder.release(); } catch (Exception ignored) {}
            decoder = null;
        }
        if (decoderSurface != null) {
            decoderSurface.release();
            decoderSurface = null;
        }
        if (texture != null) {
            texture.release();
            texture = null;
        }
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglWindow != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglWindow);
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(eglDisplay);
        }
        eglWindow = EGL14.EGL_NO_SURFACE;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglDisplay = EGL14.EGL_NO_DISPLAY;
    }
}
