# Gallery

**Release Status:** Experimental

A fast, lightweight, offline Android photo and video gallery built with Kotlin and Jetpack Compose.

## Key Features
- Smooth local media browsing with zero ads, zero `INTERNET` permission, and zero network tracking
- Built-in media actions: hide photos and videos into an encrypted VaultCore Hidden Vault (Tink AES-256-GCM + Android Keystore), restore them to public storage, and delete media
- Deletion Lock with Master PIN and biometric authentication to guard protected media and albums inside the app
- Minimalist Material 3 interface with a date-grouped photo grid, 3-column albums view, floating pill navigation dock, pinch-to-zoom viewer, slideshow, and EXIF metadata sheet

## Screenshots
![Gallery Grid](https://raw.githubusercontent.com/iyuji9041-ops/gallery/main/screenshots/01-gallery-grid.jpg)
![Image Viewer](https://raw.githubusercontent.com/iyuji9041-ops/gallery/main/screenshots/02-image-viewer.jpg)
![Security Settings](https://raw.githubusercontent.com/iyuji9041-ops/gallery/main/screenshots/03-security-settings.jpg)

## Important Notice & Disclaimer
This application is an **Experimental** release under active development.

- **Backup your media:** Because this app modifies, encrypts/moves to private storage, and deletes files directly on your device storage, unexpected bugs on certain Android versions or OEM skins could cause unintended file loss.
- **Test safely:** Test vault and deletion features on non-critical folders before organizing or hiding irreplaceable photos or videos.
- **Provided "As-Is":** This project is distributed without any warranty. The developer (Zaswix) is not responsible for accidental media deletion or storage corruption.

## Feedback & Bug Reports
Found a rendering glitch or storage bug? Please report it via GitHub Issues along with your device model and Android version.

## License
Licensed under the GNU General Public License v3.0 (GPL-3.0).
