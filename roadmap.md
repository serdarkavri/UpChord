# roadmap.md — Upchord yol haritası

Durum: **v1.10.1 tabanı + 4 özellik portu kodlandı; CI'da derlenip ilk Release bekleniyor.**

## 0.1 — Kimlik ve dağıtım (bu dalda tamamlandı)

- [x] Fork'u Upchord olarak yayınlama (`serdarkavri/UpChord`)
- [x] Paket: `com.upchord.app` (dev: `com.upchord.app.dev`; TV: `com.upchord.app.tv`)
- [x] Uygulama adı: Upchord
- [x] Projeye özel RSA-4096 imza anahtarı + CI secret'ları
- [x] Push'ta imzalı APK üreten ve Release'e yükleyen workflow
- [x] `deepseek.md`, `memory.md`, `agent.md`, `roadmap.md`

## 0.2 — CI yeşile alma (sıradaki)

- [ ] `main` push'unda `assembleProdRelease` başarılı mı doğrula
- [ ] İlk Release'te telefon + TV + Wear APK'larının varlığını kontrol et
- [ ] Upchord paketiyle temiz kurulum testi; `com.upchord.app` FileProvider/widget/alias
      yollarının çalıştığını doğrula
- [ ] İmza parmak izini kaydet; anahtarı güvenli yedekle (kaybolursa güncelleme imkânsız)

## 0.3 — Port edilen özelliklerin sertleştirilmesi

- [ ] SponsorBlock: cihazda segmente girince atlama; kapalıyken istek gitmediğini doğrula
- [ ] SponsorBlock: oynatıcı menüsüne "bu videoda atlama" (beyaz liste) girişi
- [ ] M4A dönüştürme: FLAC/WebM kaynaklarda etiket ve kapak korunuyor mu
- [ ] MP3 dönüştürme: cihazda süre/CPU ölçümü; gerekirse daha düşük bitrate seçeneği
- [ ] PiP: 12+ otomatik giriş, alt sürümlerde `onUserLeaveHint`, dönüşte durum korunuyor
- [ ] QR: davet dışı kodlarda anlaşılır hata; kamera izni reddi akışı
- [ ] Sentry: onay kapalıyken sıfır istek; DSN yokken SDK başlamıyor

## 0.4 — Yerelleştirme ve erişilebilirlik

- [ ] Yeni metinleri 50 dilin tamamına çevir; `translatable="false"` işaretlerini kaldır
- [ ] TalkBack: yeni ayar satırları ve QR ekranı için contentDescription
- [ ] Renk kontrastı: siyah QR ekranı ve ayar satırları

## 0.5 — Dağıtım cilası

- [ ] Release notlarını `CHANGELOG.md`'den üret
- [ ] Sürüm adı/kodunu Upchord çizgisine taşı (ör. `2.0.x`), tag biçimini sabitle
- [ ] İmza doğrulaması için `apksigner verify` adımı
- [ ] İsteğe bağlı: F-Droid / IzzyOnDroid metadata'sı
- [ ] README ve ekran görüntülerini Upchord markasına göre güncelle

## 1.0 — Ürün hedefleri

- [ ] Kararlı çalma/liste senkronu; çevrimdışı kütüphane
- [ ] SponsorBlock kategorileri için kullanıcı seçimi
- [ ] TV/telefon arasında gerçek uzaktan kumanda (QR ile eşleştirme + `TvAuthServer`)
- [ ] Otomatik sürüm kontrolü ve uygulama içi güncelleme akışının Upchord release'lerine bağlanması
- [ ] Performans: soğuk açılış, R8, bellek ve pil ölçümleri

## Riskler

- İmza anahtarı kaybı → mevcut kurulumların üzerine güncelleme yapılamaz.
- Upstream (BitChord) değişikliklerini almak: `upstream` remote'u ekli; çakışmalar
  ağırlıklı olarak `MainActivity.kt`, `PlaybackService.kt`, `SettingsSheet.kt` ve kimlik
  dosyalarında çıkacaktır. Kimlik değişikliklerini ayrı bir commit'te tut.
- Saf Java MP3 kodlayıcı yavaş cihazlarda uzun sürebilir; indirme bildirimi bunu yansıtmalı.
