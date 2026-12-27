# Memory.md — UpChord project memory

## v2.0.145 — Rust DSP Canlı Çok Dilli Video Dublajı (WSOLA + Vokal Ducking Mikseri)
- **Native Rust DSP Dublaj Motoru (`native/upchord_dsp/src/dubbing.rs`, `lib.rs`, `RustDsp.kt`, `AudioEnhancerProcessor.kt`)**: Sıfır ek Cargo/Gradle bağımlılığıyla saf Rust `dubbing` modülü eklendi. Sentezlenen dublaj sesinin baş/son sessizliğini kırpar, Catmull-Rom kübik yeniden örnekleme ile aktif `AudioTrack` örnekleme hızına çevirir, cümle orijinal altyazı penceresinden uzunsa perdeyi bozmadan **WSOLA** ile `1.45x`'e kadar sıkıştırır ve `DubMixer` içinde `Float32` DSP zincirine doğrudan karıştırır (25 ms hızlı saldırı / 180 ms yumuşak salınım zarfı + stereo merkez-vokal bastırma ile arka plan müziği/efektleri korunurken orijinal konuşma `-14 dB` geri çekilir).
- **Çok Dilli Canlı Dublaj Orkestrasyonu & Arayüz (`VideoDubbingEngine.kt`, `AppSettings.kt`, `PlayerHost.kt`, `AndroidPlayerHost.kt`, `MusicVideoLayout.kt`, `MainViewModel.kt`, 19 `sharedUi` `strings.xml`)**: Android yerleşik çok dilli `TextToSpeech.synthesizeToFile` + `YouTubeCaptions` / `LyricsTranslation` hattıyla Türkçe, İngilizce, Rusça, Almanca, İspanyolca, Fransızca, İtalyanca, Portekizce, Arapça, Japonca, Korece, Çince, Ukraynaca, Lehçe ve Felemenkçe dahil tüm dillerde canlı dublaj desteği eklendi. Video menüsüne (`VideoQualitySheet`) **Canlı Dublaj (Rust)** aç/kapa anahtarı ve dil seçici eklendi; 2 satır önden sentezleme, ileri/geri sarmada anlık temizleme ve `TrackLog` tanılama kaydı bağlandı.

