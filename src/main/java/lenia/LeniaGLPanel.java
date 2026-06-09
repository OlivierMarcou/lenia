package lenia;

import com.jogamp.common.nio.Buffers;
import com.jogamp.opengl.*;
import com.jogamp.opengl.awt.GLJPanel;
import com.jogamp.opengl.util.FPSAnimator;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.nio.FloatBuffer;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Panneau OpenGL pour Lenia.
 *
 * Architecture GPU ping-pong :
 *   tex[0] / tex[1]  — deux textures GL_R32F (worldW × worldH)
 *   fbo[0] / fbo[1]  — FBOs associés
 *
 * Chaque frame :
 *   1. Appliquer les opérations en attente (stamp / erase / clear / randomize / resize)
 *      via aller-retour CPU pour les modifications ponctuelles.
 *   2. Si running : exécuter N pas de simulation (shader FRAG_SIM, ping-pong)
 *   3. Afficher tex[curr] sur l'écran (shader FRAG_DISPLAY, palette + zoom/pan)
 */
public class LeniaGLPanel extends GLJPanel implements GLEventListener {


    // ── Palette → voir LeniaPalette.java ─────────────────────────────────────

    // ═════════════════════════════════════════════════════════════════════════
    // SHADERS GLSL
    // ═════════════════════════════════════════════════════════════════════════

    /** Vertex shader partagé — quad plein écran sans VBO (gl_VertexID) */
    private static final String VERT = """
        #version 330 core
        out vec2 vTC;
        void main() {
            float x = float(gl_VertexID & 1) * 2.0 - 1.0;
            float y = float((gl_VertexID >> 1) & 1) * 2.0 - 1.0;
            vTC = vec2(x * 0.5 + 0.5, y * 0.5 + 0.5);
            gl_Position = vec4(x, y, 0.0, 1.0);
        }
        """;

    /**
     * Fragment shader simulation Lenia :
     * Convolution torique du noyau gaussien, puis croissance G(u), clamp.
     * Calcule kernel_sum et conv_sum en une seule passe pour normaliser.
     */
    private static final String FRAG_SIM = """
        #version 330 core
        uniform sampler2D uState;
        uniform int  uWorldW, uWorldH;
        uniform int  uR;
        uniform float uDt, uMuK, uSigK, uMuG, uSigG;
        in  vec2 vTC;
        out float fragColor;
        void main() {
            ivec2 coord = ivec2(vTC * vec2(uWorldW, uWorldH));
            float kSum = 0.0, cSum = 0.0;
            for (int dy = -uR; dy <= uR; dy++) {
                for (int dx = -uR; dx <= uR; dx++) {
                    float r = length(vec2(dx, dy)) / float(uR);
                    if (r > 1.0) continue;
                    float d  = (r - uMuK) / uSigK;
                    float kv = exp(-0.5 * d * d);
                    kSum += kv;
                    ivec2 nc = ivec2(
                        (coord.x + dx + uWorldW) % uWorldW,
                        (coord.y + dy + uWorldH) % uWorldH);
                    cSum += kv * texelFetch(uState, nc, 0).r;
                }
            }
            float u    = (kSum > 0.0) ? cSum / kSum : 0.0;
            float gd   = (u - uMuG) / uSigG;
            float grow = 2.0 * exp(-0.5 * gd * gd) - 1.0;
            float cur  = texelFetch(uState, coord, 0).r;
            fragColor  = clamp(cur + uDt * grow, 0.0, 1.0);
        }
        """;

