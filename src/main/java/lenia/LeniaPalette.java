package lenia;

/** Palettes de couleurs partagées entre le rendu GL et les exports PNG. */
public enum LeniaPalette {
    VIRIDIS("Viridis"), PLASMA("Plasma"), INFERNO("Inferno"),
    FIRE("Fire"), OCEAN("Océan"), GREYSCALE("Gris");

    public final String label;
    LeniaPalette(String l) { this.label = l; }
    @Override public String toString() { return label; }
}
