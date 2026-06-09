package lenia;

import javax.imageio.ImageIO;
import java.awt.image.*;
import java.io.*;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.prefs.Preferences;
import java.util.stream.Stream;
import java.util.zip.*;

/**
 * Gestion de la persistance des mondes Lenia.
 *
 * Structure sur disque :
 * <pre>
 * saveDir/
 *   nom-du-monde/
 *     meta.properties    ← métadonnées (nom, taille, espèce, dates)
 *     state.bin.gz       ← état complet (float[] GZIP)
 *     preview.png        ← aperçu actuel
 *     history/
 *       2024-01-15_14-30-00.png   ← images périodiques
 * </pre>
 */
public class LeniaWorldManager {

    // ── Préférences persistantes ─────────────────────────────────────────────
    private static final Preferences PREFS = Preferences.userNodeForPackage(LeniaWorldManager.class);
    private static final String PREF_SAVE_DIR       = "saveDirectory";
    private static final String PREF_AUTOSAVE_MIN   = "autoSaveIntervalMinutes";
    private static final String PREF_AUTOSAVE_ON    = "autoSaveEnabled";

    // ── Noms générés ─────────────────────────────────────────────────────────
    private static final String[] ADJS = {
        "orbital", "quantique", "cosmique", "doré", "éternel", "primordial",
        "fluidique", "pulsant", "cristallin", "abyssal", "céleste", "lumineux",
        "vibrant", "spiralé", "infini", "vivant", "radieux", "fugace",
        "tourbillant", "silencieux", "mouvant", "fractal", "dense", "subtil"
    };
    private static final String[] NOUNS = {
        "orbium", "vague", "spirale", "nébuleuse", "écume", "plasma",
        "tourbillon", "flux", "éther", "cosmos", "nexus", "eden",
        "morphe", "glider", "cellule", "prisme", "croissant", "gyration",
        "bloom", "drift", "pulse", "halo", "vortex", "nexus"
    };

    // ── Champs ───────────────────────────────────────────────────────────────
    private Path saveDir;
    private final Random rng = new Random();

