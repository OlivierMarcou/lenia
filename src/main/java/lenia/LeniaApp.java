package lenia;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.event.ChangeListener;
import javax.swing.plaf.ColorUIResource;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.List;

public class LeniaApp extends JFrame {

    static final Color BG_DARK  = new Color(0x0E0E14);
    static final Color BG_PANEL = new Color(0x16161F);
    static final Color BG_CARD  = new Color(0x1E1E2A);
    static final Color BG_INPUT = new Color(0x252535);
    static final Color ACCENT   = new Color(0x50B4FF);
    static final Color ACCENT2  = new Color(0x8C5AFF);
    static final Color TEXT_HI  = new Color(0xE8E8F0);
    static final Color TEXT_MED = new Color(0x9090A8);
    static final Color TEXT_LO  = new Color(0x5A5A72);
    static final Color SEP      = new Color(0x2A2A3A);
    static final Color GREEN    = new Color(0x4AE080);
    static final Color ORANGE   = new Color(0xFFAA40);
    static final Color RED2     = new Color(0xFF6060);

    private LeniaSimulation   sim;
    private LeniaGLPanel      panel;
    private LeniaWorldManager worldManager;
    private String            currentWorldName;
    private Instant           lastAutoSave = null;

    // ── UI refs ───────────────────────────────────────────────────────────────
    private JLabel   lblFps, lblSize, lblZoom, lblWorldName, lblSaveStatus;
    private JLabel   lblSaveDir, lblHistoryCount, lblClass;
    private JButton  btnPlay;
    private JSlider  sldSpeed, sldZoom;
    private JTextArea txtDesc;
    private JComboBox<String> cbWorldSize;
    private JToggleButton     btnAutoSave;
    private JSpinner          spnInterval;

    // ── Grille d'espèces ────────────────────────────────────────────────────────
    private JPanel    speciesGrid;                       // conteneur des vignettes
    private JTextField speciesFilter;                    // filtre texte
    private int       selectedSpeciesIdx = 0;            // index dans Species.ALL
    private final java.util.Map<Integer, ImageIcon> thumbCache = new HashMap<>();
    private final java.util.List<JComponent> gridCells = new ArrayList<>();

