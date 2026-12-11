# memory.md — Upchord proje hafızası

Bu dosya, oturumlar arasında taşınması gereken kalıcı kararları ve durumu tutar.
Yeni bir oturumda önce burası okunur, sonra `agent.md` ve `roadmap.md`.

## Projenin kökeni

- Depo: `serdarkavri/UpChord` (GitHub fork).
- Taban: `kushagrasinghx/BitChord` 1.10.1 / versionCode 43, ana dal `main` üzerinden alındı.
- Ayrıca `serdarkavri/Visually`, YMusicV4 (GPL-3.0) fork'u olarak duruyor; **bu proje artık
  Upchord değildir** ve Upchord çalışması oraya taşınmaz.
- YMusicV4'ün UI'ı Upchord'a taşınmadı: YMusic UI'ı kendi QuickJS veri katmanına ve MSE
  oynatıcısına bağlı; BitChord UI'ı Media3 + `MainViewModel` kontratına bağlı. Karar:
  **BitChord tabanı korunur**, YMusic'ten yalnız eksik özellikler taşınır.

## Alınan kalıcı kararlar

1. **Kimlik:** Uygulama adı `Upchord`, paket `com.upchord.app`. Kotlin namespace'i
   `com.music.bitchord` olarak bırakıldı (sınıf adları ve manifest alias'ları buna bağlı).
2. **İmza:** Projeye özel yeni RSA-4096 anahtar üretildi. Özel anahtar repoda yok;
   `KEYSTORE_BASE64` + parola secret'larıyla CI'da yeniden oluşturuluyor.
3. **Release:** Her `main` push'u imzalı APK üretir ve otomatik GitHub Release'e yüklenir.
   Telefon + TV + Wear APK'ları aynı release'tedir.
4. **Telemetri:** Sentry yalnızca (a) derlemede `SENTRY_DSN` varsa ve (b) kullanıcı ayardan
   açtıysa çalışır. `io.sentry.auto-init=false`.
5. **SponsorBlock:** YMusic'in kendi servisi yerine public `sponsor.ajay.app` API'si.
   Önbellek JSON dosyasında, 6 dakika TTL, 500 kayıt LRU, video başına beyaz liste.
6. **MP3/M4A:** M4A Media3 Transformer ile (AAC), MP3 Jump3r (saf Java LAME) ile.
   Dönüştürme indirme commit edildikten **sonra** çalışır; başarısız olursa orijinal kalır.
7. **PiP:** Yalnız video resmi gösterilirken ve `MusicOnlyPlayback.showsPicture` izin
   veriyorsa devreye girer. API 31+ otomatik, altında `onUserLeaveHint`.
8. **QR:** Kamera ile okutulan bağlantı, mevcut `JamInviteLink` (`ACTION_VIEW`) akışına
   verilir. Yeni bir eşleştirme protokolü icat edilmedi.

## Yeni özelliklerin kod karşılıkları

| Özellik | Dosyalar |
| --- | --- |
| SponsorBlock | `data/sponsorblock/SponsorBlock.kt`, `PlaybackService.watchSponsorBlock()`, ayar `sponsorBlockEnabled` |
| MP3/M4A | `download/DownloadFormat.kt`, `download/Transcoder.kt`, `Downloads.convert()`, ayar `downloadFormat` |
| PiP | `ui/player/PictureInPicture.kt`, `MainActivity` yaşam döngüsü, `AndroidMusicVideo.forceForeground` |
| QR | `ui/QrScanActivity.kt`, ayarlardaki "Scan a QR code" satırı |
| Sentry | `telemetry/Telemetry.kt`, `crashReportsEnabled`, manifest `io.sentry.auto-init=false` |

## Bilinen açıklar / dikkat

- Yeni metinler şimdilik `translatable="false"`; 50 dillik çeviri setine eklenmeli.
- MP3 kod yolu CI'da ilk kez derlenecek; saf Java LAME cihazda yavaş olabilir.
- QR, TV'nin `TvAuthServer` uzaktan kumandasına bağlanmıyor; yalnız davet bağlantısı okuyor.
- SponsorBlock beyaz liste için oynatıcı menüsünde UI yok (API hazır).
- Sentry Proguard mapping yükleme adımı yok; stack trace'ler okunaksız olabilir.
- Fork'un `main` dalı ayrı bir UpChord 2.0.x hattı içeriyor (namespace `com.serdarkavri.upchord`).
  Bu dal ondan bağımsız; birleştirme ayrı bir iş olarak duruyor.

## CI notları

- Workflow: `.github/workflows/android.yml` (`Upchord Release APK`).
- Tetikleyiciler: `push` → `feat/ymusic-features`; `workflow_dispatch`. `main` kendi
  `release-apk.yml` dosyasıyla ayrı bir 2.0.x hattı yayınlıyor; çakışmaması için bu
  workflow main'de çalışmaz.
- Gerekli secret'lar: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`,
  `KEY_PASSWORD`, `SENTRY_DSN`, `LASTFM_API_KEY`, `LASTFM_SECRET`,
  `LISTEN_TOGETHER_SERVER`, `ADDON_AUTH_SERVER`.
- Release etiketi: `upchord-v<versionName>-<run_number>`.
- Sürüm kaynağı: kök `build.gradle.kts` içindeki `bitchordVersionName` / `bitchordVersionCode`.

## Ortam notu

- Geliştirme cihazı Termux/Android; Android SDK yok. Bu yüzden yerel derleme yerine
  GitHub Actions doğrulaması kullanılıyor. Depo `/mnt/sdcard/serdar/BitChord`.