    // ── Format de date ────────────────────────────────────────────────────────
    static final DateTimeFormatter DATETIME_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").withZone(ZoneId.systemDefault());
    static final DateTimeFormatter DISPLAY_FMT =
        DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault());

    // ════════════════════════════════════════════════════════════════════════
    // CONSTRUCTION / CONFIG
    // ════════════════════════════════════════════════════════════════════════

    public LeniaWorldManager() {
        String def = System.getProperty("user.home") + File.separator + "lenia-worlds";
        String dir = PREFS.get(PREF_SAVE_DIR, def);
        saveDir = Path.of(dir);
    }

    // ── Dossier de sauvegarde ─────────────────────────────────────────────────
    public Path getSaveDir()  { return saveDir; }

    public void setSaveDir(Path p) {
        saveDir = p;
        PREFS.put(PREF_SAVE_DIR, p.toString());
    }

    // ── Auto-save ─────────────────────────────────────────────────────────────
    public int  getAutoSaveInterval() { return PREFS.getInt(PREF_AUTOSAVE_MIN, 5); }
    public void setAutoSaveInterval(int minutes) { PREFS.putInt(PREF_AUTOSAVE_MIN, minutes); }

    public boolean isAutoSaveEnabled() { return PREFS.getBoolean(PREF_AUTOSAVE_ON, false); }
    public void setAutoSaveEnabled(boolean b) { PREFS.putBoolean(PREF_AUTOSAVE_ON, b); }

    // ════════════════════════════════════════════════════════════════════════
    // GÉNÉRATION DE NOM
    // ════════════════════════════════════════════════════════════════════════

    /** Génère un nom aléatoire type "orbital-orbium" */
    public String generateName() {
        String adj  = ADJS[rng.nextInt(ADJS.length)];
        String noun = NOUNS[rng.nextInt(NOUNS.length)];
        String base = adj + "-" + noun;
        // Évite les doublons en ajoutant un suffixe si le dossier existe
        Path candidate = saveDir.resolve(base);
        if (!Files.exists(candidate)) return base;
        for (int i = 2; i < 1000; i++) {
            String name = base + "-" + i;
            if (!Files.exists(saveDir.resolve(name))) return name;
        }
        return base + "-" + System.currentTimeMillis();
    }

    // ════════════════════════════════════════════════════════════════════════
    // SAUVEGARDE
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Sauvegarde complète : state + meta + preview.
     *
     * @param worldName  nom du monde
     * @param state      float[] de taille w×h
     * @param w, h       dimensions
     * @param species    espèce active
     * @param preview    image de prévisualisation (peut être null)
     */
    public void saveWorld(String worldName, float[] state, int w, int h,
                          LeniaSimulation.Species species, BufferedImage preview)
            throws IOException {
        Path worldDir = worldDir(worldName);
        Files.createDirectories(worldDir);

        // ── state.bin.gz ──
        saveState(worldDir.resolve("state.bin.gz"), state, w, h);

        // ── preview.png ──
        if (preview != null)
            ImageIO.write(preview, "png", worldDir.resolve("preview.png").toFile());

        // ── meta.properties ──
        Properties meta = loadMeta(worldDir);  // preserve existing fields
        meta.setProperty("name",        worldName);
        meta.setProperty("width",       String.valueOf(w));
        meta.setProperty("height",      String.valueOf(h));
        meta.setProperty("species",     species.name());
        meta.setProperty("speciesR",    String.valueOf(species.R()));
        meta.setProperty("speciesDt",   String.valueOf(species.dt()));
        meta.setProperty("speciesMuG",  String.valueOf(species.muG()));
        meta.setProperty("speciesSigG", String.valueOf(species.sigG()));
        meta.setProperty("lastSaved",   Instant.now().toString());
        if (!meta.containsKey("created"))
            meta.setProperty("created", Instant.now().toString());

        saveMeta(worldDir.resolve("meta.properties"), meta);
    }

    /**
     * Sauvegarde d'une image dans l'historique (uniquement image, pas l'état).
     */
    public void saveHistory(String worldName, BufferedImage img) throws IOException {
        Path histDir = worldDir(worldName).resolve("history");
        Files.createDirectories(histDir);
        String ts   = DATETIME_FMT.format(Instant.now());
        Path   file = histDir.resolve(ts + ".png");
        ImageIO.write(img, "png", file.toFile());
        pruneHistory(histDir, 200);   // garde au max 200 images
    }

    /** Supprime les images d'historique les plus anciennes si > max */
    private void pruneHistory(Path histDir, int max) {
        try (Stream<Path> s = Files.list(histDir)) {
            List<Path> files = s
                .filter(p -> p.toString().endsWith(".png"))
                .sorted()
                .toList();
            for (int i = 0; i < files.size() - max; i++)
                Files.deleteIfExists(files.get(i));
        } catch (IOException ignored) {}
    }

    // ════════════════════════════════════════════════════════════════════════
    // CHARGEMENT
    // ════════════════════════════════════════════════════════════════════════

    public record WorldData(String name, float[] state, int width, int height,
                            String speciesName, String created, String lastSaved) {}

    /** Charge un monde depuis le disque. */
    public WorldData loadWorld(String worldName) throws IOException {
        Path worldDir = worldDir(worldName);
        float[] state = loadState(worldDir.resolve("state.bin.gz"));
        Properties meta = loadMeta(worldDir);
        int w    = Integer.parseInt(meta.getProperty("width",  "512"));
        int h    = Integer.parseInt(meta.getProperty("height", "512"));
        String sp = meta.getProperty("species", "?");
        String created    = formatInstant(meta.getProperty("created", ""));
        String lastSaved  = formatInstant(meta.getProperty("lastSaved", ""));
        return new WorldData(worldName, state, w, h, sp, created, lastSaved);
    }

    // ════════════════════════════════════════════════════════════════════════
    // LISTE DES MONDES
    // ════════════════════════════════════════════════════════════════════════

    public record WorldInfo(String name, String displayDate, String size, Path previewPath) {}

    /** Retourne la liste des mondes sauvegardés, triés par date de dernière sauvegarde. */
    public List<WorldInfo> listWorlds() {
        if (!Files.isDirectory(saveDir)) return List.of();
        try (Stream<Path> s = Files.list(saveDir)) {
            return s
                .filter(p -> Files.isDirectory(p) && Files.exists(p.resolve("meta.properties")))
                .map(this::toWorldInfo)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing((WorldInfo wi) -> wi.displayDate()).reversed())
                .toList();
        } catch (IOException e) { return List.of(); }
    }

    private WorldInfo toWorldInfo(Path worldDir) {
        try {
            Properties meta = loadMeta(worldDir);
            String name  = meta.getProperty("name", worldDir.getFileName().toString());
            String date  = formatInstant(meta.getProperty("lastSaved", ""));
            int w        = Integer.parseInt(meta.getProperty("width",  "?"));
            int h        = Integer.parseInt(meta.getProperty("height", "?"));
            String size  = w + "×" + h;
            Path preview = worldDir.resolve("preview.png");
            return new WorldInfo(name, date, size, Files.exists(preview) ? preview : null);
        } catch (Exception e) { return null; }
    }

    /** Compte les images d'historique d'un monde. */
    public int historyCount(String worldName) {
        Path histDir = worldDir(worldName).resolve("history");
        if (!Files.isDirectory(histDir)) return 0;
        try (Stream<Path> s = Files.list(histDir)) {
            return (int) s.filter(p -> p.toString().endsWith(".png")).count();
        } catch (IOException e) { return 0; }
    }

    // ════════════════════════════════════════════════════════════════════════
    // RENDU CPU (pour la preview et l'historique)
    // ════════════════════════════════════════════════════════════════════════

    /**
     * Convertit un float[] en BufferedImage en appliquant la palette courante.
     * Utilisé uniquement pour les sauvegardes — pas dans la boucle de rendu.
     */
    public static BufferedImage renderState(float[] state, int w, int h,
                                             LeniaPalette palette) {
        // Redimensionne vers max 1024 pour les previews volumineuses
        int outW = Math.min(w, 1024);
        int outH = Math.min(h, 1024);
        float scaleX = (float) w / outW;
        float scaleY = (float) h / outH;

        BufferedImage img = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
        int[] px = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        for (int y = 0; y < outH; y++) {
            int sy = (int)(y * scaleY);
            for (int x = 0; x < outW; x++) {
                int sx  = (int)(x * scaleX);
                float v = Math.max(0f, Math.min(1f, state[sy * w + sx]));
                px[y * outW + x] = paletteRGB(v, palette);
            }
        }
        return img;
    }

    private static int paletteRGB(float t, LeniaPalette p) {
        return switch (p) {
            case VIRIDIS  -> packRGB(
                    0.267f+t*(0.004f+t*(1.873f+t*(-2.455f+t*1.412f))),
                    0.005f+t*(1.423f+t*(-1.084f+t*(0.576f-t*0.019f))),
                    0.329f+t*(1.234f+t*(-2.000f+t*(1.776f-t*0.620f))));
            case PLASMA   -> packRGB(
                    0.050f+t*(2.956f+t*(-2.465f+t*(1.559f-t*0.101f))),
                    0.030f+t*(-0.406f+t*(2.178f+t*(-1.970f+t*0.512f))),
                    0.527f+t*(1.320f+t*(-3.498f+t*(3.553f-t*1.427f))));
            case INFERNO  -> packRGB(
                   -0.002f+t*(0.744f+t*(1.968f+t*(-2.390f+t*1.141f))),
                   -0.001f+t*(-0.031f+t*(1.824f+t*(-1.812f+t*0.649f))),
                    0.013f+t*(1.654f+t*(-2.787f+t*(2.481f-t*1.106f))));
            case FIRE     -> packRGB(t*3f, t*3f-1f, t*3f-2f);
            case OCEAN    -> packRGB(0f, t*0.6f, 0.3f+t*0.7f);
            case GREYSCALE -> { int g = clamp8(t); yield (g<<16)|(g<<8)|g; }
        };
    }

    private static int packRGB(float r, float g, float b) {
        return (clamp8(r) << 16) | (clamp8(g) << 8) | clamp8(b);
    }
    private static int clamp8(float v) { return Math.max(0, Math.min(255, (int)(v * 255))); }

    // ════════════════════════════════════════════════════════════════════════
    // I/O BAS NIVEAU
    // ════════════════════════════════════════════════════════════════════════

    private void saveState(Path file, float[] data, int w, int h) throws IOException {
        try (DataOutputStream out = new DataOutputStream(
                new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(file))))) {
            out.writeInt(w);
            out.writeInt(h);
            for (float v : data) out.writeFloat(v);
        }
    }

    private float[] loadState(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(
                new GZIPInputStream(new BufferedInputStream(Files.newInputStream(file))))) {
            int w = in.readInt(), h = in.readInt();
            float[] data = new float[w * h];
            for (int i = 0; i < data.length; i++) data[i] = in.readFloat();
            return data;
        }
    }

    private Properties loadMeta(Path worldDir) {
        Properties p = new Properties();
        Path f = worldDir.resolve("meta.properties");
        if (Files.exists(f)) {
            try (Reader r = Files.newBufferedReader(f)) { p.load(r); }
            catch (IOException ignored) {}
        }
        return p;
    }

    private void saveMeta(Path file, Properties p) throws IOException {
        try (Writer w = Files.newBufferedWriter(file)) {
            p.store(w, "Lenia World Metadata");
        }
    }

    private Path worldDir(String name) { return saveDir.resolve(name); }

    private String formatInstant(String iso) {
        if (iso == null || iso.isBlank()) return "–";
        try { return DISPLAY_FMT.format(Instant.parse(iso)); }
        catch (Exception e) { return iso; }
    }
}
