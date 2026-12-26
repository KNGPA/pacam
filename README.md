# PACAM

Le téléphone (Android ou iPhone) comme caméra dans OBS, par câble USB, QR code ou adresse.

- `plugin/` : source OBS pour Windows (OBS 30 ou plus récent). Fabrication : `outils/construire-windows.sh`
- `android/` : app Android 8 ou plus récent. Fabrication : `outils/construire-android.sh`
- `ios/` : app iPhone, iOS 15 ou plus récent. Fabriquée par GitHub Actions (il faut un Mac), non signée, à installer avec Sideloadly
- `docs/PROTOCOLE.md` : dialogue entre le téléphone et OBS
- `tests/` : faux téléphone et essais dans un vrai OBS
