# Atelier RA

Configurateur 3D de contrôle d'accès (couloir à vantaux, tripode, barrière levante) avec réalité augmentée à l'échelle 1:1.

- Modèles générés en direct dans le navigateur (three.js) et affichés avec `<model-viewer>`.
- Ouvrir la page sur un téléphone compatible (Android ARCore ou iPhone), puis « Voir dans le réel ».
- Cotes reconstituées d'après des fiches techniques publiques ; formes simplifiées, à valeur d'illustration.

## Application Android (APK)

- Télécharger : [AtelierRA.apk](https://whiteshade15.github.io/atelier-ra/AtelierRA.apk) — Android 7+, appareil compatible ARCore.
- Configurateur embarqué hors-ligne (WebView) + réalité augmentée native ARCore / SceneView 2.2.1 (Filament).
- Pose à l'échelle 1:1 verrouillée, orientation face à l'utilisateur, éclairage HDR estimé, ombres, animation, photo avec décor réel enregistrée dans la galerie (Images › AtelierRA) avec cartouche technique.
- Sources : dossier `android/` (Gradle, `assembleRelease`).

Projet personnel — whiteshade
