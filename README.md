# LENIA — Automate cellulaire continu

Simulateur Java 21 de [Lenia](https://chakazul.github.io/lenia.html), l'automate cellulaire continu
inventé par Bert Chan. Interface Swing avec thème sombre, rendu Java2D, simulation CPU multi-threadée.

## Prérequis

- **Java 21+** (OpenJDK ou Oracle JDK)
- **Maven 3.8+**

## Compilation & lancement

> **Nouveautés de cette version**
> - 48 créatures Lenia **officielles** (patterns exacts de Bert Chan, github.com/Chakazul/Lenia), validées par simulation
> - Sélection par **grille de vignettes cliquables** (avec filtre de recherche) au lieu d'un menu déroulant
> - Clic gauche dans le monde = pose l'espèce **sélectionnée** (les paramètres ne changent qu'au bouton « Appliquer »)
> - « Appliquer » ajoute la créature **sans effacer** la vie existante
> - Au démarrage : un Orbium placé au centre

```bash
# Compiler et créer le JAR exécutable
mvn package

# Lancer
java -jar target/lenia.jar

# Ou directement avec Maven (sans créer le JAR)
mvn exec:java
```

## Contrôles

| Action                    | Effet                              |
|---------------------------|------------------------------------|
| `Espace`                  | Démarrer / Pauser la simulation    |
| `→` (flèche droite)       | Avancer d'une étape                |
| `C`                       | Effacer le monde                   |
| `R`                       | Remplissage aléatoire              |
| `H`                       | Recentrer la vue                   |
| `Ctrl` + glisser (gauche) | Panoramique                        |
| Molette                   | Zoom (point fixe sous le curseur)  |
| Mode **Placer ✚** + clic  | Placer l'espèce sélectionnée       |
| Clic droit maintenu       | Effacer les cellules               |
| `Échap`                   | Annuler le mode placement          |

## Espèces incluses

| Espèce             | R  | dt   | μG    | σG     |
|--------------------|----|------|-------|--------|
| Orbium             | 13 | 0.10 | 0.135 | 0.0150 |
| Geminium           | 13 | 0.10 | 0.260 | 0.0360 |
| Scutium gravidus   | 13 | 0.10 | 0.149 | 0.0140 |
| Gyrator            | 10 | 0.10 | 0.156 | 0.0160 |
| Particle A         |  8 | 0.10 | 0.273 | 0.0700 |
| Wavium             | 12 | 0.05 | 0.145 | 0.0200 |
| Mini Orbium        |  6 | 0.10 | 0.278 | 0.0250 |
| Croissant          | 11 | 0.10 | 0.158 | 0.0180 |
| Dense Blob         | 14 | 0.08 | 0.155 | 0.0250 |
| Hydrogeminium      | 10 | 0.10 | 0.260 | 0.0360 |
| Random A / B       | 12 | 0.10 | vary  | vary   |

## Formule Lenia

```
K(r) = exp(-½ · ((r − μK) / σK)²)   pour r ∈ [0, 1], normalisé
G(u) = 2 · exp(-½ · ((u − μG) / σG)²) − 1
A(t+dt) = clamp(A(t) + dt · G(K ★ A(t)), 0, 1)
```

## Architecture

```
src/main/java/lenia/
├── LeniaApp.java          # Fenêtre principale, UI Swing, thème sombre
├── LeniaPanel.java        # Panneau de rendu Java2D, zoom/pan/erase
└── LeniaSimulation.java   # Moteur Lenia : noyau, convolution, espèces
```

## Notes de performance

| Taille monde | R=13 — échantillons/cellule | FPS approximatif (4 cœurs) |
|:------------:|:----------------------------:|:--------------------------:|
| 256 × 256    | 729                          | > 60 fps                   |
| 512 × 512    | 729                          | ~20–40 fps                 |
| 1024 × 1024  | 729                          | ~5–10 fps                  |
| 2048+        | 729                          | < 2 fps (déconseillé)      |

La simulation parallélise les lignes via `IntStream.range().parallel()` (ForkJoinPool).
Pour des mondes > 2048, un rendu OpenGL (JOGL) ou une implémentation GPGPU serait nécessaire.