## v2.0.144 — Video Altyazı İstemci Düzeltmesi, Canlı Akışlı Rust AiLyrics, MEMC Parça Değişim & Video Takılma Düzeltmesi
- **YouTube Altyazı İstemci Zinciri & Paralel Yükleme (`YouTubeCaptions.kt`, `MainViewModel.kt`, `MusicVideoLayout.kt`)**: Web izleme sayfasının PoToken olmadan boş `timedtext` (HTTP 200 / 0 bayt) döndürüp yedek istemcileri engellemesi giderildi; `ANDROID_VR`, `ANDROID`, `IOS`, `TVHTML5_SIMPLY_EMBEDDED_PLAYER` ve `WATCH_HTML` istemcileri eşleşen `User-Agent` ve `X-Goog-Visitor-Id` başlıklarıyla sırayla denenir ve boş yanıt veren kaynakta otomatik sonraki istemciye geçilir (`json3`, standart XML `<text>` ve `srv3` `<p>` desteği + `TrackLog` tanılama). `MainViewModel.loadLyrics` içinde `YouTubeCaptions.fetch` müzik sağlayıcılarıyla paralel (`async`) çalıştırılır ve `VideoSubtitleOverlay` 0. saniyede başlayan ilk satırı da anında gösterir.
- **Canlı Akışlı Rust AiLyrics (`AiLyricsEngine.kt`, `AiLyricsCoordinator.kt`)**: Önbellekte henüz yalnızca ilk 15–30 saniye indirilmişken `NoUpstream` EOF yüzünden ilk cümleden sonra döngüden çıkma hatası giderildi. Akışlı videolarda önbellek doldukça kaynak yeniden açılıp beklenir (`1.2 sn` aralıkla yeniden deneme), 10–20 sn pencerelerle canlı olarak yeni cümleler akar ve kullanıcı videoda ileri sardığında Whisper otomatik olarak güncel oynatma konumuna (`MusicVideoEngine.lastKnownPositionMs`) atlayarak canlı altyazı üretir.
- **MEMC 60 fps Önceki Video Karesi & Video Takılma Düzeltmesi (`MotionSmoothRenderer.kt`, `MusicVideoPlayer.kt`)**: Parça değişiminde `hasAnyFrame` temizlenmediği için önceki videonun son karesinin yeni videonun görüntüsü gibi gösterilmesi `resetForTrack()` (tüm kare yuvalarını sıfırlayıp VSync'i durdurma ve çıkış yüzeyini siyaha temizleme; önce `ExoPlayer.stop()` sonra MEMC sıfırlama) ile kökten çözüldü. Video takılmalarına yol açan her 250 ms'deki agresif `setSpeed()` oynatma hızı titremesi histerezis ölü bant (`IGNORE_DRIFT_MS = 75ms`, `SETTLE_DRIFT_MS = 40ms`, `SYNC_EVERY_MS = 400ms`, `±%5` yumuşak sınır) ile giderildi; `CHUNK_BYTES` 2 MB'ye çıkarılıp video `ExoPlayer`'a `15s–45s` `DefaultLoadControl` tamponu eklendi.

## v2.0.126 — Kilit Ekranı Saat Özelleştirme (Liquid Glass, iOS, Material Expressive) & Derinlik Efekti (Depth)
- **Gerçek Derinlik Efekti (`LockScreenDepthEffect.kt`, `LockScreenPlayerUi.kt`)**: Sıfır ek bağımlılıkla çalışan cihaz içi ön plan özne ayırıcı eklendi. Üst kenar arka plan kümeleme + yığınsız BFS taşkın dolgu + alt geçiş yumuşatma ve 2 geçişli alfa bulanıklaştırma ile albüm kapağındaki sanatçı/özne saatin önüne yerleştirilir; saat rakamlarının okunabilirliği için üstte ince speküler kenar katmanı korunur ve uygun olmayan kapaklarda (`%4–%80` kapsama dışı) otomatik güvenli geri dönüş yapılır. Hem tam ekran arka plan (`Size.ORIGINAL`, `Precision.EXACT`) hem de derinlik maskesi doğrudan `lockScreenFullResArtworkUrl` (**2400×2400** / `maxresdefault` / Apple CDN `2400x2400bb`) tam çözünürlüklü kapak görseli üzerine işlenir. Yukarı kaydırınca ikinci bir sistem kilit ekranına düşmek yerine `KeyguardManager.requestDismissKeyguard` ile doğrudan kilit açma tetiklenir.
- **4 Saat Stili, 4 Yazı Tipi & 3 Renk Modu (`LockScreenController.kt`, `LockScreenPlayerUi.kt`, `AppSettings.kt`, `SettingsSheet.kt`)**: Kilit ekranı saati artık **Kompakt**, **Liquid Glass** (yarı saydam cam dolgu + parlak `Stroke` kırılma kenarı), **iOS Klasik** ve **Material Expressive** (yuvarlatılmış tarih rozeti + iki satırlı dev yığılmış saat) stillerini destekler; ayrıca **iOS (SF Pro)** / **Expressive** / **Serif** / **Mono** yazı tipleri, **Beyaz** / **Albüm** / **Gradyan** renk modları ve **Derinlik efekti (Depth)** anahtarı Ayarlar'a eklendi, 20 dil dosyasına işlendi.

## v2.0.124 — Tam Ekran iOS Tarzı Kilit Ekranı Müzik Oynatıcısı (Liquid Glass Saat & Canlı Sözler)
- **Kilit Ekranı Oynatıcısı (`LockScreenController.kt`, `LockScreenPlayerActivity.kt`, `LockScreenPlayerUi.kt`)**: Müzik çalarken ekran kilitlendiğinde kilit ekranının üzerinde (`showWhenLocked`) açılan tam ekran albüm kapaklı oynatıcı eklendi. Üstte dokunarak değiştirilebilen iki saat stili (**Kompakt** ve **Büyük Cam / Liquid Glass**), dinamik kapak rengi geçişi, altta buzlu cam medya kartı (etkileşimli sarma çubuğu, beğenme yıldızı, önceki/oynat-duraklat/sonraki ve kilit ekranında canlı senkronize şarkı sözleri), alt köşelerde gerçek el feneri (`CameraManager`) ve ses çıkışı seçici (`MediaRouter2`) dairesel cam butonları ile yukarı kaydırarak kapatma desteği sunuldu.
- **Ayarlar & Çoklu Dil Desteği (`AppSettings.kt`, `SettingsSheet.kt`, 20 `strings.xml`)**: Ayarlar altında **Kilit Ekranı Oynatıcısı** anahtarı, **Saat Stili** (Kompakt / Büyük Cam) seçicisi ve anında test için **Kilit Ekranını Önizle** satırı eklendi; 20 dil dosyasının tamamına karşılıkları işlendi.

## v2.0.123 — 60 fps MEMC Arka Plandan Dönüş & Genel Sistem Adası Albüm Kapağı / Şekil Ayarları
- **Temiz MEMC Yüzey Yenileme & Anında Anahtar Kare (`MusicVideoPlayer.kt`)**: Uygulama arka plana alındığında `ExoPlayer` video yüzeyi ayrılırken `MotionSmoothRenderer` da temizlenip `exo.playWhenReady = false` ve `syncJob` durdurulur; böylece 4 saniye içinde geri dönüldüğünde Qualcomm/Samsung `MediaCodec` daha önce ayrılmış bir `SurfaceTexture` `BufferQueue`'suna yeniden bağlanıp donmaz. Ön plana dönüşte `refresh()` video oynatıcıyı anında ses konumuna sararak yeni anahtar karenin çizilmesini sağlar ve `load()` / `STATE_READY` içinde `smoothRenderer?.setPlaying(...)` senkronize edilir.
- **Tek Seferlik Kare Bildirimi Yarışı & Aynı `TextureView` Yeniden Bağlama (`MotionSmoothRenderer.kt`)**: `onFrameDrawn` geri bildirimi yalnızca hedef görünüm gerçekten güncellendiğinde `notifiedView` kilidini kapatır; aynı `TextureView` yeniden bağlandığında EGL çıkış yüzeyi yoksa yeniden eklenir, hazırsa mevcut kare yeniden çizilerek yükleniyor göstergesi anında kaldırılır.
- **Genel Sistem Adası Albüm Kapağı Yeniden Deneme & Özelleştirme Kontrolleri (`IslandLiveUpdate.kt`, `SettingsSheet.kt`)**: İlk yüklemede Coil kapak görseli `null` dönerse `rawArtUrl` ve `postedKey`'in kilitlenip o parça boyunca kapağı bir daha yüklememesi giderildi; sonraki kalp atışında kapak otomatik çekilip bildirime işlenir. `SettingsSheet.kt` içinde Genel Sistem Dinamik Adası (`MODE_GENERAL_SYSTEM`) aktifken gizlenen **Albüm kapağı stili** (Kapalı / Kare / Yuvarlak / UpChord), tasarım stili, gösterge, butonlar, vurgu rengi ve Canlı Güncelleme izni satırları yeniden görünür hale getirildi.

## v2.0.122 — 60 fps MEMC Kilitli VSync Kararlılığı & Siyah Ekran Koruması
- **60.0 fps Kilitli VSync & Performans Çekirdeği Önceliği (`MotionSmoothRenderer.kt`)**: GL/NEON iş parçacığı `Process.THREAD_PRIORITY_URGENT_DISPLAY` önceliğine alınarak uzun oynatmada verimlilik çekirdeklerine düşüp kare süresinin `1.7 ms` → `3.8 ms`'ye çıkması önlendi. VSync kapısı `Choreographer.frameTimeNanos` ve `13.5 ms` eşiğine geçirilerek 120 Hz panellerde 2. VSync (`16.67 ms`) slotunun atlanması (`56–58 fps` titremesi) giderildi; tüm GL uniform/attribute konumları başlangıçta önbelleğe alındı.
- **Siyah Ekran & Yüzey Kurtarma (`MotionSmoothRenderer.kt`)**: Çözünürlük değişiminde (`allocateFrameFbosGl`) son OES karesi yeni FBO'ya hemen kopyalanarak siyah ekran oluşumu engellendi; `0x0` yerleşim geçişinde gerçek EGL yüzey boyutu sorgulanır ve ardışık 3 `eglSwapBuffers` hatasında doğrudan `TextureView` yedeğine otomatik geçilir.

## v2.0.121 — Android 16/17 & Vivo OriginOS Genel Sistem Dinamik Adası Görünürlük Düzeltmesi
- **`hasPromotableCharacteristics()` Düzeltmesi (`IslandLiveUpdate.kt`)**: Android 16/17 Canlı Güncelleme kurallarına göre bildirimin durum çubuğu / OEM adasına yükseltilmesini (`hasPromotableCharacteristics()`) sessizce engelleyen `setColorized(true)` çağrısı kaldırıldı; vurgu rengi `setColor(accentColor)` ile korunur.
- **Android 16/17 Genel Sistem Adası Köprüsü (`DynamicIsland.kt`, `SettingsSheet.kt`, `IslandSetupActivity.kt`)**: `MODE_GENERAL_SYSTEM` aktifken Android 16/17 cihazlarda (Vivo OriginOS Atomic Island, HyperOS, OxygenOS, One UI Now Bar) hem kaplamayı hem Canlı Güncelleme'yi gizleyen `Mode.HIDE` davranışı düzeltildi; API 36+ cihazlarda UpChord kaplaması kapalı tutulurken standart Promoted Live Update yayınlanır ve kurulum ekranında Canlı Güncelleme izni doğrudan sunulur.

## v2.0.117 — Dinamik Ada & Sistem Adası Kökten Yenileme (Sabit Genişlik, Anlık Animasyon & Kaydırma Jestleri)
- **Sistem Dinamik Adası Sabit & Kompakt Genişlik (`IslandLiveUpdate.kt`)**: Durum çubuğundaki Android 16+ / OEM Live Update çipinde şarkı adına göre oluşan aşırı genişleme ve taşma kökten çözüldü. `compactChipTitle` parantez/ek etiketleri temizleyip metni en fazla `7` karakter (`…` dahil) ile sınırlar; zamanlayıcı modunda süre bilinmiyorken veya duraklatıldığında `setShortCriticalText` artık tam şarkı adına düşmez, kompakt `"♪"` / duraklatma glifi kullanır.
- **Sıfır Ölü Süre & Hızlı Yay Fiziği (`IslandPill.kt`, `DynamicIsland.kt`)**: Kapanış sonrası üst ekran dokunuşlarını engelleyen sabit `700 ms` bekleme kaldırılıp gerçek yay oturma algılamasına (`snapshotFlow { open.value <= 0.015f }`) bağlandı. `ARM_MS` (`450 ms` → `140 ms`), `WINDOW_SETTLE_MS` (`48 ms` → `16 ms`) ve `HANDOFF_SETTLE_MS` (`48 ms` → `20 ms`) düşürüldü; açılış (`680f`) / kapanış (`800f`) yay sertliği ve içerik belirme pencereleri 120 Hz akıcılığına göre yeniden ayarlandı.
- **Genel Sistem Adası Albüm Kapağı (`CoilMediaBitmapLoader.kt`, `PlaybackService.kt`, `IslandSetupActivity.kt`)**: `MediaLibrarySession`'a Coil önbellek destekli ve kare kırpmalı `CacheBitmapLoader(CoilMediaBitmapLoader)` bağlandı; böylece One UI Now Bar, HyperOS, OriginOS, OxygenOS ve Magic Capsule gibi yerel sistem adaları UpChord logosuna düşmek yerine doğrudan parça albüm kapağını gösterir.
- **Kompakt Oranlar & Hızlı Jestler (`IslandPill.kt`, `IslandGeometry.kt`)**: Kamera kapsülü (`CAPSULE_RATIO = 2.85f`), köşe ve genişletilmiş kart ölçüleri daha kompakt ve dengeli oranlara çekildi; ada üzerinde sola/sağa kaydırarak parça değiştirme ve yukarı kaydırarak anında kapatma jestleri eklendi; ilk eklenmede gereksiz `autoExpand` tetiklenmesi yalnızca gerçek parça değişimine sınırlandı.

## v2.0.112 — Rust ARM64 NEON + GLES 60 fps Video Akıcılığı (MEMC)
- **Rust Hareket Tahmini Çekirdeği (`native/upchord_dsp/src/memc.rs`, `lib.rs`, `RustDsp.kt`)**: `160×90` küçültülmüş luma kareleri üzerinde `8×8` blok eşleştirme (ARM64 NEON `vabd_u8` + `vaddw_u8` + `vaddvq_u16` SAD, diğer ABI'ler için skaler yedek), uzamsal tahmin, 3 adımlı elmas arama, `3×3` medyan vektör yumuşatma ve sert sahne kesimi (scene-cut) algılama eklendi; Rust birim testleriyle doğrulandı.
- **Hibrit EGL/GLES 60 Hz Ara Kare Motoru (`MotionSmoothRenderer.kt`, `MusicVideoPlayer.kt`)**: `ExoPlayer` ile `TextureView` arasına donanım `SurfaceTexture` → çift tampon FBO + çift yönlü hareket-telafili warp shader proxy'si eklendi. Video zaten `≥48 fps` ise, mini oynatıcıdaysa, duraklatıldığında veya termal/GPU bütçesi aşıldığında otomatik baypas yapar; 1 karelik (~33 ms) dudak senkronu telafisi uygular.
- **Ayarlar Entegrasyonu (`AppSettings.kt`, `SettingsSheet.kt`, `strings.xml`)**: Ayarlar › Oynatma altına canlı açılıp kapatılabilen **60 fps video akıcılığı (Rust)** anahtarı eklendi.

## v2.0.111 — Resmi UpChord Tanıtım Sitesi (GitHub Pages + SEO + Canlı Sürümler)
- **Resmi Tanıtım Sitesi (`site/index.html`, `site/styles.css`, `site/app.js`, `site/assets/screenshots/`)**: UpChord'un kendi OLED siyah + Liquid Glass tasarım dili ve `SF Pro Display` tipografisiyle (`app/src/main/res/font/` CI kopyası) birebir uyumlu, TR/EN çift dilli resmi tanıtım sitesi oluşturuldu. 10 uygulama içi ekran görüntüsü kategorili, sürükle/kaydır destekli kart karuseli ve tam ekran lightbox ile sunulur.
- **SEO & Arama Motoru Optimizasyonu (`site/sitemap.xml`, `site/robots.txt`, `site/manifest.webmanifest`, `site/assets/og-banner.jpg`)**: Canonical URL, `hreflang`, Open Graph / Twitter Card görseli ve Google zengin sonuçları için `SoftwareApplication` + `FAQPage` JSON-LD şeması eklendi.
- **Otomatik Canlı Sürümler & Dağıtım (`.github/workflows/pages.yml`, `site/app.js`)**: GitHub Releases API üzerinden son sürüm APK indirme düğmesi ve değişiklik günlüğü gerçek zamanlı güncellenir; GitHub Pages (`https://serdarkavri.github.io/UpChord/`) her `site/**` ve yeni `release` yayınında otomatik dağıtılır.

## v2.0.108 — Rust ARM64 NEON Whisper & Resampler Hızlandırma + VAD/Halüsinasyon Koruması
- **Whisper ARM64 NEON SIMD & Akıllı İş Parçacığı (`native/upchord_dsp/src/whisper.rs`)**: Encoder matris çarpımları (`dot_f32`, 8-genişlikli `vfmaq_f32`) ve `Q8_0` / `F32` decoder ağırlık iç çarpımları (`dot_q8_0_block`, `vld1q_s8` → `vcvtq_f32_s32` → `vfmaq_f32`) açık ARM64 NEON intrinsics ile vektörleştirildi; küçük projeksiyonlarda (`out_dim < 512`) gereksiz OS thread oluşturma kaldırıldı.
- **VAD Enerji Atlama & `no_speech` Halüsinasyon Koruması (`whisper.rs`)**: 20 ms pencereli RMS eşiği (`has_speech_energy`, `-52 dBFS`) ile sessiz/enstrümantal 30 sn bloklar doğrudan atlanır; ilk token adımında Whisper'ın kendi `no_speech` olasılığı `%72` üzerindeyse decode erken sonlandırılarak enstrümantal bölümlerde sahte söz halüsinasyonu önlenir.
- **Polyphase Resampler ARM64 NEON (`native/upchord_dsp/src/resampler.rs`)**: 128+ tap Kaiser-pencereli sinc FIR iç çarpımı (`dot_f32_slice`) seri kayan nokta toplama bağımlılığını kıran 2×4 akümülatörlü açık NEON `vfmaq_f32` döngüsüne taşındı ve yeni Rust birim testleri eklendi.

## v2.0.107 — Performans, Pil & 120 Hz Akıcılık Paketi
- **Gözlemciye Duyarlı Sıfır-İş Rust FFT Baypası (`AudioEnhancerProcessor.kt`, `RustSpectrumFeed.kt`, `LiveAudioSpectrum.kt`, `MeshGradient.kt`)**: Ekran kapalıyken veya hiçbir görsel yüzey (Dinamik Ada, Sistem Adası glifi, AGSL mesh) spektrumu dinlemiyorken 1024 noktalı Rust FFT (`RustDsp.feedSpectrum`) tamamen atlanır; aktif olduğunda da yalnızca abonesi bulunan `StateFlow` kanalları tahsis edilip yayınlanır ve `bassPulse` için `0.015f` ölü bant uygulanır.
- **120 Hz Çizim Fazı İzolasyonu (`IslandPill.kt`)**: `EqualizerBars` spektrum verisini yalnızca `playing && liveSpectrum` iken ve aktif animasyon stilinin gerektirdiği tek akıştan `State` nesnesi olarak toplar; `.value` yalnızca `Modifier.drawBehind` içinde okunarak 30 Hz Compose yeniden birleştirmeleri (recomposition) sıfırlanır ve her karede oluşan dizi tahsisleri kaldırılır.
- **Coil 3 Bellek & Çözümleme Optimizasyonu (`UpChordApplication.kt`)**: `Precision.INEXACT` ile bellekte daha büyük boyutta çözülmüş albüm kapakları Ana Sayfa, MiniPlayer ve Kuyruk satırlarında yeniden çözülmeden doğrudan paylaşılır; kaydırma akıcılığı için crossfade süresi `200 ms` → `150 ms` olarak sıkılaştırıldı.

## v2.0.106 — Ses Kalitesi & Rust ARM64 NEON DSP Paketi
- **Tahsisatsız TPDF Dithering & Tam DSP Kapsamı (`PcmBoundary.kt`, `PrecisionAudioSink.kt`, `DspChain.kt`)**: `PCM_16BIT` çıkışında DSP (`DspChain.hasActiveProcessing`) veya yeniden örnekleyici aktifken tüm alt-LSB hassasiyetli örneklere TPDF dither uygulanır (DSP kapalıyken ve 16-bit ızgarasındaki örneklerde bit-exact korunur). Sıcak döngüdeki saniyede 192 bin `ThreadLocalRandom` + lambda çağrısı sıfır tahsisli satır içi `xorshift32` PRNG ile değiştirildi.
- **ARM64 NEON SIMD Hızlandırması (`native/upchord_dsp/src/lib.rs`)**: Stereo 4x 16-tap `compute_true_peak_block` (`vld2q_f32` + `vfmaq_f32`) ve 10-bant `process_eq_svf_sub_block` (L/R paralel `float32x2_t` NEON) vektörleştirilerek DSP açıkken CPU yükü ve pil tüketimi düşürüldü.

## v2.0.105 — Hız Paketi: Sıradaki Parça & Söz Ön-Isıtma, Paralel ISRC ve Sağlayıcı Zaman Aşımı
- **Paralel Şarkı Sözü Yarışı & Bellek Önbelleği (`LyricsRepository.kt`, `LyricsPickTest.kt`)**: ISRC kimlik tespiti (`BiniLyrics.identify`) artık tüm sağlayıcıları 2,5 sn bloke etmek yerine paralel çalışır; ISRC kullanmayan sağlayıcılar (BetterLyrics, SimpMusic, LrcLib, KuGou vb.) t=0 anında başlar. Sağlayıcı başına 4,5 sn bekleme sınırı eklendi ve 48 parçalık bellek içi LRU önbelleğiyle `MainViewModel` + `PlaybackService` çift ağ isteği kaldırıldı.
- **Sıradaki Parça Ses & Söz Ön-Isıtma (`AudioCache.kt`, `PlaybackService.kt`)**: `AudioCache` ön-yükleme gecikmesi 8 sn → 4 sn, kuyruk çözümleme aralığı 500 ms → 250 ms olarak hızlandırıldı; çalan parçanın sözleri yüklendikten hemen sonra kuyruktaki bir sonraki parçanın sözleri arka planda önbelleğe (`LyricsRepository.prefetch`) alınarak anlık geçiş sağlandı.

## v2.0.104 — Oda Katılımında Yönetici Doğrulaması & Çift Sağlama Basamağı
- **Çift Sağlama Basamağı (`ListenRoomModels.kt`)**: `RoomCodeCodec` 2 bağımsız doğrulama karakterine (`UC-XXXX-XXCC`, 1/1024) yükseltildi; rastgele yazılan kodlar neredeyse hiç ağa çıkmadan reddedilir.
- **Yönetici Yanıtı Gelmeden Odaya Girmeme (`ListenRoomManager.kt`, `ListenRoomSheet.kt`)**: `isHostVerified` eklendi; dinleyici Katıl'a bastığında yönetici gerçekten yanıt verene kadar aktif oda ekranına (`1/5`) geçmez, Katıl düğmesinde **Bağlanıyor…** göstergesiyle en fazla 5 saniye bekler ve yönetici yoksa **Oda bulunamadı** hatasıyla olduğu yerde kalır.

## v2.0.103 — Oda Kodu Doğrulama, Arka Plan Senkron & Çoklu Relay Sosyal İyileştirmeleri
- **Oda Kodu Sağlama Basamağı & Yönetici Zaman Aşımı (`ListenRoomModels.kt`, `ListenRoomManager.kt`, `ListenRoomSheet.kt`, 20 dil `strings.xml`)**: `RoomCodeCodec` 8. karaktere ağırlıklı doğrulama basamağı ekledi; tek harf değiştirilmiş kodlar ağa çıkmadan anında reddedilir. Geçerli ancak çevrimdışı odalarda ise 10 saniye içinde yönetici yanıt vermezse bağlantı kapatılıp `room_error_not_found` hatası gösterilir.
- **Kesintisiz Arka Plan Oynatma (`MainActivity.kt`)**: Yönetici oynatma durumu `c.playWhenReady` üzerinden bildirilir (tamponlama anında yanlış duraklatma göndermez); dinleyici senkron toleransı 2,5 saniyeye çıkarıldı ve parça değişiminde `Player.STATE_READY` beklenerek gereksiz atlama/kesilme engellendi.
- **Çoklu Relay Sosyal İletim (`SocialManager.kt`)**: Takip istekleri, DM ve oda davetleri tüm relay'lere (`nos.lol` öncelikli) paralel gönderilir ve ilk 3 relay eşzamanlı olarak yalnızca `#p` filtresiyle dinlenir; iki cihaz farklı relay'lere düşse bile istek ve mesajlar anında ulaşır.

## v2.0.102 — Arama Çubuğu Genişlik Düzeltmesi
- **Üst Çubuk Düzeni (`MainActivity.kt`)**: **Ortak Dinleme Odası** ve **NFC Beam** kısayolları yalnızca **Ana Sayfa (`TAB_HOME`)** üst çubuğunda gösterilecek şekilde ayrıldı; **Ara (`TAB_SEARCH`)** sekmesinde sağda yalnızca **Müzik Tanıma (Shazam)** ve **Profil** simgeleri bırakılarak arama kutusunun daralması giderildi.

## v2.0.101 — Sunucusuz Sosyal Katman (Takip İsteği, Şifreli DM, Oda Daveti & Akıllı Hibrit Push)
- **Rust ECDH Sosyal Kripto Çekirdeği (`native/upchord_dsp` v0.9.0, `Cargo.toml`, `room.rs`, `lib.rs`, `RustDsp.kt`)**: `k256` `ecdh` özelliği etkinleştirildi; iki cihazın genel/gizli anahtarlarından ortak anahtar türeten ECDH (`diffie_hellman`) + ChaCha20 + HMAC-SHA256 + BIP-340 Schnorr tabanlı kalıcı Nostr `kind: 4424` olayları (`nativeSocialBuildEvent`, `nativeSocialOpenEvent`) ve Rust birim testi (`social_ecdh_event_roundtrips_between_two_peers`) eklendi.
- **Sosyal Yönetici, Yerel Depolama & Akıllı Hibrit Push (`playback/room/SocialModels.kt`, `SocialManager.kt`, `SocialNotifications.kt`, `SocialPushWorker.kt`, `AppSettings.kt`, `MainActivity.kt`)**: Takip isteği (`follow_req`, `follow_acc`), 1'e 1 şifreli özel mesaj (`dm`) ve tek dokunuşlu Ortak Dinleme odası daveti (`room_invite`) eklendi. Uygulama veya müzik oynatma açıkken canlı WebSocket dinleyicisi, kapalıyken 15 dakikalık WorkManager (`SocialPushWorker`) ile pil dostu bildirim kontrolü yapar; kullanıcı arayüzünden açılıp kapatılabilir (`socialBackgroundPush`).
- **Arkadaşlar & DM Arayüzü (`ui/room/SocialTabContent.kt`, `ListenRoomSheet.kt`, `ListenRoomTest.kt`, 20 dil `strings.xml`)**: Ortak Dinleme penceresine hem boşta hem odadayken erişilebilen okunmamış/istek rozetli **Arkadaşlar** sekmesi, oda üyelerinin yanına tek dokunuşlu takip/mesaj düğmesi, paylaşılabilir Arkadaş Kodu (`upchord:friend:<pubkey64>:<name>`), 1'e 1 DM ekranı ve tıklanabilir tek dokunuşlu oda davet kartları eklendi.

## v2.0.99 — Merkeziyetsiz Rust Ortak Dinleme Odası (Maks. 5 Kişi)
- **v2.0.100 — Ortak Dinleme Odası Canlı Sohbet & Kalıcı Kullanıcı Adı:**
  - `AppSettings` içine kalıcı oda kullanıcı adı (`room_username`) ve cihaz kimlik anahtarı (`room_identity_key`) eklendi; her kullanıcı merkezi sunucu olmadan `@kullanıcıadı#XXXX` benzersiz kimliğiyle tanınır (`RoomHandleCodec`).
  - `ListenRoomManager` ve `ListenRoomSheet` üzerine oda içi uçtan uca şifreli anlık sohbet (`type = "chat"`, 80 mesajlık geçici bellek tamponu, okunmamış mesaj sayacı) ve tek dokunuşlu hızlı emoji tepkileri (`🔥 ❤️ 🎵 👏 🙌`) eklendi.
  - 20 dil dosyasının tamamına yeni sohbet ve kullanıcı adı metinleri ile `ListenRoomTest` birim testleri eklendi.

- **Rust Kripto & Nostr Protokol Çekirdeği (`native/upchord_dsp` v0.8.0, `room.rs`, `lib.rs`, `RustDsp.kt`)**: Saf Rust `k256` (BIP-340 Schnorr) + `sha2` + RFC 8439 ChaCha20 + HMAC-SHA256 (Encrypt-then-MAC) ile oda kodundan alan ayrımlı anahtar türetme, uçtan uca şifreleme, Nostr geçici olay (kind `24242`) imzalama/doğrulama ve ağ gecikmesi telafili senkron pozisyon hesabı eklendi.
- **Sunucusuz Oda Yöneticisi (`playback/room/ListenRoomModels.kt`, `ListenRoomManager.kt`)**: Ktor OkHttp WebSockets üzerinden halka açık Nostr relay'lerine (`relay.damus.io`, `nos.lol`, `relay.primal.net`, `relay.snort.social`) otomatik yedekli bağlanır; maksimum **5 kişi** sınırını (1 Yönetici + 4 Dinleyici) ve yalnızca yöneticinin oynatma yetkisini kriptografik olarak uygular.
- **Oda Arayüzü & Canlı Senkron (`ui/room/ListenRoomSheet.kt`, `MainActivity.kt`, `ListenRoomTest.kt`)**: Ana sayfa ve Arama üst çubuğuna Oda kısayolu eklendi; Oda Kur / Kodla Katıl, tek dokunuşla kod kopyalama/paylaşma, canlı üye listesi ve `MediaController` üzerinden otomatik parça/saniye senkronizasyonu bağlandı. Tüm 20 dil kataloğu güncellendi.

## v2.0.98 — Genel Sistem Dinamik Adasını Kullan Modu
- **Yeni Mod (`IslandConfig.MODE_GENERAL_SYSTEM = 2`)**: `IslandConfig.kt`, `AppSettings.kt`, `DynamicIsland.kt`, `SettingsSheet.kt` ve `IslandSetupActivity.kt` içine **Genel Sistem Dinamik Adasını Kullan** seçeneği eklendi.
- **OEM Yerel Ada Uyumluluğu**: Vivo OriginOS (Atomic Island), Samsung One UI (Now Bar), Xiaomi HyperOS, OnePlus OxygenOS gibi destekleyen cihazlarda UpChord üst katmanını ve Android 16 ek Live Update bildirimini gizleyerek cihazın kendi yerel sistem medya adasının UpChord `MediaSession` bildirimini doğrudan ve çakışmasız göstermesini sağlar.

## v2.0.97 — Gelişmiş Rust Müzik Tanıma + Arka Plan Tarama ve Bildirim
- **Rust Akustik Parmak İzi Geliştirmeleri (`native/upchord_dsp/src/shazam.rs`)**: Mikrofon/ortam sesi için DC ofset temizleme, ~80 Hz 1. derece yüksek geçiren filtre (HPF) ve yumuşak `tanh` sınırlayıcılı RMS otomatik kazanç (AGC) ön işleme hattı (`preprocess_mic_audio`) eklendi; 2048 noktalı Hann penceresi `OnceLock` ile önbelleğe alındı; yerel parmak izi eşleştirmesinde ±1 çerçeve kayma toleransı ve düşük sesli mikrofon birim testi eklendi.
- **Çok Aşamalı Tarama (`RustShazamEngine.kt`)**: 14 saniyeye kadar aşamalı tarama (3s → 6s → 9.5s genişletilmiş pencere → 14s + Whisper yedeği) ve sanatçı+başlık bulunamazsa yalnızca başlıkla ikinci YouTube Music araması eklendi.
- **Arka Plan Dinleme Servisi ve Bildirim (`ShazamBackgroundService.kt`, `AndroidManifest.xml`, `ShazamSheet.kt`, `PlayerDeepLink.kt`, `MainActivity.kt`)**: `FOREGROUND_SERVICE_MICROPHONE` ön plan servisiyle uygulama arka plana atıldığında veya başka uygulamaya (Instagram/TikTok vb.) geçildiğinde tarama kesintisiz sürer; bildirim çubuğunda **Dinleme sürüyor… / İptal** bildirimi gösterilir, şarkı bulunduğunda albüm kapaklı yüksek öncelikli (heads-up) bildirimle **Şarkıyı aç** ve **Paylaş** eylemleri sunulur.

## v2.0.93 — Dynamic+ Modu (Dinamik Ada + Sistem Adası)
- **Derleme düzeltmesi**: `IslandSetupActivity.kt` içindeki `PermissionsStep` fonksiyonuna eksik `update: Update` parametresi eklendi; `IslandPill.kt` içindeki `IslandColors` sınıfı `data class` yapılarak `colors.copy(...)` hatası giderildi. Ayrıca `IslandPill.kt` içinde `Modifier.background(Color/Brush)` tip uyuşmazlığı `.then(...)` ile ayrıştırılarak düzeltildi. `values-tr/strings.xml` içindeki `5'li` kaçışsız kesme işareti `5\'li` olarak düzeltildi.
- **Dynamic+ Ayarı (`IslandConfig.kt`, `AppSettings.kt`, `SettingsSheet.kt`, `IslandSetupActivity.kt`)**: Hem **Dinamik Ada** hem **Sistem Adası** için tek anahtarla etkinleştirilebilen **Dynamic+** modu (`dynamicIslandPlus`) eklendi.
- **UpChord Dinamik Ada (`IslandPill.kt`, `IslandPlayer.kt`, `MediaWidgetActions.kt`, `PlaybackService.kt`)**: Dynamic+ açıkken kapalı kapsülde yuvarlatılmış kapak + kapak renginde canlı dalga çubuğu; açıldığında üst-sol koyu obsidiyen zeminden alt-sağa albüm kapağının baskın renginde yumuşak parlayan kart, sağ alt köşesinde mini kırmızı **UpChord** rozeti taşıyan albüm kapağı, kayan başlık/sanatçı, sağda kapak renginde canlı dalga, sürüklenebilir düz ilerleme çubuğu ve **Beğen / Önceki / Oynat-Duraklat / Sonraki / Beğenme** (`ACTION_TOGGLE_DISLIKE`) 5'li kontrol çubuğu sunulur.
- **Sistem Adası (`IslandLiveUpdate.kt`, `DynamicIsland.kt`)**: Dynamic+ açıkken Android 16+ Live Update bildirimine mini UpChord rozetli albüm kapağı, albüm renginde renklendirilmiş kart (`setColorized(true)`), 5 çubuklu canlı dalga çipi, canlı şarkı ilerleme çubuğu (`setProgress`) ve **Beğen / Önceki / Oynat-Duraklat / Sonraki** kontrolleri uygulanır.

## v2.0.92 — Söz Paylaşımı Apple & Spotify Stilleri, Video/Düz Söz Seçimi, Canlı Gradyan & AI Video Koruması
- **Söz Paylaşım Stilleri (`LyricsShareCard.kt`, `AndroidLyricsShareSheet.kt`, `LyricsShareVideo.kt`)**: **Gradyan**, **Apple** ve **Spotify** kart stilleri artık hem **Video** hem **Görsel** modunda her zaman seçilebilir (Canvas klibi olmasa bile pasif/gri yapılmaz); şarkının Apple veya Spotify Canvas klibi varsa Video modunda klip arka planı da otomatik kullanılır.
- **Video & Senkronsuz (Düz) Söz Paylaşımı (`PlayerLyrics.kt`, `NowPlayingScreen.kt`)**: Videolar sekmesindeki kliplerde veya Genius düz sözlerinde satırlara uzun basarak seçim başlatma (`enabled = true`) ve üst sağdaki Paylaş simgesinin sözler açıkken anında görünmesi sağlandı.
- **Canlı Animasyonlu Gradyan Arka Plan (`LyricsShareVideo.kt`, `AndroidLyricsShareSheet.kt`)**: Koyu kapaklı şarkılarda Video önizleme ve MP4 dışa aktarımının simsiyah görünmesine yol açan 4-piksel örneklemesi, 4×4 HSV parlaklık/doygunluk güçlendirmeli palet çıkarıcıya yükseltildi.
- **Videolar Sekmesi AI Koruması (`PlaybackService.kt`)**: `checkAiTrackGuard()` artık normal YouTube videolarında (`song.isVideo || song.isVideoOrigin`) erken döner; böylece Videolar sekmesindeki vlog/eğitim/trend videoları yanlışlıkla "Yapay zekâ içerik atlandı" uyarısıyla atlanmaz.

## v2.0.91 — Dinamik Ada Kapanışta Sola Sıçrama (Resize Jump) Düzeltmesi
- **Dinamik Ada (`DynamicIsland.kt`, `IslandPill.kt`)**: Açık Dinamik Ada kapanırken tek pencerenin genişliğini küçültmek Android/One UI SurfaceFlinger'da kapsülün 1–2 kareliğine ekranın sol üst kenarına sıçrayıp merkeze dönmesine yol açıyordu. Sabit boyutlu iki ayrı overlay penceresi (`compactView` + `expandedView`) ile sıfır-boyutlandırmalı devir (handoff) mimarisine geçildi; böylece kapanışta ve açılışta ada yerinden hiç kıpırdamadan sabit kalır. Ayrıca `dynamicIslandBarAnim` değişikliği canlı yeniden yerleşim (`relayout`) listesine eklendi.

## v2.0.90 — Dinamik Ada iOS Dalga & Yan Animasyonlar, Sesli/Gradyan Söz Videosu, İçerik Tercihleri & Özel Video Kategorileri, Ayrı Müzik/Video MiniPlayer Hafızası
- **Dinamik Ada (`IslandPill.kt`, `IslandConfig.kt`, `IslandSetupActivity.kt`, `SettingsSheet.kt`)**: Kamera kapsülüne ince koyu-cam dış çerçeve ve ortalanmış **6 çubuklu iOS dalga animasyonu** (`•|‖|••`) eklendi; **iOS Dalga (6 çubuk)**, **Klasik (3 çubuk)**, **Nabız Noktaları** ve **Parıltı Halkası** yan animasyon stilleri (canlı Rust 16-bant spektrum desteğiyle) seçilebilir hale getirildi.
- **Şarkı Sözü Video Paylaşımı (`AndroidLyricsShareSheet.kt`, `LyricsShareVideo.kt`)**: Video modu tüm şarkılar için (senkron söz veya Canvas klibi olmasa bile) aktif edildi; **Sesli / Sessiz** ses anahtarı eklendi (Sesli açıkken şarkının gerçek sesi MP4 içine aktarılır); klibi olmayan şarkılarda hem canlı önizlemede hem de dışa aktarılan MP4 videoda **akıcı animasyonlu bulanık gradyan arka plan** üretilir.
- **İçerik Tercihleri, Arama Filtreleri ve Özel Video Kategorileri (`ContentFilter.kt`, `ContentPreferencesDialogs.kt`, `Innertube.kt`, `YoutubeVideos.kt`, `VideosScreen.kt`, `SearchScreen.kt`, `MainViewModel.kt`, `SettingsSheet.kt`)**:
  - `Ayarlar → İçerik Tercihleri` altına **Ülkeye Göre İçerik Tercihi** (`gl` bölge geçersiz kılma + `Accept-Language` uyumu), **Yasaklı Kelimeler / Sözcük Filtresi** ve **Aramalarda Yapay Zeka (AI) Filtresi** eklendi.
  - **Ara** sekmesine anlık **AI Gizle**, **Kelime Filtresi** ve **Ülke** hızlı filtre çipleri eklendi.
  - **Videolar** sekmesine **Kategori ekle** (`+`) özelliği eklendi; kullanıcı kendi kategorisini adlandırıp hazır konu listesinden veya kendi eklediği konulardan seçerek özel sekme oluşturabiliyor, düzenleyebiliyor ve silebiliyor.
- **Ayrı Müzik & Video MiniPlayer Hafızası (`TabMediaMemory.kt`, `MainActivity.kt`)**: **Videolar** sekmesine geçildiğinde alttaki MiniPlayer en son izlenen videoyu (kaldığı süreyle), **Ana Sayfa / Müzik** sekmelerine geçildiğinde ise en son dinlenen şarkıyı (kaldığı süreyle) ayrı ayrı korur; dokunulduğunda ilgili kuyruğu kaldığı saniyeden devam ettirir.

Durable context for coding agents. This file records decisions and failure
modes that are expensive to rediscover. It is not a changelog. Read
`AGENTS.md` for the repository map, commands, release workflow and
conventions.

## Product identity

- UpChord is an independent, community-driven third-party YouTube Music
  client. Not affiliated with Google, YouTube, Spotify, Discord or Telegram.
- GPLv3. Every dependency must be GPLv3-compatible.
- The repository directory may be named `UpChord`; the product, packages and
  Gradle root project are named `UpChord`.
- Release line at the time of writing: `2.0.x`, versionCode managed by CI
  (`44 + run number`).
- Platforms: Android phone, Android TV, Wear OS remote, web player, browser
  extension, Electron desktop.

## Decisions that must not be reopened casually

### Naming

- The user-added HTTP source protocol is always an **addon**, in code, UI and
  docs. Never "Eclipse". Do not rename it.
- UI must feel native on each platform; the web player deliberately replicates
  the Apple Music web player's layout and motion.

### Playback

- Media3/ExoPlayer is the Android player. Audio is progressive by default;
  HLS and DASH support exist because addons and Apple canvas artwork need them.
- FFmpeg decoding is added as the *last* audio renderer so a platform decoder
  wins wherever one exists. The Java half is vendored; `libffmpegJNI.so` is
  built from librempeg, the only FFmpeg line with an AC-4 decoder.
- Automix analysis is split: native DSP extracts features, ONNX models run in
  Kotlin. The ONNX assets stay in `app/src/main/assets` for desktop/release
  hosting but are excluded from the APK and downloaded on first use.
- Bit-perfect USB output is a userspace USB Audio Class path on libusb, not
  Android's mixer. Oboe is built with format/rate conversion compiled out: a
  stream that needs conversion is rejected, not silently converted.
- Watch as speaker is a receiver, like Cast. The phone keeps the queue and
  decides tracks; the watch plays what it is told.

### No project server

- Listen Together, the open-app presence ping and the Go party server under
  `backend/` were removed on 2026-12-13. The fork had no server of its own:
  release builds talked to upstream's party host, and the deploy workflow
  failed on every push for want of secrets. The apps now run without any
  UpChord-operated server. Bringing a server feature back means running and
  paying for that server first.
- Old party preference files stay excluded in `backup_rules.xml` and
  `data_extraction_rules.xml`, so a device upgraded from a party build never
  uploads its party secrets.

### Web

- No PWA, no service worker, no manifest install, for now.
- Vite + React 19 + TypeScript strict, React Router with lazy routes, Zustand
  for player/queue, TanStack Query for fetches, CSS Modules and Apple Music
  design tokens. No component library.
- Shaka Player handles YouTube SABR and DASH addon streams; a plain `<audio>`
  element handles progressive addon URLs. Both route through one Web Audio
  graph for volume, crossfade and EQ.
- The Kotlin implementation is the specification. Port behaviour faithfully
  before simplifying. Lines that look redundant have more than once been the
  actual fix.
- Probe real responses and save them under `web/fixtures/` before writing a
  parser. A lenient JSON parser turns a wrong envelope into an empty list.
- The extension exists because a page cannot do the required networking and
  sign-in work. Chromium uses direct `externally_connectable`; Firefox uses a
  content-script page relay.
- The dev extension id is pinned by `extension/dev-key/`. The site trusts
  `http://localhost:5173` exactly (`strictPort`).
- Desktop Electron reuses the extension's request handling through a browser
  shim; it needs no extension installed.

## Project memory index (from the web build brief)

These facts were established before the web port and remain reference points:

- Lyric clock dates readings by sample time.
- `am-lyrics` is the lyric benchmark.
- `lrc.red` is Bini's backend.
- vivi's YouTube client is InnerTubeX.
- Sources are user-added HTTP addons.
- Say "addon", never "Eclipse".
- UI must feel native.
- Coil inline `ImageRequest` restarts; the same lesson applies to React effects.

## Build and release memory

- `bitchordVersionCode` and `bitchordVersionName` live in the root
  `build.gradle.kts`, shared by phone and watch. The watch is installed and
  updated from the phone APK, so its version must move with the phone.
- `bitchordBetaSuffix` marks a sideloaded test build as a pre-release.
  `AppUpdateChecker.isNewer()` treats any `-suffix` as older than a clean
  release of the same number. Blank it before cutting a real release.
- Flavor `dev` uses `com.serdarkavri.upchord.dev` and can sit beside `prod`
  (`com.serdarkavri.upchord`). `benchmark` is the release build signed with the
  debug key under its own package.
- R8 is deliberately on for release: Compose runs measurably faster when
  optimized. Obfuscation is off; libraries reached by name are kept whole.
- R8 `8.13.23` is pinned in the root build. AGP 8.10.1's bundled R8
  miscompiles the very large `NowPlayingScreen` during debug dexing and ART
  rejects the class with a `VerifyError`. Release dexing was unaffected, which
  is why only dev crashed.
- NewPipeExtractor ships an `org.schabi.newpipe.extractor.utils.Utils` that
  collides with a patched project copy. Debug keeps dex separate and the
  project copy wins; release merges dex and D8 rejects the duplicate. The
  library jar is stripped by `stripNewPipeExtractorUtils`, and its transitive
  dependencies are declared manually.
- `settings.gradle.kts` includes Android modules only when an SDK is present.
  Do not make desktop configuration depend on Android.
- Local secrets: `local.properties` (`LASTFM_API_KEY`, `LASTFM_SECRET`,
  `ADDON_AUTH_SERVER`) and `keystore.properties`
  plus the keystore. CI supplies them as repository secrets.
- Addon auth on Android uses hardware key attestation. Desktop cannot, so it
  checks in at `POST /v1/attest-desktop` with a fresh P-256 key and receives a
  token whose `sl` claim is `desktop`. Addons that require the phone refuse it.

## Native memory

- Every shared library links with `-Wl,-z,max-page-size=16384` for Android 15+
  16 KB page kernels.
- The analyzer deliberately does not use `-ffast-math`; its log/mel-adjacent
  arithmetic is tuned against exact IEEE behaviour. The loop-mix renderer does
  use fast-math, where nothing depends on exact IEEE behaviour.
- DST is LGPL and kept as its own library (`upchord_dst`) so it can be
  rebuilt or swapped without touching the rest.
- `upchord_exclusive` exports JNI only through `bitperfect/exports.map`; Oboe
  is static and its symbols must not be exported.

## Known failure modes

- A watch build only pairs with a phone build of the same flavor *and* the same
  signing key. A local prod watch APK will not pair with a CI-signed prod
  phone; release watch APKs must come from CI.
- The web app's extension download/version check reads
  `app/public/downloads/extension.json`, written by the extension packaging
  step. Bump `web/extension/package.json` to publish an update.
- `app/src/main/assets/*.onnx` being present does not mean they ship in the
  APK. Packaging excludes `*.onnx` on purpose.
- Audio telemetry proves application-side state only. Do not present it as
  proof of physical hardware behaviour unless that behaviour was measured on
  the hardware.

## Repository hygiene

- No `Co-Authored-By` trailer and no "Generated with Claude Code" line in
  commits or PRs.
- Never commit keystores, `keystore.properties`, `local.properties`, API keys,
  APKs, AABs or build output.
- `.claude/` is local-only. `AGENTS.md` and the per-agent `*.md` files are
  tracked so work from GitHub has the same instructions.
- Keep comments that record measured failure modes; they are part of the
  project's engineering memory.

## UpChord rename (2.0)

- The application id changed from `com.music.bitchord` to
  `com.serdarkavri.upchord`; dev is `com.serdarkavri.upchord.dev` and TV is
  `com.serdarkavri.upchord.tv`. This is a new install, not an upgrade. Existing
  users must export a backup from the old build and import it.
- Kotlin packages, JNI symbols, ProGuard rules, Gradle version properties and
  the Wear OS protocol package moved with the id. A second pass renamed the
  internal names that are neither stored nor exchanged (native libraries, C++
  namespaces, string resource keys, Gradle properties). Preference file names,
  the `bitchord://` track URI scheme, the addon `bitchordAuth` field and proof
  context, Wear capability and Data Layer paths, hostnames and native copyright
  headers keep the old name on purpose; see `docs/UPCHORD_MIGRATION.md`.
- The release key is PKCS#12, alias `upchord`, and lives outside the repository.
  GitHub Actions reads it from `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`,
  `KEY_ALIAS` and `KEY_PASSWORD`. `app/build.gradle.kts` derives `storeType`
  from the file extension; a PKCS#12 file named `.jks` fails to load.
- Every push to `main` runs `.github/workflows/release-apk.yml`, which builds
  `assembleProdRelease` and publishes `UpChord-<version>.apk` with generated
  release notes. `versionCode` is `44 + run_number`; never reuse a tag for a
  different APK.

## Backup schema 2

- `Backup.BackupFile` now carries `playlists`, `offlinePlaylists` and `queue`.
  The three are nullable: `null` means the file predates schema 2 and the
  device's library is left alone. An empty list is a real empty library.
- Rows are copied whole through `BackupSong`, so playlist order, local file
  URIs and queue metadata survive. A dropped URI or tier would change what the
  row does when played.
- Importing a queue writes the `LastPlayed` restart snapshot only. It does not
  start playback; the next cold start restores it.
- Drive backup still carries settings and listening months. Library sync
  through Drive is not implemented yet.

## GitHub-first workflow (2026-12-13)

- Work is pushed to `serdarkavri/UpChord` and verified by GitHub Actions; the
  maintainer works without a local Android SDK. Release APKs come only from
  `release-apk.yml` on push to `main`. See `AGENTS.md` for the procedure.
- The repository is a fork of `kushagrasinghx/BitChord`. Upstream's donation
  links, badges and contact details were removed on 2026-12-13; the README
  Credits section, `MAINTAINERS.md`, the copyright headers and the developer
  credit in Settings keep the attribution GPLv3 and courtesy ask for.
- Automix models download from this repository's `automix-models-v1` release
  (`AutomixModels.kt`), not from upstream. That release is a pre-release never
  marked latest, because the update checker reads `releases/latest`.
  Publishing any release fires `desktop.yml`'s `release` trigger; cancel that
  run for a models release. New weights need a new tag and new sizes and
  hashes in `AutomixModels.kt`.
- As of this date the repository holds only the four release-signing secrets.
  `LASTFM_*`, `ADDON_AUTH_SERVER`, `BITCHORD_ADDON_AUTH_URL` and
  `DEBUG_KEYSTORE_BASE64` are unset, so CI release APKs ship without Last.fm
  keys or addon auth. Without a Last.fm key the app hides the Last.fm sign-in
  row; ListenBrainz scrobbling needs no app key (each user pastes a token),
  and Replay genres come from MusicBrainz, which needs none either.
- `feat/ymusic-features` branched before the UpChord rename. It uses
  `com.music.bitchord` packages, application id `com.upchord.app`, version
  1.10.1, and publishes pre-releases tagged `upchord-v1.10.1-<run>` from its own
  `android.yml`. It is a different app id from `main`'s
  `com.serdarkavri.upchord`; the two install side by side and do not update
  each other. It also adds lowercase `memory.md`/`agent.md`, which collide with
  `Memory.md` on case-insensitive filesystems (Android shared storage, Windows,
  macOS). Port its features onto `main` rather than merging it as is.

## Değişiklik günlüğü
- **2026-12-15 (Rust DSP canlı durumu & CI LocaleStringsTest düzeltmesi):** `RustDsp.logHeaderLine` ile native kütüphane (`libupchord_dsp.so`) ve efekt durumu `Uygulama günlüğünü kopyala` üst bilgisine eklendi, `Ayarlar › Ses` altına canlı `Rust DSP motoru` durum satırı eklendi ve tüm 19 dil kataloğundaki eksik string anahtarları tamamlanarak `Check` (`LocaleStringsTest`) testleri yeşile geçirildi.

Her değişiklik buraya, aynı PR içinde yazılır (kullanıcının isteği, 2026-12-14).
Kullanıcının haberi olmadan değişiklik yapılmaz.

### 2026-12-14
- PR #33: Dinamik Ada v4 (birleşti).
- PR #34: Dinamik Ada v5. Kapanınca orantılı kapsül, açılınca medya kartı.
  Kurulum ekranı uygulama temasında ve cam görünümlü. Videolar visionOS ile
  geliyor (Ayarlar > "Videoları visionOS ile yükle", varsayılan açık).
  Reddedilen video bağlantısı tekrar denenmiyor. PO-token 20 dk önbellekte.
  JioSaavn önbelleği eklendi. Sistem adası YouTube Music gibi medya oturumunu
  kullanıyor. Ada oynat/duraklat düğmesi gerçek oynatıcı durumunu gösteriyor.
  Expressive+ oynatıcıda "Şimdi Çalınıyor" başlığı, kalite çipi, söz kartı ve
  küçültülmüş düğmeler (commit 5af47408). Kullanıcı bu oynatıcı değişikliğini
  geri istedi.
- PR #35: Mesaj bildirimi sesi çalarken Duraklat/Başlat artık ters çalışmıyor
  (`setShowPlayButtonIfPlaybackIsSuppressed(false)`).
- PR #36: Ada açılıp kapanırken yapılan dokunuş artık müziği başlatıp
  durdurmuyor (düğmeler 450 ms sonra etkin).
- PR #37: Ada penceresi şekilleri (Hafif yuvarlak, Yumuşak köşe, Oval
  varsayılan, Kapsül). Ada temaları (Genel, Sade, Expressive, Liquid).
  errorpill.mp4 hataları: düz kenarlar, açılırken kayan ve kesilen içerik,
  taşan yaylanma, gerilen kapak arka planı, zayıf karartma.
### 2026-12-15
- PR (player-revert-audio-mode): Material 3 Expressive oynatıcı mt.jpg'deki
  eski haline döndü (5af47408 geri alındı: "Şimdi Çalınıyor" başlığı, kalite
  çipi, söz kartı ve küçük düğmeler kalktı).
- Aynı PR: Video sekmesindeki şarkılarda video kutusunun köşesinde "Ses moduna
  geç" düğmesi (nota simgesi). Dokununca video kalkar, videonun kapağı şarkı
  kapağı gibi görünür; kapağın köşesindeki "Videoya dön" (kamera simgesi)
  videoya geri döndürür. Sadece o video için, uygulama açık kaldığı sürece
  geçerli. Müzik sekmesindeki şarkılarda düğme yok.
- Dinamik Ada pencere kesilmesi ve hizalama düzeltmesi: `IslandHost` pencere
  boyutları `WRAP_CONTENT` yerine açık piksel boyutlarıyla güncelleniyor
  (Android `ViewRootImpl`'in `WRAP_CONTENT` pencereleri `320 dp` ile
  sınırlayıp açık kartın sol/sağ kenarlarını kesmesi ve açılırken yatay
  sıçrama yapması giderildi). Oval pencere iç boşluğu (`padX`) köşe eğrisine
  uyumlu hale getirildi ve açık kart içeriğinin açılma/kapanma ortasında
  kesilmeden belirmesi için solma eşiği geciktirildi.
- İlk kurulum ve uygulama içi tanıtım: Kurulum ekranındaki "Girişi atla"
  düğmesi kaldırıldı, Google ile giriş zorunlu oldu. Girişten sonra temel
  ayarların (tema, Material Expressive, Dinamik Ada, SponsorBlock, sessizliği
  atla) seçildiği kurulum adımı eklendi. Kurulum bitince canlı uygulama
  üzerinde 4 adımlı tanıtım (`InAppTourOverlay`) açılır; her adım 5 sn
  sürer ve kullanıcı beklemek istemezse 5 sn içinde (veya dilediği an)
  iptal edip normal kullanıma geçebilir.
- Genel uygulama günlüğü kopyalama: `Ayarlar › Diğer` bölümüne "Uygulama
  günlüğünü kopyala" (`copy_app_log`) satırı eklendi. `DebugLog` üzerine
  gizli bilgileri temizleyen sınırlı bellek tamponu, `TrackLog.forApp`
  üzerine de cihaz/sürüm bilgisiyle birlikte genel uygulama ve oynatma
  kayıtlarını tek metinde toplayan dışa aktarım eklendi.
- Sistem Dinamik Adası Canlı Güncelleme (Android 16+): `IslandLiveUpdate`
  Canlı Güncelleme (`setRequestPromotedOngoing`) gönderimi geri getirildi
  ve Sistem Adası altına `dynamicIslandLiveUpdate` anahtarı eklendi.
  Samsung cihazlarda Now Bar ile çift kart çıkmaması için varsayılan kapalı,
  Vivo OriginOS ve diğer Android 16+ cihazlarda sistem adasının çalışması
  için varsayılan açık olarak başlar.
- Rust ses DSP çekirdeği (`native/upchord_dsp`): `TruePeakLimiter`'ın 4x
  aşırı örneklemeli 16-tap windowed-sinc gerçek tepe (true-peak) hesabı
  Android telefonlar için Rust JNI (`libupchord_dsp.so`) ile hızlandırıldı.
  `RustDsp` köprüsü JVM testlerinde otomatik Kotlin yedeğine düşer;
  `release-apk.yml` derleme öncesinde Rust testlerini çalıştırıp
  `arm64-v8a`, `armeabi-v7a` ve `x86_64` için 16 KB sayfa hizalı `.so`
  üretir.
- Rust DSP Pro (`native/upchord_dsp` v0.2.0): `EqualizerProcessor`'ın
  trapezoidal SVF filtre döngüsü Rust JNI (`nativeEqSvfSubBlock`) çekirdeğine
  taşındı. Ayrıca `DspChain` içine `AudioEnhancerProcessor` eklendi:
  uyarlanabilir çift bantlı gürültü engelleme, DC engelleyici + 3 örnekli
  cızırtı/çıtırtı bastırıcı ve +12 dB'e kadar yumuşak dizli kompresör +
  analog `tanh` tavan korumalı Audio Booster (Ayarlar › Ses altında,
  kapalıyken bit-exact geçiş korunur).
- Rust Yapay Zeka Temiz & Tok Ses (`native/upchord_dsp` v0.3.0): `nnnoiseless` (saf Rust 48 kHz RNNoise GRU sinir ağı, BSD-3-Clause) `AudioEnhancerState` içine eklendi. Faz hizalı müzik-dostu gürültü engellemenin ardından 28 Hz alt-bas temizliği, 110 Hz harmonik tok bas güçlendirici, 280 Hz çamur temizliği, 3.2 kHz vokal netliği, 10.5 kHz hava parlaklığı ve yumuşak dizli kompresör uygular. Ayarlar › Ses altına `Yapay Zeka Temiz & Tok Ses` anahtarı ve günlük başlığına `ai=true/false` bilgisi eklendi.
- Dinamik Ada açılma/kapanma ve dokunma düzeltmesi: `islandHorizontalOffsets` ve `collapsedShiftX` ile kapalı kapsülün açılış anında yana sıçraması giderildi; alt kontrol butonları açılış yüksekliğiyle birlikte hareket edecek şekilde bağlanarak yarım kesilme düzeltildi; kapalı kapsül oranları Samsung Now Bar ile çakışmayacak şekilde daraltıldı (`CAPSULE_RATIO=3.05f`); Erişilebilirlik servisi kapalıyken durum çubuğunun hemen altına 8 dp dokunma alanı eklendi ve `IslandBackdrop` 1.24x ölçekle 16:9 kapak kenarlarındaki gri şeritler temizlendi.
- Rust Yapay Zekâ Şarkı Engelleyici (`native/upchord_dsp` v0.4.0 + `AiSongGuard`): `Ayarlar › Ses` altına `Yapay Zekâ Şarkı Engelleyici (Rust)` anahtarı eklendi. Açık olduğunda önce başlık/sanatçı/albüm metadatasındaki açık AI/Suno/Udio/RVC işaretlerini anında yakalar; etiket yoksa `AudioEnhancerProcessor` üzerinden sesi değiştirmeden (salt-okunur) saf Rust `AiTrackAnalyzer` çekirdeğine ilk ~5 sn PCM besleyerek mikro-dinamik düzlük, üst frekans vocoder kesimi ve stereo faz anomalisini puanlar. Eşiği aşan parçaları `PlaybackService` otomatik atlar ve ardışık atlama korumasıyla (en fazla 5) sonsuz döngüyü önler.
- Rust NFC Dokundur & Paylaş + Liquid Glass (`native/upchord_dsp` v0.5.0, `UpChordBeamService`, `UpChordBeamManager`, `LiquidGlassBeamOverlay`): İki UpChord telefonunun üst kenarları birbirine değdiğinde NFC HCE + ReaderMode üzerinden Rust `UCRD` CRC-32 ikili paketi aktarılır. YouTube Music parçaları kaldığı saniyeden anında açılır; yerel ses dosyaları ise tek kullanımlık jetonlu yerel Wi-Fi TCP akışıyla aktarılır. Gelen parça Android 13+ AGSL `RuntimeShader` Liquid Glass üst kenar dalga animasyonu ve titreşimle açılır.
- **NFC Derleme Düzeltmesi + AI Şarkı Engelleyici v2**: `UpChordBeam.kt` (`song.localUri` cross-module smart cast) ve `MainActivity.kt` (`c?.currentPosition ?: 0L`) Kotlin derleme hataları giderildi; `AiSongGuard` arama sonuçlarını (`MainViewModel`) filtreleyecek, YouTube video açıklamasındaki (`SongInfoRepository.fetchDescription`) `Suno`/`Udio`/`Yapay Zeka` beyanlarını yakalayacak, tek şarkılık kuyrukta oynatmayı duraklatacak ve Ayarlar'dan seçilebilir Hassas Rust ses eşiği (`rustAiBlockStrict`) sunacak şekilde güncellendi.
- **AI Şarkı Engelleyici Geri Dönme (Re-play) Düzeltmesi**: `PlaybackService.checkAiTrackGuard` engellenen AI parçayı sonraki şarkıya geçtikten sonra kuyruktan da çıkarır (`removeMediaItem`), `AiSongGuard` ise `lastSkippedId` kalıcı muafiyeti yerine oturum içi `blockedTracks` belleği ve 1.5 sn geçiş debounce'u kullanır; böylece Geri (`|<<`) tuşuyla veya Son Aramalar'dan tekrar açılsa bile AI engelleyici açıkken parça çalmaz.
- **Dinamik Ada Ön Plan Koruması + Sistem Adası Anahtarı**: UpChord ön plandayken (`DynamicIsland.inForeground` / `MainActivity.onResume`–`onPause`) şarkı açarken/değiştirirken Dinamik Ada'nın otomatik büyümesi (`IslandPill.kt`) kapatıldı; Ayarlar → Dinamik Ada içine Android 16+ cihazlarda telefonun kendi **Sistem Adası (Canlı Güncelleme)** özelliğini tek dokunuşla açıp kapatma anahtarı (`island_system_toggle`) eklendi.
- **Dinamik Ada Kapsüle Dönüş Süresi (Varsayılan 3 sn + Ayarlanabilir 1–10 sn)**: `IslandPill.kt` içindeki sabit 6 saniyelik `OPEN_MS` kaldırılarak `IslandConfig.autoCollapseSec` (varsayılan `3 sn`, `1–10 sn` arası) eklendi; hem `Dinamik Ada'yı özelleştir` ekranında sürgü (`SetupSlider`) hem de Ayarlar → Dinamik Ada içinde hızlı süre satırı olarak ayarlanabilir.
- **Sistem Adası Ekolayzır / Süre Seçeneği (`IslandLiveUpdate.kt`)**: OriginOS / Android 16+ sistem dinamik adasında kronometre (`02:48`) varsayılan olarak kapatılıp yerine ~1.1 sn ritimli ufak ekolayzır çubukları (`▂▆▄▇` vb.) eklendi; Ayarlar → Sistem Adası altındaki **Sistem adasında kalan süreyi göster** (`dynamicIslandLiveShowTimer`) seçeneğiyle istenirse süreye geri dönülebilir.
- **Ayarlar › Performans UI Hızlandırma Seçenekleri (`agslMeshShader`, `baselineProfileOptimization`, `limitHazeBlur`)**: Performans kategorisine 3 yeni seçenek eklendi: (1) Android 13+ tek geçişli AGSL `RuntimeShader` mesh arka planı (`PlayerPlatformUi.android.kt` + `MeshGradient.kt`), (2) genişletilmiş `baseline-prof.txt` + `androidx.profileinstaller:profileinstaller:1.4.1` (`:app` & `:tv`) ve canlı durumlu `BaselineProfileOptimizer`, (3) `HazePerformance.limitBlur` ile tüm `optimizedHazeEffect` ve `TopFadeBlur` yüzeylerinde örnekleme ölçeğini (`0.33f → 0.16f`) ve blur yarıçapını (`12 dp` tavan) sınırlayan Haze bütçesi. Tüm 20 dil kataloğu güncellendi.
- **Rust AI Şarkı & AI Cover Engelleyici v3 (`native/upchord_dsp` v0.6.0, `AiSongGuard`, `AiBlockStore`, sıfır sızıntılı arama filtresi)**: `AiTrackAnalyzer` saf Rust 1024-noktalı çift kanallı (Mid/Side) FFT motoruna yükseltildi; enstrümantal introyu atlayarak 40 sn'ye kadar vokal-aktif pencerelerde Mid-vs-Side üst frekans dikişi (cover seam), HiFi-GAN metalik tarak artefaktı ve formant akı katılığıyla AI Cover (`cover_score`) + tam üretim (`gen_score`) ayrı puanlanıyor. `SongInfoRepository.fetchAiSignals` YouTube gizli `keywords` etiketlerini ve resmi `Altered or synthetic content` beyanını okuyor. `AiBlockStore` engellenen şarkı ve tekrarlayan AI kanallarını kalıcı saklıyor; ana arama, canlı typeahead dropdown, arama önerileri, Videolar sekmesi, Spotify araması, Addon araması ve AutoPlay/Radyo tamamen filtreleniyor (şüpheli cover satırları arka planda derin doğrulamadan geçiriliyor). Ayarlar › Ses altına "Öğrenilen AI engellerini temizle" satırı ve `AiSongGuardTest` eklendi.
- **Rust AI Cover Yanlış Pozitif Kalibrasyonu (v3.1)**: Gerçek albüm kayıtlarında (`audio/opus @ 145 kbps`, ör. `Sen Allahın Bir Lütfusun — Ceren Sagu`, `score=62%`) tek bir uzun vokal notası yüzünden yaşanan yanlış pozitif giderildi: minimum vokal penceresi `40` (~0.42 sn) → `160` (~1.7 sn) + `active_hops >= 420` çıkarıldı, `comb`/`seam`/`flux` eşikleri stüdyo de-esser ve parlak kadın vokallere göre yeniden kalibre edildi, resmi albüm parçaları + `"Provided to YouTube"` etiketli resmi yayınlar için ayrı yüksek eşik eklendi, sezgisel Rust skorlarının diske kalıcı yazılması kapatıldı (eski `rust-*` kayıtları açılışta otomatik temizlenir) ve kullanıcının sezgisel olarak atlanan parçayı elle tekrar seçmesi oturum içi izin (override) sayılır.
- **Rust DSP v0.7.0 — 4 Yeni Modül + 6 Bağımsız Ayar (`spectrum.rs`, `resampler.rs`, `karaoke.rs`, `audiophile.rs`)**: Her biri Ayarlar › Ses altından bağımsız açılıp kapatılabilen 6 yeni Rust DSP özelliği eklendi: (1) `rustLiveSpectrum` — 1024-pt FFT 16-bant canlı spektrum + bas ritmi (`RustSpectrumFeed`, Dinamik Ada `IslandPill`, Android 16 Sistem Adası `IslandLiveUpdate` ve AGSL `MeshGradient` ritim nefesi), (2) `rustResampler` — NEON SIMD 128-tap polyphase Kaiser-sinc yeniden örnekleyici (`StreamingResampler`), (3) `rustKaraokeMode` — 75% bindirmeli STFT Karaoke/vokal azaltıcı (`<190 Hz` bas ve stereo eşlik korumalı), (4) `rustCrossfeed` (Bauer/Meier kulaklık crossfeed), `rustNightMode` (dinamik aralık sıkıştırıcı) ve `rustStudioReverb` (4-hatlı Householder FDN stereo yankı). Tüm 20 dil kataloğu güncellendi.

### 2026-12-16
- **Anında Güncelleme Denetimi + Ayarlar Altbilgi Markalaması**: `AppUpdateChecker` önbelleksiz (`Cache-Control: no-cache`, `User-Agent`) GitHub API isteğine ek olarak CGNAT/rate-limit durumlarında anında çalışan kotasız `github.com/serdarkavri/UpChord/releases/latest` 302 yönlendirme yedeği ve canlı `CheckState` akışı kazandı. `MainActivity` uygulama öne her geldiğinde (`onResume`, 2 dk bekleme) ve ön planda her 5 dakikada bir güncelleme tarıyor, sürüm bazlı (`lastPromptedUpdateVersion`) pencere açıyor. Ayarlar sonuna manuel "Güncellemeleri denetle" satırı ile yeni altbilgi (`UpChord <sürüm>`, `https://github.com/serdarkavri/UpChord/`, `https://t.me/upchordapp`) eklendi.
- **Sistem Dinamik Adası Tam Özelleştirme + UpChord Ada Kapak Seçeneği + Şarkı Bitince Otomatik Kapanma**: Android 16+ Sistem Dinamik Adası (`IslandLiveUpdate`) için tasarım stili (Sistem / Material 3 Expressive / UpChord / Sade), durum çubuğu göstergesi (Canlı Ekolayzır / Kalan Süre / Nota / Başlık), kontrol butonları (Tam / Oynat / Yok), albüm kapağı stili (Kapalı / Kare / Yuvarlak / UpChord Çerçeveli) ve renk seçimi (Sistem / Albüm Paleti / 8 Özel Renk) eklendi; UpChord Dinamik Adası'na albüm kapağı göster/gizle (`dynamicIslandShowArt`) anahtarı konuldu. `PlaybackService`, `IslandPlayer` ve `DynamicIsland` içinde `STATE_ENDED`/`STATE_IDLE` sonrası `playWhenReady=true` takılması giderilerek şarkı bitince her iki Dinamik Ada'nın da otomatik kapanması sağlandı. Tüm 20 dil kataloğu güncellendi.

## 2026-12-16 — Şarkı/Video Kart Paylaşımı, Sekmeleri Ayarla ve Video Söz Ses Kesilme Düzeltmesi
- **Apple / Spotify / Gradyan Şarkı & Video Paylaşım Kartı:** `TrackShareCard.kt` ve `AndroidTrackShareSheet.kt` eklendi. Şarkı ve video menüsündeki **Paylaş** eylemi artık doğrudan ham link yerine Gradyan / Apple / Spotify kart stilleri, Hikâye/Kart geçişi, UpChord logosu anahtarı, Galeriye Kaydet, Görsel Paylaş ve tek dokunuşla Bağlantıyı Paylaş seçeneklerini sunan paylaşım sayfasını açar (`MainActivity.kt`).
- **Ayarlar → Görünüm → Sekmeleri Ayarla:** `AppSettings.kt` içine `NavTab`, `navTabOrder` ve `navTabHidden` kalıcı ayarları eklendi. `SettingsSheet.kt` altında tüm sekmelerin yukarı/aşağı sıralanabildiği, `Ana sayfa` ve `Keşfet` sabit (kaldırılamaz) kalarak `Radyo`, `Kitaplık`, `Videolar` ve `Ara` sekmelerinin eklenip kaldırılabildiği alt sayfa oluşturuldu ve `MainActivity.kt` (`GlassNavBar` ve `FloatingBottomBar`) ile bağlandı.
- **Video Modunda Sözlere Tıklayınca Ses Kesilmesi Düzeltmesi:** `MusicVideoPlayer.kt` içindeki sessiz video `ExoPlayer` örneğine açıkça `setAudioAttributes(AudioAttributes.DEFAULT, false)` ve `setHandleAudioBecomingNoisy(false)` eklendi; `PlaybackService.kt` içindeki `SessionPlayer.seekTo` sırasında crossfade dışında `volume` değerinin sıfırda kalması engellendi ve `updateAudioEffectSession` yenilendi.

- **Rust AiLyrics (Çevrimdışı Whisper):** `native/upchord_dsp/src/whisper.rs` üzerinden saf Rust GGML Whisper çıkarım motoru (Tiny ~44 MB / Base ~82 MB indirilebilir modeller), `AiLyricsModels`, `AiLyricsEngine`, `AiLyricsCoordinator` ve Ayarlar > Görünüm > AiLyrics yönetim ekranı eklendi.
- **Rust Shazam (Şarkı Tanıma):** `native/upchord_dsp/src/shazam.rs` ile saf Rust FFT takımyıldızı parmak izi + `RustShazamEngine` (önbellek indeksleme + çevrimdışı Whisper söz arama yedeği) + `ShazamSheet` ve üst çubuk kısayolu eklendi.
- **Rust Shazam v5 Hızlı Şarkı Tanıma**: `shazam.rs` içine sıfır bağımlılıklı Shazam v5 akustik imza (2048-pt Hann FFT + 4 bant tepe noktası + CRC32/Base64) eklendi; `RustShazamEngine` 3.2 saniyede hızlı eşleşme ve YouTube Music çözümlemesi yapar, `UNPROCESSED`/`VOICE_RECOGNITION` mikrofon kaynağıyla müzik harmoniklerini korur.
- **NFC Gönder / Al ve Paylaş Kısayolu**: `UpChordBeam` içinde `CardEmulation.setPreferredService`, NFC-A + NFC-B `ReaderMode` ve `ON_RESUME`/`ON_PAUSE` yaşam döngüsü düzeltmeleri yapıldı; `NfcBeamSheet` (Gönder / Al sekmeleri), müzik paylaşım menüsüne "NFC ile Gönder" butonu ve üst çubuğa NFC kısayolu eklendi.

## v2.0.139 — Ses/Video Dili Seçimi, Arama Sıralama Motoru ve Güçlü YZ Altyazı Sistemi
- **Video ve Ses Dili Seçeneği (`Innertube.currentAudioLanguage`):** YouTube otomatik dublaj (Türkçe videoların İngilizce sesle açılması) sorununu çözmek için `AppSettings.preferredAudioLanguage` ve `Innertube.audioLanguageOverride` eklendi. `InnerTubeXResolver` ve `YoutubeVideos` bu tercihi `hl` / `Accept-Language` olarak gönderir. Hem Ayarlar > Dil menüsünden hem de video oynatıcı kalite çekmecesinden seçilebilir.
- **Kaybolan Kanal Düzeltmesi ve Gelişmiş Arama Motoru (`SearchRanking.kt`):** `VideosScreen.kt` içindeki genel YouTube video aramalarından müzik-odaklı `AiSongGuard` sonradan silme filtresi kaldırıldı (gerçek kanalların 1-2 saniye sonra kaybolması düzeltildi). Türkçe ve Latin karakter normalizasyonlu çok sinyalli `SearchRanking` algoritması hem video aramasına (`YoutubeVideos.kt`) hem genel aramaya (`YtMusicRepository.kt`) entegre edildi.
- **Güçlü Whisper YZ Modelleri ve Seçilen Dilde Video Altyazısı:** `AiLyricsModelVariant` içine `Small (Q5_1, 190 MB)` ve `Large-v3-Turbo (Q5_0, 574 MB)` modelleri eklendi. `AiLyricsEngine` maksimum süre sınırı 45 dakikaya çıkarıldı, dile göre ayrı önbellek (`${id}_${lang}.lrc`) ve `LyricsTranslation` çeviri boru hattı ile kullanıcının videoda seçtiği dilde senkronize altyazı üretimi eklendi.

## v2.0.141 — Sıfır CPU YouTube Altyazı Motoru ve Whisper CPU/Q5 Düzeltmesi
- **Sıfır CPU YouTube Altyazıları (`YouTubeCaptions.kt`):** YouTube videoları için `/youtubei/v1/player` `captionTracks` + `fmt=json3` + sunucu tarafı `&tlang=<dil>` çevirisi eklendi. Altyazılar artık 1 saniyeden kısa sürede ve %0 CPU ile doğrudan gelir.
- **Whisper CPU Tüketimi ve Kilitlenme Düzeltmesi (`whisper.rs` & `AiLyricsEngine.kt`):** `Tensor::row_f32` içinde `Q5_0`/`Q5_1` tensörlerinin her satırda tüm matrisi yeniden çözmesine (`O(N^2)`) yol açan hata O(1) satır çözmeye çevrildi, Whisper thread sınırı maksimum 2 çekirdeğe düşürüldü, `Small` modeli hızlı `ggml-small-q8_0.bin` (264 MB) sürümüne alındı ve arka plan thread önceliği + chunk arası 150ms soğuma eklendi.

## v2.0.142 — Geniş Ekran Video Boyutu Düzeltmesi ve Rust Whisper Hız/Doğruluk İyileştirmesi
- **Video Oynatma Boyutu (`NowPlayingScreen.kt`):** `VideoThumbnails.square` ayarının canlı oynatılan videoyu da kare albüm kapağı boyutuna kırpması kaldırıldı; videolar artık her zaman tam genişlikte doğal video en-boy oranıyla oynatılır.
- **Rust Whisper Doğruluk ve Gecikme İyileştirmesi (`whisper.rs` & `AiLyricsEngine.kt`):** 48 kHz -> 16 kHz örnekleme öncesine 7 kHz anti-aliasing alçak geçiren filtre, alan-ortalamalı decimation ve RMS ses seviyesi normalizasyonu eklendi (s/ş/ç/t ünsüz bozulmaları giderildi). İlk 30 saniye 15'er saniyelik daha hızlı pencerelerle işlenir, Whisper zaman damgalarına -250 ms senkron avansı uygulanır ve seçili ses dili (`preferredAudioLanguage`) Whisper'a dil ipucu olarak geçirilir.

## v2.0.143 — Video Üstü Canlı Sinema Altyazısı ve Güvenilir YouTube Altyazı Çıkarıcı
- **Video Üstü Altyazı Katmanı (`VideoSubtitleOverlay`):** `MusicVideoLayout.kt` ve `NowPlayingScreen.kt` içine `rememberLyricClock` (60 fps) ile senkronize sinema tipi altyazı katmanı eklendi; altyazılar artık hem dikey 16:9 video kartında hem yatay/tam ekran videoda doğrudan görüntünün alt ortasında canlı akar.
- **Güvenilir YouTube Altyazı Çekimi (`YouTubeCaptions.kt`):** İzleme sayfası (`youtube.com/watch`) `ytInitialPlayerResponse` içinden `captionTracks` çıkarma, XML timedtext yedeği ve okunaklı satır birleştirme (`coalesceSubtitleLines`) eklendi. `AiLyricsEngine.kt` eksik önbellekli 1 satırlık parçayı kalıcı önbelleğe yazmaktan korundu.