    /**
     * Fragment shader d'affichage :
     * Mappe la vue (offset + zoom) sur la texture, applique la palette.
     * Fond sombre en dehors des bords du monde.
     */
    private static final String FRAG_DISPLAY = """
        #version 330 core
        uniform sampler2D uState;
        uniform int   uWorldW, uWorldH;
        uniform float uOffX, uOffY;
        uniform float uInvZoom;
        uniform float uViewW, uViewH;
        uniform int   uPalette;
        in  vec2 vTC;
        out vec4 fragColor;

        vec3 viridis(float t) {
            return clamp(vec3(
                0.267+t*(0.004+t*(1.873+t*(-2.455+t*1.412))),
                0.005+t*(1.423+t*(-1.084+t*(0.576-t*0.019))),
                0.329+t*(1.234+t*(-2.000+t*(1.776-t*0.620)))), 0.0, 1.0);
        }
        vec3 plasma(float t) {
            return clamp(vec3(
                0.050+t*(2.956+t*(-2.465+t*(1.559-t*0.101))),
                0.030+t*(-0.406+t*(2.178+t*(-1.970+t*0.512))),
                0.527+t*(1.320+t*(-3.498+t*(3.553-t*1.427)))), 0.0, 1.0);
        }
        vec3 inferno(float t) {
            return clamp(vec3(
               -0.002+t*(0.744+t*(1.968+t*(-2.390+t*1.141))),
               -0.001+t*(-0.031+t*(1.824+t*(-1.812+t*0.649))),
                0.013+t*(1.654+t*(-2.787+t*(2.481-t*1.106)))), 0.0, 1.0);
        }
        vec3 fire(float t)  { return clamp(vec3(t*3.0, t*3.0-1.0, t*3.0-2.0), 0.0, 1.0); }
        vec3 ocean(float t) { return clamp(vec3(0.0, t*0.6, 0.3+t*0.7), 0.0, 1.0); }
        vec3 grey(float t)  { return vec3(t); }

        vec3 colormap(float t) {
            if (uPalette == 0) return viridis(t);
            if (uPalette == 1) return plasma(t);
            if (uPalette == 2) return inferno(t);
            if (uPalette == 3) return fire(t);
            if (uPalette == 4) return ocean(t);
            return grey(t);
        }

        void main() {
            vec2 screen = vTC * vec2(uViewW, uViewH);
            float wx    = uOffX + screen.x * uInvZoom;
            float wy    = uOffY + screen.y * uInvZoom;
            if (wx < 0.0 || wx >= float(uWorldW) || wy < 0.0 || wy >= float(uWorldH)) {
                fragColor = vec4(0.055, 0.055, 0.078, 1.0);  // fond BG_DARK
                return;
            }
            vec2 tc   = vec2(wx / float(uWorldW), wy / float(uWorldH));
            float v   = texture(uState, tc).r;
            fragColor = vec4(colormap(v), 1.0);
        }
        """;

    // ═════════════════════════════════════════════════════════════════════════
    // CHAMPS
    // ═════════════════════════════════════════════════════════════════════════

    private final LeniaSimulation sim;

    // GL objects
    private final int[] tex = new int[2];
    private final int[] fbo = new int[2];
    private int vao;
    private int progSim, progDisplay;
    private boolean glReady = false;

    // Uniform locations — simulation
    private int uS_State, uS_W, uS_H, uS_R, uS_Dt, uS_MuK, uS_SigK, uS_MuG, uS_SigG;

    // Uniform locations — display
    private int uD_State, uD_W, uD_H, uD_OffX, uD_OffY, uD_InvZoom, uD_VW, uD_VH, uD_Pal;

    // Ping-pong state
    private int curr = 0, next = 1;
    private int worldW, worldH;

    // Vue
    private double zoom    = 1.0;
    private double offsetX = 0, offsetY = 0;
    private LeniaPalette palette = LeniaPalette.VIRIDIS;

    // Contrôle simulation
    public volatile boolean running       = false;
    private volatile int    stepsPerFrame = 1;
    private volatile boolean pendingStep  = false;

    // FPS
    private long  fpsTime  = System.currentTimeMillis();
    private int   fpsCount = 0;
    private volatile float fps = 0f;

    // Souris
    private int     lastMX, lastMY;
    private boolean panDrag   = false;
    private boolean eraseDrag = false;
    private boolean stampDrag = false;
    private boolean stampMode = false;

    // Opérations en attente (EDT → thread GL)
    private volatile boolean pendingClear      = false;
    private volatile boolean pendingRandomize  = false;
    private volatile boolean pendingResize     = false;
    private volatile int     pendingResW, pendingResH;

