# agent.md — Upchord çalışma kuralları

Bu dosya, repoda çalışan her yapay zekâ ajanı (DeepSeek, Claude, Codex, Gemini) için
bağlayıcı çalışma kurallarını tanımlar. Buradaki kurallar genel alışkanlıkların önündedir.

## Proje kimliği

- Ürün adı: **Upchord**
- Uygulama paketi: **`com.upchord.app`** (dev: `com.upchord.app.dev`)
- TV paketi: `com.upchord.app.tv` · Wear paketi: `com.upchord.app`
- Kotlin namespace'i (`com.music.bitchord`) **değiştirilmez**. Paket adı ile namespace
  bilinçli olarak ayrıdır: sınıf adları, manifest bileşenleri ve `AppIcon` alias'ları
  namespace'e bağlıdır; `applicationId` değişikliği bunları etkilemez.
- Taban: `kushagrasinghx/BitChord` (GPL-3.0). Fork: `serdarkavri/UpChord`.

## Build ve doğrulama

```bash
# Yerel hızlı kontrol (SDK varsa)
./gradlew :app:assembleDevDebug
./gradlew :app:testDevDebugUnitTest

# Sürüm derlemesi (imza için keystore.properties gerekir)
./gradlew :app:assembleProdRelease

# TV ve saat de aynı komutla derlenir
./gradlew :tv:assembleProdRelease :wearos:assembleProdRelease
```

- Android SDK yoksa derleme doğrulaması **GitHub Actions** üzerinden yapılır:
  `.github/workflows/android.yml`.
- `feat/ymusic-features` push'u imzalı APK üretir ve (prerelease olarak) GitHub
  Releases'e yayınlar. `main` kendi 2.0.x hattını ayrı workflow ile yayınlar.
- Bir değişikliği "tamam" saymadan önce: derleme + en az bir ilgili birim testi.
- Spotless/ktlint elle çalıştırılmıyorsa en azından `git diff --check` temiz olmalı.

## Gizli bilgiler

- İmza anahtarı repoda **tutmaz**. `upchord-release.jks` `.gitignore` içindedir.
- CI'daki karşılıkları repo secrets'larıdır:
  `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`, `SENTRY_DSN`,
  `LASTFM_API_KEY`, `LASTFM_SECRET`, `LISTEN_TOGETHER_SERVER`, `ADDON_AUTH_SERVER`.
- Hiçbir ajan secret değerini kod, doküman, commit mesajı veya log'a yazmaz.
- API anahtarları `local.properties` (yerel) veya GitHub Secrets (CI) üzerinden gelir.

## Kod yerleşimi

| Alan | Yer |
| --- | --- |
| Telefon kabuğu, servisler | `app/src/main/java/com/music/bitchord/` |
| Paylaşılan UI | `sharedUi/src/jvmSharedMain/kotlin/com/music/bitchord/ui/` |
| Veri/Innertube/ayarlar | `app/src/main/java/com/music/bitchord/data/`, `shared/src/` |
| İndirme hattı | `app/src/main/java/com/music/bitchord/download/` |
| Oynatma servisi | `app/src/main/java/com/music/bitchord/playback/PlaybackService.kt` |
| SponsorBlock | `app/src/main/java/com/music/bitchord/data/sponsorblock/` |
| PiP | `app/src/main/java/com/music/bitchord/ui/player/PictureInPicture.kt` |
| QR tarama | `app/src/main/java/com/music/bitchord/ui/QrScanActivity.kt` |
| Telemetri | `app/src/main/java/com/music/bitchord/telemetry/Telemetry.kt` |

## Davranış kuralları

- Mevcut mimariyi taklit et: DI framework yok, `object` + `StateFlow` + `init(context)`
  deseni kullanılır. Yeni kütüphane eklemeden önce repoda aynı işi yapan bir modül var mı bak.
- `sharedUi` ekranları uygulamaya `PlayerHost`/`AppUiHost` üzerinden bağlanır; doğrudan
  `MediaController`/`AppSettings` kullanmaz.
- Yeni metinler `app/src/main/res/values/strings.xml` içine eklenir. Çevirisi yoksa
  `translatable="false"` işaretlenir; `LocaleStringsTest` her çevrilebilir anahtarın
  tüm dillerde olmasını zorunlu kılar.
- Kullanıcıya ait davranışları varsayılan olarak **kapalı** tut (SponsorBlock, Sentry,
  dönüştürme). Açık rıza olmadan ağ isteği veya telemetri yok.
- GPL-3.0 uyumu korunur; yeni bağımlılıklar GPL-3.0 ile uyumlu olmalı.
- Büyük dosyalarda (`PlaybackService.kt`, `MainActivity.kt`, `SettingsSheet.kt`) değişiklik
  yaparken en yakın mevcut deseni kopyala; yeni soyutlama icat etme.

## CI/release akışı

1. Değişiklik → commit → `git push origin main`.
2. `Upchord Release APK` workflow'u: JDK 17 → secrets → `assembleProdRelease`.
3. APK'lar `upchord-v<versionName>-<run>` etiketiyle Release'e yüklenir.
4. Başarısız derlemede Release oluşmaz; log Actions sekmesindedir.
