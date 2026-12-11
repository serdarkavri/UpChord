# deepseek.md — DeepSeek ajanı için bağlam

Bu dosya, DeepSeek tabanlı bir kod ajanının Upchord deposunda verimli çalışması için
gereken özet bağlamı verir. Kalıcı kurallar için `agent.md`, karar geçmişi için
`memory.md`, sıradaki işler için `roadmap.md` okunmalıdır.

## Tek cümlelik özet

Upchord, BitChord (GPL-3.0) tabanlı, Kotlin Multiplatform + Compose bir YouTube Music
istemcisidir; paketi `com.upchord.app`, UI'ı BitChord'ın Apple Music esintili arayüzüdür.

## Mimari özet (kısa)

- Modüller: `:app` (telefon kabuğu), `:sharedUi` (Compose ekranları), `:shared` (veri,
  Innertube, model), `:tv`, `:wearos`, `backend/` (Go), `web/` (pnpm), `native/` (ffmpeg).
- DI yok. `object` + `MutableStateFlow` + `init(context)`; grafik `BitChordApplication`.
- Oynatma: Media3 `PlaybackService.kt` (~11k satır) + `StableSessionPlayer`; UI `MediaController`.
- İndirme: `download/Downloads.kt` + `DownloadService` + `DownloadStore`.
- YouTube: Ktor tabanlı `shared/.../innertube` + InnerTubeX/NewPipe; Rhino/QuickJS yardımcı.

## Upchord'a özgü değişiklikler

- Kimlik: `app/build.gradle.kts` `applicationId = "com.upchord.app"`; dev:
  `com.upchord.app.dev`; TV: `com.upchord.app.tv`; Wear: `com.upchord.app`.
- İsim: `app/src/main/res/values/strings.xml` → `app_name = Upchord`.
- İmza: `keystore.properties` (CI'da secret'lardan üretilir) → `upchord-release.jks`.
- Release: `.github/workflows/android.yml` push'ta `assembleProdRelease` + Release yayını.
- Yeni özellikler: SponsorBlock, M4A/MP3 dönüştürme, PiP, QR tarama, Sentry (opt-in).

## Çalışma komutları

```bash
./gradlew :app:assembleDevDebug          # hızlı derleme
./gradlew :app:testDevDebugUnitTest      # birim testleri
./gradlew assembleProdRelease            # imzalı sürüm
git diff --check                         # boşluk hataları
```

Android SDK yoksa derlemeyi yerelde denemek yerine push edip Actions sonucunu bekle.

## Kod okuma sırası (ilk oturum)

1. `app/build.gradle.kts` — paket, flavor, imza, bağımlılıklar.
2. `app/src/main/java/com/music/bitchord/BitChordApplication.kt` — servis grafiği.
3. `app/src/main/java/com/music/bitchord/MainActivity.kt` — kök Compose, PiP, niyetler.
4. `app/src/main/java/com/music/bitchord/playback/PlaybackService.kt` — oynatma ve ticker'lar.
5. `app/src/main/java/com/music/bitchord/download/Downloads.kt` — indirme hattı.
6. `sharedUi/.../ui/player/PlayerHost.kt` — UI ↔ uygulama sözleşmesi.

## Yeni özellik eklerken

- Ayar ekle: `AppSettings` (StateFlow + `init` + `set` + `KEY_` sabiti).
- Metin ekle: `values/strings.xml`; çeviri yoksa `translatable="false"`.
- UI satırı: `SettingsSheet.kt` içindeki ilgili bölüme `row { SettingsRow(...) }`.
- Oynatma davranışı: `PlaybackService` içinde `scope.launch` döngüsü; ana thread'de `seekTo`.
- İndirme davranışı: `Downloads.transfer` sonrası; başarısızlıkta orijinali koru.
- TV modülü `app` kaynaklarını derlediği için yeni bağımlılığı `tv/build.gradle.kts`'ye de ekle.

## Yapılmaması gerekenler

- Kotlin namespace'ini değiştirme; yalnızca `applicationId`/isim değişir.
- Secret'ları dosyaya yazma; CI secret'larını kullan.
- `sharedUi` içinden doğrudan `MediaController`/`AppSettings` çağırma.
- Kullanıcı onayı olmadan ağ isteği/telemetri başlatma.
- Force-push veya upstream geçmişini yeniden yazma.

## Bilinen tuzaklar

- `LocaleStringsTest`: `translatable="false"` olmayan her anahtar tüm dillerde olmalı.
- `tv` build'i `../app/src/main/java` + `res` + `jniLibs` derler; app'e eklenen bağımlılık
  TV'ye de eklenmeli, `BuildConfig` alanları TV'de de tanımlanmalı.
- `AssumeTrue` yok; testler Android'e bağımlıysa `androidDeviceTest` altındadır.
- `PlaybackService` büyük; değişiklikten sonra `:app:testDevDebugUnitTest` çalıştır.
