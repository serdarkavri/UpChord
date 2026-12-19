(() => {
  'use strict';

  const REPO = 'serdarkavri/UpChord';
  const RELEASES_API = `https://api.github.com/repos/${REPO}/releases?per_page=15`;
  const CACHE_KEY = 'upchord_releases_cache_v1';
  const CACHE_TTL_MS = 10 * 60 * 1000;

  const SCREENSHOTS = [
    {
      src: './assets/screenshots/01-home.jpg',
      category: 'explore',
      tr: { tag: 'Ana Sayfa', title: 'Liquid Glass Ana Ekran', desc: 'Kişiselleştirilmiş öneriler, Replay ’26 kısayolu, kayan MiniPlayer ve cam efektli alt gezinme çubuğu.' },
      en: { tag: 'Home', title: 'Liquid Glass Home Feed', desc: 'Personalized picks, Replay ’26 pill, floating MiniPlayer, and frosted glass bottom navigation.' }
    },
    {
      src: './assets/screenshots/02-now-playing.jpg',
      category: 'player',
      tr: { tag: 'Oynatıcı', title: 'Şimdi Çalınıyor & Automix', desc: 'Canlı kodek/bitrate telemetrisi, Automix BPM/ölçü geçiş bilgisi ve tek dokunuşla senkron şarkı sözü.' },
      en: { tag: 'Now Playing', title: 'Now Playing & Automix', desc: 'Live codec/bitrate readout, Automix BPM & bar transition plan, and inline synced lyrics preview.' }
    },
    {
      src: './assets/screenshots/03-track-menu.jpg',
      category: 'player',
      tr: { tag: 'Kontroller', title: 'Gelişmiş Parça Menüsü', desc: 'Kaliteyi yükselt (Lossless), Videoya dönüştür, Radyo başlat, İndir ve önbellek kontrolü tek cam panelde.' },
      en: { tag: 'Controls', title: 'Rich Track Action Sheet', desc: 'Upgrade quality (Lossless), switch to video, start radio, download, and cache control in one glass sheet.' }
    },
    {
      src: './assets/screenshots/04-listen-room-create.jpg',
      category: 'social',
      tr: { tag: 'Ortak Dinleme', title: 'Şifreli Oda Oluştur', desc: 'Rust ChaCha20 + Schnorr ile uçtan uca şifreli, merkezi sunucusuz 5 kişilik canlı dinleme odası.' },
      en: { tag: 'Listen Room', title: 'Create Encrypted Room', desc: 'Serverless 5-listener sync room end-to-end encrypted with Rust ChaCha20 and BIP-340 Schnorr.' }
    },
    {
      src: './assets/screenshots/05-listen-room-join.jpg',
      category: 'social',
      tr: { tag: 'Odaya Katıl', title: 'Doğrulamalı Oda Kodu', desc: 'Çift sağlama basamaklı UC-XXXX-XXXX kodu ve yönetici doğrulamasıyla anında senkron katılım.' },
      en: { tag: 'Join Room', title: 'Verified Room Code Join', desc: 'Dual-checksum UC-XXXX-XXXX room codes with host verification before entering playback sync.' }
    },
    {
      src: './assets/screenshots/06-friends-dm.jpg',
      category: 'social',
      tr: { tag: 'Sosyal Katman', title: 'Arkadaşlar & Şifreli DM', desc: 'ECDH uçtan uca şifreli özel mesajlar, tek dokunuşlu oda davetleri ve pil dostu arka plan bildirimleri.' },
      en: { tag: 'Social Layer', title: 'Friends & Encrypted DMs', desc: 'ECDH end-to-end encrypted DMs, one-tap room invites, and battery-friendly background checks.' }
    },
    {
      src: './assets/screenshots/07-radio-mixes.jpg',
      category: 'explore',
      tr: { tag: 'Radyo', title: 'Kişiselleştirilmiş Miksler', desc: 'Supermix, Keşif, Yeni Çıkanlar ve Arşiv miksleriyle kesintisiz radyo akışı.' },
      en: { tag: 'Radio', title: 'Personalized Mixes', desc: 'Supermix, Discovery, New Releases, and Archive mixes in a clean vibrant grid.' }
    },
    {
      src: './assets/screenshots/08-library-stats.jpg',
      category: 'explore',
      tr: { tag: 'Kitaplık', title: 'İstatistikler & Yerel Müzik', desc: 'Dinleme dakikası kartları, Favoriler, İndirmeler, Kaydedilenler ve cihaz içi yerel müzik arşivi.' },
      en: { tag: 'Library', title: 'Listening Stats & Local Music', desc: 'Live listening minutes cards, Favorites, Downloads, Saved tracks, and local audio files.' }
    },
    {
      src: './assets/screenshots/09-videos.jpg',
      category: 'player',
      tr: { tag: 'Videolar', title: 'Videolar & Klip Sekmesi', desc: 'Trendler, Müzik, Oyun ve Haberler akışında sorunsuz ses/video geçişi ve arka planda oynatma.' },
      en: { tag: 'Videos', title: 'Music Videos & Clips', desc: 'Trending, Music, Gaming, and News video feeds with seamless audio/video switching.' }
    },
    {
      src: './assets/screenshots/10-replay-26.jpg',
      category: 'explore',
      tr: { tag: 'Replay ’26', title: 'Yıllık Müzik Özeti', desc: 'Yıl boyu dinleme alışkanlıklarınızı görselleştiren etkileşimli ve paylaşılabilir Replay ’26 hikayeleri.' },
      en: { tag: 'Replay ’26', title: 'Annual Music Recap', desc: 'Interactive, shareable Replay ’26 story cards celebrating your year in music.' }
    }
  ];

  const I18N = {
    tr: {
      doc_title: 'UpChord — Odyofil YouTube Music İstemcisi | Rust NEON DSP, USB DAC & AI',
      nav_screens: 'Ekranlar',
      nav_features: 'Özellikler',
      nav_audio: 'Ses Motoru',
      nav_releases: 'Sürümler',
      nav_faq: 'SSS',
      nav_download: 'APK İndir',
      hero_title_1: 'YouTube Music,',
      hero_title_2: 'Odyofil Standartlarında.',
      hero_sub: 'Rust ARM64 NEON Float32 DSP ses motoru, Bit-Perfect USB DAC çıkışı, cihaz içi Whisper AI şarkı sözü, Automix DJ geçişleri, sunucusuz uçtan uca şifreli Ortak Dinleme Odaları ve akıcı 120 Hz Liquid Glass arayüz. Tamamen açık kaynak, reklamsız ve gizlilik odaklı.',
      hero_cta_download: 'Son Sürümü İndir (APK)',
      hero_cta_github: 'GitHub Deposu',
      hero_cta_screens: 'Ekranları Gör',
      meta_gpl: 'GPL-3.0 Açık Kaynak',
      meta_noads: 'Sıfır Reklam & Telemetri',
      meta_langs: '20 Dil Desteği',
      stat_dsp: 'Rust ARM64 DSP Çekirdeği',
      stat_dac: 'USB DAC & DSD Çıkışı',
      stat_ai: 'Çevrimdışı Senkron Söz',
      stat_room: 'Sunucusuz Oda & DM',
      stat_ui: 'Dinamik Ada & AGSL Mesh',
      stat_multi: 'Telefon · TV · Wear · Auto',
      screens_eyebrow: 'Uygulama İçi Ekranlar',
      screens_title: 'Her Pikselde Liquid Glass Zarafeti',
      screens_desc: 'Kartları yana kaydırarak veya kategori seçerek gerçek UpChord ekranlarını inceleyin. Büyütmek için herhangi bir ekrana tıklayın.',
      filter_all: 'Tümü (10)',
      filter_player: 'Oynatıcı',
      filter_social: 'Oda & Sosyal',
      filter_explore: 'Keşif & Kitaplık',
      feat_eyebrow: 'Kapsamlı Özellik Analizi',
      feat_title: 'Sıradan Bir Müzik İstemcisinden Çok Daha Fazlası',
      feat_desc: 'UpChord, ses mühendisliği, yerel yapay zekâ ve merkeziyetsiz kriptografiyi tek bir 120 Hz Jetpack Compose arayüzünde birleştirir.',
      f1_title: 'Rust ARM64 NEON Float32 DSP Çekirdeği',
      f1_desc: 'Tamamen 32-bit kayan nokta hassasiyetli ses hattı; ARM64 NEON SIMD ile hızlandırılmış 10-bant parametrik SVF EQ, 4× aşırı örneklemeli True-Peak sınırlayıcı, 128+ tap Kaiser-pencereli Polyphase Resampler ve tahsisatsız xorshift32 TPDF Dithering içerir. Stüdyo Yankı, Crossfeed, Gece Modu, RNNoise Gürültü Azaltma ve Çıtırtı Giderme doğrudan yerel Rust kütüphanesinde çalışır.',
      f2_title: 'Bit-Perfect USB DAC, DSD & Çoklu Kaynak',
      f2_desc: 'Harici USB-C DAC bağlandığında Oboe ve libusb tabanlı doğrudan ses çıkışı Android\'in yeniden örnekleme mikserini baypas ederek bit-birebir aktarım sağlar. YouTube Music akışlarına ek olarak Lossless kaynak ikamesi, DSD/FFmpeg çözümleme, WebDAV, SMB ağ paylaşımları, yerel cihaz müzikleri ve Spotify kitaplık aktarımı tek çatıda birleşir.',
      f3_title: 'ONNX Automix & Çift Oynatıcı',
      f3_desc: 'İki bağımsız Media3/ExoPlayer motoru ile sıfır kesintili DJ geçişleri. İsteğe bağlı ONNX BeatTracker ve VocalTracker modelleri BPM, ölçü (bar) ve vokal bitişlerini analiz ederek şarkıları tam ritminde harmanlar.',
      f4_title: 'Cihaz İçi Whisper AI Söz & Paylaşım',
      f4_desc: 'Paralel söz yarışı (BetterLyrics, LrcLib, SimpMusic, KuGou) ve 48 parçalık LRU önbelleğe ek olarak; sözü bulunmayan şarkı ve videolarda NEON hızlandırmalı çevrimdışı Rust Whisper motoru VAD korumasıyla zaman damgalı söz üretir. Satır içi çeviri ve Apple/Spotify/Gradyan söz paylaşım kartları dahildir.',
      f5_title: 'Sunucusuz Ortak Dinleme Odası & DM',
      f5_desc: 'Merkezi sunucu veya hesap gerekmeden Rust k256 (BIP-340 Schnorr + ECDH) ve ChaCha20-HMAC ile uçtan uca şifreli, 5 kişiye kadar canlı senkron dinleme odaları (UC-XXXX-XXXX). Oda içi canlı sohbet, hızlı emoji tepkileri, 1\'e 1 şifreli DM, tek dokunuşlu oda daveti ve NFC Beam desteği sunar.',
      f6_title: 'Dinamik Ada, Dynamic+ & Sistem Adası',
      f6_desc: 'Sıfır-boyutlandırmalı çift katmanlı akıcı Dinamik Ada; 120 Hz çizim-fazında çalışan canlı Rust FFT dalga çubukları, Dynamic+ 5\'li kontrol kartı, Android 16 Live Update Sistem Adası ve Samsung Now Bar / OriginOS / HyperOS yerel ada modu sunar.',
      f7_title: 'Rust Müzik Tanıma (Shazam)',
      f7_desc: '2048-pt Hann akustik parmak izi, 80 Hz HPF ve AGC mikrofon ön işleme ile 14 saniyeye kadar çok aşamalı tarama yapar. Arka plan ön-plan servisi sayesinde Instagram/TikTok gibi diğer uygulamalardaki şarkıları kesintisiz tanır ve heads-up bildirimle açar.',
      f8_title: 'AI Song Guard, Replay ’26 & Çoklu Platform',
      f8_desc: 'Gerçek zamanlı spektral analizle yapay zekâ üretimi şarkıları tespit eden AI Song Guard, yıllık paylaşılabilir Replay ’26 hikaye kartları, Apple Music / Spotify Canvas video kapakları, Last.fm / ListenBrainz scrobbling, 20 dil ve Android TV / Wear OS / Auto desteği.',
      pipe_eyebrow: 'Teknik Mimari',
      pipe_title: 'Uçtan Uca Odyofil Sinyal Zinciri',
      pipe_desc: 'Her nota, akış çözümlemeden kulaklığınıza ulaşana kadar sıfır gereksiz tahsis ve donanım vektörleştirmesiyle işlenir.',
      p1_t: 'Çoklu Kaynak & Ön-Isıtma',
      p1_d: 'InnerTubeX, Lossless ikame, WebDAV/SMB ve yerel dosyalar; sıradaki parça ve sözü 4 sn içinde arka planda ön-ısıtılır.',
      p2_t: 'Media3 1.11 + Çift Oynatıcı',
      p2_d: 'Opus, FLAC, ALAC ve DSD/FFmpeg çözümleme; ONNX Automix ile BPM ve ölçü hizalı kesintisiz çapraz geçiş.',
      p3_t: 'Float32 + ARM64 NEON',
      p3_d: 'NEON 10-bant SVF EQ, 4× True-Peak sınırlayıcı, 128+ tap Polyphase Resampler ve gözlemciye duyarlı sıfır-iş FFT.',
      p4_t: 'TPDF Dither & USB DAC',
      p4_d: '16-bit sınırında tahsisatsız xorshift32 TPDF dithering veya harici DAC\'lara Oboe/libusb Bit-Perfect doğrudan çıkış.',
      p5_t: '120 Hz Liquid Glass UI',
      p5_d: 'AGSL dinamik mesh arka plan, çizim-fazında izole Dinamik Ada spektrumu ve Coil 3 bellek paylaşımı.',
      rel_eyebrow: 'Canlı GitHub Sürümleri',
      rel_title: 'Sürümler & Otomatik Değişiklik Günlüğü',
      rel_desc: 'GitHub Releases üzerinden gerçek zamanlı çekilir. Yeni bir güncelleme yayınlandığı anda indirme bağlantısı ve sürüm notları burada otomatik görünür.',
      rel_refresh: 'Yenile',
      rel_all_gh: 'Tüm Sürümler (GitHub)',
      rel_latest_badge: 'En Güncel Sürüm',
      rel_download_apk: 'Android APK İndir',
      rel_download_tv: 'Android TV APK',
      rel_view_gh: 'GitHub\'da Aç',
      rel_empty_notes: 'Bu sürüm için detaylı değişiklik günlüğü GitHub üzerinde yer almaktadır.',
      rel_error: 'GitHub API hız sınırına ulaşıldı. Sürümleri doğrudan GitHub Releases sayfasından görüntüleyebilirsiniz.',
      zoom_label: 'Büyüt',
      swipe_hint: 'Kaydır ↔',
      faq_eyebrow: 'Sıkça Sorulan Sorular',
      faq_title: 'Merak Edilenler',
      q1: 'UpChord ücretsiz ve açık kaynak mı?',
      a1: 'Evet. UpChord tamamen GPL-3.0 lisansıyla açık kaynak olarak geliştirilir; reklam, izleyici veya merkezi kullanıcı analitiği içermez.',
      q2: 'Güncellemeleri nasıl alırım?',
      a2: 'Uygulama içindeki dahili güncelleme denetleyicisi yeni sürümleri otomatik bildirir; ayrıca bu sayfadaki Sürümler bölümü GitHub Releases ile canlı senkron çalışır.',
      q3: 'Ortak Dinleme Odası için hesap veya sunucu gerekiyor mu?',
      a3: 'Hayır. UpChord hiçbir merkezi sunucu kullanmaz. Cihazınızda yerel üretilen kriptografik kimlikle (@kullanıcı#XXXX) Rust ChaCha20 + Schnorr + ECDH şifrelemesi üzerinden halka açık Nostr relay\'leri ile çalışır.',
      q4: 'Bit-Perfect USB DAC modu her telefonda çalışır mı?',
      a4: 'USB OTG destekleyen Android cihazlarda harici USB-C DAC/dongle bağlandığında Oboe/libusb yolu devreye girer ve Android mikserini atlayarak doğrudan örnekleme hızında çıkış verir.',
      q5: 'AI şarkı sözü üretimi internet gerektiriyor mu?',
      a5: 'Model bir kez indirildikten sonra tamamen çevrimdışı çalışır. Saf Rust ARM64 NEON Whisper motoru sesi cihazınızda analiz ederek zaman damgalı sözleri yerel önbelleğe kaydeder.',
      q6: 'Hangi platformlar destekleniyor?',
      a6: 'Android 9.0+ telefon ve tabletler ana hedeftir; buna ek olarak Android TV (özel TV APK), Wear OS medya kontrolü, Android Auto ve ortak kod tabanlı masaüstü/web istemcisi mevcuttur.',
      foot_issues: 'Sorun Bildir'
    },
    en: {
      doc_title: 'UpChord — Audiophile YouTube Music Client | Rust NEON DSP, USB DAC & AI',
      nav_screens: 'Screens',
      nav_features: 'Features',
      nav_audio: 'Audio Engine',
      nav_releases: 'Releases',
      nav_faq: 'FAQ',
      nav_download: 'Download APK',
      hero_title_1: 'YouTube Music,',
      hero_title_2: 'Engineered for Audiophiles.',
      hero_sub: 'Rust ARM64 NEON Float32 DSP engine, Bit-Perfect USB DAC output, on-device Whisper AI synced lyrics, Automix DJ transitions, serverless end-to-end encrypted Listen Rooms, and a fluid 120 Hz Liquid Glass interface. Fully open source, ad-free, and private.',
      hero_cta_download: 'Download Latest APK',
      hero_cta_github: 'GitHub Repository',
      hero_cta_screens: 'Explore Screens',
      meta_gpl: 'GPL-3.0 Open Source',
      meta_noads: 'Zero Ads & Telemetry',
      meta_langs: '20 Languages',
      stat_dsp: 'Rust ARM64 DSP Core',
      stat_dac: 'USB DAC & DSD Output',
      stat_ai: 'Offline Synced Lyrics',
      stat_room: 'Serverless Rooms & DMs',
      stat_ui: 'Dynamic Island & AGSL',
      stat_multi: 'Phone · TV · Wear · Auto',
      screens_eyebrow: 'In-App Experience',
      screens_title: 'Liquid Glass Craft in Every Pixel',
      screens_desc: 'Swipe through real UpChord screens or filter by category. Click any card to inspect full-size.',
      filter_all: 'All (10)',
      filter_player: 'Player',
      filter_social: 'Rooms & Social',
      filter_explore: 'Discover & Library',
      feat_eyebrow: 'Complete Feature Architecture',
      feat_title: 'Far Beyond a Standard Music Client',
      feat_desc: 'UpChord unites audiophile signal processing, local AI inference, and decentralized cryptography inside a 120 Hz Jetpack Compose app.',
      f1_title: 'Rust ARM64 NEON Float32 DSP Core',
      f1_desc: 'Full 32-bit floating-point pipeline featuring ARM64 NEON-vectorized 10-band parametric SVF EQ, 4× oversampled True-Peak limiter, 128+ tap Kaiser Polyphase Resampler, and zero-alloc xorshift32 TPDF dithering. Studio Reverb, Crossfeed, Night Mode, RNNoise denoising, and De-Crackle all run natively in Rust.',
      f2_title: 'Bit-Perfect USB DAC, DSD & Multi-Source',
      f2_desc: 'Direct Oboe/libusb USB-C DAC output bypasses the Android audio mixer for true bit-exact playback. Alongside YouTube Music, enjoy Lossless source substitution, DSD/FFmpeg decoding, WebDAV, SMB network shares, local files, and Spotify library import.',
      f3_title: 'ONNX Automix & Dual-Player Crossfade',
      f3_desc: 'Two independent Media3/ExoPlayer engines deliver seamless DJ transitions. Optional ONNX BeatTracker and VocalTracker models align BPM, musical bars, and vocal tails automatically.',
      f4_title: 'On-Device Whisper AI Lyrics & Sharing',
      f4_desc: 'Parallel multi-provider lyrics racing (BetterLyrics, LrcLib, SimpMusic, KuGou) plus a 48-track LRU cache. When no lyrics exist, the ARM64 NEON Rust Whisper engine generates synced lyrics offline with VAD silence skipping, inline translation, and Apple/Spotify/Gradient share cards.',
      f5_title: 'Serverless Listen Rooms & Encrypted DMs',
      f5_desc: 'Host up to 5-listener live synced rooms (UC-XXXX-XXXX) without any central server using Rust k256 (BIP-340 Schnorr + ECDH) and ChaCha20-HMAC over Nostr relays. Includes live room chat, quick reactions, 1-to-1 encrypted DMs, one-tap invites, and NFC Beam.',
      f6_title: 'Dynamic Island, Dynamic+ & System Island',
      f6_desc: 'Zero-resize dual-layer Dynamic Island with 120 Hz draw-phase Rust FFT spectrum bars, Dynamic+ 5-button control card, Android 16 Live Update System Island, and native OEM compatibility (Samsung Now Bar, OriginOS, HyperOS).',
      f7_title: 'Rust Acoustic Recognition (Shazam)',
      f7_desc: '2048-pt Hann acoustic fingerprinting with 80 Hz HPF and AGC microphone preprocessing, multi-stage 14s scanning, Whisper fallback, and a background foreground service to identify songs playing in Instagram or TikTok.',
      f8_title: 'AI Song Guard, Replay ’26 & Multi-Platform',
      f8_desc: 'Real-time spectral AI Song Guard detection, shareable Replay ’26 annual recap stories, Apple Music & Spotify Canvas loops, Last.fm / ListenBrainz scrobbling, 20 languages, and Android TV / Wear OS / Auto support.',
      pipe_eyebrow: 'Technical Architecture',
      pipe_title: 'End-to-End Audiophile Signal Chain',
      pipe_desc: 'Every sample is engineered for zero-allocation throughput and hardware SIMD efficiency from stream resolution to your headphones.',
      p1_t: 'Multi-Source & Pre-Warm',
      p1_d: 'InnerTubeX, Lossless substitution, WebDAV/SMB, and local audio; next track & lyrics pre-warm in 4 seconds.',
      p2_t: 'Media3 1.11 + Dual Engine',
      p2_d: 'Opus, FLAC, ALAC, and DSD/FFmpeg decoding with ONNX Automix BPM and bar-aligned crossfading.',
      p3_t: 'Float32 + ARM64 NEON',
      p3_d: 'NEON 10-band SVF EQ, 4× True-Peak limiter, 128+ tap Polyphase Resampler, and observer-gated zero-work FFT.',
      p4_t: 'TPDF Dither & USB DAC',
      p4_d: 'Zero-alloc xorshift32 TPDF dithering at 16-bit output or direct Oboe/libusb Bit-Perfect USB DAC passthrough.',
      p5_t: '120 Hz Liquid Glass UI',
      p5_d: 'AGSL dynamic mesh backdrop, draw-phase isolated Dynamic Island spectrum, and Coil 3 decode reuse.',
      rel_eyebrow: 'Live GitHub Releases',
      rel_title: 'Releases & Automatic Changelog',
      rel_desc: 'Fetched live from GitHub Releases. Whenever a new update ships, its direct APK download link and release notes appear here automatically.',
      rel_refresh: 'Refresh',
      rel_all_gh: 'All Releases (GitHub)',
      rel_latest_badge: 'Latest Release',
      rel_download_apk: 'Download Android APK',
      rel_download_tv: 'Android TV APK',
      rel_view_gh: 'View on GitHub',
      rel_empty_notes: 'Detailed release notes for this version are available on GitHub.',
      rel_error: 'GitHub API rate limit reached. You can view and download all releases directly on GitHub.',
      zoom_label: 'Zoom',
      swipe_hint: 'Swipe ↔',
      faq_eyebrow: 'Frequently Asked Questions',
      faq_title: 'Good to Know',
      q1: 'Is UpChord free and open source?',
      a1: 'Yes. UpChord is licensed under GPL-3.0 with zero ads, zero trackers, and zero central user telemetry.',
      q2: 'How do updates work?',
      a2: 'The built-in in-app updater notifies you automatically, and this page syncs live with GitHub Releases for instant APK downloads and changelogs.',
      q3: 'Do Listen Rooms or DMs require a central server?',
      a3: 'No. UpChord uses local cryptographic identities (@handle#XXXX) with Rust ChaCha20 + Schnorr + ECDH end-to-end encryption over public Nostr relays.',
      q4: 'Does Bit-Perfect USB DAC work on any Android phone?',
      a4: 'On Android devices supporting USB OTG, plugging in a USB-C DAC/dongle enables the direct Oboe/libusb path, bypassing Android\'s resampler.',
      q5: 'Does AI lyrics generation work offline?',
      a5: 'Yes. Once the optional Whisper GGML model is downloaded, the ARM64 NEON Rust engine transcribes synced lyrics completely on-device without internet.',
      q6: 'Which platforms are supported?',
      a6: 'Android 9.0+ phones and tablets are the primary target, alongside dedicated Android TV APKs, Wear OS controls, Android Auto, and a shared desktop/web client.',
      foot_issues: 'Report Issue'
    }
  };

  let currentLang = new URLSearchParams(location.search).get('lang') === 'en'
    ? 'en'
    : (localStorage.getItem('upchord_lang') || 'tr');
  let currentFilter = 'all';
  let visibleIndices = SCREENSHOTS.map((_, i) => i);
  let lightboxPos = 0;
  let cachedReleases = null;

  function t(key) {
    return (I18N[currentLang] && I18N[currentLang][key]) || I18N.tr[key] || key;
  }

  function applyLanguage(lang) {
    currentLang = lang === 'en' ? 'en' : 'tr';
    localStorage.setItem('upchord_lang', currentLang);
    document.documentElement.lang = currentLang;
    document.title = t('doc_title');
    document.querySelectorAll('.lang-btn').forEach(btn => {
      btn.classList.toggle('active', btn.dataset.lang === currentLang);
    });
    document.querySelectorAll('[data-i18n]').forEach(el => {
      const val = t(el.dataset.i18n);
      if (val) el.textContent = val;
    });
    renderScreenshots();
    if (cachedReleases) renderReleases(cachedReleases);
  }

  /* ========================================================================
     Instagram-Post Style Swipeable Screenshot Carousel & Lightbox
     ======================================================================== */
  const track = document.getElementById('carouselTrack');
  const dotsWrap = document.getElementById('carouselDots');
  const thumbsWrap = document.getElementById('igThumbs');
  const igCounter = document.getElementById('igCounter');
  const igActiveTag = document.getElementById('igActiveTag');
  const igActiveTitle = document.getElementById('igActiveTitle');
  const igActiveDesc = document.getElementById('igActiveDesc');
  const prevBtn = document.getElementById('prevSlide');
  const nextBtn = document.getElementById('nextSlide');
  let activeSlide = 0;

  function renderScreenshots() {
    if (!track || !dotsWrap) return;
    track.innerHTML = '';
    dotsWrap.innerHTML = '';
    if (thumbsWrap) thumbsWrap.innerHTML = '';
    visibleIndices = [];

    SCREENSHOTS.forEach((shot, idx) => {
      if (currentFilter !== 'all' && shot.category !== currentFilter) return;
      const vIdx = visibleIndices.length;
      visibleIndices.push(idx);
      const copy = shot[currentLang];

      const slide = document.createElement('div');
      slide.className = 'ig-slide';
      slide.innerHTML = `
        <div class="ig-phone-frame" data-vidx="${vIdx}" role="button" tabindex="0" aria-label="${escapeHtml(copy.title)}">
          <img src="${shot.src}" alt="${escapeHtml(copy.title)}" width="498" height="1080" loading="${vIdx < 2 ? 'eager' : 'lazy'}">
        </div>
      `;
      track.appendChild(slide);

      const dot = document.createElement('button');
      dot.type = 'button';
      dot.className = 'carousel-dot' + (vIdx === 0 ? ' active' : '');
      dot.setAttribute('aria-label', copy.title);
      dot.addEventListener('click', () => scrollToSlide(vIdx));
      dotsWrap.appendChild(dot);

      if (thumbsWrap) {
        const th = document.createElement('button');
        th.type = 'button';
        th.className = 'ig-thumb' + (vIdx === 0 ? ' active' : '');
        th.setAttribute('aria-label', copy.title);
        th.innerHTML = `<img src="${shot.src}" alt="" loading="lazy">`;
        th.addEventListener('click', () => scrollToSlide(vIdx));
        thumbsWrap.appendChild(th);
      }
    });

    activeSlide = 0;
    track.scrollLeft = 0;
    syncActiveSlideUI(0);
  }

  function scrollToSlide(vIdx) {
    if (!track || !visibleIndices.length) return;
    const clamped = Math.max(0, Math.min(visibleIndices.length - 1, vIdx));
    track.scrollTo({ left: clamped * track.clientWidth, behavior: 'smooth' });
    syncActiveSlideUI(clamped);
  }

  function syncActiveSlideUI(idx) {
    if (!visibleIndices.length) return;
    activeSlide = Math.max(0, Math.min(visibleIndices.length - 1, idx));
    const shot = SCREENSHOTS[visibleIndices[activeSlide]];
    const copy = shot[currentLang];

    if (igCounter) igCounter.textContent = `${activeSlide + 1} / ${visibleIndices.length}`;
    if (igActiveTag) igActiveTag.textContent = copy.tag;
    if (igActiveTitle) igActiveTitle.textContent = copy.title;
    if (igActiveDesc) igActiveDesc.textContent = copy.desc;

    dotsWrap?.querySelectorAll('.carousel-dot').forEach((d, i) => {
      d.classList.toggle('active', i === activeSlide);
    });
    thumbsWrap?.querySelectorAll('.ig-thumb').forEach((th, i) => {
      th.classList.toggle('active', i === activeSlide);
    });
    prevBtn?.classList.toggle('disabled', activeSlide === 0);
    nextBtn?.classList.toggle('disabled', activeSlide >= visibleIndices.length - 1);
  }

  function updateFromScroll() {
    if (!track || track.clientWidth <= 0) return;
    const idx = Math.round(track.scrollLeft / track.clientWidth);
    if (idx !== activeSlide) syncActiveSlideUI(idx);
  }

  // Smooth mouse drag-to-swipe on desktop + native touch swipe on mobile
  let isDragging = false;
  let dragStartX = 0;
  let dragStartScroll = 0;
  let dragMoved = false;

  if (track) {
    track.addEventListener('scroll', () => requestAnimationFrame(updateFromScroll), { passive: true });
    track.addEventListener('mousedown', e => {
      isDragging = true;
      dragMoved = false;
      dragStartX = e.pageX;
      dragStartScroll = track.scrollLeft;
      track.classList.add('dragging');
    });
    window.addEventListener('mousemove', e => {
      if (!isDragging) return;
      const dx = e.pageX - dragStartX;
      if (Math.abs(dx) > 6) dragMoved = true;
      track.scrollLeft = dragStartScroll - dx;
    });
    window.addEventListener('mouseup', () => {
      if (!isDragging) return;
      isDragging = false;
      track.classList.remove('dragging');
      const dx = track.scrollLeft - dragStartScroll;
      if (Math.abs(dx) > 40) {
        scrollToSlide(activeSlide + (dx > 0 ? 1 : -1));
      } else {
        scrollToSlide(activeSlide);
      }
    });
    track.addEventListener('click', e => {
      if (dragMoved) return;
      const frame = e.target.closest('.ig-phone-frame');
      if (frame) openLightbox(Number(frame.dataset.vidx));
    });
    track.addEventListener('keydown', e => {
      if (e.key === 'ArrowRight') scrollToSlide(activeSlide + 1);
      if (e.key === 'ArrowLeft') scrollToSlide(activeSlide - 1);
      if (e.key === 'Enter' && e.target.classList.contains('ig-phone-frame')) {
        openLightbox(Number(e.target.dataset.vidx));
      }
    });
    window.addEventListener('resize', () => {
      if (track.clientWidth > 0) {
        track.scrollLeft = activeSlide * track.clientWidth;
      }
    });
  }

  prevBtn?.addEventListener('click', () => scrollToSlide(activeSlide - 1));
  nextBtn?.addEventListener('click', () => scrollToSlide(activeSlide + 1));
  document.getElementById('igZoomBtn')?.addEventListener('click', () => openLightbox(activeSlide));

  document.querySelectorAll('.filter-pill').forEach(btn => {
    btn.addEventListener('click', () => {
      currentFilter = btn.dataset.filter || 'all';
      document.querySelectorAll('.filter-pill').forEach(p => p.classList.toggle('active', p === btn));
      renderScreenshots();
    });
  });

  // Lightbox
  const lightbox = document.getElementById('lightbox');
  const lbImg = document.getElementById('lbImg');
  const lbTitle = document.getElementById('lbTitle');
  const lbDesc = document.getElementById('lbDesc');

  function openLightbox(vIdx) {
    if (!visibleIndices.length) return;
    lightboxPos = ((vIdx % visibleIndices.length) + visibleIndices.length) % visibleIndices.length;
    const shot = SCREENSHOTS[visibleIndices[lightboxPos]];
    const copy = shot[currentLang];
    lbImg.src = shot.src;
    lbImg.alt = copy.title;
    lbTitle.textContent = copy.title;
    lbDesc.textContent = copy.desc;
    lightbox.classList.add('open');
    document.body.style.overflow = 'hidden';
  }

  function closeLightbox() {
    lightbox.classList.remove('open');
    document.body.style.overflow = '';
  }

  document.getElementById('lbClose')?.addEventListener('click', closeLightbox);
  document.getElementById('lbPrev')?.addEventListener('click', () => openLightbox(lightboxPos - 1));
  document.getElementById('lbNext')?.addEventListener('click', () => openLightbox(lightboxPos + 1));
  lightbox?.addEventListener('click', e => {
    if (e.target === lightbox) closeLightbox();
  });
  window.addEventListener('keydown', e => {
    if (!lightbox?.classList.contains('open')) return;
    if (e.key === 'Escape') closeLightbox();
    if (e.key === 'ArrowLeft') openLightbox(lightboxPos - 1);
    if (e.key === 'ArrowRight') openLightbox(lightboxPos + 1);
  });

  /* ========================================================================
     Live GitHub Releases & Automatic Changelog
     ======================================================================== */
  function escapeHtml(str) {
    return String(str ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function formatBytes(bytes) {
    if (!bytes || bytes <= 0) return '';
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }

  function formatDate(iso) {
    if (!iso) return '';
    try {
      return new Intl.DateTimeFormat(currentLang === 'en' ? 'en-US' : 'tr-TR', {
        year: 'numeric',
        month: 'short',
        day: 'numeric'
      }).format(new Date(iso));
    } catch {
      return iso.slice(0, 10);
    }
  }

  function renderMarkdown(md) {
    if (!md || !md.trim()) return `<p>${escapeHtml(t('rel_empty_notes'))}</p>`;
    const lines = md.replace(/\r\n/g, '\n').split('\n');
    let html = '';
    let inList = false;

    const inline = s => escapeHtml(s)
      .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');

    for (const raw of lines) {
      const line = raw.trim();
      if (!line) {
        if (inList) { html += '</ul>'; inList = false; }
        continue;
      }
      if (/^#{1,3}\s+/.test(line)) {
        if (inList) { html += '</ul>'; inList = false; }
        html += `<h4>${inline(line.replace(/^#{1,3}\s+/, ''))}</h4>`;
      } else if (/^[-*]\s+/.test(line)) {
        if (!inList) { html += '<ul>'; inList = true; }
        html += `<li>${inline(line.replace(/^[-*]\s+/, ''))}</li>`;
      } else {
        if (inList) { html += '</ul>'; inList = false; }
        html += `<p>${inline(line)}</p>`;
      }
    }
    if (inList) html += '</ul>';
    return html;
  }

  function pickApks(assets) {
    const apks = (assets || []).filter(a => /\.apk$/i.test(a.name));
    const tvApk = apks.find(a => /tv/i.test(a.name));
    const phoneApk = apks.find(a => !/tv/i.test(a.name)) || apks[0] || null;
    return { phoneApk, tvApk };
  }

  function renderReleases(releases) {
    cachedReleases = releases;
    const latestEl = document.getElementById('latestReleaseContainer');
    const listEl = document.getElementById('changelogList');
    if (!latestEl || !listEl) return;

    const valid = (releases || []).filter(r => !r.draft && !r.prerelease);
    if (!valid.length) {
      latestEl.innerHTML = `<div class="release-hero"><p>${escapeHtml(t('rel_error'))}</p></div>`;
      listEl.innerHTML = '';
      return;
    }

    const latest = valid[0];
    const { phoneApk, tvApk } = pickApks(latest.assets);
    const primaryUrl = phoneApk ? phoneApk.browser_download_url : latest.html_url;

    // Update Hero & Navbar CTAs dynamically
    const badge = document.getElementById('heroVersionBadge');
    if (badge) {
      badge.textContent = currentLang === 'en'
        ? `${latest.tag_name} Live · Android + TV + Wear`
        : `${latest.tag_name} Yayında · Android + TV + Wear`;
    }
    const navBtn = document.getElementById('navDownloadBtn');
    const heroBtn = document.getElementById('heroDownloadBtn');
    const heroLbl = document.getElementById('heroDownloadLabel');
    const heroSize = document.getElementById('heroApkSize');
    if (navBtn) navBtn.href = primaryUrl;
    if (heroBtn) heroBtn.href = primaryUrl;
    if (heroLbl) {
      heroLbl.textContent = currentLang === 'en'
        ? `Download ${latest.tag_name} (APK)`
        : `${latest.tag_name} İndir (APK)`;
    }
    if (heroSize && phoneApk) {
      heroSize.textContent = `✓ APK · ${formatBytes(phoneApk.size)}`;
    }

    latestEl.innerHTML = `
      <div class="release-hero">
        <div class="release-top">
          <div>
            <div class="release-tag-row">
              <span class="release-badge">● ${escapeHtml(t('rel_latest_badge'))}</span>
              <span class="release-tag">${escapeHtml(latest.tag_name)}</span>
              <span class="release-date">${escapeHtml(formatDate(latest.published_at))}</span>
            </div>
            ${latest.name && latest.name !== latest.tag_name ? `<h3 style="margin:4px 0 0;font-size:1.12rem">${escapeHtml(latest.name)}</h3>` : ''}
          </div>
          <div class="release-assets">
            <a href="${escapeHtml(primaryUrl)}" class="btn btn-primary" rel="noopener">
              ${escapeHtml(t('rel_download_apk'))}${phoneApk ? ` (${escapeHtml(formatBytes(phoneApk.size))})` : ''} ↓
            </a>
            ${tvApk ? `<a href="${escapeHtml(tvApk.browser_download_url)}" class="btn btn-glass" rel="noopener">${escapeHtml(t('rel_download_tv'))} (${escapeHtml(formatBytes(tvApk.size))}) ↓</a>` : ''}
            <a href="${escapeHtml(latest.html_url)}" target="_blank" rel="noopener" class="btn btn-glass">${escapeHtml(t('rel_view_gh'))} ↗</a>
          </div>
        </div>
        <div class="release-body">${renderMarkdown(latest.body)}</div>
      </div>
    `;

    listEl.innerHTML = '';
    valid.slice(1, 10).forEach((rel, idx) => {
      const { phoneApk: rApk } = pickApks(rel.assets);
      const item = document.createElement('article');
      item.className = 'changelog-item' + (idx === 0 ? ' open' : '');
      item.innerHTML = `
        <button type="button" class="changelog-summary" aria-expanded="${idx === 0 ? 'true' : 'false'}">
          <div class="changelog-meta">
            <span class="changelog-version">${escapeHtml(rel.tag_name)}</span>
            <span>${escapeHtml(rel.name && rel.name !== rel.tag_name ? rel.name : formatDate(rel.published_at))}</span>
            <span class="release-date">${escapeHtml(formatDate(rel.published_at))}</span>
          </div>
          <span class="changelog-chevron">▾</span>
        </button>
        <div class="changelog-content">
          <div class="release-body" style="border-top:none;margin-top:0;padding-top:14px">
            ${renderMarkdown(rel.body)}
          </div>
          <div class="release-assets" style="margin-top:10px">
            ${rApk ? `<a href="${escapeHtml(rApk.browser_download_url)}" class="btn btn-glass" rel="noopener">${escapeHtml(t('rel_download_apk'))} (${escapeHtml(formatBytes(rApk.size))}) ↓</a>` : ''}
            <a href="${escapeHtml(rel.html_url)}" target="_blank" rel="noopener" class="btn btn-glass">${escapeHtml(t('rel_view_gh'))} ↗</a>
          </div>
        </div>
      `;
      const btn = item.querySelector('.changelog-summary');
      btn.addEventListener('click', () => {
        const open = item.classList.toggle('open');
        btn.setAttribute('aria-expanded', String(open));
      });
      listEl.appendChild(item);
    });
  }

  async function loadReleases(force = false) {
    if (!force) {
      try {
        const raw = localStorage.getItem(CACHE_KEY);
        if (raw) {
          const parsed = JSON.parse(raw);
          if (Date.now() - parsed.ts < CACHE_TTL_MS && Array.isArray(parsed.data)) {
            renderReleases(parsed.data);
            return;
          }
        }
      } catch { /* ignore storage errors */ }
    }

    try {
      const res = await fetch(RELEASES_API, {
        headers: { Accept: 'application/vnd.github+json' }
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      try {
        localStorage.setItem(CACHE_KEY, JSON.stringify({ ts: Date.now(), data }));
      } catch { /* ignore quota */ }
      renderReleases(data);
    } catch {
      const latestEl = document.getElementById('latestReleaseContainer');
      if (latestEl && !cachedReleases) {
        latestEl.innerHTML = `
          <div class="release-hero">
            <p style="margin:0 0 14px">${escapeHtml(t('rel_error'))}</p>
            <a href="https://github.com/${REPO}/releases" target="_blank" rel="noopener" class="btn btn-primary">${escapeHtml(t('rel_all_gh'))} ↗</a>
          </div>
        `;
      }
    }
  }

  /* ========================================================================
     Navigation, Language, Reveal Animations & Init
     ======================================================================== */
  document.querySelectorAll('.lang-btn').forEach(btn => {
    btn.addEventListener('click', () => applyLanguage(btn.dataset.lang));
  });

  const menuBtn = document.getElementById('menuBtn');
  const navLinks = document.getElementById('navLinks');
  menuBtn?.addEventListener('click', () => navLinks?.classList.toggle('open'));
  navLinks?.querySelectorAll('a').forEach(a => {
    a.addEventListener('click', () => navLinks.classList.remove('open'));
  });

  document.getElementById('refreshReleasesBtn')?.addEventListener('click', () => loadReleases(true));

  const observer = new IntersectionObserver(
    entries => {
      entries.forEach(entry => {
        if (entry.isIntersecting) {
          entry.target.classList.add('visible');
          observer.unobserve(entry.target);
        }
      });
    },
    { threshold: 0.08 }
  );
  document.querySelectorAll('.reveal').forEach(el => observer.observe(el));

  applyLanguage(currentLang);
  loadReleases(false);
})();
