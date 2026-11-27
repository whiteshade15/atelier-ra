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

## Mode caméra (tous téléphones, sans ARCore)

Sur les téléphones non certifiés ARCore, l'appli et le site basculent automatiquement sur un mode caméra :
caméra + orientation (gyroscope) + hauteur du téléphone → plan du sol calculé, pose au toucher à l'échelle 1:1,
grille de 1 m et réglages d'étalonnage (hauteur, champ de vision). Suivi en rotation uniquement : rester sur place.

## Analyse de la scène (IA embarquée)

Bouton « Analyser » du mode caméra : sur une image figée, deux réseaux de neurones tournent sur le téléphone —
Depth Anything V2 Small (profondeur, ONNX Runtime Web) et EfficientDet-Lite0 (objets, MediaPipe).
La profondeur relative est mise à l'échelle grâce au sol connu (RANSAC), corrigée au point de contact des objets,
puis convertie en carte d'occupation : occultation par les objets réels, objets nommés, chevauchements,
espace libre de chaque côté et placement automatique dans la zone la plus dégagée.
Modèles dans `ml/` (licences : Depth Anything V2 Small — Apache-2.0 ; EfficientDet-Lite0 — Apache-2.0).

Projet personnel — whiteshade