    /** Chaque entrée : [wx, wy, R, stamp[0]...stamp[n]] */
    private final ConcurrentLinkedQueue<float[]> pendingStamps = new ConcurrentLinkedQueue<>();

    /** Chaque entrée : [wx, wy, radius] */
    private final ConcurrentLinkedQueue<int[]>   pendingErases = new ConcurrentLinkedQueue<>();

    // Capture état → PNG (pour sauvegardes)
    private volatile CountDownLatch captureLatch = null;
    private volatile float[]        capturedState = null;

    // Chargement d'un monde
    private record StateLoad(float[] data, int w, int h) {}
    private volatile StateLoad pendingLoad = null;

    // Callback clic monde
    private BiConsumer<Integer, Integer> onWorldClick;

    private final FPSAnimator animator;

    // ═════════════════════════════════════════════════════════════════════════
    // CONSTRUCTION
    // ═════════════════════════════════════════════════════════════════════════

    public LeniaGLPanel(LeniaSimulation sim) {
        super(buildCaps());
        this.sim    = sim;
        this.worldW = sim.getWidth();
        this.worldH = sim.getHeight();

        addGLEventListener(this);
        setupMouse();
        setFocusable(true);
        setBackground(new Color(0x0E0E14));

        animator = new FPSAnimator(this, 60, true);
        // Démarrage différé après que la fenêtre soit visible
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentShown(java.awt.event.ComponentEvent e) {
                if (!animator.isAnimating()) animator.start();
            }
        });
    }

    private static GLCapabilities buildCaps() {
        GLProfile profile;
        try {
            profile = GLProfile.get(GLProfile.GL3);
        } catch (GLException e) {
            System.err.println("[Lenia] GL3 indisponible, repli sur GL par défaut : " + e.getMessage());
            profile = GLProfile.getDefault();
        }
        GLCapabilities caps = new GLCapabilities(profile);
        caps.setDoubleBuffered(true);
        caps.setHardwareAccelerated(true);
        return caps;
    }

    // ═════════════════════════════════════════════════════════════════════════
    // GL EVENT LISTENER
    // ═════════════════════════════════════════════════════════════════════════

    @Override
    public void init(GLAutoDrawable d) {
        GL3 gl = d.getGL().getGL3();
        gl.setSwapInterval(1);

        // VAO vide obligatoire en GL 3.3 core profile
        int[] arr = new int[1];
        gl.glGenVertexArrays(1, arr, 0);
        vao = arr[0];
        gl.glBindVertexArray(vao);

        // Textures ping-pong
        gl.glGenTextures(2, tex, 0);
        for (int i = 0; i < 2; i++) {
            gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[i]);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_MIN_FILTER, GL3.GL_NEAREST);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_MAG_FILTER, GL3.GL_LINEAR);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_WRAP_S, GL3.GL_CLAMP_TO_EDGE);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_WRAP_T, GL3.GL_CLAMP_TO_EDGE);
            gl.glTexImage2D(GL3.GL_TEXTURE_2D, 0, GL3.GL_R32F, worldW, worldH, 0,
                    GL3.GL_RED, GL3.GL_FLOAT, (FloatBuffer) null);
        }

        // FBOs
        gl.glGenFramebuffers(2, fbo, 0);
        for (int i = 0; i < 2; i++) {
            gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, fbo[i]);
            gl.glFramebufferTexture2D(GL3.GL_FRAMEBUFFER, GL3.GL_COLOR_ATTACHMENT0,
                    GL3.GL_TEXTURE_2D, tex[i], 0);
            int st = gl.glCheckFramebufferStatus(GL3.GL_FRAMEBUFFER);
            if (st != GL3.GL_FRAMEBUFFER_COMPLETE)
                System.err.println("[Lenia] FBO " + i + " incomplet : 0x" + Integer.toHexString(st));
        }
        gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, 0);

        // Programmes
        progSim     = compileProgram(gl, VERT, FRAG_SIM);
        progDisplay = compileProgram(gl, VERT, FRAG_DISPLAY);

        // Uniforms — simulation
        uS_State = gl.glGetUniformLocation(progSim, "uState");
        uS_W     = gl.glGetUniformLocation(progSim, "uWorldW");
        uS_H     = gl.glGetUniformLocation(progSim, "uWorldH");
        uS_R     = gl.glGetUniformLocation(progSim, "uR");
        uS_Dt    = gl.glGetUniformLocation(progSim, "uDt");
        uS_MuK   = gl.glGetUniformLocation(progSim, "uMuK");
        uS_SigK  = gl.glGetUniformLocation(progSim, "uSigK");
        uS_MuG   = gl.glGetUniformLocation(progSim, "uMuG");
        uS_SigG  = gl.glGetUniformLocation(progSim, "uSigG");

        // Uniforms — display
        uD_State  = gl.glGetUniformLocation(progDisplay, "uState");
        uD_W      = gl.glGetUniformLocation(progDisplay, "uWorldW");
        uD_H      = gl.glGetUniformLocation(progDisplay, "uWorldH");
        uD_OffX   = gl.glGetUniformLocation(progDisplay, "uOffX");
        uD_OffY   = gl.glGetUniformLocation(progDisplay, "uOffY");
        uD_InvZoom= gl.glGetUniformLocation(progDisplay, "uInvZoom");
        uD_VW     = gl.glGetUniformLocation(progDisplay, "uViewW");
        uD_VH     = gl.glGetUniformLocation(progDisplay, "uViewH");
        uD_Pal    = gl.glGetUniformLocation(progDisplay, "uPalette");

        glReady = true;
        System.out.println("[Lenia] GL initialisé : " + gl.glGetString(GL3.GL_RENDERER)
                + " / " + gl.glGetString(GL3.GL_VERSION));
    }

    @Override public void reshape(GLAutoDrawable d, int x, int y, int w, int h) { /* géré dans display */ }

    @Override
    public void display(GLAutoDrawable d) {
        if (!glReady) return;
        GL3 gl = d.getGL().getGL3();

        // ── 0. Chargement monde (priorité max) ────────────────────────────
        StateLoad load = pendingLoad;
        if (load != null) {
            pendingLoad = null;
            if (load.w() != worldW || load.h() != worldH) doResize(gl, load.w(), load.h());
            FloatBuffer buf = Buffers.newDirectFloatBuffer(load.data());
            gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
            gl.glTexSubImage2D(GL3.GL_TEXTURE_2D, 0, 0, 0, worldW, worldH,
                    GL3.GL_RED, GL3.GL_FLOAT, buf);
        }

        // ── 0b. Capture état pour sauvegarde ──────────────────────────────
        CountDownLatch latch = captureLatch;
        if (latch != null) {
            FloatBuffer buf = Buffers.newDirectFloatBuffer(worldW * worldH);
            gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
            gl.glGetTexImage(GL3.GL_TEXTURE_2D, 0, GL3.GL_RED, GL3.GL_FLOAT, buf);
            float[] arr = new float[worldW * worldH];
            buf.rewind(); buf.get(arr);
            capturedState = arr;
            captureLatch  = null;
            latch.countDown();
        }

        // ── 1. Opérations en attente ───────────────────────────────────────
        if (pendingResize) {
            pendingResize = false;
            doResize(gl, pendingResW, pendingResH);
        }
        if (pendingClear) {
            pendingClear = false;
            doClear(gl);
        }
        if (pendingRandomize) {
            pendingRandomize = false;
            doRandomize(gl);
        }
        if (!pendingStamps.isEmpty() || !pendingErases.isEmpty()) {
            doEdits(gl);
        }

        // ── 2. Simulation ──────────────────────────────────────────────────
        LeniaSimulation.Species sp = sim.getActiveSpecies();
        if (running) {
            for (int s = 0; s < stepsPerFrame; s++) simStep(gl, sp);
            // FPS
            fpsCount++;
            long now = System.currentTimeMillis();
            if (now - fpsTime >= 1000L) {
                fps = fpsCount * 1000f / (now - fpsTime);
                fpsCount = 0;
                fpsTime  = now;
            }
        } else if (pendingStep) {
            pendingStep = false;
            simStep(gl, sp);
        }

        // ── 3. Affichage ───────────────────────────────────────────────────
        int vw = getWidth(), vh = getHeight();
        gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, 0);
        gl.glViewport(0, 0, vw, vh);
        gl.glClearColor(0.055f, 0.055f, 0.078f, 1f);
        gl.glClear(GL3.GL_COLOR_BUFFER_BIT);

        gl.glUseProgram(progDisplay);
        gl.glActiveTexture(GL3.GL_TEXTURE0);
        gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
        gl.glUniform1i(uD_State,   0);
        gl.glUniform1i(uD_W,       worldW);
        gl.glUniform1i(uD_H,       worldH);
        gl.glUniform1f(uD_OffX,    (float) offsetX);
        gl.glUniform1f(uD_OffY,    (float) offsetY);
        gl.glUniform1f(uD_InvZoom, (float)(1.0 / zoom));
        gl.glUniform1f(uD_VW,      vw);
        gl.glUniform1f(uD_VH,      vh);
        gl.glUniform1i(uD_Pal,     palette.ordinal());
        gl.glDrawArrays(GL3.GL_TRIANGLE_STRIP, 0, 4);
    }

    @Override
    public void dispose(GLAutoDrawable d) {
        GL3 gl = d.getGL().getGL3();
        gl.glDeleteTextures(2, tex, 0);
        gl.glDeleteFramebuffers(2, fbo, 0);
        gl.glDeleteProgram(progSim);
        gl.glDeleteProgram(progDisplay);
        gl.glDeleteVertexArrays(1, new int[]{vao}, 0);
    }

    // ═════════════════════════════════════════════════════════════════════════
    // OPÉRATIONS GL INTERNES
    // ═════════════════════════════════════════════════════════════════════════

    /** Un pas de simulation : curr → next, puis swap */
    private void simStep(GL3 gl, LeniaSimulation.Species sp) {
        gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, fbo[next]);
        gl.glViewport(0, 0, worldW, worldH);

        gl.glUseProgram(progSim);
        gl.glActiveTexture(GL3.GL_TEXTURE0);
        gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
        gl.glUniform1i(uS_State, 0);
        gl.glUniform1i(uS_W,     worldW);
        gl.glUniform1i(uS_H,     worldH);
        gl.glUniform1i(uS_R,     sp.R());
        gl.glUniform1f(uS_Dt,    (float) sp.dt());
        gl.glUniform1f(uS_MuK,   (float) sp.muK());
        gl.glUniform1f(uS_SigK,  (float) sp.sigK());
        gl.glUniform1f(uS_MuG,   (float) sp.muG());
        gl.glUniform1f(uS_SigG,  (float) sp.sigG());
        gl.glDrawArrays(GL3.GL_TRIANGLE_STRIP, 0, 4);

        int tmp = curr; curr = next; next = tmp;
        gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, 0);
    }

    /** Efface la texture courante (upload de zéros) */
    private void doClear(GL3 gl) {
        FloatBuffer buf = Buffers.newDirectFloatBuffer(worldW * worldH);
        // buf déjà à zéro
        gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
        gl.glTexSubImage2D(GL3.GL_TEXTURE_2D, 0, 0, 0, worldW, worldH,
                GL3.GL_RED, GL3.GL_FLOAT, buf);
    }

    /** Remplissage aléatoire — initialisation correcte pour Lenia */
    private void doRandomize(GL3 gl) {
        Random rng = new Random();
        // Densité p = muG de l'espèce active : u_intérieur ≈ p × 1.0 = muG → viable
        float p = (float) sim.getActiveSpecies().muG();
        FloatBuffer buf = Buffers.newDirectFloatBuffer(worldW * worldH);
        for (int i = 0; i < worldW * worldH; i++)
            buf.put(rng.nextFloat() < p ? (0.5f + rng.nextFloat() * 0.5f) : 0f);
        buf.rewind();
        gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
        gl.glTexSubImage2D(GL3.GL_TEXTURE_2D, 0, 0, 0, worldW, worldH,
                GL3.GL_RED, GL3.GL_FLOAT, buf);
    }

    /**
     * Applique les stamps et erases en attente.
     * Aller-retour CPU minimal — ne se produit qu'à la demande (clic/drag souris).
     */
    private void doEdits(GL3 gl) {
        // Téléchargement texture → tableau CPU
        FloatBuffer dlBuf = Buffers.newDirectFloatBuffer(worldW * worldH);
        gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
        gl.glGetTexImage(GL3.GL_TEXTURE_2D, 0, GL3.GL_RED, GL3.GL_FLOAT, dlBuf);
        float[] arr = new float[worldW * worldH];
        dlBuf.rewind();
        dlBuf.get(arr);

        // Stamps
        float[] op;
        while ((op = pendingStamps.poll()) != null) {
            int wx = (int) op[0], wy = (int) op[1], R = (int) op[2];
            int sd = 2 * R + 1;
            for (int dy = -R; dy <= R; dy++) {
                int wy2 = ((wy + dy) % worldH + worldH) % worldH;
                for (int dx = -R; dx <= R; dx++) {
                    float v = op[3 + (dy + R) * sd + (dx + R)];
                    if (v > 0.001f) {
                        int wx2 = ((wx + dx) % worldW + worldW) % worldW;
                        arr[wy2 * worldW + wx2] = Math.min(1f, arr[wy2 * worldW + wx2] + v);
                    }
                }
            }
        }

        // Erases
        int[] er;
        while ((er = pendingErases.poll()) != null) {
            int cx = er[0], cy = er[1], rad = er[2];
            for (int dy = -rad; dy <= rad; dy++) {
                int wy2 = ((cy + dy) % worldH + worldH) % worldH;
                for (int dx = -rad; dx <= rad; dx++) {
                    if (dx * dx + dy * dy <= rad * rad) {
                        int wx2 = ((cx + dx) % worldW + worldW) % worldW;
                        arr[wy2 * worldW + wx2] = 0f;
                    }
                }
            }
        }

        // Ré-upload
        FloatBuffer upBuf = Buffers.newDirectFloatBuffer(arr);
        gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[curr]);
        gl.glTexSubImage2D(GL3.GL_TEXTURE_2D, 0, 0, 0, worldW, worldH,
                GL3.GL_RED, GL3.GL_FLOAT, upBuf);
    }

    /** Redimensionnement du monde : recrée les textures et FBOs */
    private void doResize(GL3 gl, int newW, int newH) {
        worldW = newW;
        worldH = newH;

        gl.glDeleteTextures(2, tex, 0);
        gl.glDeleteFramebuffers(2, fbo, 0);

        gl.glGenTextures(2, tex, 0);
        for (int i = 0; i < 2; i++) {
            gl.glBindTexture(GL3.GL_TEXTURE_2D, tex[i]);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_MIN_FILTER, GL3.GL_NEAREST);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_MAG_FILTER, GL3.GL_LINEAR);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_WRAP_S, GL3.GL_CLAMP_TO_EDGE);
            gl.glTexParameteri(GL3.GL_TEXTURE_2D, GL3.GL_TEXTURE_WRAP_T, GL3.GL_CLAMP_TO_EDGE);
            gl.glTexImage2D(GL3.GL_TEXTURE_2D, 0, GL3.GL_R32F, worldW, worldH, 0,
                    GL3.GL_RED, GL3.GL_FLOAT, (FloatBuffer) null);
        }
        gl.glGenFramebuffers(2, fbo, 0);
        for (int i = 0; i < 2; i++) {
            gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, fbo[i]);
            gl.glFramebufferTexture2D(GL3.GL_FRAMEBUFFER, GL3.GL_COLOR_ATTACHMENT0,
                    GL3.GL_TEXTURE_2D, tex[i], 0);
        }
        gl.glBindFramebuffer(GL3.GL_FRAMEBUFFER, 0);
        curr = 0; next = 1;
    }

    // ═════════════════════════════════════════════════════════════════════════
    // COMPILATION SHADERS
    // ═════════════════════════════════════════════════════════════════════════

    private int compileProgram(GL3 gl, String vertSrc, String fragSrc) {
        int vs = compileShader(gl, GL3.GL_VERTEX_SHADER,   vertSrc);
        int fs = compileShader(gl, GL3.GL_FRAGMENT_SHADER, fragSrc);
        int p  = gl.glCreateProgram();
        gl.glAttachShader(p, vs);
        gl.glAttachShader(p, fs);
        gl.glLinkProgram(p);
        int[] st = new int[1];
        gl.glGetProgramiv(p, GL3.GL_LINK_STATUS, st, 0);
        if (st[0] == GL3.GL_FALSE) {
            byte[] log = new byte[2048]; int[] len = new int[1];
            gl.glGetProgramInfoLog(p, 2048, len, 0, log, 0);
            System.err.println("[Lenia] Lien programme : " + new String(log, 0, len[0]));
        }
        gl.glDeleteShader(vs);
        gl.glDeleteShader(fs);
        return p;
    }

    private int compileShader(GL3 gl, int type, String src) {
        int s = gl.glCreateShader(type);
        gl.glShaderSource(s, 1, new String[]{src}, null);
        gl.glCompileShader(s);
        int[] st = new int[1];
        gl.glGetShaderiv(s, GL3.GL_COMPILE_STATUS, st, 0);
        if (st[0] == GL3.GL_FALSE) {
            byte[] log = new byte[2048]; int[] len = new int[1];
            gl.glGetShaderInfoLog(s, 2048, len, 0, log, 0);
            System.err.println("[Lenia] Shader : " + new String(log, 0, len[0]));
        }
        return s;
    }

    // ═════════════════════════════════════════════════════════════════════════
    // SOURIS
    // ═════════════════════════════════════════════════════════════════════════

    private void setupMouse() {
        addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                requestFocusInWindow();
                if (SwingUtilities.isLeftMouseButton(e)) {
                    if ((e.getModifiersEx() & InputEvent.CTRL_DOWN_MASK) != 0) {
                        panDrag = true;
                        lastMX = e.getX(); lastMY = e.getY();
                    } else if (stampMode) {
                        stampDrag = true;
                        fireStamp(e.getX(), e.getY());
                    }
                } else if (SwingUtilities.isRightMouseButton(e)) {
                    eraseDrag = true;
                    fireErase(e.getX(), e.getY());
                }
            }
            @Override public void mouseReleased(MouseEvent e) {
                panDrag = false; eraseDrag = false; stampDrag = false;
            }
        });

        addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseDragged(MouseEvent e) {
                if (panDrag) {
                    double dx = e.getX() - lastMX, dy = e.getY() - lastMY;
                    offsetX -= dx / zoom;
                    // Y Swing (0=haut) est inversé par rapport au Y GL (0=bas)
                    // → pan vers le bas (dy>0) doit révéler la partie basse du monde (offsetY croît)
                    offsetY += dy / zoom;
                    lastMX = e.getX(); lastMY = e.getY();
                } else if (eraseDrag) {
                    fireErase(e.getX(), e.getY());
                } else if (stampDrag) {
                    fireStamp(e.getX(), e.getY());
                }
            }
        });

        addMouseWheelListener(e -> {
            double factor = e.getWheelRotation() < 0 ? 1.15 : 1.0 / 1.15;
            double mx = e.getX();
            // Pivot en Y : convertir sy Swing → fmy dans le repère GL
            double fmy = getHeight() - e.getY();
            offsetX += mx  / zoom;
            offsetY += fmy / zoom;
            zoom = Math.max(0.1, Math.min(64.0, zoom * factor));
            offsetX -= mx  / zoom;
            offsetY -= fmy / zoom;
        });
    }

    private void fireStamp(int sx, int sy) {
        int[] wc = screenToWorld(sx, sy);
        if (onWorldClick != null) onWorldClick.accept(wc[0], wc[1]);
    }

    private void fireErase(int sx, int sy) {
        int[] wc = screenToWorld(sx, sy);
        int r = Math.max(2, (int)(18.0 / zoom));
        pendingErases.add(new int[]{wc[0], wc[1], r});
    }

    private int[] screenToWorld(int sx, int sy) {
        int wx = (int) Math.floor(offsetX + sx / zoom);
        // Y Swing (0=haut) ↔ Y GL (0=bas) : inverser sy
        int wy = (int) Math.floor(offsetY + (getHeight() - sy) / zoom);
        return new int[]{
            Math.max(0, Math.min(worldW - 1, wx)),
            Math.max(0, Math.min(worldH - 1, wy))
        };
    }

    // ═════════════════════════════════════════════════════════════════════════
    // API PUBLIQUE
    // ═════════════════════════════════════════════════════════════════════════

    public void setOnWorldClick(BiConsumer<Integer, Integer> cb) { this.onWorldClick = cb; }

    public void setStampMode(boolean b) {
        stampMode = b;
        setCursor(b ? Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR) : Cursor.getDefaultCursor());
    }
    public boolean isStampMode() { return stampMode; }

    /**
     * Met en file d'attente un stamp à la position monde (wx, wy).
     * Appelé depuis l'EDT ; consommé dans le thread GL.
     */
    public void queueStamp(int wx, int wy, float[] stamp, int R) {
        float[] op = new float[3 + stamp.length];
        op[0] = wx; op[1] = wy; op[2] = R;
        System.arraycopy(stamp, 0, op, 3, stamp.length);
        pendingStamps.add(op);
    }

    public void clear()      { pendingClear     = true; }
    public void randomize()  { pendingRandomize = true; }
    public void stepOnce()   { pendingStep      = true; }

    public void resize(int newW, int newH) {
        sim.resize(newW, newH);
        pendingResW   = newW;
        pendingResH   = newH;
        pendingResize = true;
    }

    public void toggleRunning() { running = !running; }
    public boolean isRunning()  { return running; }

    public void setStepsPerFrame(int n) { stepsPerFrame = Math.max(1, n); }
    public float getFps()               { return fps; }

    public double getZoom() { return zoom; }

    public void setZoom(double z) {
        double cx = offsetX + getWidth()  / (2.0 * zoom);
        double cy = offsetY + getHeight() / (2.0 * zoom);
        zoom    = Math.max(0.1, Math.min(64.0, z));
        offsetX = cx - getWidth()  / (2.0 * zoom);
        offsetY = cy - getHeight() / (2.0 * zoom);
    }

    public void centerView() {
        offsetX = worldW / 2.0 - getWidth()  / (2.0 * zoom);
        // Y GL : offsetY = Y monde au bas de l'écran
        offsetY = worldH / 2.0 - getHeight() / (2.0 * zoom);
    }

    public void setPalette(LeniaPalette p) { palette = p; }
    public LeniaPalette getPalette()       { return palette; }

    public void startAnimator() {
        if (!animator.isAnimating()) animator.start();
    }

    // ════════════════════════════════════════════════════════════════════════
    // CAPTURE / CHARGEMENT D'ÉTAT (pour la persistance)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Bloque jusqu'à ce que le thread GL ait pris un snapshot de l'état courant.
     * Appelable depuis un thread quelconque (EDT, SwingWorker…).
     * @return float[] de taille worldW×worldH, ou null si timeout.
     */
    public float[] captureState() throws InterruptedException {
        CountDownLatch l = new CountDownLatch(1);
        capturedState = null;
        captureLatch  = l;
        l.await(3, TimeUnit.SECONDS);
        return capturedState;
    }

    /** Dimensions du monde lors de la dernière capture. */
    public int getCapturedW() { return worldW; }
    public int getCapturedH() { return worldH; }

    /**
     * Charge un état depuis un float[].
     * Si les dimensions sont différentes, le monde est redimensionné.
     */
    public void loadState(float[] data, int w, int h) {
        pendingLoad = new StateLoad(data, w, h);
        sim.resize(w, h);
    }
}