    // ── Spinners paramètres ───────────────────────────────────────────────────
    private JSpinner spnR, spnDt, spnMuK, spnSigK, spnMuG, spnSigG;
    private boolean  paramSyncLock = false;   // évite les boucles de mise à jour

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "false");
        SwingUtilities.invokeLater(() -> {
            applyDarkLAF();
            LeniaApp app = new LeniaApp();
            app.setVisible(true);
            app.panel.startAnimator();
        });
    }

    public LeniaApp() {
        sim          = new LeniaSimulation(512, 512);
        panel        = new LeniaGLPanel(sim);
        worldManager = new LeniaWorldManager();
        currentWorldName = worldManager.generateName();

        setTitle("LENIA — " + currentWorldName);
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setSize(1500, 940);
        setMinimumSize(new Dimension(1000, 640));
        setLocationRelativeTo(null);
        getContentPane().setBackground(BG_DARK);
        setLayout(new BorderLayout());

        add(buildTopBar(),  BorderLayout.NORTH);
        add(panel,          BorderLayout.CENTER);
        add(buildSidebar(), BorderLayout.EAST);

        panel.setOnWorldClick((wx, wy) -> {
            // Pose l'espèce SÉLECTIONNÉE dans la grille (pas l'espèce active).
            // Les paramètres de simulation ne changent qu'au clic sur "Appliquer".
            LeniaSimulation.Species sp = LeniaSimulation.Species.ALL.get(selectedSpeciesIdx);
            panel.queueStamp(wx, wy, sp.stamp(), sp.stampR());
        });

        new javax.swing.Timer(300, e -> updateHUD()).start();
        new javax.swing.Timer(15_000, e -> checkAutoSave()).start();

        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(e -> {
            if (e.getID() != KeyEvent.KEY_PRESSED) return false;
            switch (e.getKeyCode()) {
                case KeyEvent.VK_SPACE -> toggleRunning();
                case KeyEvent.VK_RIGHT -> panel.stepOnce();
                case KeyEvent.VK_C     -> panel.clear();
                case KeyEvent.VK_R     -> panel.randomize();
                case KeyEvent.VK_H     -> { panel.centerView(); panel.setZoom(1.0); updateZoomSlider(); }
                case KeyEvent.VK_S     -> { if ((e.getModifiersEx() & InputEvent.CTRL_DOWN_MASK) != 0) triggerSave(false); }
            }
            return false;
        });

        SwingUtilities.invokeLater(() -> {
            syncParamsFromSpecies();
            selectSpecies(0);   // Orbium sélectionné par défaut
            // Place un Orbium au centre au démarrage (au lieu de remplir l'écran)
            LeniaSimulation.Species sp = LeniaSimulation.Species.ALL.get(0);
            panel.queueStamp(sim.getWidth()/2, sim.getHeight()/2, sp.stamp(), sp.stampR());
            if (!panel.isRunning()) toggleRunning();
        });
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SIMULATION
    // ─────────────────────────────────────────────────────────────────────────

    private void toggleRunning() {
        panel.toggleRunning();
        btnPlay.setText(panel.isRunning() ? "⏸" : "▶");
        btnPlay.setForeground(panel.isRunning() ? ACCENT : TEXT_HI);
    }

    private void updateHUD() {
        lblFps.setText(String.format("%.0f fps", panel.getFps()));
        lblSize.setText(sim.getWidth() + "×" + sim.getHeight());
        lblZoom.setText(String.format("×%.2f", panel.getZoom()));
    }

    private void updateZoomSlider() {
        int v = (int)(panel.getZoom() * 10);
        sldZoom.setValue(Math.max(sldZoom.getMinimum(), Math.min(sldZoom.getMaximum(), v)));
    }

    // ─────────────────────────────────────────────────────────────────────────
    // PARAMÈTRES ESPÈCE — synchronisation UI ↔ modèle
    // ─────────────────────────────────────────────────────────────────────────

    /** Recharge les spinners depuis l'espèce active. */
    private void syncParamsFromSpecies() {
        LeniaSimulation.Species sp = sim.getActiveSpecies();
        if (sp == null) return;
        paramSyncLock = true;
        spnR.setValue(sp.R());
        spnDt.setValue(sp.dt());
        spnMuK.setValue(sp.muK());
        spnSigK.setValue(sp.sigK());
        spnMuG.setValue(sp.muG());
        spnSigG.setValue(sp.sigG());
        txtDesc.setText(sp.description());
        lblClass.setText(sp.behaviorClass());
        paramSyncLock = false;
    }

    /** Applique les valeurs des spinners vers l'espèce active et recompile le noyau. */
    private void applyParamsToSpecies() {
        if (paramSyncLock) return;
        LeniaSimulation.Species sp = sim.getActiveSpecies();
        if (sp == null) return;
        sp.setR    ((int)(Integer) spnR.getValue());
        sp.setDt   ((double)(Double) spnDt.getValue());
        sp.setMuK  ((double)(Double) spnMuK.getValue());
        sp.setSigK ((double)(Double) spnSigK.getValue());
        sp.setMuG  ((double)(Double) spnMuG.getValue());
        sp.setSigG ((double)(Double) spnSigG.getValue());
        sim.refreshKernel();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SAUVEGARDE
    // ─────────────────────────────────────────────────────────────────────────

    private void triggerSave(boolean isHistory) {
        String name = currentWorldName;
        LeniaPalette pal = panel.getPalette();
        LeniaSimulation.Species species = sim.getActiveSpecies();
        lblSaveStatus.setText("Sauvegarde…"); lblSaveStatus.setForeground(ORANGE);

        new SwingWorker<Void, Void>() {
            @Override protected Void doInBackground() throws Exception {
                float[] state = panel.captureState(); if (state == null) return null;
                int w = panel.getCapturedW(), h = panel.getCapturedH();
                BufferedImage preview = LeniaWorldManager.renderState(state, w, h, pal);
                worldManager.saveWorld(name, state, w, h, species, preview);
                if (isHistory) worldManager.saveHistory(name, preview);
                return null;
            }
            @Override protected void done() {
                try {
                    get();
                    lastAutoSave = Instant.now();
                    lblSaveStatus.setText("Sauvegardé " + LeniaWorldManager.DISPLAY_FMT.format(lastAutoSave));
                    lblSaveStatus.setForeground(GREEN);
                    updateHistoryCount();
                } catch (Exception ex) {
                    lblSaveStatus.setText("Erreur : " + ex.getMessage());
                    lblSaveStatus.setForeground(RED2);
                }
            }
        }.execute();
    }

    private void checkAutoSave() {
        if (!worldManager.isAutoSaveEnabled()) return;
        long intervalMs = worldManager.getAutoSaveInterval() * 60_000L;
        Instant ref = lastAutoSave != null ? lastAutoSave : Instant.EPOCH;
        if (Instant.now().toEpochMilli() - ref.toEpochMilli() >= intervalMs) triggerSave(true);
    }

    private void updateHistoryCount() {
        int n = worldManager.historyCount(currentWorldName);
        lblHistoryCount.setText(n + " image" + (n > 1 ? "s" : "") + " dans l'historique");
    }

    private void renameWorld() {
        String n = JOptionPane.showInputDialog(this, "Nouveau nom :", currentWorldName);
        if (n == null || n.isBlank()) return;
        currentWorldName = n.trim();
        lblWorldName.setText(currentWorldName);
        setTitle("LENIA — " + currentWorldName);
        updateHistoryCount();
    }

    private void saveAsWorld() {
        String n = (String) JOptionPane.showInputDialog(this, "Nom :", "Sauvegarder sous",
                JOptionPane.PLAIN_MESSAGE, null, null, currentWorldName);
        if (n == null || n.isBlank()) return;
        currentWorldName = n.trim();
        lblWorldName.setText(currentWorldName);
        setTitle("LENIA — " + currentWorldName);
        triggerSave(false);
    }

    private void chooseSaveFolder() {
        JFileChooser fc = new JFileChooser(worldManager.getSaveDir().toFile());
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showDialog(this, "Choisir") == JFileChooser.APPROVE_OPTION) {
            worldManager.setSaveDir(fc.getSelectedFile().toPath());
            lblSaveDir.setText(truncatePath(worldManager.getSaveDir()));
            updateHistoryCount();
        }
    }

    private void openSaveFolder() {
        try { Files.createDirectories(worldManager.getSaveDir());
              Desktop.getDesktop().open(worldManager.getSaveDir().toFile()); }
        catch (Exception ex) { JOptionPane.showMessageDialog(this, ex.getMessage()); }
    }

    private void showLoadDialog() {
        List<LeniaWorldManager.WorldInfo> worlds = worldManager.listWorlds();
        if (worlds.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Aucun monde dans :\n" + worldManager.getSaveDir()); return;
        }
        JDialog dlg = new JDialog(this, "Charger un monde", true);
        dlg.setSize(660, 500); dlg.setLocationRelativeTo(this);
        dlg.setLayout(new BorderLayout(8, 8)); dlg.getContentPane().setBackground(BG_DARK);

        DefaultListModel<LeniaWorldManager.WorldInfo> model = new DefaultListModel<>();
        worlds.forEach(model::addElement);
        JList<LeniaWorldManager.WorldInfo> list = new JList<>(model);
        list.setBackground(BG_INPUT); list.setForeground(TEXT_HI);
        list.setFont(new Font("SansSerif", Font.PLAIN, 12));
        list.setSelectionBackground(new Color(0x2040A0));
        list.setCellRenderer(new DefaultListCellRenderer() {
            public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean foc) {
                LeniaWorldManager.WorldInfo wi = (LeniaWorldManager.WorldInfo) v;
                setText(String.format("<html><b>%s</b> &nbsp;<font color='#9090A8'>%s — %s</font></html>",
                        wi.name(), wi.size(), wi.displayDate()));
                setBackground(sel ? new Color(0x2040A0) : BG_INPUT);
                setForeground(TEXT_HI); setBorder(new EmptyBorder(4, 8, 4, 8));
                return this;
            }
        });

        JLabel preview = new JLabel("", SwingConstants.CENTER);
        preview.setPreferredSize(new Dimension(200, 200));
        preview.setBackground(BG_CARD); preview.setOpaque(true);
        preview.setBorder(BorderFactory.createLineBorder(SEP));

        list.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            LeniaWorldManager.WorldInfo wi = list.getSelectedValue();
            if (wi != null && wi.previewPath() != null) {
                try { BufferedImage img = ImageIO.read(wi.previewPath().toFile());
                      preview.setIcon(new ImageIcon(img.getScaledInstance(196,196,Image.SCALE_SMOOTH)));
                } catch (IOException ignored) { preview.setIcon(null); }
            } else preview.setIcon(null);
        });

        JPanel center = new JPanel(new BorderLayout(6,0)); center.setBackground(BG_DARK);
        center.add(new JScrollPane(list), BorderLayout.CENTER); center.add(preview, BorderLayout.EAST);
        center.setBorder(new EmptyBorder(8,8,0,8)); dlg.add(center, BorderLayout.CENTER);

        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 8)); btns.setBackground(BG_DARK);
        JButton btnLoad = mkBtn("Charger", ACCENT), btnCancel = mkBtn("Annuler", TEXT_MED);
        btns.add(btnCancel); btns.add(btnLoad); dlg.add(btns, BorderLayout.SOUTH);

        btnLoad.addActionListener(e -> { LeniaWorldManager.WorldInfo wi = list.getSelectedValue();
            if (wi != null) { dlg.dispose(); doLoadWorld(wi.name()); }});
        list.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount()==2 && list.getSelectedValue()!=null)
                    { dlg.dispose(); doLoadWorld(list.getSelectedValue().name()); }
            }
        });
        btnCancel.addActionListener(e -> dlg.dispose());
        if (!worlds.isEmpty()) list.setSelectedIndex(0);
        dlg.setVisible(true);
    }

    private void doLoadWorld(String name) {
        new SwingWorker<LeniaWorldManager.WorldData, Void>() {
            protected LeniaWorldManager.WorldData doInBackground() throws Exception
                { return worldManager.loadWorld(name); }
            protected void done() {
                try {
                    LeniaWorldManager.WorldData d = get();
                    panel.loadState(d.state(), d.width(), d.height());
                    panel.centerView();
                    currentWorldName = d.name();
                    lblWorldName.setText(currentWorldName);
                    setTitle("LENIA — " + currentWorldName);
                    cbWorldSize.setSelectedItem(d.width() + "×" + d.height());
                    java.util.List<LeniaSimulation.Species> allSp = LeniaSimulation.Species.ALL;
                    for (int i = 0; i < allSp.size(); i++) {
                        if (allSp.get(i).name().equals(d.speciesName())) {
                            selectedSpeciesIdx = i;
                            sim.setSpecies(allSp.get(i));
                            syncParamsFromSpecies();
                            renderSpeciesGrid();
                            break;
                        }
                    }
                    updateHistoryCount();
                    lblSaveStatus.setText("Chargé : " + d.lastSaved()); lblSaveStatus.setForeground(GREEN);
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(LeniaApp.this, "Erreur : " + ex.getMessage());
                }
            }
        }.execute();
    }

    // ─────────────────────────────────────────────────────────────────────────
    // TOP BAR
    // ─────────────────────────────────────────────────────────────────────────

    private JPanel buildTopBar() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        bar.setBackground(BG_PANEL); bar.setBorder(new MatteBorder(0,0,1,0,SEP));
        bar.setPreferredSize(new Dimension(0, 46));

        JLabel logo = new JLabel("LENIA");
        logo.setFont(new Font("Monospaced", Font.BOLD, 20)); logo.setForeground(ACCENT);
        logo.setBorder(new EmptyBorder(0,8,0,10)); bar.add(logo);
        bar.add(vSep());

        bar.add(new JLabel("🌍"));
        lblWorldName = monoLabel(currentWorldName, TEXT_HI);
        lblWorldName.setFont(new Font("Monospaced", Font.BOLD, 12)); bar.add(lblWorldName);
        bar.add(mkTinyBtn("✏", "Renommer", e -> renameWorld()));
        bar.add(vSep());

        bar.add(mkIconBtn("💾", "Sauvegarder (Ctrl+S)", e -> triggerSave(false)));
        bar.add(mkIconBtn("📂", "Charger un monde",     e -> showLoadDialog()));
        bar.add(vSep());

        bar.add(smallLabel("Monde :"));
        String[] sizes = {"128×128","256×256","512×512","1024×1024","2048×2048","4096×4096","8000×8000"};
        cbWorldSize = new JComboBox<>(sizes); cbWorldSize.setSelectedItem("512×512");
        styleCombo(cbWorldSize, 110); cbWorldSize.addActionListener(e -> onResizeWorld()); bar.add(cbWorldSize);
        bar.add(vSep());

        bar.add(smallLabel("Palette :"));
        JComboBox<LeniaPalette> cbPal = new JComboBox<>(LeniaPalette.values());
        styleCombo(cbPal, 90); cbPal.addActionListener(e -> panel.setPalette((LeniaPalette)cbPal.getSelectedItem())); bar.add(cbPal);
        bar.add(vSep());

        btnPlay = mkIconBtn("▶", "Démarrer/Arrêter (Espace)", e -> toggleRunning()); btnPlay.setForeground(TEXT_HI); bar.add(btnPlay);
        bar.add(mkIconBtn("⏭", "Étape unique (→)", e -> panel.stepOnce()));
        bar.add(mkIconBtn("⬛", "Effacer (C)",      e -> panel.clear()));
        bar.add(mkIconBtn("🎲", "Aléatoire (R)",    e -> panel.randomize()));
        bar.add(mkIconBtn("🏠", "Recentrer (H)",    e -> { panel.centerView(); panel.setZoom(1.0); updateZoomSlider(); }));
        bar.add(vSep());

        lblFps  = monoLabel("-- fps", GREEN); lblSize = monoLabel("512×512", TEXT_MED); lblZoom = monoLabel("×1.00", TEXT_MED);
        bar.add(lblFps); bar.add(monoLabel(" | ", TEXT_LO)); bar.add(lblSize); bar.add(monoLabel(" | ", TEXT_LO)); bar.add(lblZoom);
        return bar;
    }

    private void onResizeWorld() {
        String sel = (String) cbWorldSize.getSelectedItem();
        int s = Integer.parseInt(sel.split("×")[0]);
        if (s >= 4096 && JOptionPane.showConfirmDialog(this,
                "Monde " + s + "×" + s + " peut être lent. Continuer ?",
                "Confirmation", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            cbWorldSize.setSelectedItem("512×512"); return;
        }
        boolean was = panel.isRunning();
        if (was) { panel.toggleRunning(); btnPlay.setText("▶"); btnPlay.setForeground(TEXT_HI); }
        panel.resize(s, s); panel.centerView();
        if (was) { panel.toggleRunning(); btnPlay.setText("⏸"); btnPlay.setForeground(ACCENT); }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SIDEBAR
    // ─────────────────────────────────────────────────────────────────────────

    private JComponent buildSidebar() {
        JPanel sb = new JPanel(); sb.setLayout(new BoxLayout(sb, BoxLayout.Y_AXIS));
        sb.setBackground(BG_PANEL); sb.setBorder(new MatteBorder(0,1,0,0,SEP));
        sb.add(buildSpeciesCard());
        sb.add(buildParamsCard());
        sb.add(buildSaveCard());
        sb.add(buildSimCard());
        sb.add(buildViewCard());
        sb.add(buildHelpCard());
        sb.add(Box.createVerticalGlue());
        JScrollPane sp = new JScrollPane(sb); sp.setBorder(null);
        sp.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.getVerticalScrollBar().setUnitIncrement(12); sp.setPreferredSize(new Dimension(270, 0));
        return sp;
    }

    // ── Card Espèces ──────────────────────────────────────────────────────────
    private JPanel buildSpeciesCard() {
        JPanel card = card("🧬 Espèces");

        // Champ de filtre
        speciesFilter = new JTextField();
        speciesFilter.setMaximumSize(new Dimension(Integer.MAX_VALUE, 26));
        speciesFilter.setAlignmentX(LEFT_ALIGNMENT);
        speciesFilter.setBackground(BG_INPUT); speciesFilter.setForeground(TEXT_HI);
        speciesFilter.setCaretColor(TEXT_HI);
        speciesFilter.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(SEP), new EmptyBorder(3,6,3,6)));
        speciesFilter.putClientProperty("JTextField.placeholderText", "🔍 Filtrer…");
        speciesFilter.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e){ renderSpeciesGrid(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e){ renderSpeciesGrid(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e){ renderSpeciesGrid(); }
        });
        card.add(speciesFilter); card.add(Box.createVerticalStrut(6));

        // Grille de vignettes (4 colonnes) dans un scroll
        speciesGrid = new JPanel(new GridLayout(0, 4, 5, 5));
        speciesGrid.setBackground(BG_CARD);
        JScrollPane gridScroll = new JScrollPane(speciesGrid,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        gridScroll.setBorder(BorderFactory.createLineBorder(SEP));
        gridScroll.getViewport().setBackground(BG_CARD);
        gridScroll.setAlignmentX(LEFT_ALIGNMENT);
        gridScroll.setPreferredSize(new Dimension(240, 220));
        gridScroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 240));
        gridScroll.getVerticalScrollBar().setUnitIncrement(16);
        card.add(gridScroll); card.add(Box.createVerticalStrut(8));

        renderSpeciesGrid();

        // Classe comportementale
        lblClass = new JLabel("Glider");
        lblClass.setFont(new Font("SansSerif", Font.ITALIC, 10)); lblClass.setForeground(ACCENT2);
        lblClass.setAlignmentX(LEFT_ALIGNMENT); card.add(lblClass); card.add(Box.createVerticalStrut(3));

        txtDesc = new JTextArea(3, 20); txtDesc.setLineWrap(true); txtDesc.setWrapStyleWord(true);
        txtDesc.setEditable(false); txtDesc.setBackground(BG_INPUT); txtDesc.setForeground(TEXT_MED);
        txtDesc.setFont(new Font("SansSerif", Font.PLAIN, 11)); txtDesc.setBorder(new EmptyBorder(5,6,5,6));
        JScrollPane ds = new JScrollPane(txtDesc); ds.setBorder(BorderFactory.createLineBorder(SEP));
        ds.setAlignmentX(LEFT_ALIGNMENT); ds.setMaximumSize(new Dimension(Integer.MAX_VALUE, 60));
        card.add(ds); card.add(Box.createVerticalStrut(8));

        JPanel btns = new JPanel(new GridLayout(1, 2, 6, 0)); btns.setBackground(BG_CARD);
        btns.setAlignmentX(LEFT_ALIGNMENT); btns.setMaximumSize(new Dimension(Integer.MAX_VALUE, 30));
        JButton btnApply = mkBtn("Appliquer", ACCENT2);
        btnApply.addActionListener(e -> applyAndPlace());
        JToggleButton btnPlace = new JToggleButton("Placer ✚"); styleToggle(btnPlace);
        btnPlace.addActionListener(e -> panel.setStampMode(btnPlace.isSelected()));
        panel.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
             .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancelStamp");
        panel.getActionMap().put("cancelStamp", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { panel.setStampMode(false); btnPlace.setSelected(false); }
        });
        btns.add(btnApply); btns.add(btnPlace); card.add(btns);
        return card;
    }

    /** Vignette d'une espèce : rend le pattern (ou bruit/noyau) avec la palette. */
    private ImageIcon thumbFor(int idx) {
        ImageIcon cached = thumbCache.get(idx);
        if (cached != null) return cached;
        LeniaSimulation.Species sp = LeniaSimulation.Species.ALL.get(idx);
        int size = 46;
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        float[] stamp = sp.stamp();           // tableau carré (2*stampR+1)²
        int sd = stamp.length > 0 ? (int)Math.round(Math.sqrt(stamp.length)) : 1;
        for (int py = 0; py < size; py++) {
            for (int px = 0; px < size; px++) {
                // léger zoom arrière (0.82) et centrage
                double scale = sd / (size * 0.82);
                int sx = (int)((px - size*0.09) * scale);
                int sy = (int)((py - size*0.09) * scale);
                float v = 0f;
                if (sx >= 0 && sx < sd && sy >= 0 && sy < sd) v = stamp[sy*sd + sx];
                img.setRGB(px, py, viridisRGB(v));
            }
        }
        ImageIcon icon = new ImageIcon(img);
        thumbCache.put(idx, icon);
        return icon;
    }

    /** Couleur viridis (int RGB) pour une valeur [0,1]. */
    private static int viridisRGB(float t) {
        t = Math.max(0f, Math.min(1f, t));
        int r = (int)Math.max(0,Math.min(255, Math.round((0.267+t*(0.004+t*(1.873+t*(-2.455+t*1.412))))*255)));
        int g = (int)Math.max(0,Math.min(255, Math.round((0.005+t*(1.423+t*(-1.084+t*(0.576-t*0.019))))*255)));
        int b = (int)Math.max(0,Math.min(255, Math.round((0.329+t*(1.234+t*(-2.000+t*(1.776-t*0.620))))*255)));
        return (r<<16)|(g<<8)|b;
    }

    /** (Re)construit la grille de vignettes selon le filtre. */
    private void renderSpeciesGrid() {
        if (speciesGrid == null) return;
        speciesGrid.removeAll();
        gridCells.clear();
        String filter = speciesFilter != null ? speciesFilter.getText().toLowerCase().trim() : "";
        java.util.List<LeniaSimulation.Species> all = LeniaSimulation.Species.ALL;
        for (int i = 0; i < all.size(); i++) {
            LeniaSimulation.Species sp = all.get(i);
            if (!filter.isEmpty()
                && !sp.name().toLowerCase().contains(filter)
                && !sp.behaviorClass().toLowerCase().contains(filter)) continue;
            final int idx = i;
            JLabel cell = new JLabel(thumbFor(i));
            cell.setToolTipText(sp.name() + " — " + sp.behaviorClass());
            cell.setOpaque(true);
            cell.setBackground(new Color(0x05060A));
            cell.setBorder(BorderFactory.createLineBorder(idx == selectedSpeciesIdx ? ACCENT : SEP,
                                                          idx == selectedSpeciesIdx ? 2 : 1));
            cell.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            cell.addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) { selectSpecies(idx); }
            });
            gridCells.add(cell);
            speciesGrid.add(cell);
        }
        speciesGrid.revalidate();
        speciesGrid.repaint();
    }

    /** Sélectionne une espèce (met à jour l'affichage, PAS les paramètres ni le monde). */
    private void selectSpecies(int idx) {
        selectedSpeciesIdx = idx;
        LeniaSimulation.Species sp = LeniaSimulation.Species.ALL.get(idx);
        if (lblClass != null) lblClass.setText(sp.behaviorClass());
        if (txtDesc  != null) txtDesc.setText(sp.description());
        renderSpeciesGrid();
    }

    /** Bouton "Appliquer" : adopte les paramètres de l'espèce sélectionnée et l'ajoute au monde. */
    private void applyAndPlace() {
        LeniaSimulation.Species sp = LeniaSimulation.Species.ALL.get(selectedSpeciesIdx);
        sim.setSpecies(sp);
        syncParamsFromSpecies();
        if ("soup".equals(sp.kind())) {
            panel.randomize();                 // ajoute du bruit, sans effacer
        } else {
            panel.queueStamp(sim.getWidth()/2, sim.getHeight()/2, sp.stamp(), sp.stampR());
        }
        if (!panel.isRunning()) toggleRunning();
    }

    // ── Card Paramètres ───────────────────────────────────────────────────────
    private JPanel buildParamsCard() {
        JPanel card = card("🔬 Paramètres");

        card.add(sectionLabel("Noyau K(r)"));
        card.add(Box.createVerticalStrut(3));

        // R
        card.add(paramRow("Rayon R",
            "Rayon du noyau de convolution (en cellules). Augmenter R ralentit la simulation.",
            spnR = mkIntSpinner(1, 40, 13)));

        // dt
        card.add(paramRow("dt",
            "Pas de temps. Plus petit = simulation plus stable mais plus lente.",
            spnDt = mkDblSpinner(0.001, 1.0, 0.1, 0.005)));

        // muK
        card.add(paramRow("μK",
            "Centre du noyau gaussien (position radiale normalisée 0..1).",
            spnMuK = mkDblSpinner(0.01, 0.99, 0.5, 0.01)));

        // sigK
        card.add(paramRow("σK",
            "Largeur du noyau gaussien. Plus grand = noyau plus étalé.",
            spnSigK = mkDblSpinner(0.001, 0.5, 0.15, 0.005)));

        card.add(Box.createVerticalStrut(6));
        card.add(sectionLabel("Croissance G(u)"));
        card.add(Box.createVerticalStrut(3));

        // muG
        card.add(paramRow("μG",
            "Centre de la fonction de croissance. Contrôle la densité d'équilibre.",
            spnMuG = mkDblSpinner(0.001, 0.999, 0.135, 0.005)));

        // sigG
        card.add(paramRow("σG",
            "Largeur de la fonction de croissance. Rétrécir crée des espèces plus fragiles.",
            spnSigG = mkDblSpinner(0.001, 0.5, 0.015, 0.001)));

        card.add(Box.createVerticalStrut(8));

        // Boutons action
        JPanel row1 = hRow();
        JButton btnApply = mkBtnSmall("✓ Appliquer", ACCENT);
        JButton btnReset  = mkBtnSmall("↺ Réinitialiser", TEXT_MED);
        btnApply.addActionListener(e -> applyParamsToSpecies());
        btnReset.addActionListener(e -> syncParamsFromSpecies());
        row1.add(btnApply); row1.add(Box.createHorizontalStrut(6)); row1.add(btnReset);
        card.add(row1); card.add(Box.createVerticalStrut(4));

        JPanel row2 = hRow();
        JButton btnStamp  = mkBtnSmall("🔁 Régénérer stamp", ACCENT2);
        JButton btnSaveAs = mkBtnSmall("💾 Sauver espèce", TEXT_MED);
        btnStamp.addActionListener(e -> {
            LeniaSimulation.Species sp = sim.getActiveSpecies();
            sp.invalidateStamp();   // re-décode (pattern) ou régénère (soup)
        });
        btnSaveAs.addActionListener(e -> saveSpeciesAs());
        row2.add(btnStamp); row2.add(Box.createHorizontalStrut(6)); row2.add(btnSaveAs);
        card.add(row2);

        // Auto-apply quand spinner change
        ChangeListener applyOnChange = e -> applyParamsToSpecies();
        for (JSpinner sp : new JSpinner[]{spnR, spnDt, spnMuK, spnSigK, spnMuG, spnSigG})
            sp.addChangeListener(applyOnChange);

        return card;
    }

    private void saveSpeciesAs() {
        String name = (String) JOptionPane.showInputDialog(this, "Nom de la nouvelle espèce :",
                "Sauver espèce", JOptionPane.PLAIN_MESSAGE, null, null,
                sim.getActiveSpecies().name() + " (copie)");
        if (name == null || name.isBlank()) return;
        LeniaSimulation.Species copy = sim.getActiveSpecies().copy();
        copy.setName(name.trim());
        LeniaSimulation.Species.ALL.add(copy);
        selectedSpeciesIdx = LeniaSimulation.Species.ALL.size() - 1;
        thumbCache.remove(selectedSpeciesIdx);
        renderSpeciesGrid();
        sim.setSpecies(copy);
        JOptionPane.showMessageDialog(this, "Espèce \"" + name + "\" ajoutée à la liste.", "Sauvegardé", JOptionPane.INFORMATION_MESSAGE);
    }

    // ── Card Sauvegarde ───────────────────────────────────────────────────────
    private JPanel buildSaveCard() {
        JPanel card = card("💾 Sauvegarde");

        JPanel nameRow = hRow();
        nameRow.add(smallLabel("Monde : "));
        JLabel nm = monoLabel(currentWorldName, ACCENT);
        nm.setFont(new Font("Monospaced", Font.BOLD, 10)); nameRow.add(nm);
        card.add(nameRow); card.add(Box.createVerticalStrut(3));

        lblSaveStatus = new JLabel("Jamais sauvegardé");
        lblSaveStatus.setFont(new Font("SansSerif", Font.ITALIC, 10)); lblSaveStatus.setForeground(TEXT_LO);
        lblSaveStatus.setAlignmentX(LEFT_ALIGNMENT); card.add(lblSaveStatus); card.add(Box.createVerticalStrut(5));

        card.add(smallLabel("Dossier :")); card.add(Box.createVerticalStrut(2));
        lblSaveDir = new JLabel(truncatePath(worldManager.getSaveDir()));
        lblSaveDir.setFont(new Font("Monospaced", Font.PLAIN, 10)); lblSaveDir.setForeground(TEXT_MED);
        lblSaveDir.setAlignmentX(LEFT_ALIGNMENT); card.add(lblSaveDir); card.add(Box.createVerticalStrut(3));

        JPanel dirBtns = hRow();
        JButton btnBrowse = mkBtnSmall("📁 Choisir", ACCENT2);
        JButton btnOpen   = mkBtnSmall("🔗 Ouvrir",  TEXT_MED);
        btnBrowse.addActionListener(e -> chooseSaveFolder());
        btnOpen.addActionListener(e -> openSaveFolder());
        dirBtns.add(btnBrowse); dirBtns.add(Box.createHorizontalStrut(6)); dirBtns.add(btnOpen);
        card.add(dirBtns); card.add(Box.createVerticalStrut(7));

        JPanel saveBtns = new JPanel(new GridLayout(1, 2, 6, 0));
        saveBtns.setBackground(BG_CARD); saveBtns.setAlignmentX(LEFT_ALIGNMENT);
        saveBtns.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        JButton btnSave   = mkBtn("💾 Sauver",    ACCENT);
        JButton btnSaveAs = mkBtn("📝 Sous…",     TEXT_MED);
        btnSave.addActionListener(e -> triggerSave(false));
        btnSaveAs.addActionListener(e -> saveAsWorld());
        saveBtns.add(btnSave); saveBtns.add(btnSaveAs); card.add(saveBtns);
        card.add(Box.createVerticalStrut(4));

        JButton btnLoad = mkBtn("📂 Charger un monde", ACCENT);
        btnLoad.setAlignmentX(LEFT_ALIGNMENT); btnLoad.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        btnLoad.addActionListener(e -> showLoadDialog()); card.add(btnLoad);
        card.add(Box.createVerticalStrut(10));

        card.add(sectionLabel("Auto-sauvegarde")); card.add(Box.createVerticalStrut(4));

        JPanel autoRow = hRow();
        btnAutoSave = new JToggleButton(worldManager.isAutoSaveEnabled() ? "🔄 ON" : "⏸ OFF");
        btnAutoSave.setSelected(worldManager.isAutoSaveEnabled());
        styleToggle(btnAutoSave); btnAutoSave.setForeground(worldManager.isAutoSaveEnabled() ? GREEN : TEXT_MED);
        btnAutoSave.addActionListener(e -> {
            boolean on = btnAutoSave.isSelected();
            worldManager.setAutoSaveEnabled(on);
            btnAutoSave.setText(on ? "🔄 ON" : "⏸ OFF"); btnAutoSave.setForeground(on ? GREEN : TEXT_MED);
            if (on) lastAutoSave = null;
        });
        autoRow.add(btnAutoSave); autoRow.add(Box.createHorizontalStrut(6)); autoRow.add(smallLabel("toutes les"));
        autoRow.add(Box.createHorizontalStrut(3));
        spnInterval = new JSpinner(new SpinnerNumberModel(worldManager.getAutoSaveInterval(), 1, 120, 1));
        spnInterval.setPreferredSize(new Dimension(50, 22));
        ((JSpinner.DefaultEditor)spnInterval.getEditor()).getTextField().setBackground(BG_INPUT);
        ((JSpinner.DefaultEditor)spnInterval.getEditor()).getTextField().setForeground(TEXT_HI);
        spnInterval.addChangeListener(ev -> worldManager.setAutoSaveInterval((Integer)spnInterval.getValue()));
        autoRow.add(spnInterval); autoRow.add(Box.createHorizontalStrut(3)); autoRow.add(smallLabel("min"));
        card.add(autoRow); card.add(Box.createVerticalStrut(4));

        lblHistoryCount = new JLabel("–"); lblHistoryCount.setFont(new Font("SansSerif", Font.PLAIN, 10));
        lblHistoryCount.setForeground(TEXT_LO); lblHistoryCount.setAlignmentX(LEFT_ALIGNMENT);
        card.add(lblHistoryCount); updateHistoryCount();
        return card;
    }

    // ── Card Simulation ───────────────────────────────────────────────────────
    private JPanel buildSimCard() {
        JPanel card = card("⚙️ Simulation");
        card.add(smallLabel("Vitesse (pas/frame) :")); card.add(Box.createVerticalStrut(4));
        sldSpeed = new JSlider(1, 10, 1); styleSlider(sldSpeed);
        Hashtable<Integer, JLabel> lbl = new Hashtable<>();
        lbl.put(1, miniLabel("1")); lbl.put(5, miniLabel("5")); lbl.put(10, miniLabel("10"));
        sldSpeed.setLabelTable(lbl); sldSpeed.setPaintLabels(true);
        sldSpeed.addChangeListener(e -> panel.setStepsPerFrame(sldSpeed.getValue()));
        card.add(sldSpeed); return card;
    }

    // ── Card Vue ──────────────────────────────────────────────────────────────
    private JPanel buildViewCard() {
        JPanel card = card("🔍 Vue");
        card.add(smallLabel("Zoom :")); card.add(Box.createVerticalStrut(4));
        sldZoom = new JSlider(1, 640, 10); styleSlider(sldZoom);
        Hashtable<Integer, JLabel> zl = new Hashtable<>();
        zl.put(1, miniLabel("0.1×")); zl.put(100, miniLabel("10×")); zl.put(320, miniLabel("32×")); zl.put(640, miniLabel("64×"));
        sldZoom.setLabelTable(zl); sldZoom.setPaintLabels(true);
        sldZoom.addChangeListener(e -> panel.setZoom(sldZoom.getValue() / 10.0));
        card.add(sldZoom); card.add(Box.createVerticalStrut(5));
        JButton btnC = mkBtn("Recentrer (H)", ACCENT); btnC.setAlignmentX(LEFT_ALIGNMENT);
        btnC.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        btnC.addActionListener(e -> { panel.centerView(); panel.setZoom(1.0); updateZoomSlider(); });
        card.add(btnC); return card;
    }

    // ── Card Aide ─────────────────────────────────────────────────────────────
    private JPanel buildHelpCard() {
        JPanel card = card("❓ Raccourcis");
        String[][] sc = {
            {"Espace",       "Démarrer / Pauser"},
            {"→",            "Étape unique"},
            {"Ctrl+S",       "Sauvegarder"},
            {"C",            "Effacer"},
            {"R",            "Aléatoire"},
            {"H",            "Recentrer"},
            {"Ctrl+glisser", "Panoramique"},
            {"Molette",      "Zoom"},
            {"Clic gauche",  "Placer (mode ✚)"},
            {"Clic droit",   "Effacer cellules"},
            {"Échap",        "Annuler placement"},
        };
        for (String[] row : sc) {
            JPanel line = new JPanel(new BorderLayout(8,0)); line.setBackground(BG_CARD);
            line.setMaximumSize(new Dimension(Integer.MAX_VALUE, 20));
            JLabel k = new JLabel(row[0]); k.setFont(new Font("Monospaced", Font.PLAIN, 10));
            k.setForeground(ACCENT); k.setPreferredSize(new Dimension(85, 18));
            JLabel v = new JLabel(row[1]); v.setFont(new Font("SansSerif", Font.PLAIN, 11)); v.setForeground(TEXT_MED);
            line.add(k, BorderLayout.WEST); line.add(v, BorderLayout.CENTER);
            card.add(line); card.add(Box.createVerticalStrut(2));
        }
        return card;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // SPINNER HELPERS
    // ─────────────────────────────────────────────────────────────────────────

    private JSpinner mkIntSpinner(int min, int max, int val) {
        JSpinner sp = new JSpinner(new SpinnerNumberModel(val, min, max, 1));
        styleSpinner(sp); return sp;
    }

    private JSpinner mkDblSpinner(double min, double max, double val, double step) {
        JSpinner sp = new JSpinner(new SpinnerNumberModel(val, min, max, step));
        JSpinner.NumberEditor ed = new JSpinner.NumberEditor(sp, "0.0000");
        sp.setEditor(ed); styleSpinner(sp); return sp;
    }

    private void styleSpinner(JSpinner sp) {
        sp.setPreferredSize(new Dimension(90, 22)); sp.setMaximumSize(new Dimension(90, 22));
        sp.setBackground(BG_INPUT);
        Component ed = sp.getEditor();
        if (ed instanceof JSpinner.DefaultEditor de) {
            de.getTextField().setBackground(BG_INPUT);
            de.getTextField().setForeground(TEXT_HI);
            de.getTextField().setFont(new Font("Monospaced", Font.PLAIN, 11));
            de.getTextField().setCaretColor(ACCENT);
        }
    }

    /**
     * Ligne de paramètre : label + tooltip + spinner alignés.
     */
    private JPanel paramRow(String label, String tooltip, JSpinner spinner) {
        JPanel row = new JPanel(new BorderLayout(6, 0));
        row.setBackground(BG_CARD); row.setAlignmentX(LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 26));
        row.setBorder(new EmptyBorder(1, 0, 1, 0));

        JLabel lbl = new JLabel(label);
        lbl.setFont(new Font("Monospaced", Font.PLAIN, 11)); lbl.setForeground(TEXT_MED);
        lbl.setToolTipText(tooltip); lbl.setPreferredSize(new Dimension(42, 22));

        JLabel tip = new JLabel("?");
        tip.setFont(new Font("SansSerif", Font.PLAIN, 9)); tip.setForeground(TEXT_LO);
        tip.setToolTipText(tooltip); tip.setPreferredSize(new Dimension(14, 22));

        row.add(lbl,     BorderLayout.WEST);
        row.add(tip,     BorderLayout.CENTER);
        row.add(spinner, BorderLayout.EAST);
        return row;
    }

    private JPanel sectionLabel(String text) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        p.setBackground(BG_CARD); p.setAlignmentX(LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 16));
        JLabel l = new JLabel(text); l.setFont(new Font("SansSerif", Font.BOLD, 10)); l.setForeground(ACCENT2);
        p.add(l); return p;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HELPERS UI généraux
    // ─────────────────────────────────────────────────────────────────────────

    private JPanel card(String title) {
        JPanel p = new JPanel(); p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBackground(BG_CARD); p.setBorder(new CompoundBorder(new MatteBorder(0,0,1,0,SEP), new EmptyBorder(10,12,10,12)));
        p.setAlignmentX(LEFT_ALIGNMENT);
        JLabel lbl = new JLabel(title); lbl.setFont(new Font("SansSerif", Font.BOLD, 12));
        lbl.setForeground(TEXT_HI); lbl.setAlignmentX(LEFT_ALIGNMENT);
        p.add(lbl); p.add(Box.createVerticalStrut(8)); return p;
    }

    private JPanel hRow() {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        p.setBackground(BG_CARD); p.setAlignmentX(LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 30)); return p;
    }

    private JComponent vSep() {
        JSeparator s = new JSeparator(SwingConstants.VERTICAL); s.setForeground(SEP);
        s.setPreferredSize(new Dimension(1, 28));
        JPanel w = new JPanel(); w.setBackground(BG_PANEL); w.setBorder(new EmptyBorder(0,3,0,3)); w.add(s); return w;
    }

    private JLabel smallLabel(String t) {
        JLabel l = new JLabel(t); l.setFont(new Font("SansSerif", Font.PLAIN, 11));
        l.setForeground(TEXT_MED); l.setAlignmentX(LEFT_ALIGNMENT); return l;
    }
    private JLabel miniLabel(String t) {
        JLabel l = new JLabel(t); l.setFont(new Font("SansSerif", Font.PLAIN, 9)); l.setForeground(TEXT_LO); return l;
    }
    private JLabel monoLabel(String t, Color fg) {
        JLabel l = new JLabel(t); l.setFont(new Font("Monospaced", Font.BOLD, 12)); l.setForeground(fg); return l;
    }

    private JButton mkIconBtn(String icon, String tip, ActionListener al) {
        JButton btn = new JButton(icon); btn.setToolTipText(tip);
        btn.setFont(new Font("SansSerif", Font.PLAIN, 15)); btn.setForeground(TEXT_HI); btn.setBackground(BG_INPUT);
        btn.setBorder(new EmptyBorder(4,9,4,9)); btn.setFocusPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)); btn.addActionListener(al);
        btn.addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { btn.setBackground(new Color(0x303048)); }
            public void mouseExited(MouseEvent e)  { btn.setBackground(BG_INPUT); }
        }); return btn;
    }

    private JButton mkTinyBtn(String text, String tip, ActionListener al) {
        JButton btn = new JButton(text); btn.setToolTipText(tip);
        btn.setFont(new Font("SansSerif", Font.PLAIN, 11)); btn.setForeground(TEXT_LO); btn.setBackground(BG_PANEL);
        btn.setBorder(new EmptyBorder(2,5,2,5)); btn.setFocusPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)); btn.addActionListener(al); return btn;
    }

    private JButton mkBtn(String text, Color fg) {
        JButton btn = new JButton(text); btn.setFont(new Font("SansSerif", Font.PLAIN, 11));
        btn.setForeground(fg); btn.setBackground(BG_INPUT); btn.setBorder(new EmptyBorder(4,8,4,8));
        btn.setFocusPainted(false); btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        btn.addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { btn.setBackground(new Color(0x303048)); }
            public void mouseExited(MouseEvent e)  { btn.setBackground(BG_INPUT); }
        }); return btn;
    }

    private JButton mkBtnSmall(String text, Color fg) {
        JButton b = mkBtn(text, fg); b.setFont(new Font("SansSerif", Font.PLAIN, 10));
        b.setBorder(new EmptyBorder(3,6,3,6)); return b;
    }

    private void styleToggle(JToggleButton btn) {
        btn.setFont(new Font("SansSerif", Font.PLAIN, 11)); btn.setForeground(GREEN); btn.setBackground(BG_INPUT);
        btn.setBorder(new EmptyBorder(4,8,4,8)); btn.setFocusPainted(false);
        btn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
    }

    private void styleSlider(JSlider s) {
        s.setBackground(BG_CARD); s.setForeground(TEXT_MED);
        s.setAlignmentX(LEFT_ALIGNMENT); s.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
    }

    private <E> void styleCombo(JComboBox<E> cb, int maxW) {
        cb.setBackground(BG_INPUT); cb.setForeground(TEXT_HI);
        cb.setFont(new Font("SansSerif", Font.PLAIN, 11));
        cb.setBorder(new EmptyBorder(2,4,2,4)); cb.setMaximumSize(new Dimension(maxW, 26));
    }

    private String truncatePath(Path p) {
        String s = p.toString(); return s.length() <= 34 ? s : "…" + s.substring(s.length()-33);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // THÈME
    // ─────────────────────────────────────────────────────────────────────────

    private static void applyDarkLAF() {
        try {
            for (UIManager.LookAndFeelInfo info : UIManager.getInstalledLookAndFeels())
                if ("Nimbus".equals(info.getName())) { UIManager.setLookAndFeel(info.getClassName()); break; }
        } catch (Exception ignored) {}
        UIManager.put("control",               new ColorUIResource(BG_PANEL));
        UIManager.put("info",                  new ColorUIResource(BG_CARD));
        UIManager.put("nimbusBase",            new ColorUIResource(new Color(0x30303E)));
        UIManager.put("nimbusBlueGrey",        new ColorUIResource(new Color(0x2A2A3A)));
        UIManager.put("nimbusLightBackground", new ColorUIResource(BG_INPUT));
        UIManager.put("nimbusFocus",           new ColorUIResource(ACCENT));
        UIManager.put("nimbusSelectionBackground", new ColorUIResource(new Color(0x2040A0)));
        UIManager.put("text",                  new ColorUIResource(TEXT_HI));
        UIManager.put("textText",              new ColorUIResource(TEXT_HI));
        UIManager.put("textHighlight",         new ColorUIResource(new Color(0x2040A0)));
        UIManager.put("textHighlightText",     new ColorUIResource(TEXT_HI));
        UIManager.put("textInactiveText",      new ColorUIResource(TEXT_LO));
        UIManager.put("ComboBox.background",   new ColorUIResource(BG_INPUT));
        UIManager.put("ComboBox.foreground",   new ColorUIResource(TEXT_HI));
        UIManager.put("Button.background",     new ColorUIResource(BG_INPUT));
        UIManager.put("Button.foreground",     new ColorUIResource(TEXT_HI));
        UIManager.put("ScrollBar.background",  new ColorUIResource(BG_PANEL));
        UIManager.put("Slider.background",     new ColorUIResource(BG_CARD));
        UIManager.put("Slider.foreground",     new ColorUIResource(ACCENT));
        UIManager.put("OptionPane.background", new ColorUIResource(BG_DARK));
        UIManager.put("Panel.background",      new ColorUIResource(BG_DARK));
        UIManager.put("ToolTip.background",    new ColorUIResource(BG_CARD));
        UIManager.put("ToolTip.foreground",    new ColorUIResource(TEXT_HI));
    }
}
